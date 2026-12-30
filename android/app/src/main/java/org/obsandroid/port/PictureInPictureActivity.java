// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.util.Rational;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Toast;
import java.util.Collections;

/** Independent Program / Camera PiP display; texture ownership retires only after native EGL teardown. */
public final class PictureInPictureActivity extends Activity implements TextureView.SurfaceTextureListener {
    public static final String EXTRA_MODE = "pip_mode"; // 0 = Program, 1 = Camera PiP
    private static final String ACTION_TOGGLE_MODE = "org.obsandroid.port.PIP_TOGGLE_MODE";

    private static final class Lease {
        final SurfaceTexture texture;
        final Surface surface;
        volatile boolean retired;
        Lease(SurfaceTexture texture) { this.texture = texture; surface = new Surface(texture); }
    }
    private Lease visibleLease;
    private Lease nativeLease; // EngineRuntime.EXECUTOR only.
    private boolean entered;
    private int pipMode; // 0 = Program, 1 = Camera
    private BroadcastReceiver modeReceiver;

    private PictureInPictureParams buildPipParams() {
        Intent toggleIntent = new Intent(ACTION_TOGGLE_MODE).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getBroadcast(this, 701, toggleIntent, flags);
        String title = pipMode == 1
            ? ObsLanguage.t(this, "Ver Programa", "Ver Programa", "View Program")
            : ObsLanguage.t(this, "Ver Cámara", "Ver Câmera", "View Camera");
        Icon icon = Icon.createWithResource(this, android.R.drawable.ic_menu_camera);
        RemoteAction action = new RemoteAction(icon, title, title, pi);
        return new PictureInPictureParams.Builder()
            .setAspectRatio(new Rational(16, 9))
            .setActions(Collections.singletonList(action))
            .build();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        pipMode = getIntent() != null ? getIntent().getIntExtra(EXTRA_MODE, 0) : 0;
        NativeBridge.setPipPreviewMode(pipMode);
        modeReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!ACTION_TOGGLE_MODE.equals(intent.getAction())) return;
                pipMode = (pipMode == 0) ? 1 : 0;
                NativeBridge.setPipPreviewMode(pipMode);
                try { setPictureInPictureParams(buildPipParams()); } catch (Throwable ignored) {}
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_TOGGLE_MODE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(modeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(modeReceiver, filter);
        TextureView preview = new TextureView(this);
        preview.setSurfaceTextureListener(this); setContentView(preview);
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        Lease lease = new Lease(texture); visibleLease = lease;
        EngineRuntime.EXECUTOR.execute(() -> {
            if (lease.retired) return;
            NativeBridge.setPipPreviewMode(pipMode);
            boolean attached = NativeBridge.attachPipPreview(lease.surface, width, height);
            if (attached) nativeLease = lease;
            runOnUiThread(() -> {
                if (isFinishing() || lease.retired) return;
                if (!attached) {
                    Toast.makeText(this, ObsLanguage.t(this,
                        "Abre el estudio antes de usar la vista flotante",
                        "Abra o estúdio antes de usar a visualização flutuante",
                        "Open the studio before using Picture-in-Picture"), Toast.LENGTH_SHORT).show();
                    finish();
                    return;
                }
                previewEnter();
            });
        });
    }
    private void previewEnter() {
        if (entered) return;
        try {
            // Program/Camera is letterboxed by the OBS display callback for either canvas orientation.
            entered = enterPictureInPictureMode(buildPipParams());
        } catch (RuntimeException unavailable) { entered = false; }
        android.util.Log.i("ObsPiP", "entered=" + entered + " mode=" + pipMode);
        if (!entered) {
            Toast.makeText(this, ObsLanguage.t(this,
                "Android no permitió la ventana flotante",
                "O Android não permitiu a janela flutuante",
                "Android did not allow Picture-in-Picture"), Toast.LENGTH_SHORT).show();
            finish();
        }
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        Lease lease = visibleLease;
        if (lease == null) return;
        EngineRuntime.EXECUTOR.execute(() -> { if (!lease.retired && nativeLease == lease) NativeBridge.attachPipPreview(lease.surface, width, height); });
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        Lease lease = visibleLease; visibleLease = null;
        if (lease != null) retire(lease);
        return false;
    }
    private void retire(Lease lease) {
        if (lease.retired) return;
        lease.retired = true;
        EngineRuntime.EXECUTOR.execute(() -> {
            if (nativeLease == lease) { NativeBridge.detachPipPreview(); nativeLease = null; }
            lease.surface.release(); lease.texture.release();
        });
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration config) {
        super.onPictureInPictureModeChanged(inPip, config);
        if (!inPip && entered && !isFinishing()) {
            Activity studio = ObsHost.getActiveActivity();
            if (studio != null && studio != this) startActivity(new Intent(this, studio.getClass()).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            finish();
        }
    }
    @Override protected void onDestroy() {
        if (modeReceiver != null) {
            try { unregisterReceiver(modeReceiver); } catch (Throwable ignored) {}
            modeReceiver = null;
        }
        if (visibleLease != null) { retire(visibleLease); visibleLease = null; }
        super.onDestroy();
    }
}
