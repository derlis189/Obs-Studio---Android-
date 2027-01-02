// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Multi-camera USB UVC controller:
 * - Always runs USB open/claim/negotiation on dedicated background worker thread (never main UI thread).
 * - Keeps BroadcastReceiver alive for true hot-plug attach/detach auto-reconnect.
 * - Uses stable VID:PID[:serial] identities that survive unplug/replug bus renumbering.
 * - Probes UVC descriptors first so only VideoControl + chosen RGB VideoStreaming interfaces are claimed
 *   (skipping secondary IR cameras like Logitech BRIO Windows Hello interface id=2).
 * - Avoids redundant USB teardown/reopen when the resolved physical device and stream mode are unchanged.
 */
final class UsbUvcController {
    private static final String TAG = "ObsUsbUvc";
    private static final String ACTION_USB_PERMISSION = "org.obsandroid.port.USB_UVC_PERMISSION";

    private static final class UvcRequest {
        final String selector;
        final int height;
        final int fps;
        final int fmt;

        UvcRequest(String selector, int height, int fps, int fmt) {
            this.selector = selector;
            this.height = height;
            this.fps = fps;
            this.fmt = fmt;
        }
    }

    private static final class ActiveSession {
        final String sessionKey;
        final String devPath;
        final UsbDevice device;
        final UsbDeviceConnection connection;
        final List<UsbInterface> claimedInterfaces;
        final int height;
        final int fps;
        final int fmt;
        final boolean sharedBus;

        ActiveSession(String sessionKey, UsbDevice device, UsbDeviceConnection connection,
                      List<UsbInterface> claimedInterfaces, int height, int fps, int fmt, boolean sharedBus) {
            this.sessionKey = sessionKey;
            this.devPath = device.getDeviceName();
            this.device = device;
            this.connection = connection;
            this.claimedInterfaces = claimedInterfaces;
            this.height = height;
            this.fps = fps;
            this.fmt = fmt;
            this.sharedBus = sharedBus;
        }
    }

    private final Context context;
    private final Object stateLock = new Object();
    private final Map<String, ActiveSession> activeByPath = new LinkedHashMap<>();
    private final Set<String> pendingPermPaths = new LinkedHashSet<>();
    private List<UvcRequest> desiredRequests = new ArrayList<>();
    private BroadcastReceiver receiver;
    private final java.util.concurrent.ExecutorService worker =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OBS-UsbUvc");
            t.setDaemon(true);
            return t;
        });
    private volatile boolean disposed;

    UsbUvcController(Context context, Runnable unusedFailure) {
        this.context = context.getApplicationContext();
    }

    private static boolean isUvcDevice(UsbDevice dev) {
        if (dev == null) return false;
        for (int i = 0; i < dev.getInterfaceCount(); ++i) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) {
                return true;
            }
        }
        return false;
    }

    static String vidPidKey(UsbDevice dev) {
        return String.format(Locale.US, "usb:%04X:%04X", dev.getVendorId(), dev.getProductId());
    }

    private static String safeSerial(UsbDevice dev) {
        try {
            String s = dev.getSerialNumber();
            if (s == null) return "";
            s = s.replaceAll("[^A-Za-z0-9._-]", "").trim();
            if (s.length() > 32) s = s.substring(0, 32);
            return s;
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String stableDeviceId(UsbDevice dev, boolean duplicateVidPid) {
        return stableDeviceId(dev, duplicateVidPid, false);
    }

    static String stableDeviceId(UsbDevice dev, boolean duplicateVidPid, boolean duplicateSerial) {
        if (dev == null) return "default";
        String base = vidPidKey(dev);
        if (duplicateVidPid) {
            String ser = safeSerial(dev);
            if (!ser.isEmpty() && !duplicateSerial) return base + ":" + ser;
            return base + "@" + dev.getDeviceId();
        }
        return base;
    }

    private static boolean matchesSelector(String selector, UsbDevice dev) {
        if (selector == null || selector.isEmpty() || "default".equals(selector)) return true;
        if (selector.equals(dev.getDeviceName())) return true; // Legacy /dev/bus/usb/... compatibility
        String vp = vidPidKey(dev);
        if (selector.equalsIgnoreCase(vp)) return true;
        if (selector.regionMatches(true, 0, vp + ":", 0, vp.length() + 1)) {
            String wantSer = selector.substring(vp.length() + 1);
            String actualSer = safeSerial(dev);
            return !actualSer.isEmpty() && wantSer.equalsIgnoreCase(actualSer);
        }
        if (selector.regionMatches(true, 0, vp + "@", 0, vp.length() + 1)) {
            try {
                int wantId = Integer.parseInt(selector.substring(vp.length() + 1));
                return wantId == dev.getDeviceId();
            } catch (NumberFormatException ignored) {}
        }
        return false;
    }

    static String listUvcDevices(Context context) {
        StringBuilder sb = new StringBuilder();
        try {
            UsbManager mgr = context.getSystemService(UsbManager.class);
            if (mgr == null) return "";
            List<UsbDevice> uvcDevs = new ArrayList<>();
            Map<String, Integer> vpCounts = new LinkedHashMap<>();
            Map<String, Integer> vpSerCounts = new LinkedHashMap<>();
            for (UsbDevice dev : mgr.getDeviceList().values()) {
                if (!isUvcDevice(dev)) continue;
                uvcDevs.add(dev);
                String vp = vidPidKey(dev);
                vpCounts.put(vp, vpCounts.getOrDefault(vp, 0) + 1);
                String ser = safeSerial(dev);
                if (!ser.isEmpty()) {
                    String vpSer = vp + ":" + ser;
                    vpSerCounts.put(vpSer, vpSerCounts.getOrDefault(vpSer, 0) + 1);
                }
            }
            uvcDevs.sort((a, b) -> Integer.compare(a.getDeviceId(), b.getDeviceId()));
            Map<String, Integer> vpOrdinal = new LinkedHashMap<>();
            for (UsbDevice dev : uvcDevs) {
                String vp = vidPidKey(dev);
                boolean dup = vpCounts.getOrDefault(vp, 0) > 1;
                String ser = safeSerial(dev);
                boolean dupSer = !ser.isEmpty() && vpSerCounts.getOrDefault(vp + ":" + ser, 0) > 1;
                String id = stableDeviceId(dev, dup, dupSer);
                int ord = vpOrdinal.getOrDefault(vp, 0) + 1;
                vpOrdinal.put(vp, ord);
                String name = dev.getProductName();
                if (name == null || name.isEmpty()) name = dev.getManufacturerName();
                if (name == null || name.isEmpty()) name = "Cámara/Capturadora USB";
                String suffix = dup ? (" #" + ord) : "";
                String label = String.format(Locale.US, "USB UVC: %s (%04X:%04X)%s",
                    name, dev.getVendorId(), dev.getProductId(), suffix);
                sb.append(id).append('\t').append(label).append('\n');
            }
        } catch (Exception e) {
            Log.w(TAG, "listUvcDevices failed", e);
        }
        return sb.toString();
    }

    private static UvcRequest parseSingleSpec(String rawSpec) {
        String s = (rawSpec != null && !rawSpec.isEmpty()) ? rawSpec : "default";
        String selector = s;
        int height = 720;
        int fps = 30;
        int fmt = 0;
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            String tail = s.substring(at + 1);
            String[] parts = tail.split(":");
            try {
                if (parts.length >= 1 && !parts[0].isEmpty()) {
                    height = Integer.parseInt(parts[0]);
                    selector = s.substring(0, at);
                }
                if (parts.length >= 2 && !parts[1].isEmpty()) fps = Integer.parseInt(parts[1]);
                if (parts.length >= 3 && !parts[2].isEmpty()) fmt = Integer.parseInt(parts[2]);
            } catch (NumberFormatException ignored) {
                // Keep selector intact if '@' belonged to device id suffix
            }
        }
        if (selector.isEmpty()) selector = "default";
        if (height < 240 || height > 2160) height = 720;
        fps = (fps >= 50) ? 60 : 30;
        if (fmt < 0 || fmt > 4) fmt = 0;
        return new UvcRequest(selector, height, fps, fmt);
    }

    private static List<UvcRequest> parseRequests(String raw) {
        List<UvcRequest> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); ++i) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    String spec = obj.optString("spec", "default");
                    out.add(parseSingleSpec(spec));
                }
                return out;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to parse UVC JSON requests: " + t.getMessage());
            }
        }
        out.add(parseSingleSpec(trimmed));
        return out;
    }

    void updateRequests(String specOrJson, boolean forceReconnect) {
        if (disposed) return;
        final List<UvcRequest> parsed = parseRequests(specOrJson);
        ensureReceiverRegistered();
        worker.execute(() -> reconcileOnWorker(parsed, forceReconnect));
    }

    void start(String preferredDeviceSpec) {
        updateRequests(preferredDeviceSpec, false);
    }

    boolean hasActiveStreams() {
        synchronized (stateLock) {
            return !activeByPath.isEmpty();
        }
    }

    private synchronized void ensureReceiverRegistered() {
        if (receiver != null || disposed) return;
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (disposed || intent == null) return;
                final String act = intent.getAction();
                final UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                final boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                worker.execute(() -> {
                    if (disposed) return;
                    if (ACTION_USB_PERMISSION.equals(act)) {
                        if (dev != null) {
                            synchronized (stateLock) { pendingPermPaths.remove(dev.getDeviceName()); }
                        }
                        if (granted && dev != null) {
                            Log.i(TAG, "USB UVC permission granted for " + dev.getProductName() + " (" + dev.getDeviceName() + ")");
                            reconcileOnWorker(desiredRequests, false);
                        } else {
                            Log.w(TAG, "USB UVC permission denied for " + (dev != null ? dev.getDeviceName() : "null"));
                        }
                    } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                        if (dev != null) {
                            ActiveSession removed;
                            synchronized (stateLock) {
                                pendingPermPaths.remove(dev.getDeviceName());
                                removed = activeByPath.remove(dev.getDeviceName());
                            }
                            if (removed != null) {
                                Log.i(TAG, "USB UVC device detached (" + removed.sessionKey + "); waiting for hot-plug reconnect");
                                closeSession(removed);
                            }
                        }
                    } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                        if (dev != null && isUvcDevice(dev) && !desiredRequests.isEmpty()) {
                            Log.i(TAG, "USB UVC device attached (" + dev.getProductName() + "); auto-reconnecting");
                            reconcileOnWorker(desiredRequests, false);
                        }
                    }
                });
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter);
        }
    }

    private void reconcileOnWorker(List<UvcRequest> nextRequests, boolean forceReconnect) {
        if (disposed) return;
        desiredRequests = new ArrayList<>(nextRequests);
        UsbManager mgr = context.getSystemService(UsbManager.class);
        if (mgr == null) return;

        // Collect all currently connected UVC devices in deterministic deviceId order
        List<UsbDevice> connected = new ArrayList<>();
        Map<String, UsbDevice> connectedByPath = new LinkedHashMap<>();
        Map<String, Integer> vpCounts = new LinkedHashMap<>();
        Map<String, Integer> vpSerCounts = new LinkedHashMap<>();
        for (UsbDevice dev : mgr.getDeviceList().values()) {
            if (!isUvcDevice(dev)) continue;
            connected.add(dev);
            String vp = vidPidKey(dev);
            vpCounts.put(vp, vpCounts.getOrDefault(vp, 0) + 1);
            String ser = safeSerial(dev);
            if (!ser.isEmpty()) {
                String vpSer = vp + ":" + ser;
                vpSerCounts.put(vpSer, vpSerCounts.getOrDefault(vpSer, 0) + 1);
            }
        }
        connected.sort((a, b) -> Integer.compare(a.getDeviceId(), b.getDeviceId()));
        for (UsbDevice dev : connected) {
            connectedByPath.put(dev.getDeviceName(), dev);
        }

        // Report total UVC devices sharing the USB bus so native layer automatically prefers
        // compressed MJPEG and caps USB 2.0 ISO alt bandwidth when >=2 cards share a USB-C hub.
        final int busDeviceCount = Math.max(connected.size(), desiredRequests.size());
        final boolean wantSharedBus = busDeviceCount >= 2;
        try {
            NativeBridge.setUvcBusDeviceCount(Math.max(1, busDeviceCount));
        } catch (Throwable ignored) {}

        // Snapshot currently active sessions so already-streaming devices keep sticky assignments
        // across scene transitions (zero unnecessary teardown/reopen or card swapping).
        Map<String, ActiveSession> activeSnapshot;
        synchronized (stateLock) {
            activeSnapshot = new LinkedHashMap<>(activeByPath);
        }

        // Resolve each desired request to a unique physical UsbDevice (3-pass sticky assignment)
        Map<String, UsbDevice> targetDevByPath = new LinkedHashMap<>();
        Map<String, UvcRequest> targetReqByPath = new LinkedHashMap<>();
        boolean[] reqAssigned = new boolean[desiredRequests.size()];

        // Pass 1: Keep already-active devices bound to their matching request
        for (int i = 0; i < desiredRequests.size(); ++i) {
            UvcRequest req = desiredRequests.get(i);
            UsbDevice chosen = null;
            // Exact sessionKey match among active sessions first
            for (ActiveSession cur : activeSnapshot.values()) {
                UsbDevice live = connectedByPath.get(cur.devPath);
                if (live == null || targetDevByPath.containsKey(cur.devPath)) continue;
                if (cur.sessionKey.equalsIgnoreCase(req.selector)) {
                    chosen = live;
                    break;
                }
            }
            if (chosen == null) {
                for (ActiveSession cur : activeSnapshot.values()) {
                    UsbDevice live = connectedByPath.get(cur.devPath);
                    if (live == null || targetDevByPath.containsKey(cur.devPath)) continue;
                    if (matchesSelector(req.selector, live)) {
                        chosen = live;
                        break;
                    }
                }
            }
            if (chosen != null) {
                targetDevByPath.put(chosen.getDeviceName(), chosen);
                targetReqByPath.put(chosen.getDeviceName(), req);
                reqAssigned[i] = true;
            }
        }

        // Pass 2: Match remaining requests to remaining connected devices by selector
        for (int i = 0; i < desiredRequests.size(); ++i) {
            if (reqAssigned[i]) continue;
            UvcRequest req = desiredRequests.get(i);
            for (UsbDevice dev : connected) {
                if (targetDevByPath.containsKey(dev.getDeviceName())) continue;
                if (matchesSelector(req.selector, dev)) {
                    targetDevByPath.put(dev.getDeviceName(), dev);
                    targetReqByPath.put(dev.getDeviceName(), req);
                    reqAssigned[i] = true;
                    break;
                }
            }
        }

        // Pass 3: Fallback any remaining non-default request to an unassigned UVC device (e.g. swapped webcam)
        for (int i = 0; i < desiredRequests.size(); ++i) {
            if (reqAssigned[i]) continue;
            UvcRequest req = desiredRequests.get(i);
            if ("default".equals(req.selector)) continue;
            for (UsbDevice dev : connected) {
                if (!targetDevByPath.containsKey(dev.getDeviceName())) {
                    targetDevByPath.put(dev.getDeviceName(), dev);
                    targetReqByPath.put(dev.getDeviceName(), req);
                    reqAssigned[i] = true;
                    break;
                }
            }
        }

        if (targetDevByPath.isEmpty() && !desiredRequests.isEmpty()) {
            Log.i(TAG, "No USB UVC video device connected; receiver stays armed for hot-plug attach");
        }

        // 1) Close any active sessions no longer requested OR whose mode changed OR forceReconnect requested
        List<ActiveSession> toClose = new ArrayList<>();
        synchronized (stateLock) {
            Iterator<Map.Entry<String, ActiveSession>> it = activeByPath.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ActiveSession> e = it.next();
                String path = e.getKey();
                ActiveSession cur = e.getValue();
                UvcRequest want = targetReqByPath.get(path);
                boolean keepSame = !forceReconnect
                    && want != null
                    && cur.height == want.height
                    && cur.fps == want.fps
                    && cur.fmt == want.fmt
                    && (cur.fmt != 0 || cur.sharedBus == wantSharedBus);
                if (!keepSame) {
                    toClose.add(cur);
                    it.remove();
                }
            }
        }
        for (ActiveSession s : toClose) {
            closeSession(s);
        }

        // 2) Open any missing target devices (only on this worker thread!)
        for (Map.Entry<String, UsbDevice> entry : targetDevByPath.entrySet()) {
            if (disposed) return;
            String path = entry.getKey();
            UsbDevice dev = entry.getValue();
            UvcRequest req = targetReqByPath.get(path);
            synchronized (stateLock) {
                if (activeByPath.containsKey(path)) continue; // Already streaming at exact same mode!
            }
            String vp = vidPidKey(dev);
            boolean dup = vpCounts.getOrDefault(vp, 0) > 1;
            String ser = safeSerial(dev);
            boolean dupSer = !ser.isEmpty() && vpSerCounts.getOrDefault(vp + ":" + ser, 0) > 1;
            String sessionKey = stableDeviceId(dev, dup, dupSer);
            if (mgr.hasPermission(dev)) {
                openAndStreamOnWorker(mgr, dev, sessionKey, req, wantSharedBus);
            } else {
                boolean shouldAsk;
                synchronized (stateLock) {
                    shouldAsk = forceReconnect || pendingPermPaths.add(path);
                }
                if (shouldAsk) {
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    Intent permIntent = new Intent(ACTION_USB_PERMISSION);
                    permIntent.setPackage(context.getPackageName());
                    int reqCode = 401 + (Math.abs(dev.getDeviceId()) % 50);
                    PendingIntent pi = PendingIntent.getBroadcast(context, reqCode, permIntent, flags);
                    Log.i(TAG, "Requesting USB UVC permission for " + dev.getProductName() + " (" + sessionKey + ")");
                    try {
                        mgr.requestPermission(dev, pi);
                    } catch (Throwable t) {
                        Log.w(TAG, "requestPermission failed: " + t.getMessage());
                        synchronized (stateLock) { pendingPermPaths.remove(path); }
                    }
                }
            }
        }
    }

    private void openAndStreamOnWorker(UsbManager mgr, UsbDevice dev, String sessionKey, UvcRequest req, boolean sharedBus) {
        if (disposed) return;
        UsbDeviceConnection conn = null;
        List<UsbInterface> claimed = new ArrayList<>();
        try {
            conn = mgr.openDevice(dev);
            if (conn == null) {
                Log.e(TAG, "UsbManager.openDevice returned null for " + sessionKey);
                return;
            }
            int fd = conn.getFileDescriptor();
            byte[] descriptors = conn.getRawDescriptors();
            if (fd < 0 || descriptors == null || descriptors.length == 0) {
                Log.e(TAG, "Invalid USB fd or descriptors for " + sessionKey);
                conn.close();
                return;
            }

            // Probe descriptors via Rust parser so we claim ONLY VideoControl + chosen RGB VideoStreaming
            // interfaces (never touching secondary IR interfaces such as Logitech BRIO id=2).
            int wantVcIf = -1;
            int wantVsIf = -1;
            try {
                int[] probed = NativeBridge.probeUvcInterfaces(descriptors);
                if (probed != null && probed.length >= 2) {
                    wantVcIf = probed[0];
                    wantVsIf = probed[1];
                }
            } catch (Throwable ignored) {}

            LinkedHashMap<Integer, UsbInterface> uniqueVideoIfs = new LinkedHashMap<>();
            for (int i = 0; i < dev.getInterfaceCount(); ++i) {
                UsbInterface intf = dev.getInterface(i);
                if (intf.getInterfaceClass() != UsbConstants.USB_CLASS_VIDEO) continue;
                int id = intf.getId();
                if (wantVsIf >= 0) {
                    if (id != wantVcIf && id != wantVsIf) continue;
                }
                UsbInterface prev = uniqueVideoIfs.get(id);
                if (prev == null || (prev.getAlternateSetting() != 0 && intf.getAlternateSetting() == 0)) {
                    uniqueVideoIfs.put(id, intf);
                }
            }
            for (UsbInterface intf : uniqueVideoIfs.values()) {
                boolean ok = conn.claimInterface(intf, true);
                Log.i(TAG, String.format(Locale.US,
                    "claimInterface(%04X:%04X id=%d alt=%d sub=%d eps=%d) -> %s",
                    dev.getVendorId(), dev.getProductId(), intf.getId(), intf.getAlternateSetting(),
                    intf.getInterfaceSubclass(), intf.getEndpointCount(), ok));
                if (ok) claimed.add(intf);
            }

            NativeBridge.enableCapture(4, true);
            Log.i(TAG, String.format(Locale.US,
                "Starting native USB UVC [%s] fd=%d descBytes=%d target=%dp@%dfps fmt=%d sharedBus=%s (vc=%d vs=%d)",
                sessionKey, fd, descriptors.length, req.height, req.fps, req.fmt, sharedBus, wantVcIf, wantVsIf));
            if (!NativeBridge.startUvcSession(sessionKey, fd, descriptors, req.height, req.fps, req.fmt)) {
                Log.e(TAG, "NativeBridge.startUvcSession failed for " + sessionKey);
                releaseConnection(conn, claimed);
                return;
            }
            ActiveSession sess = new ActiveSession(sessionKey, dev, conn, claimed, req.height, req.fps, req.fmt, sharedBus);
            synchronized (stateLock) {
                if (disposed) {
                    // Disposed while opening — tear down cleanly
                    NativeBridge.stopUvcSession(sessionKey);
                    releaseConnection(conn, claimed);
                    return;
                }
                activeByPath.put(dev.getDeviceName(), sess);
            }
        } catch (Throwable e) {
            Log.e(TAG, "openAndStreamOnWorker failed for " + sessionKey, e);
            try { NativeBridge.stopUvcSession(sessionKey); } catch (Throwable ignored) {}
            releaseConnection(conn, claimed);
        }
    }

    private static void releaseConnection(UsbDeviceConnection conn, List<UsbInterface> claimed) {
        if (conn == null) return;
        if (claimed != null) {
            for (UsbInterface intf : claimed) {
                try { conn.releaseInterface(intf); } catch (Throwable ignored) {}
            }
        }
        try { conn.close(); } catch (Throwable ignored) {}
    }

    private static void closeSession(ActiveSession s) {
        if (s == null) return;
        try { NativeBridge.stopUvcSession(s.sessionKey); } catch (Throwable ignored) {}
        releaseConnection(s.connection, s.claimedInterfaces);
    }

    /** Stops all active streams synchronously (safe to call before libobs shutdown) and unregisters receiver. */
    void stopSynchronously() {
        disposed = true;
        unregisterReceiverSafe();
        List<ActiveSession> toClose;
        synchronized (stateLock) {
            desiredRequests = new ArrayList<>();
            pendingPermPaths.clear();
            toClose = new ArrayList<>(activeByPath.values());
            activeByPath.clear();
        }
        for (ActiveSession s : toClose) {
            closeSession(s);
        }
        try { NativeBridge.stopUvcCapture(); } catch (Throwable ignored) {}
        worker.shutdown();
    }

    void stop() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            disposed = true;
            unregisterReceiverSafe();
            try {
                worker.execute(this::stopSynchronously);
            } catch (Throwable ignored) {
                new Thread(this::stopSynchronously, "obs-uvc-stop").start();
            }
        } else {
            stopSynchronously();
        }
    }

    private synchronized void unregisterReceiverSafe() {
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignored) {}
            receiver = null;
        }
    }

    JSONObject getDiagnosticSnapshot() {
        JSONObject o = new JSONObject();
        try {
            JSONArray active = new JSONArray();
            JSONArray pending = new JSONArray();
            JSONArray desired = new JSONArray();
            synchronized (stateLock) {
                for (ActiveSession s : activeByPath.values()) {
                    JSONObject item = new JSONObject();
                    item.put("sessionKey", s.sessionKey);
                    item.put("vidPid", vidPidKey(s.device));
                    item.put("deviceId", s.device.getDeviceId());
                    item.put("product", s.device.getProductName() != null ? s.device.getProductName() : "");
                    item.put("height", s.height);
                    item.put("fps", s.fps);
                    item.put("fmt", s.fmt);
                    item.put("sharedBus", s.sharedBus);
                    active.put(item);
                }
                for (String p : pendingPermPaths) pending.put(p);
                for (UvcRequest r : desiredRequests) {
                    JSONObject item = new JSONObject();
                    item.put("selector", r.selector);
                    item.put("height", r.height);
                    item.put("fps", r.fps);
                    item.put("fmt", r.fmt);
                    desired.put(item);
                }
            }
            o.put("disposed", disposed);
            o.put("activeSessions", active);
            o.put("pendingPermissions", pending);
            o.put("desiredRequests", desired);
            JSONArray connected = new JSONArray();
            UsbManager mgr = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (mgr != null) {
                for (UsbDevice dev : mgr.getDeviceList().values()) {
                    if (!isUvcDevice(dev)) continue;
                    JSONObject item = new JSONObject();
                    item.put("vidPid", vidPidKey(dev));
                    item.put("deviceId", dev.getDeviceId());
                    item.put("product", dev.getProductName() != null ? dev.getProductName() : "");
                    item.put("hasPermission", mgr.hasPermission(dev));
                    item.put("interfaceCount", dev.getInterfaceCount());
                    connected.put(item);
                }
            }
            o.put("connectedUvcDevices", connected);
        } catch (Throwable ignored) {}
        return o;
    }
}
