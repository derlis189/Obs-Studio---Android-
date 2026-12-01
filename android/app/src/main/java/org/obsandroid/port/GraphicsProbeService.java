// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import org.json.JSONObject;

/** This process never loads NativeBridge/libobs/Qt or opens any user recording. */
public final class GraphicsProbeService extends Service {
    private HandlerThread worker;
    private Messenger messenger;
    private static native String nativeProbe(String codec, String request);

    @Override public void onCreate() {
        super.onCreate();
        worker = new HandlerThread("obs-graphics-diagnostic"); worker.start();
        messenger = new Messenger(new Handler(worker.getLooper(), message -> {
            if (message.what == 2 || (message.what == 3 && (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)) { terminate(); return true; }
            if (message.what != 1 || message.replyTo == null) return false;
            JSONObject result;
            try {
                System.loadLibrary("obs-graphics-probe");
                String request = message.getData().getString("codec_request",
                    "{\"mime\":\"video/avc\",\"width\":320,\"height\":240,\"fps\":30,\"bitrate\":1000000,\"mode\":2}");
                String config = CodecSelector.videoConfig(request);
                String codec = new JSONObject(config).optString("codec", "");
                result = new JSONObject(nativeProbe(codec, request));
            } catch (Throwable error) {
                result = new JSONObject();
                try { result.put("compatible", false).put("failedStage", "probeException").put("error", error.getClass().getSimpleName()); }
                catch (Exception ignored) {}
            }
            try {
                result.put("probePid", Process.myPid()).put("process", Application.getProcessName());
                Message reply = Message.obtain(null, 1);
                Bundle data = new Bundle(); data.putString("report", result.toString()); reply.setData(data);
                message.replyTo.send(reply);
            } catch (Exception error) { terminate(); }
            return true;
        }));
    }

    @Override public IBinder onBind(Intent intent) { return messenger.getBinder(); }
    @Override public void onDestroy() {
        if (worker != null) worker.quitSafely();
        super.onDestroy();
        terminate();
    }
    private static void terminate() {
        // Never allow a future manifest/configuration mistake to kill the studio process.
        if (Application.getProcessName().endsWith(":graphicsprobe")) Process.killProcess(Process.myPid());
    }
}
