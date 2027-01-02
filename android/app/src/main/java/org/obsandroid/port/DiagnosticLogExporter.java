// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Collects a sanitized, self-contained device diagnostic report (device & SoC hardware,
 * runtime permissions, live memory/battery/power/thermal consumption, Camera2 & USB UVC
 * active/detected cameras, audio/screen capture state, libobs state & session logs,
 * historical process crashes/ANRs/OOM kills, and current-process logcat) and exports or
 * shares it via Android's share sheet or Storage Access Framework.
 */
public final class DiagnosticLogExporter {
    private static final String TAG = "ObsDiagExport";
    private static final int MAX_CACHED_REPORTS = 5;
    private static final int MAX_LOGCAT_BYTES = 260 * 1024;
    private static final int MAX_OBS_LOG_TAIL_BYTES = 96 * 1024;
    private static final int MAX_CRASH_FILE_BYTES = 32 * 1024;

    // Patterns used to scrub stream keys, auth tokens, passwords, and embedded URL credentials.
    private static final Pattern PAT_JSON_SECRET = Pattern.compile(
        "(?i)(\"(?:key|stream_?key|passphrase|password|token|secret|auth|authorization|oauth|cookie|client_secret|access_token|refresh_token)\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern PAT_KV_SECRET = Pattern.compile(
        "(?i)((?:stream_?key|passphrase|password|passwd|pwd|token|secret|auth|streamid|oauth|api_?key)\\s*[=:]\\s*)([^\\s&;,\"'\\)\\]}]+)");
    private static final Pattern PAT_BEARER = Pattern.compile(
        "(?i)(Bearer\\s+|Basic\\s+|oauth:)([A-Za-z0-9._~+/=-]{6,})");
    private static final Pattern PAT_URL_USERINFO = Pattern.compile(
        "(?i)([a-z][a-z0-9+.-]*://)([^\\s/@:]+:[^\\s/@]+)(@)");
    private static final Pattern PAT_RTMP_KEY = Pattern.compile(
        "(?i)((?:rtmps?|srt|rist)://[^\\s\"'<>]+/(?:live2?|app|stream|publish|ingest)/)([^\\s\"'<>?&#]+)");
    private static final Pattern PAT_TWITCH_LIVE_KEY = Pattern.compile(
        "\\b(live_[0-9]{5,}_[A-Za-z0-9_-]{8,})\\b");

    private DiagnosticLogExporter() {}

    static String sanitizeSecrets(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        s = PAT_JSON_SECRET.matcher(s).replaceAll("$1[REDACTED]$3");
        s = PAT_BEARER.matcher(s).replaceAll("$1[REDACTED]");
        s = PAT_URL_USERINFO.matcher(s).replaceAll("$1[REDACTED]$3");
        s = PAT_RTMP_KEY.matcher(s).replaceAll("$1[REDACTED]");
        s = PAT_TWITCH_LIVE_KEY.matcher(s).replaceAll("[REDACTED_STREAM_KEY]");
        s = PAT_KV_SECRET.matcher(s).replaceAll("$1[REDACTED]");
        return s;
    }

    static String suggestedFilename() {
        String model = (Build.MODEL != null ? Build.MODEL : "android")
            .replaceAll("[^A-Za-z0-9._-]+", "_")
            .replaceAll("^_+|_+$", "");
        if (model.isEmpty()) model = "android";
        if (model.length() > 24) model = model.substring(0, 24);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return "obs-android-diag-" + model + "-" + fmt.format(new Date()) + ".txt";
    }

    private static String prettyJson(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "{}";
        try {
            String trimmed = raw.trim();
            if (trimmed.startsWith("[")) return new JSONArray(trimmed).toString(2);
            return new JSONObject(trimmed).toString(2);
        } catch (Throwable ignored) {
            return raw;
        }
    }

    private static String prettyJson(JSONObject obj) {
        if (obj == null) return "{}";
        try {
            return obj.toString(2);
        } catch (Throwable ignored) {
            return obj.toString();
        }
    }

    private static boolean hasPerm(Context ctx, String perm) {
        try {
            return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static JSONObject collectPermissions(Context ctx) {
        JSONObject p = new JSONObject();
        try {
            p.put("CAMERA", hasPerm(ctx, Manifest.permission.CAMERA));
            p.put("RECORD_AUDIO", hasPerm(ctx, Manifest.permission.RECORD_AUDIO));
            if (Build.VERSION.SDK_INT >= 31) {
                p.put("BLUETOOTH_CONNECT", hasPerm(ctx, Manifest.permission.BLUETOOTH_CONNECT));
            }
            if (Build.VERSION.SDK_INT >= 33) {
                p.put("POST_NOTIFICATIONS", hasPerm(ctx, Manifest.permission.POST_NOTIFICATIONS));
            }
            p.put("SYSTEM_ALERT_WINDOW", Settings.canDrawOverlays(ctx));
        } catch (Throwable ignored) {}
        return p;
    }

    private static JSONObject collectPowerStats(Context ctx) {
        JSONObject p = new JSONObject();
        try {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                int curNowUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                int curAvgUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
                int chargeUah = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                p.put("capacityPct", cap);
                if (curNowUa != Integer.MIN_VALUE) {
                    p.put("currentNowMicroA", curNowUa);
                    p.put("currentNowMilliA", Math.round(curNowUa / 100.0) / 10.0);
                }
                if (curAvgUa != Integer.MIN_VALUE) {
                    p.put("currentAvgMicroA", curAvgUa);
                    p.put("currentAvgMilliA", Math.round(curAvgUa / 100.0) / 10.0);
                }
                if (chargeUah != Integer.MIN_VALUE && chargeUah > 0) {
                    p.put("chargeCounterMah", Math.round(chargeUah / 1000.0));
                }
                p.put("charging", bm.isCharging());
            }
            if (Build.VERSION.SDK_INT >= 29) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    p.put("powerSaveMode", pm.isPowerSaveMode());
                    p.put("ignoringBatteryOptimizations", pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));
                    p.put("thermalStatus", pm.getCurrentThermalStatus());
                }
            }
        } catch (Throwable ignored) {}
        return p;
    }

    private static String exitReasonName(int reason) {
        if (Build.VERSION.SDK_INT < 30) return String.valueOf(reason);
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY (OOM/LMK)";
            case ApplicationExitInfo.REASON_CRASH: return "JAVA_CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "NATIVE_CRASH";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INIT_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            default: return "REASON_" + reason;
        }
    }

    private static void appendHistoricalExitReasons(Context ctx, StringBuilder sb) {
        if (Build.VERSION.SDK_INT < 30) {
            sb.append("(Requires Android 11+ / API 30+)\n");
            return;
        }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                sb.append("(ActivityManager unavailable)\n");
                return;
            }
            List<ApplicationExitInfo> reasons = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 8);
            if (reasons == null || reasons.isEmpty()) {
                sb.append("(No historical process exits recorded)\n");
                return;
            }
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            for (ApplicationExitInfo info : reasons) {
                sb.append("- ").append(fmt.format(new Date(info.getTimestamp())))
                  .append(" | proc=").append(info.getProcessName())
                  .append(" | pid=").append(info.getPid())
                  .append(" | reason=").append(exitReasonName(info.getReason()))
                  .append(" | status=").append(info.getStatus())
                  .append(" | importance=").append(info.getImportance())
                  .append(" | pssKb=").append(info.getPss())
                  .append(" | rssKb=").append(info.getRss());
                String desc = info.getDescription();
                if (desc != null && !desc.isEmpty()) {
                    sb.append(" | desc=").append(desc);
                }
                sb.append('\n');
                if (info.getReason() == ApplicationExitInfo.REASON_ANR
                        || info.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    try (InputStream trace = info.getTraceInputStream()) {
                        if (trace != null) {
                            byte[] buf = readBounded(trace, 16 * 1024);
                            if (buf.length > 0) {
                                sb.append("  --- exit trace (first 16 KiB) ---\n");
                                sb.append(new String(buf, StandardCharsets.UTF_8)).append('\n');
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            sb.append("(Could not read historical process exits: ").append(t.getMessage()).append(")\n");
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[4096];
        int remaining = maxBytes;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n <= 0) break;
            bos.write(buf, 0, n);
            remaining -= n;
        }
        return bos.toByteArray();
    }

    private static String readFileTail(File file, int maxBytes) {
        if (file == null || !file.isFile()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            if (len <= 0) return "";
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            byte[] data = new byte[(int) (len - start)];
            raf.readFully(data);
            String text = new String(data, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = text.indexOf('\n');
                if (nl >= 0 && nl + 1 < text.length()) {
                    text = "... [truncated " + start + " bytes] ...\n" + text.substring(nl + 1);
                }
            }
            return text;
        } catch (Throwable t) {
            return "(error reading " + file.getName() + ": " + t.getMessage() + ")";
        }
    }

    private static void appendRecentFiles(File dir, int maxFiles, int maxBytesPerFile, StringBuilder sb) {
        if (dir == null || !dir.isDirectory()) {
            sb.append("(Directory absent: ").append(dir != null ? dir.getName() : "null").append(")\n");
            return;
        }
        File[] files = dir.listFiles(f -> f.isFile() && (f.getName().endsWith(".txt") || f.getName().endsWith(".log")));
        if (files == null || files.length == 0) {
            sb.append("(No files found)\n");
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        int count = Math.min(files.length, maxFiles);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (int i = 0; i < count; i++) {
            File f = files[i];
            sb.append("--- ").append(f.getName())
              .append(" (").append(f.length()).append(" bytes, modified ")
              .append(fmt.format(new Date(f.lastModified()))).append(") ---\n");
            sb.append(readFileTail(f, maxBytesPerFile));
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        }
    }

    private static void appendSanitizedBasicIni(Context ctx, StringBuilder sb) {
        File profilesDir = new File(ctx.getFilesDir(), "obs-studio/basic/profiles");
        if (!profilesDir.isDirectory()) {
            sb.append("(No OBS profile directory)\n");
            return;
        }
        File[] profiles = profilesDir.listFiles(File::isDirectory);
        if (profiles == null || profiles.length == 0) {
            sb.append("(No OBS profiles found)\n");
            return;
        }
        for (File p : profiles) {
            File basicIni = new File(p, "basic.ini");
            if (!basicIni.isFile()) continue;
            sb.append("--- profile: ").append(p.getName()).append("/basic.ini ---\n");
            sb.append(readFileTail(basicIni, 16 * 1024));
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        }
    }

    private static String captureProcessLogcat() {
        Process proc = null;
        try {
            int pid = android.os.Process.myPid();
            ProcessBuilder pb = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=" + pid);
            pb.redirectErrorStream(true);
            proc = pb.start();
            final InputStream is = proc.getInputStream();
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {}
            }, "OBS-LogcatRead");
            reader.start();
            boolean finished = proc.waitFor(3, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
            }
            reader.join(500);
            byte[] all = bos.toByteArray();
            if (all.length <= MAX_LOGCAT_BYTES) {
                return new String(all, StandardCharsets.UTF_8);
            }
            int offset = all.length - MAX_LOGCAT_BYTES;
            String tail = new String(all, offset, MAX_LOGCAT_BYTES, StandardCharsets.UTF_8);
            int nl = tail.indexOf('\n');
            if (nl >= 0 && nl + 1 < tail.length()) tail = tail.substring(nl + 1);
            return "... [logcat truncated " + offset + " bytes] ...\n" + tail;
        } catch (Throwable t) {
            return "(logcat unavailable: " + t.getMessage() + ")\n";
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String collectLiveEngineStateSafe() {
        try {
            if (FlutterStudioActivity.isEngineAlive()) {
                String state = NativeBridge.flutterGetState();
                if (state != null && !state.isEmpty()) return prettyJson(state);
            } else if (QtObsActivity.getActiveInstance() != null) {
                String state = NativeBridge.remoteGetState();
                if (state != null && !state.isEmpty()) return prettyJson(state);
            }
        } catch (Throwable t) {
            return "(engine state unavailable: " + t.getMessage() + ")";
        }
        return "(OBS engine not currently active in this process)";
    }

    static String buildShortSummary(Context ctx) {
        Context app = ctx.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(LauncherActivity.PREFS_NAME, Context.MODE_PRIVATE);
        String uiMode = QtObsActivity.getActiveInstance() != null
            ? "qt" : prefs.getString(LauncherActivity.KEY_UI_MODE, "flutter");
        StringBuilder sb = new StringBuilder(256);
        sb.append("OBS Studio Android ").append(BuildConfig.VERSION_NAME)
          .append(" (").append(BuildConfig.APPLICATION_ID).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" | Android ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")");
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) {
            sb.append(" | SoC ").append(Build.SOC_MODEL);
        }
        sb.append('\n');
        sb.append("UI: ").append(uiMode)
          .append(" | Lang: ").append(ObsLanguage.get(app))
          .append(" | Cameras active: ").append(CaptureService.cameraActive)
          .append(" | USB UVC: ").append(CaptureService.uvcActive)
          .append(" | Mic: ").append(CaptureService.microphoneActive)
          .append(" | Screen: ").append(CaptureService.screenActive);
        return sb.toString();
    }

    public static String buildReport(Context ctx) {
        Context app = ctx.getApplicationContext();
        SimpleDateFormat utcFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        utcFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        SimpleDateFormat localFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
        Date now = new Date();
        SharedPreferences prefs = app.getSharedPreferences(LauncherActivity.PREFS_NAME, Context.MODE_PRIVATE);
        String uiMode = QtObsActivity.getActiveInstance() != null
            ? "qt" : prefs.getString(LauncherActivity.KEY_UI_MODE, "flutter");

        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("====================================================================\n");
        sb.append("OBS STUDIO ANDROID — DIAGNOSTIC LOG REPORT\n");
        sb.append("====================================================================\n");
        sb.append("Generated UTC   : ").append(utcFmt.format(now)).append('\n');
        sb.append("Generated Local : ").append(localFmt.format(now)).append('\n');
        sb.append("App Package     : ").append(BuildConfig.APPLICATION_ID).append('\n');
        sb.append("App Version     : ").append(BuildConfig.VERSION_NAME)
          .append(" (code ").append(BuildConfig.VERSION_CODE).append(", debug=").append(BuildConfig.DEBUG).append(")\n");
        sb.append("Build Flags     : PGO=").append(BuildConfig.OBS_PGO_MODE)
          .append(", dynamicFeatures=").append(BuildConfig.OBS_DYNAMIC_FEATURES).append('\n');
        sb.append("UI Mode / Lang  : ").append(uiMode)
          .append(" / ").append(ObsLanguage.get(app)).append('\n');
        sb.append("PID / Process   : ").append(android.os.Process.myPid()).append('\n');
        sb.append("Device          : ").append(Build.MANUFACTURER).append(' ')
          .append(Build.BRAND).append(' ').append(Build.MODEL)
          .append(" (device=").append(Build.DEVICE)
          .append(", board=").append(Build.BOARD)
          .append(", hardware=").append(Build.HARDWARE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) {
            sb.append("SoC             : ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL)
              .append(" | mediaPerfClass=").append(Build.VERSION.MEDIA_PERFORMANCE_CLASS).append('\n');
        }
        sb.append("Android OS      : ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT)
          .append(", patch=").append(Build.VERSION.SECURITY_PATCH)
          .append(", inc=").append(Build.VERSION.INCREMENTAL).append(")\n");
        sb.append("ABIs            : ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');

        sb.append("\n[1] RUNTIME PERMISSIONS\n");
        sb.append(prettyJson(collectPermissions(app))).append('\n');

        sb.append("\n[2] CONSUMPTION, BATTERY, POWER, THERMAL & MEMORY\n");
        sb.append("-- Power & BatteryManager --\n");
        sb.append(prettyJson(collectPowerStats(app))).append('\n');
        sb.append("-- Mobile Thermal Policy --\n");
        sb.append(prettyJson(ThermalController.statusJson())).append('\n');
        sb.append("-- Live Device Health (RAM/PSS/GPU/Thermal/Work Budgets) --\n");
        sb.append(prettyJson(ObsHost.getDeviceHealthJson())).append('\n');

        sb.append("\n[3] CAMERAS (CAMERA2 & USB UVC), AUDIO & SCREEN CAPTURE STATE\n");
        sb.append("-- CaptureService Live Snapshot --\n");
        sb.append(prettyJson(CaptureService.getDiagnosticSnapshot(app))).append('\n');
        sb.append("-- Camera2 Enumerated Cameras --\n");
        try {
            sb.append(CameraController.listCameras(app)).append('\n');
        } catch (Throwable t) {
            sb.append("(listCameras error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- USB PTP DSLR Snapshot --\n");
        try {
            sb.append(prettyJson(UsbPtpController.getDiagnosticSnapshot(app))).append('\n');
        } catch (Throwable t) {
            sb.append("(UsbPtpController error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Browser Sources Snapshot --\n");
        try {
            sb.append(prettyJson(BrowserSourceManager.getDiagnosticSnapshot())).append('\n');
        } catch (Throwable t) {
            sb.append("(BrowserSourceManager error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Native Live Chat Snapshot --\n");
        try {
            sb.append(prettyJson(NativeChatManager.getDiagnosticSnapshot())).append('\n');
        } catch (Throwable t) {
            sb.append("(NativeChatManager error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Hardware Video Sources Snapshot --\n");
        try {
            sb.append(prettyJson(NativeBridge.getHwVideoDiagnostics())).append('\n');
        } catch (Throwable t) {
            sb.append("(HwVideo diagnostics unavailable: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Live Graphics & Text Sources Snapshot --\n");
        try {
            sb.append(prettyJson(LiveGraphicsManager.getDiagnosticSnapshot())).append('\n');
        } catch (Throwable t) {
            sb.append("(LiveGraphicsManager error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Network Inputs Snapshot (NDI / SRT / RIST) --\n");
        try {
            sb.append(prettyJson(NdiDiscoveryManager.getDiagnosticSnapshot(app))).append('\n');
        } catch (Throwable t) {
            sb.append("(NdiDiscoveryManager error: ").append(t.getMessage()).append(")\n");
        }
        try {
            sb.append(prettyJson(NativeBridge.getNetworkSourcesDiagnostics())).append('\n');
        } catch (Throwable t) {
            sb.append("(Network sources diagnostics unavailable: ").append(t.getMessage()).append(")\n");
        }
        sb.append("-- Device Diagnostics (Encoders, Network, Audio, Runtimes) --\n");
        sb.append(prettyJson(DeviceDiagnostics.getDiagnosticsJson(app))).append('\n');

        sb.append("\n[4] FULL HARDWARE & CAMERA2 / MEDIACODEC PROFILE\n");
        try {
            sb.append(prettyJson(DeviceHardwareProfiler.collectJson(app))).append('\n');
        } catch (Throwable t) {
            sb.append("(hardware profile error: ").append(t.getMessage()).append(")\n");
        }
        String gfxDiag = prefs.getString("graphics_diagnostics", "[]");
        if (gfxDiag != null && !gfxDiag.equals("[]")) {
            sb.append("-- Graphics Probe History --\n");
            sb.append(prettyJson(gfxDiag)).append('\n');
        }

        sb.append("\n[5] LIVE LIBOBS ENGINE STATE & PROFILE CONFIG (SANITIZED)\n");
        sb.append(collectLiveEngineStateSafe()).append('\n');
        sb.append("-- OBS Profile basic.ini --\n");
        appendSanitizedBasicIni(app, sb);

        sb.append("\n[6] CRASHES, ANRs & HISTORICAL PROCESS EXITS\n");
        sb.append("-- Android ApplicationExitInfo --\n");
        appendHistoricalExitReasons(app, sb);
        sb.append("-- Recorded Crash Files (obs-studio/crashes) --\n");
        appendRecentFiles(new File(app.getFilesDir(), "obs-studio/crashes"), 3, MAX_CRASH_FILE_BYTES, sb);

        sb.append("\n[7] RECENT LIBOBS SESSION LOGS (obs-studio/logs)\n");
        appendRecentFiles(new File(app.getFilesDir(), "obs-studio/logs"), 2, MAX_OBS_LOG_TAIL_BYTES, sb);

        sb.append("\n[8] CURRENT PROCESS LOGCAT (pid=").append(android.os.Process.myPid()).append(")\n");
        sb.append(captureProcessLogcat());
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        sb.append("====================================================================\n");
        sb.append("END OF DIAGNOSTIC REPORT (sensitive keys/tokens redacted)\n");
        sb.append("====================================================================\n");

        return sanitizeSecrets(sb.toString());
    }

    static File writeReportFile(Context ctx) throws Exception {
        File dir = ObsLogProvider.directory(ctx);
        String name = suggestedFilename();
        File target = new File(dir, name);
        String report = buildReport(ctx);
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(report.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        File[] existing = dir.listFiles((d, n) -> n.endsWith(".txt"));
        if (existing != null && existing.length > MAX_CACHED_REPORTS) {
            Arrays.sort(existing, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < existing.length - MAX_CACHED_REPORTS; i++) {
                //noinspection ResultOfMethodCallIgnored
                existing[i].delete();
            }
        }
        return target;
    }

    static Map<String, Object> writeReportToUri(Context ctx, Uri dstUri) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String report = buildReport(ctx);
            byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = ctx.getContentResolver().openOutputStream(dstUri, "w")) {
                if (os == null) throw new java.io.IOException("ContentResolver returned null stream");
                os.write(bytes);
                os.flush();
            }
            long kb = Math.max(1L, (bytes.length + 1023L) / 1024L);
            out.put("ok", true);
            out.put("sizeKb", kb);
            out.put("message", ObsLanguage.t(ctx,
                "Log de diagnóstico guardado (" + kb + " KB, sin claves privadas).",
                "Log de diagnóstico salvo (" + kb + " KB, sem chaves privadas).",
                "Diagnostic log saved (" + kb + " KB, private keys redacted)."));
        } catch (Throwable t) {
            Log.w(TAG, "writeReportToUri failed", t);
            out.put("ok", false);
            out.put("message", ObsLanguage.t(ctx,
                "No se pudo guardar el log: " + t.getMessage(),
                "Não foi possível salvar o log: " + t.getMessage(),
                "Could not save log: " + t.getMessage()));
        }
        return out;
    }

    static Map<String, Object> shareDiagnosticLog(Activity activity) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (activity == null || activity.isFinishing()) {
            out.put("ok", false);
            out.put("message", "Activity unavailable");
            return out;
        }
        try {
            File file = writeReportFile(activity);
            Uri uri = ObsLogProvider.uriFor(activity, file);
            String subject = "OBS Studio Android — Diagnostic Log (" + Build.MANUFACTURER + " " + Build.MODEL + ")";
            String summary = buildShortSummary(activity);
            String chooserTitle = ObsLanguage.t(activity,
                "Compartir log de diagnóstico",
                "Compartilhar log de diagnóstico",
                "Share diagnostic log");

            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, subject);
            send.putExtra(Intent.EXTRA_TEXT, summary);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(ClipData.newUri(activity.getContentResolver(), file.getName(), uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            Intent chooser = Intent.createChooser(send, chooserTitle);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.runOnUiThread(() -> {
                try {
                    activity.startActivity(chooser);
                } catch (Throwable t) {
                    Log.w(TAG, "Could not open share chooser", t);
                }
            });

            long kb = Math.max(1L, (file.length() + 1023L) / 1024L);
            out.put("ok", true);
            out.put("filename", file.getName());
            out.put("sizeKb", kb);
            out.put("message", ObsLanguage.t(activity,
                "Log listo para compartir (" + kb + " KB · sin claves privadas).",
                "Log pronto para compartilhar (" + kb + " KB · sem chaves privadas).",
                "Diagnostic log ready to share (" + kb + " KB · private keys redacted)."));
        } catch (Throwable t) {
            Log.w(TAG, "shareDiagnosticLog failed", t);
            out.put("ok", false);
            out.put("message", ObsLanguage.t(activity,
                "No se pudo generar el log de diagnóstico: " + t.getMessage(),
                "Não foi possível gerar o log de diagnóstico: " + t.getMessage(),
                "Could not build diagnostic log: " + t.getMessage()));
        }
        return out;
    }
}
