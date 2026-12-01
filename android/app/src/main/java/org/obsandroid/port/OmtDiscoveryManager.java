// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.util.Log;
import java.net.InetAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class OmtDiscoveryManager {
    private static final String TAG = "ObsOmtDiscovery";
    private static final String OMT_SERVICE_TYPE = "_omt._tcp.";
    private static final Map<String, String> sDiscovered = new ConcurrentHashMap<>();
    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sListener;
    private static WifiManager.MulticastLock sMulticastLock;
    private static boolean sRunning = false;

    public static synchronized void startDiscovery(Context ctx) {
        if (ctx == null || sRunning) return;
        try {
            Context app = ctx.getApplicationContext();
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                sMulticastLock = wm.createMulticastLock("obs-omt-mdns");
                sMulticastLock.setReferenceCounted(false);
                sMulticastLock.acquire();
            }
            sNsdManager = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
            if (sNsdManager == null) return;
            sListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String regType) {
                    Log.i(TAG, "mDNS OMT discovery started: " + regType);
                }

                @Override
                public void onServiceFound(NsdServiceInfo service) {
                    if (service == null || service.getServiceName() == null) return;
                    final String rawName = service.getServiceName();
                    sDiscovered.putIfAbsent(rawName, "");
                    try {
                        sNsdManager.resolveService(service, new NsdManager.ResolveListener() {
                            @Override
                            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                                Log.d(TAG, "mDNS OMT resolve failed (" + errorCode + ") for " + rawName);
                            }

                            @Override
                            public void onServiceResolved(NsdServiceInfo resolved) {
                                InetAddress host = resolved.getHost();
                                int port = resolved.getPort();
                                String url = (host != null && host.getHostAddress() != null && port > 0)
                                    ? ("omt://" + host.getHostAddress() + ":" + port) : "";
                                String name = resolved.getServiceName() != null ? resolved.getServiceName() : rawName;
                                if (!url.isEmpty()) {
                                    sDiscovered.put(name, url);
                                    Log.i(TAG, "mDNS OMT source resolved: " + name + " -> " + url);
                                }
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
                    Log.w(TAG, "mDNS OMT start failed: " + errorCode);
                    sRunning = false;
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            };
            sNsdManager.discoverServices(OMT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, sListener);
            sRunning = true;
        } catch (Throwable t) {
            Log.w(TAG, "startDiscovery failed", t);
        }
    }

    public static synchronized void stopDiscovery() {
        try {
            if (sRunning && sNsdManager != null && sListener != null) {
                sNsdManager.stopServiceDiscovery(sListener);
            }
        } catch (Throwable ignored) {}
        sRunning = false;
        sListener = null;
        try {
            if (sMulticastLock != null && sMulticastLock.isHeld()) {
                sMulticastLock.release();
            }
        } catch (Throwable ignored) {}
        sMulticastLock = null;
    }

    public static String listMdnsSources() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : sDiscovered.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(entry.getKey()).append('|').append(entry.getValue());
        }
        return sb.toString();
    }

    private OmtDiscoveryManager() {}
}
