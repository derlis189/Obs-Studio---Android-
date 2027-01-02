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
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * USB_CLASS_STILL_IMAGE (PTP/MTP) DSLR LiveView controller for Canon EOS, Nikon Z/DSLR,
 * and Sony cameras:
 * - Verifies Bulk IN + Bulk OUT endpoints on USB_CLASS_STILL_IMAGE (preferring PTP subclass 1 / proto 1).
 * - Disambiguates duplicate identical DSLRs (same VID:PID or shared dummy serial) using @deviceId + #1/#2.
 * - Deduplicates USB permission prompts and supports explicit forceReconnect from OBS source properties.
 * - Checks NativeBridge.isPtpCaptureRunning() so a stalled native session is cleanly reopened instead of wedging.
 */
public final class UsbPtpController {
    private static final String TAG = "ObsUsbPtp";
    private static final String ACTION_PTP_PERMISSION = "org.obsandroid.port.USB_PTP_PERMISSION";
    private static final Object LOCK = new Object();
    private static UsbDevice activeDevice;
    private static UsbDeviceConnection activeConnection;
    private static UsbInterface activeInterface;
    private static int activeEpIn;
    private static int activeEpOut;
    private static int activeMaxPkt;
    private static String pendingPermPath;
    private static BroadcastReceiver receiver;
    private static volatile boolean desiredActive;
    private static volatile String preferredDeviceSpec = "default";

    private static final java.util.concurrent.ExecutorService PTP_EXEC =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OBS-USB-PTP");
            t.setDaemon(true);
            return t;
        });
    private static Context registeredCtx;

    private static boolean hasBulkInOut(UsbInterface intf) {
        if (intf == null) return false;
        boolean hasIn = false;
        boolean hasOut = false;
        for (int i = 0; i < intf.getEndpointCount(); ++i) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) hasIn = true;
            else if (ep.getDirection() == UsbConstants.USB_DIR_OUT) hasOut = true;
        }
        return hasIn && hasOut;
    }

    private static UsbInterface findPtpInterface(UsbDevice dev) {
        if (dev == null) return null;
        UsbInterface fallback = null;
        for (int i = 0; i < dev.getInterfaceCount(); ++i) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() != UsbConstants.USB_CLASS_STILL_IMAGE) continue;
            if (!hasBulkInOut(intf)) continue;
            // Standard ISO 15740 PTP-over-USB uses SubClass=1, Protocol=1
            if (intf.getInterfaceSubclass() == 1 && intf.getInterfaceProtocol() == 1) {
                return intf;
            }
            if (fallback == null) fallback = intf;
        }
        return fallback;
    }

    private static String vendorLabel(int vid) {
        if (vid == 0x04A9) return "Canon EOS";
        if (vid == 0x04B0) return "Nikon";
        if (vid == 0x054C) return "Sony";
        if (vid == 0x04CB) return "Fujifilm";
        if (vid == 0x04DA) return "Panasonic";
        return "DSLR PTP";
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

    private static String ptpVidPid(UsbDevice dev) {
        return String.format(Locale.US, "ptp:%04X:%04X", dev.getVendorId(), dev.getProductId());
    }

    private static String stablePtpId(UsbDevice dev, boolean duplicateVidPid, boolean duplicateSerial) {
        if (dev == null) return "default";
        String base = ptpVidPid(dev);
        if (duplicateVidPid) {
            String ser = safeSerial(dev);
            if (!ser.isEmpty() && !duplicateSerial) return base + ":" + ser;
            return base + "@" + dev.getDeviceId();
        }
        return base;
    }

    private static boolean matchesPtpSpec(String spec, UsbDevice dev) {
        if (spec == null || spec.isEmpty() || "default".equals(spec)) return true;
        if (spec.equals(dev.getDeviceName())) return true;
        String vp = ptpVidPid(dev);
        if (spec.equalsIgnoreCase(vp)) return true;
        if (spec.regionMatches(true, 0, vp + ":", 0, vp.length() + 1)) {
            String wantSer = spec.substring(vp.length() + 1);
            String actualSer = safeSerial(dev);
            return !actualSer.isEmpty() && wantSer.equalsIgnoreCase(actualSer);
        }
        if (spec.regionMatches(true, 0, vp + "@", 0, vp.length() + 1)) {
            try {
                return Integer.parseInt(spec.substring(vp.length() + 1)) == dev.getDeviceId();
            } catch (NumberFormatException ignored) {}
        }
        return false;
    }

    public static String listPtpDevices(Context ctx) {
        StringBuilder sb = new StringBuilder();
        if (ctx == null) return "";
        try {
            UsbManager mgr = ctx.getSystemService(UsbManager.class);
            if (mgr == null) return "";
            List<UsbDevice> devs = new ArrayList<>();
            Map<String, Integer> vpCounts = new LinkedHashMap<>();
            Map<String, Integer> vpSerCounts = new LinkedHashMap<>();
            for (UsbDevice dev : mgr.getDeviceList().values()) {
                if (findPtpInterface(dev) == null) continue;
                devs.add(dev);
                String vp = ptpVidPid(dev);
                vpCounts.put(vp, vpCounts.getOrDefault(vp, 0) + 1);
                String ser = safeSerial(dev);
                if (!ser.isEmpty()) {
                    String vpSer = vp + ":" + ser;
                    vpSerCounts.put(vpSer, vpSerCounts.getOrDefault(vpSer, 0) + 1);
                }
            }
            devs.sort((a, b) -> Integer.compare(a.getDeviceId(), b.getDeviceId()));
            Map<String, Integer> vpOrd = new LinkedHashMap<>();
            for (UsbDevice dev : devs) {
                String vp = ptpVidPid(dev);
                boolean dup = vpCounts.getOrDefault(vp, 0) > 1;
                String ser = safeSerial(dev);
                boolean dupSer = !ser.isEmpty() && vpSerCounts.getOrDefault(vp + ":" + ser, 0) > 1;
                String id = stablePtpId(dev, dup, dupSer);
                int ord = vpOrd.getOrDefault(vp, 0) + 1;
                vpOrd.put(vp, ord);
                String prod = dev.getProductName();
                if (prod == null || prod.isEmpty()) prod = vendorLabel(dev.getVendorId());
                String suffix = dup ? (" #" + ord) : "";
                String label = String.format(Locale.US, "PTP %s: %s (%04X:%04X)%s",
                    vendorLabel(dev.getVendorId()), prod, dev.getVendorId(), dev.getProductId(), suffix);
                sb.append(id).append('\t').append(label).append('\n');
            }
        } catch (Throwable t) {
            Log.w(TAG, "listPtpDevices failed", t);
        }
        return sb.toString();
    }

    public static String listPtpDevicesStatic() {
        return listPtpDevices(ObsHost.getAppContext());
    }

    public static void startStatic(String deviceSpec) {
        startStatic(deviceSpec, false);
    }

    public static void startStatic(String deviceSpec, boolean forceReconnect) {
        final Context ctx = ObsHost.getAppContext();
        if (ctx == null) return;
        final String nextSpec = (deviceSpec != null && !deviceSpec.isEmpty()) ? deviceSpec : "default";
        synchronized (LOCK) {
            desiredActive = true;
            preferredDeviceSpec = nextSpec;
            if (forceReconnect) pendingPermPath = null;
            ensureReceiverLocked(ctx);
        }
        // Always perform USB lookup/open/claim off the calling OBS/UI thread
        PTP_EXEC.execute(() -> {
            synchronized (LOCK) {
                if (!desiredActive) return;
                UsbManager mgr = ctx.getSystemService(UsbManager.class);
                if (mgr == null) return;
                List<UsbDevice> devs = new ArrayList<>();
                for (UsbDevice dev : mgr.getDeviceList().values()) {
                    if (findPtpInterface(dev) != null) devs.add(dev);
                }
                devs.sort((a, b) -> Integer.compare(a.getDeviceId(), b.getDeviceId()));
                UsbDevice chosen = null;
                for (UsbDevice dev : devs) {
                    if (matchesPtpSpec(preferredDeviceSpec, dev)) {
                        chosen = dev;
                        break;
                    }
                    if (chosen == null) chosen = dev;
                }
                if (chosen == null) {
                    Log.i(TAG, "No USB PTP DSLR connected; waiting for hot-plug");
                    return;
                }
                // Check NativeBridge.isPtpCaptureRunning() so a stalled/exited native worker
                // is cleanly closed and reopened instead of silently staying wedged!
                boolean nativeAlive = false;
                try { nativeAlive = NativeBridge.isPtpCaptureRunning(); } catch (Throwable ignored) {}
                if (!forceReconnect && nativeAlive && activeDevice != null && activeConnection != null
                        && chosen.getDeviceName().equals(activeDevice.getDeviceName())) {
                    return;
                }
                connectLocked(ctx, mgr, chosen, forceReconnect);
            }
        });
    }

    public static void stopStatic() {
        final Context ctxToUnreg;
        final BroadcastReceiver rxToUnreg;
        synchronized (LOCK) {
            desiredActive = false;
            pendingPermPath = null;
            ctxToUnreg = registeredCtx;
            rxToUnreg = receiver;
            registeredCtx = null;
            receiver = null;
        }
        if (ctxToUnreg != null && rxToUnreg != null) {
            try { ctxToUnreg.unregisterReceiver(rxToUnreg); } catch (Throwable ignored) {}
        }
        PTP_EXEC.execute(() -> {
            synchronized (LOCK) {
                if (!desiredActive) closeLocked();
            }
        });
    }

    private static void ensureReceiverLocked(Context appCtx) {
        if (receiver != null) return;
        final Context ctx = appCtx.getApplicationContext();
        registeredCtx = ctx;
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (intent == null) return;
                final String act = intent.getAction();
                final boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                final UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                PTP_EXEC.execute(() -> {
                    synchronized (LOCK) {
                        if (ACTION_PTP_PERMISSION.equals(act)) {
                            if (dev != null && dev.getDeviceName().equals(pendingPermPath)) {
                                pendingPermPath = null;
                            }
                            if (granted && dev != null && desiredActive) {
                                Log.i(TAG, "USB PTP permission granted for " + dev.getProductName());
                                UsbManager mgr = ctx.getSystemService(UsbManager.class);
                                if (mgr != null) openLocked(mgr, dev);
                            } else {
                                Log.w(TAG, "USB PTP permission denied for " + (dev != null ? dev.getDeviceName() : "null"));
                            }
                        } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                            if (dev != null) {
                                if (dev.getDeviceName().equals(pendingPermPath)) pendingPermPath = null;
                                if (activeDevice != null && dev.getDeviceName().equals(activeDevice.getDeviceName())) {
                                    Log.i(TAG, "USB PTP DSLR detached");
                                    closeLocked();
                                }
                            }
                        } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                            if (desiredActive && dev != null && findPtpInterface(dev) != null) {
                                boolean nativeAlive = false;
                                try { nativeAlive = NativeBridge.isPtpCaptureRunning(); } catch (Throwable ignored) {}
                                if (activeDevice == null || !nativeAlive) {
                                    if (matchesPtpSpec(preferredDeviceSpec, dev) || "default".equals(preferredDeviceSpec)) {
                                        Log.i(TAG, "USB PTP DSLR attached; auto-connecting");
                                        UsbManager mgr = ctx.getSystemService(UsbManager.class);
                                        if (mgr != null) connectLocked(ctx, mgr, dev, false);
                                    }
                                }
                            }
                        }
                    }
                });
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_PTP_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else ctx.registerReceiver(receiver, filter);
    }

    private static void connectLocked(Context ctx, UsbManager mgr, UsbDevice dev, boolean forceReconnect) {
        if (mgr.hasPermission(dev)) {
            pendingPermPath = null;
            openLocked(mgr, dev);
        } else {
            String path = dev.getDeviceName();
            if (!forceReconnect && path.equals(pendingPermPath)) {
                return; // Permission dialog already pending for this device
            }
            pendingPermPath = path;
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            Intent permIntent = new Intent(ACTION_PTP_PERMISSION).setPackage(ctx.getPackageName());
            int reqCode = 460 + (Math.abs(dev.getDeviceId()) % 40);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, reqCode, permIntent, flags);
            Log.i(TAG, "Requesting USB PTP permission for " + dev.getProductName() + " (" + ptpVidPid(dev) + ")");
            try {
                mgr.requestPermission(dev, pi);
            } catch (Throwable t) {
                pendingPermPath = null;
                Log.w(TAG, "PTP requestPermission failed: " + t.getMessage());
            }
        }
    }

    private static void openLocked(UsbManager mgr, UsbDevice dev) {
        closeLocked();
        UsbInterface intf = findPtpInterface(dev);
        if (intf == null) return;
        int epIn = 0, epOut = 0, maxPkt = 512;
        for (int i = 0; i < intf.getEndpointCount(); ++i) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN && epIn == 0) {
                    epIn = ep.getAddress();
                    maxPkt = Math.max(maxPkt, ep.getMaxPacketSize());
                } else if (ep.getDirection() == UsbConstants.USB_DIR_OUT && epOut == 0) {
                    epOut = ep.getAddress();
                }
            }
        }
        if (epIn == 0 || epOut == 0) {
            Log.e(TAG, "PTP interface missing Bulk IN/OUT endpoints");
            return;
        }
        UsbDeviceConnection conn = mgr.openDevice(dev);
        if (conn == null || !conn.claimInterface(intf, true)) {
            if (conn != null) conn.close();
            Log.e(TAG, "Could not open/claim USB PTP interface");
            return;
        }
        activeDevice = dev;
        activeConnection = conn;
        activeInterface = intf;
        activeEpIn = epIn;
        activeEpOut = epOut;
        activeMaxPkt = maxPkt;
        Log.i(TAG, String.format(Locale.US,
            "Starting PTP LiveView %s (%04X:%04X) fd=%d in=0x%02x out=0x%02x maxPkt=%d",
            vendorLabel(dev.getVendorId()), dev.getVendorId(), dev.getProductId(),
            conn.getFileDescriptor(), epIn, epOut, maxPkt));
        if (!NativeBridge.startPtpCapture(conn.getFileDescriptor(), dev.getVendorId(), epIn, epOut, maxPkt)) {
            closeLocked();
        }
    }

    private static void closeLocked() {
        try { NativeBridge.stopPtpCapture(); } catch (Throwable ignored) {}
        if (activeConnection != null) {
            if (activeInterface != null) {
                try { activeConnection.releaseInterface(activeInterface); } catch (Throwable ignored) {}
            }
            try { activeConnection.close(); } catch (Throwable ignored) {}
        }
        activeInterface = null;
        activeConnection = null;
        activeDevice = null;
        activeEpIn = 0;
        activeEpOut = 0;
        activeMaxPkt = 0;
    }

    static JSONObject getDiagnosticSnapshot(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            synchronized (LOCK) {
                o.put("desiredActive", desiredActive);
                o.put("preferredDeviceSpec", preferredDeviceSpec);
                o.put("pendingPermPath", pendingPermPath != null ? pendingPermPath : "");
                if (activeDevice != null) {
                    JSONObject act = new JSONObject();
                    act.put("vidPid", ptpVidPid(activeDevice));
                    act.put("vendor", vendorLabel(activeDevice.getVendorId()));
                    act.put("product", activeDevice.getProductName() != null ? activeDevice.getProductName() : "");
                    act.put("deviceId", activeDevice.getDeviceId());
                    act.put("epIn", activeEpIn);
                    act.put("epOut", activeEpOut);
                    act.put("maxPkt", activeMaxPkt);
                    o.put("activeDevice", act);
                }
            }
            boolean nativeRunning = false;
            String nativeStatus = "";
            try {
                nativeRunning = NativeBridge.isPtpCaptureRunning();
                String s = NativeBridge.getPtpStatus();
                if (s != null) nativeStatus = s;
            } catch (Throwable ignored) {}
            o.put("nativeRunning", nativeRunning);
            o.put("nativeStatus", nativeStatus);
            JSONArray connected = new JSONArray();
            if (ctx != null) {
                UsbManager mgr = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
                if (mgr != null) {
                    for (UsbDevice dev : mgr.getDeviceList().values()) {
                        if (findPtpInterface(dev) == null) continue;
                        JSONObject item = new JSONObject();
                        item.put("vidPid", ptpVidPid(dev));
                        item.put("vendor", vendorLabel(dev.getVendorId()));
                        item.put("product", dev.getProductName() != null ? dev.getProductName() : "");
                        item.put("deviceId", dev.getDeviceId());
                        item.put("hasPermission", mgr.hasPermission(dev));
                        connected.put(item);
                    }
                }
            }
            o.put("connectedPtpDevices", connected);
        } catch (Throwable ignored) {}
        return o;
    }

    private UsbPtpController() {}
}
