// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.ActivityManager;
import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Real-time Android hardware, MediaCodec, RAM, thermal, audio, optional runtime, and network (CGNAT/LAN) diagnostics.
 */
public final class DeviceDiagnostics {
    private static final String TAG = "ObsDiagnostics";

    public static int recommendedReplayBudgetMb(Context ctx) {
        if (ctx == null) return 96;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 96;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            long totalMb = mi.totalMem / (1024L * 1024L);
            if (mi.lowMemory || totalMb <= 4200L) return 64;
            if (totalMb <= 8400L) return 128;
            if (totalMb <= 12500L) return 192;
            return 256;
        } catch (Throwable ignored) {
            return 96;
        }
    }

    public static void applyReplayBudgetForDevice(Context ctx) {
        int mb = recommendedReplayBudgetMb(ctx);
        try {
            NativeBridge.setReplayMemoryBudgetMb(mb);
            Log.i(TAG, "Applied dynamic Replay RAM budget: " + mb + " MiB");
        } catch (Throwable ignored) {}
    }

    private static JSONObject inspectEncoderForMime(String mime, String label) {
        JSONObject out = new JSONObject();
        try {
            out.put("label", label);
            out.put("mime", mime);
            out.put("supported", false);
            out.put("hardware", false);
            out.put("name", "");
            out.put("maxInstances", 0);
            out.put("maxWidth", 0);
            out.put("maxHeight", 0);
            out.put("maxBitrateKbps", 0);

            MediaCodecInfo best = null;
            boolean bestHw = false;
            for (MediaCodecInfo info : CodecSelector.getRegularCodecs()) {
                if (!info.isEncoder()) continue;
                boolean match = false;
                for (String t : info.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(mime)) { match = true; break; }
                }
                if (!match) continue;
                boolean hw = Build.VERSION.SDK_INT >= 29
                    ? (!info.isSoftwareOnly() && info.isHardwareAccelerated())
                    : (!info.getName().toLowerCase(java.util.Locale.ROOT).startsWith("omx.google."));
                if (best == null || (hw && !bestHw)) {
                    best = info;
                    bestHw = hw;
                }
            }
            if (best != null) {
                MediaCodecInfo.CodecCapabilities caps = best.getCapabilitiesForType(mime);
                out.put("supported", true);
                out.put("hardware", bestHw);
                out.put("name", best.getName());
                out.put("maxInstances", caps.getMaxSupportedInstances());
                MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
                if (vc != null) {
                    out.put("maxWidth", vc.getSupportedWidths().getUpper());
                    out.put("maxHeight", vc.getSupportedHeights().getUpper());
                    out.put("maxBitrateKbps", vc.getBitrateRange().getUpper() / 1000);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "inspectEncoderForMime(" + mime + ") failed: " + t.getMessage());
        }
        return out;
    }

    public static JSONObject getNetworkDiagnostics(Context ctx) {
        JSONObject net = new JSONObject();
        boolean wifi = false;
        boolean ethernet = false;
        boolean cellular = false;
        List<String> ipv4s = new ArrayList<>();
        try {
            if (ctx != null) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities nc = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (nc != null) {
                        wifi = nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                        ethernet = nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                        cellular = nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    }
                }
            }
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && !ipv4s.contains(host)) ipv4s.add(host);
                    }
                }
            }
        } catch (Throwable ignored) {}

        boolean likelyCgnat = cellular && !wifi && !ethernet;
        String warning = "";
        if (likelyCgnat) {
            warning = "Estás en datos móviles (probable CGNAT): usa SRT Caller o RTMP saliente. SRT Listener y Control Remoto Web LAN requieren Wi-Fi o Ethernet.";
        } else if (!wifi && !ethernet) {
            warning = "Sin conexión Wi-Fi/Ethernet activa para recepción LAN (NDI/OMT/Web Remote).";
        }
        try {
            net.put("wifi", wifi);
            net.put("ethernet", ethernet);
            net.put("cellular", cellular);
            net.put("likelyCgnat", likelyCgnat);
            net.put("cgnatWarning", warning);
            JSONArray ips = new JSONArray();
            for (String ip : ipv4s) ips.put(ip);
            net.put("ipv4List", ips);
        } catch (Throwable ignored) {}
        return net;
    }

    public static String getDiagnosticsJson(Context ctx) {
        JSONObject root = new JSONObject();
        try {
            long totalMb = 0, availMb = 0;
            boolean lowMem = false;
            if (ctx != null) {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    totalMb = mi.totalMem / (1024L * 1024L);
                    availMb = mi.availMem / (1024L * 1024L);
                    lowMem = mi.lowMemory;
                }
            }
            root.put("ramTotalMb", totalMb);
            root.put("ramAvailMb", availMb);
            root.put("lowMemory", lowMem);
            root.put("replayBudgetMb", recommendedReplayBudgetMb(ctx));
            root.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a");
            root.put("sdkInt", Build.VERSION.SDK_INT);
            root.put("deviceModel", Build.MANUFACTURER + " " + Build.MODEL);

            JSONArray codecs = new JSONArray();
            JSONObject h264 = inspectEncoderForMime("video/avc", "H.264 / AVC");
            JSONObject hevc = inspectEncoderForMime("video/hevc", "H.265 / HEVC");
            JSONObject av1 = inspectEncoderForMime("video/av01", "AV1");
            JSONObject aac = inspectEncoderForMime("audio/mp4a-latm", "AAC Audio");
            codecs.put(h264);
            codecs.put(hevc);
            codecs.put(av1);
            codecs.put(aac);
            root.put("codecs", codecs);

            int maxH264 = h264.optInt("maxInstances", 0);
            String codecAdvice = (maxH264 > 0 && maxH264 <= 3)
                ? ("Este SoC limita H.264 a " + maxH264 + " instancias simultáneas: usá Mosaico 2×2 en ISO si grabás y transmitís a la vez.")
                : (maxH264 > 0 ? ("MediaCodec H.264 soporta hasta " + maxH264 + " instancias hardware simultáneas.") : "");
            root.put("codecAdvice", codecAdvice);

            root.put("network", getNetworkDiagnostics(ctx));

            JSONObject audio = new JSONObject();
            boolean pbActive = AudioCaptureController.isPlaybackCaptureActive();
            boolean pbSilenced = AudioCaptureController.isPlaybackCaptureSilenced();
            String pbSource = AudioCaptureController.playbackBlockedSource();
            audio.put("playbackCaptureActive", pbActive);
            audio.put("playbackSilenced", pbSilenced);
            audio.put("playbackBlockedSource", pbSource);
            audio.put("playbackStatus", ScreenCaptureController.playbackStatusDescription(ctx));
            audio.put("playbackWarning", pbSilenced
                ? ObsLanguage.t(ctx,
                    "Audio interno bloqueado por " + (pbSource.isEmpty() ? "la app abierta" : pbSource)
                        + ": no permite captura interna por políticas de Android/DRM.",
                    "Áudio interno bloqueado por " + (pbSource.isEmpty() ? "o app aberto" : pbSource)
                        + ": não permite captura interna por políticas do Android/DRM.",
                    "Internal audio blocked by " + (pbSource.isEmpty() ? "the active app" : pbSource)
                        + ": disallows internal capture due to Android/DRM policy.")
                : "");
            root.put("audio", audio);

            JSONObject runtimes = new JSONObject();
            boolean ndiInstalled = false;
            boolean cubismInstalled = false;
            if (ctx != null) {
                File ndiLib = NdiDiscoveryManager.getInternalNdiLibFile(ctx);
                File bundledNdi = new File(ctx.getApplicationInfo().nativeLibraryDir, "libndi.so");
                ndiInstalled = (ndiLib.isFile() && ndiLib.length() > 65536)
                    || (bundledNdi.isFile() && bundledNdi.length() > 65536);
                if (!ndiInstalled && ctx.getApplicationInfo().sourceDir != null) {
                    try (java.util.zip.ZipFile apk = new java.util.zip.ZipFile(ctx.getApplicationInfo().sourceDir)) {
                        java.util.zip.ZipEntry ze = apk.getEntry("lib/arm64-v8a/libndi.so");
                        ndiInstalled = (ze != null && ze.getSize() > 65536);
                    } catch (Throwable ignored) {}
                }
                File cubism = new File(ctx.getFilesDir(), "obs-studio/vtuber/live2dcubismcore.min.js");
                cubismInstalled = cubism.isFile() && cubism.length() > 8192;
                if (!cubismInstalled) {
                    try (java.io.InputStream is = ctx.getAssets().open("vtuber/live2dcubismcore.min.js")) {
                        cubismInstalled = is.read() >= 0;
                    } catch (Throwable ignored) {}
                }
            }
            runtimes.put("ndiInstalled", ndiInstalled);
            runtimes.put("cubismInstalled", cubismInstalled);
            root.put("runtimes", runtimes);

            JSONArray omtArr = new JSONArray();
            String omtRaw = NdiDiscoveryManager.listOmtMdnsSources();
            if (omtRaw != null && !omtRaw.isEmpty()) {
                for (String line : omtRaw.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    String[] p = line.split("\t", 2);
                    JSONObject o = new JSONObject();
                    o.put("name", p[0]);
                    o.put("url", p.length > 1 ? p[1] : "");
                    omtArr.put(o);
                }
            }
            root.put("omtMdnsSources", omtArr);

            JSONArray ndiArr = new JSONArray();
            String ndiRaw = NdiDiscoveryManager.listMdnsSources();
            if (ndiRaw != null && !ndiRaw.isEmpty()) {
                for (String line : ndiRaw.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    String[] p = line.split("\t", 2);
                    JSONObject o = new JSONObject();
                    o.put("name", p[0]);
                    o.put("address", p.length > 1 ? p[1] : "");
                    ndiArr.put(o);
                }
            }
            root.put("ndiMdnsSources", ndiArr);
        } catch (Throwable t) {
            Log.w(TAG, "getDiagnosticsJson failed: " + t.getMessage());
        }
        return root.toString();
    }

    private DeviceDiagnostics() {}
}
