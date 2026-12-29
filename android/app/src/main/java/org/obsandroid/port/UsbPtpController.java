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
import java.util.Locale;

/** USB_CLASS_STILL_IMAGE (PTP/MTP) DSLR LiveView controller for Canon, Nikon Z/DSLR, and Sony cameras. */
public final class UsbPtpController {
    private static final String TAG = "ObsUsbPtp";
    private static final String ACTION_PTP_PERMISSION = "org.obsandroid.port.USB_PTP_PERMISSION";
    private static final Object LOCK = new Object();
    private static UsbDevice activeDevice;
    private static UsbDeviceConnection activeConnection;
    private static UsbInterface activeInterface;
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

    private static UsbInterface findPtpInterface(UsbDevice dev) {
        if (dev == null) return null;
        for (int i = 0; i < dev.getInterfaceCount(); ++i) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_STILL_IMAGE) {
                return intf;
            }
        }
        return null;
    }

    private static String vendorLabel(int vid) {
        if (vid == 0x04A9) return "Canon EOS";
        if (vid == 0x04B0) return "Nikon";
        if (vid == 0x054C) return "Sony";
        return "DSLR PTP";
    }

    private static String stablePtpId(UsbDevice dev) {
        return String.format(Locale.US, "ptp:%04X:%04X", dev.getVendorId(), dev.getProductId());
    }

    private static boolean matchesPtpSpec(String spec, UsbDevice dev) {
        if (spec == null || spec.isEmpty() || "default".equals(spec)) return true;
        if (spec.equals(dev.getDeviceName())) return true;
        return spec.equalsIgnoreCase(stablePtpId(dev));
    }

    public static String listPtpDevices(Context ctx) {
        StringBuilder sb = new StringBuilder();
        if (ctx == null) return "";
        try {
            UsbManager mgr = ctx.getSystemService(UsbManager.class);
            if (mgr == null) return "";
            for (UsbDevice dev : mgr.getDeviceList().values()) {
                if (findPtpInterface(dev) == null) continue;
                String prod = dev.getProductName();
                if (prod == null || prod.isEmpty()) prod = vendorLabel(dev.getVendorId());
                String label = String.format(Locale.US, "PTP %s: %s (%04X:%04X)",
                    vendorLabel(dev.getVendorId()), prod, dev.getVendorId(), dev.getProductId());
                sb.append(stablePtpId(dev)).append('\t').append(label).append('\n');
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
        final Context ctx = ObsHost.getAppContext();
        if (ctx == null) return;
        final String nextSpec = (deviceSpec != null && !deviceSpec.isEmpty()) ? deviceSpec : "default";
        synchronized (LOCK) {
            desiredActive = true;
            preferredDeviceSpec = nextSpec;
            ensureReceiverLocked(ctx);
        }
        // Always perform USB lookup/open/claim off the calling OBS/UI thread
        PTP_EXEC.execute(() -> {
            synchronized (LOCK) {
                if (!desiredActive) return;
                UsbManager mgr = ctx.getSystemService(UsbManager.class);
                if (mgr == null) return;
                UsbDevice chosen = null;
                for (UsbDevice dev : mgr.getDeviceList().values()) {
                    if (findPtpInterface(dev) == null) continue;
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
                // Avoid tearing down & reopening the exact same already-streaming DSLR
                if (activeDevice != null && activeConnection != null
                        && chosen.getDeviceName().equals(activeDevice.getDeviceName())) {
                    return;
                }
                connectLocked(ctx, mgr, chosen);
            }
        });
    }

    public static void stopStatic() {
        final Context ctxToUnreg;
        final BroadcastReceiver rxToUnreg;
        synchronized (LOCK) {
            desiredActive = false;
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
                final String act = intent.getAction();
                final boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                final UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                PTP_EXEC.execute(() -> {
                    synchronized (LOCK) {
                        if (ACTION_PTP_PERMISSION.equals(act)) {
                            if (granted && dev != null && desiredActive) {
                                UsbManager mgr = ctx.getSystemService(UsbManager.class);
                                if (mgr != null) openLocked(mgr, dev);
                            }
                        } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                            if (dev != null && activeDevice != null && dev.getDeviceName().equals(activeDevice.getDeviceName())) {
                                Log.i(TAG, "USB PTP DSLR detached");
                                closeLocked();
                            }
                        } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                            if (desiredActive && dev != null && findPtpInterface(dev) != null && activeDevice == null) {
                                Log.i(TAG, "USB PTP DSLR attached; auto-connecting");
                                UsbManager mgr = ctx.getSystemService(UsbManager.class);
                                if (mgr != null) connectLocked(ctx, mgr, dev);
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

    private static void connectLocked(Context ctx, UsbManager mgr, UsbDevice dev) {
        if (mgr.hasPermission(dev)) {
            openLocked(mgr, dev);
        } else {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            Intent permIntent = new Intent(ACTION_PTP_PERMISSION).setPackage(ctx.getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 409, permIntent, flags);
            mgr.requestPermission(dev, pi);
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
        Log.i(TAG, String.format(Locale.US, "Starting PTP LiveView %04X:%04X fd=%d in=0x%02x out=0x%02x",
            dev.getVendorId(), dev.getProductId(), conn.getFileDescriptor(), epIn, epOut));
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
    }

    private UsbPtpController() {}
}
