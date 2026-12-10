// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.util.Rational;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Toast;

/** Independent Program display; texture ownership retires only after native EGL teardown. */
public final class PictureInPictureActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final class Lease {
        final SurfaceTexture texture;
        final Surface surface;
        volatile boolean retired;
        Lease(SurfaceTexture texture) { this.texture = texture; surface = new Surface(texture); }
    }
    private Lease visibleLease;
    private Lease nativeLease; // EngineRuntime.EXECUTOR only.
    private boolean entered;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextureView preview = new TextureView(this);
        preview.setSurfaceTextureListener(this); setContentView(preview);
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        Lease lease = new Lease(texture); visibleLease = lease;
        EngineRuntime.EXECUTOR.execute(() -> {
            if (lease.retired) return;
            boolean attached = NativeBridge.attachPipPreview(lease.surface, width, height);
            if (attached) nativeLease = lease;
            runOnUiThread(() -> {
                if (isFinishing() || lease.retired) return;
                if (!attached) { Toast.makeText(this, "Abre el estudio antes de usar la vista flotante", Toast.LENGTH_SHORT).show(); finish(); return; }
                previewEnter();
            });
        });
    }
    private void previewEnter() {
        if (entered) return;
        try {
            // Program is letterboxed by the OBS display callback for either canvas orientation.
            entered = enterPictureInPictureMode(new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(16, 9)).build());
        } catch (RuntimeException unavailable) { entered = false; }
        android.util.Log.i("ObsPiP", "entered=" + entered);
        if (!entered) { Toast.makeText(this, "Android no permitió la ventana flotante", Toast.LENGTH_SHORT).show(); finish(); }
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
        if (visibleLease != null) { retire(visibleLease); visibleLease = null; }
        super.onDestroy();
    }
}
