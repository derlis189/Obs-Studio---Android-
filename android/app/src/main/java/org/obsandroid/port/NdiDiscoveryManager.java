// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

public final class NdiDiscoveryManager {
    private static final String TAG = "ObsNdiDiscovery";
    private static final String NDI_SERVICE_TYPE = "_ndi._tcp.";
    private static final String OMT_SERVICE_TYPE = "_omt._tcp.";
    private static final Map<String, String> sDiscovered = new ConcurrentHashMap<>();
    private static final Map<String, String> sDiscoveredOmt = new ConcurrentHashMap<>();
    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sListener;
    private static NsdManager.DiscoveryListener sOmtListener;
    private static WifiManager.MulticastLock sMulticastLock;
    private static final long DISCOVERY_WINDOW_MS = 20_000L;
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Runnable sAutoStop = NdiDiscoveryManager::stopDiscovery;
    private static Context sAppCtx;
    private static long sLastScanStartedMs = 0L;
    private static volatile boolean sRunning = false;
    private static volatile boolean sOmtRunning = false;

    public static synchronized void initContext(Context ctx) {
        if (ctx != null) sAppCtx = ctx.getApplicationContext();
    }

    public static synchronized void startDiscovery(Context ctx) {
        if (ctx != null) sAppCtx = ctx.getApplicationContext();
        Context app = sAppCtx;
        if (app == null) return;
        sLastScanStartedMs = SystemClock.uptimeMillis();
        sMain.removeCallbacks(sAutoStop);
        sMain.postDelayed(sAutoStop, DISCOVERY_WINDOW_MS);
        if (sRunning) return;
        try {
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                sMulticastLock = wm.createMulticastLock("obs-ndi-mdns");
                sMulticastLock.setReferenceCounted(false);
                sMulticastLock.acquire();
            }
            final NsdManager nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
            sNsdManager = nsd;
            if (nsd == null) return;
            sListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String regType) {
                    Log.i(TAG, "mDNS NDI discovery started: " + regType);
                }

                @Override
                public void onServiceFound(NsdServiceInfo service) {
                    if (!sRunning || service == null || service.getServiceName() == null) return;
                    final String rawName = service.getServiceName();
                    sDiscovered.putIfAbsent(rawName, "");
                    try {
                        nsd.resolveService(service, new NsdManager.ResolveListener() {
                            @Override
                            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                                Log.d(TAG, "mDNS resolve failed (" + errorCode + ") for " + rawName);
                            }

                            @Override
                            public void onServiceResolved(NsdServiceInfo resolved) {
                                InetAddress host = resolved.getHost();
                                int port = resolved.getPort();
                                String addr = (host != null && host.getHostAddress() != null)
                                    ? (host.getHostAddress() + ":" + port) : "";
                                String name = resolved.getServiceName() != null ? resolved.getServiceName() : rawName;
                                sDiscovered.put(name, addr);
                                Log.i(TAG, "mDNS NDI source resolved: " + name + " -> " + addr);
                            }
                        });
                    } catch (Throwable ignored) {}
                }

                @Override
                public void onServiceLost(NsdServiceInfo service) {
                    if (service != null && service.getServiceName() != null) {
                        sDiscovered.remove(service.getServiceName());
                    }
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {}

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    Log.w(TAG, "mDNS start failed: " + errorCode);
                    sRunning = false;
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            };
            nsd.discoverServices(NDI_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, sListener);
            sRunning = true;

            if (!sOmtRunning) {
                sOmtListener = new NsdManager.DiscoveryListener() {
                    @Override
                    public void onDiscoveryStarted(String regType) {
                        Log.i(TAG, "mDNS OMT discovery started: " + regType);
                    }

                    @Override
                    public void onServiceFound(NsdServiceInfo service) {
                        if (!sOmtRunning || service == null || service.getServiceName() == null) return;
                        final String rawName = service.getServiceName();
                        sDiscoveredOmt.putIfAbsent(rawName, "");
                        try {
                            nsd.resolveService(service, new NsdManager.ResolveListener() {
                                @Override
                                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                                    Log.d(TAG, "mDNS OMT resolve failed (" + errorCode + ") for " + rawName);
                                }

                                @Override
                                public void onServiceResolved(NsdServiceInfo resolved) {
                                    InetAddress host = resolved.getHost();
                                    int port = resolved.getPort();
                                    String addr = (host != null && host.getHostAddress() != null && port > 0)
                                        ? ("omt://" + host.getHostAddress() + ":" + port) : "";
                                    String name = resolved.getServiceName() != null ? resolved.getServiceName() : rawName;
                                    sDiscoveredOmt.put(name, addr);
                                    Log.i(TAG, "mDNS OMT source resolved: " + name + " -> " + addr);
                                }
                            });
                        } catch (Throwable ignored) {}
                    }

                    @Override
                    public void onServiceLost(NsdServiceInfo service) {
                        if (service != null && service.getServiceName() != null) {
                            sDiscoveredOmt.remove(service.getServiceName());
                        }
                    }

                    @Override
                    public void onDiscoveryStopped(String serviceType) {}

                    @Override
                    public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                        Log.w(TAG, "mDNS OMT start failed: " + errorCode);
                        sOmtRunning = false;
                    }

                    @Override
                    public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
                };
                try {
                    nsd.discoverServices(OMT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, sOmtListener);
                    sOmtRunning = true;
                } catch (Throwable t) {
                    Log.w(TAG, "OMT mDNS discoverServices failed: " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "startDiscovery failed", t);
        }
    }

    public static synchronized void stopDiscovery() {
        sMain.removeCallbacks(sAutoStop);
        try {
            if (sRunning && sNsdManager != null && sListener != null) {
                sNsdManager.stopServiceDiscovery(sListener);
            }
        } catch (Throwable ignored) {}
        try {
            if (sOmtRunning && sNsdManager != null && sOmtListener != null) {
                sNsdManager.stopServiceDiscovery(sOmtListener);
            }
        } catch (Throwable ignored) {}
        sRunning = false;
        sOmtRunning = false;
        sListener = null;
        sOmtListener = null;
        try {
            if (sMulticastLock != null && sMulticastLock.isHeld()) {
                sMulticastLock.release();
            }
        } catch (Throwable ignored) {}
        sMulticastLock = null;
    }

    private static void triggerOnDemandScanIfStale() {
        Context app = sAppCtx;
        if (app != null && !sRunning && (SystemClock.uptimeMillis() - sLastScanStartedMs) > DISCOVERY_WINDOW_MS) {
            startDiscovery(app);
        }
    }

    public static String listMdnsSources() {
        triggerOnDemandScanIfStale();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sDiscovered.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue() != null ? e.getValue() : "").append('\n');
        }
        return sb.toString();
    }

    public static String listOmtMdnsSources() {
        triggerOnDemandScanIfStale();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sDiscoveredOmt.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue() != null ? e.getValue() : "").append('\n');
        }
        return sb.toString();
    }

    public static File getInternalNdiLibFile(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "obs-studio/ndi");
        if (!dir.isDirectory()) dir.mkdirs();
        return new File(dir, "libndi.so");
    }

    public static void syncExternalDropInNdiLib(Context ctx) {
        try {
            File[] mediaDirs = ctx.getExternalMediaDirs();
            if (mediaDirs == null || mediaDirs.length == 0 || mediaDirs[0] == null) return;
            File ndiDir = new File(mediaDirs[0], "ndi");
            if (!ndiDir.isDirectory()) ndiDir.mkdirs();
            File[] candidates = new File[]{
                new File(ndiDir, "libndi.so"),
                new File(mediaDirs[0], "plugins/libndi.so")
            };
            for (File f : candidates) {
                if (f.isFile() && f.length() > 65536) {
                    File dst = getInternalNdiLibFile(ctx);
                    if (!dst.exists() || dst.length() != f.length()) {
                        String res = installNdiLibrary(ctx, f.getAbsolutePath());
                        Log.i(TAG, "Drop-in libndi.so sync -> " + res);
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncExternalDropInNdiLib failed", t);
        }
    }

    private static final int MAX_NDI_ZIP_ENTRIES = 512;
    private static final long MAX_NDI_LIB_BYTES = 64L * 1024L * 1024L;

    static String checkArm64Elf(byte[] data) {
        if (data == null || data.length < 64) return "Archivo demasiado pequeño para ser libndi.so.";
        if (data[0] == 'M' && data[1] == 'Z') return "Es un binario de Windows (.dll), no libndi.so para Android ARM64.";
        if (data[0] != 0x7F || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') return "El archivo no es un binario ELF (.so) válido.";
        if ((data[4] & 0xFF) != 2 || (data[5] & 0xFF) != 1) return "Se requiere un ELF de 64 bits (arm64-v8a).";
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int type = bb.getShort(16) & 0xFFFF;
        if (type != 3) return "El binario ELF no es una biblioteca compartida (ET_DYN).";
        int machine = bb.getShort(18) & 0xFFFF;
        if (machine != 183) return "Arquitectura incompatible (e_machine=" + machine + "); se requiere libndi.so para Android ARM64 (arm64-v8a).";
        long phoff = bb.getLong(32);
        int phentsize = bb.getShort(54) & 0xFFFF;
        int phnum = bb.getShort(56) & 0xFFFF;
        if (phoff < 64 || phentsize < 56 || phnum <= 0 || phnum > 64) {
            return "Cabecera de segmentos ELF inválida.";
        }
        long phEnd = phoff + (long) phentsize * phnum;
        if (phEnd <= data.length) {
            for (int i = 0; i < phnum; i++) {
                int off = (int) (phoff + (long) i * phentsize);
                int pType = bb.getInt(off);
                int pFlags = bb.getInt(off + 4);
                // Reject PT_LOAD segments that are both writable and executable (W+X).
                if (pType == 1 && (pFlags & 0x3) == 0x3) {
                    return "El binario ELF contiene segmentos W+X no permitidos.";
                }
            }
        }
        return null;
    }

    private static boolean containsAsciiToken(File f, String token) throws IOException {
        byte[] needle = token.getBytes(StandardCharsets.US_ASCII);
        if (needle.length == 0) return false;
        byte[] buf = new byte[65536];
        int match = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            int r;
            while ((r = in.read(buf)) != -1) {
                for (int i = 0; i < r; i++) {
                    if (buf[i] == needle[match]) {
                        if (++match == needle.length) return true;
                    } else {
                        match = (buf[i] == needle[0]) ? 1 : 0;
                    }
                }
            }
        }
        return false;
    }

    private static String validateStagedNdiFile(File staged) throws IOException {
        if (staged.length() < 64 || staged.length() > MAX_NDI_LIB_BYTES) {
            return "Tamaño de libndi.so fuera de rango permitido (máx. 64 MiB).";
        }
        byte[] head = new byte[(int) Math.min(staged.length(), 8192)];
        try (InputStream in = new FileInputStream(staged)) {
            int off = 0, r;
            while (off < head.length && (r = in.read(head, off, head.length - off)) > 0) off += r;
        }
        String elfErr = checkArm64Elf(head);
        if (elfErr != null) return elfErr;
        if (!containsAsciiToken(staged, "NDIlib_initialize")
                || !containsAsciiToken(staged, "NDIlib_find_create")) {
            return "El binario ELF no exporta los símbolos requeridos del runtime NDI (NDIlib_initialize).";
        }
        return null;
    }

    public static JSONObject getDiagnosticSnapshot(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("mdnsNdiRunning", sRunning);
            o.put("mdnsOmtRunning", sOmtRunning);
            o.put("discoveredNdiCount", sDiscovered.size());
            o.put("discoveredOmtCount", sDiscoveredOmt.size());
            if (ctx != null) {
                File f = new File(new File(ctx.getFilesDir(), "obs-studio/ndi"), "libndi.so");
                o.put("internalLibInstalled", f.isFile() && f.length() > 64);
                o.put("internalLibBytes", f.isFile() ? f.length() : 0L);
            }
        } catch (Throwable ignored) {}
        return o;
    }

    public static String installNdiLibrary(Context ctx, String sourcePath) {
        if (ctx == null || sourcePath == null || sourcePath.isEmpty()) {
            return "ERR\t" + ObsLanguage.t(ctx,
                    "Ruta de archivo vacía.",
                    "Caminho de arquivo vazio.",
                    "Empty file path.");
        }
        File src = new File(sourcePath);
        if (!src.isFile() || !src.canRead()) {
            return "ERR\t" + ObsLanguage.t(ctx,
                    "No se puede leer el archivo: ",
                    "Não é possível ler o arquivo: ",
                    "Cannot read file: ") + src.getName();
        }
        File dst = getInternalNdiLibFile(ctx);
        File tmp = new File(dst.getParentFile(), "libndi.so.tmp." + System.nanoTime());
        String lower = src.getName().toLowerCase(Locale.US);
        boolean installed = false;
        try {
            if (lower.endsWith(".zip") || lower.endsWith(".aar") || lower.endsWith(".apk")) {
                String matchEntry = null;
                try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(src)))) {
                    ZipEntry e;
                    int entries = 0;
                    while ((e = zis.getNextEntry()) != null) {
                        if (++entries > MAX_NDI_ZIP_ENTRIES) {
                            return "ERR\t" + ObsLanguage.t(ctx,
                                    "Archivo comprimido excede el límite de entradas (" + MAX_NDI_ZIP_ENTRIES + ").",
                                    "Arquivo compactado excede o limite de entradas (" + MAX_NDI_ZIP_ENTRIES + ").",
                                    "Archive exceeds entry limit (" + MAX_NDI_ZIP_ENTRIES + ").");
                        }
                        String n = e.getName().replace('\\', '/');
                        if (e.isDirectory() || n.contains("..") || !n.toLowerCase(Locale.US).endsWith("libndi.so")) continue;
                        ByteArrayOutputStream head = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int tot = 0, r;
                        while (tot < 8192 && (r = zis.read(buf, 0, Math.min(buf.length, 8192 - tot))) > 0) {
                            head.write(buf, 0, r);
                            tot += r;
                        }
                        if (checkArm64Elf(head.toByteArray()) == null) {
                            if (matchEntry == null || n.toLowerCase(Locale.US).contains("arm64")) {
                                matchEntry = n;
                            }
                        }
                    }
                }
                if (matchEntry == null) {
                    return "ERR\t" + ObsLanguage.t(ctx,
                            "El paquete no contiene ningún libndi.so válido para Android ARM64 (arm64-v8a).",
                            "O pacote não contém nenhum libndi.so válido para Android ARM64 (arm64-v8a).",
                            "Package does not contain a valid Android ARM64 (arm64-v8a) libndi.so.");
                }
                try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(src)))) {
                    ZipEntry e;
                    byte[] buf = new byte[65536];
                    int entries = 0;
                    while ((e = zis.getNextEntry()) != null) {
                        if (++entries > MAX_NDI_ZIP_ENTRIES) {
                            return "ERR\t" + ObsLanguage.t(ctx,
                                    "Archivo comprimido excede el límite de entradas.",
                                    "Arquivo compactado excede o limite de entradas.",
                                    "Archive exceeds entry limit.");
                        }
                        if (e.getName().replace('\\', '/').equals(matchEntry)) {
                            long written = 0L;
                            try (FileOutputStream out = new FileOutputStream(tmp)) {
                                int r;
                                while ((r = zis.read(buf)) != -1) {
                                    written += r;
                                    if (written > MAX_NDI_LIB_BYTES) {
                                        return "ERR\t" + ObsLanguage.t(ctx,
                                                "libndi.so excede el límite de 64 MiB.",
                                                "libndi.so excede o limite de 64 MiB.",
                                                "libndi.so exceeds the 64 MiB limit.");
                                    }
                                    out.write(buf, 0, r);
                                }
                            }
                            break;
                        }
                    }
                }
            } else {
                if (src.length() > MAX_NDI_LIB_BYTES) {
                    return "ERR\t" + ObsLanguage.t(ctx,
                            "libndi.so excede el límite de 64 MiB.",
                            "libndi.so excede o limite de 64 MiB.",
                            "libndi.so exceeds the 64 MiB limit.");
                }
                try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    long written = 0L;
                    int r;
                    while ((r = in.read(buf)) != -1) {
                        written += r;
                        if (written > MAX_NDI_LIB_BYTES) {
                            return "ERR\t" + ObsLanguage.t(ctx,
                                    "libndi.so excede el límite de 64 MiB.",
                                    "libndi.so excede o limite de 64 MiB.",
                                    "libndi.so exceeds the 64 MiB limit.");
                        }
                        out.write(buf, 0, r);
                    }
                }
            }
            String valErr = validateStagedNdiFile(tmp);
            if (valErr != null) {
                return "ERR\t" + valErr;
            }
            tmp.setReadable(false, false);
            tmp.setReadable(true, true);
            tmp.setExecutable(false, false);
            tmp.setExecutable(true, true);
            tmp.setWritable(false, false);
            if (!tmp.renameTo(dst)) {
                return "ERR\t" + ObsLanguage.t(ctx,
                        "No se pudo reemplazar libndi.so de forma atómica.",
                        "Não foi possível substituir libndi.so de forma atômica.",
                        "Could not atomically replace libndi.so.");
            }
            installed = true;
            Log.i(TAG, "Installed libndi.so -> " + dst.getAbsolutePath() + " (" + dst.length() + " bytes)");
            return "OK\t" + dst.getAbsolutePath();
        } catch (Exception e) {
            Log.e(TAG, "installNdiLibrary failed", e);
            return "ERR\t" + ObsLanguage.t(ctx,
                    "Error instalando libndi.so: ",
                    "Erro ao instalar libndi.so: ",
                    "Error installing libndi.so: ") + e.getMessage();
        } finally {
            if (!installed && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private NdiDiscoveryManager() {}
}
