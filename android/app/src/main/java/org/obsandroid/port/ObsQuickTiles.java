// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import org.json.JSONObject;

/** Helpers shared by Android Quick Settings Tiles and launcher shortcuts. */
final class ObsQuickTiles {
    static final String EXTRA_QUICK_ACTION = "obs_quick_action";
    static final String ACTION_TOGGLE_STREAM = "toggle_stream";
    static final String ACTION_START_STREAM = "start_stream";
    static final String ACTION_TOGGLE_RECORD = "toggle_record";
    static final String ACTION_START_RECORD = "start_record";
    static final String ACTION_SAVE_REPLAY = "save_replay";
    static final String ACTION_OPEN_VERTICAL = "open_vertical";
    static final String ACTION_OPEN_QT = "open_qt";

    static volatile boolean sStreamingActive = false;
    static volatile boolean sRecordingActive = false;
    static volatile boolean sReplayActive = false;

    static void updateLiveFlags(Context ctx, boolean streaming, boolean recording, boolean replay) {
        boolean changed = (sStreamingActive != streaming)
            || (sRecordingActive != recording)
            || (sReplayActive != replay);
        sStreamingActive = streaming;
        sRecordingActive = recording;
        sReplayActive = replay;
        if (changed && ctx != null) {
            requestSync(ctx);
        }
    }

    static void requestSync(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        Context app = ctx.getApplicationContext();
        try {
            TileService.requestListeningState(app, new ComponentName(app, StreamQuickTileService.class));
            TileService.requestListeningState(app, new ComponentName(app, RecordQuickTileService.class));
            TileService.requestListeningState(app, new ComponentName(app, ReplayQuickTileService.class));
        } catch (Throwable ignored) {}
    }

    static void syncFromNativeAsync(Context ctx) {
        if (ctx == null || !FlutterStudioActivity.isEngineAlive()) return;
        EngineRuntime.EXECUTOR.execute(() -> {
            try {
                String json = NativeBridge.flutterGetStateCompact();
                if (json == null || json.isEmpty()) return;
                JSONObject st = new JSONObject(json);
                updateLiveFlags(
                    ctx,
                    st.optBoolean("streaming", false),
                    st.optBoolean("recording", false),
                    st.optBoolean("replayActive", false)
                );
            } catch (Throwable ignored) {}
        });
    }

    static boolean executeOrLaunch(TileService tileService, String liveAction, String launchAction) {
        Context app = tileService.getApplicationContext();
        if (FlutterStudioActivity.isEngineAlive()) {
            Intent svc = new Intent(app, CaptureService.class).setAction(CaptureService.QUICK_ACTION)
                .putExtra(EXTRA_QUICK_ACTION, liveAction);
            try {
                app.startService(svc);
            } catch (Throwable t) {
                try {
                    app.startForegroundService(svc);
                } catch (Throwable ignored) {}
            }
            return true;
        }
        Intent launch = new Intent(app, LauncherActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_QUICK_ACTION, launchAction);
        if (Build.VERSION.SDK_INT >= 34) {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                app,
                launchAction.hashCode(),
                launch,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            tileService.startActivityAndCollapse(pi);
        } else {
            @SuppressWarnings("deprecation")
            Runnable r = () -> tileService.startActivityAndCollapse(launch);
            r.run();
        }
        return false;
    }

    private ObsQuickTiles() {}
}
