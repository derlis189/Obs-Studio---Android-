// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;
import android.content.Context;
import android.net.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only an explicit SRTLA start requests a cellular network. Uses zero-GC native Rust router when available. */
final class BondedSrt implements AutoCloseable {
    private final ConnectivityManager cm;
    private final Object handleLock = new Object();
    private long nativeHandle;
    private final SrtlaSession fallbackSession;
    private final ExecutorService dnsExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OBS-SRTLA-DNS");
        t.setDaemon(true);
        return t;
    });
    private final ConnectivityManager.NetworkCallback[] callbacks = new ConnectivityManager.NetworkCallback[2];
    private volatile boolean closed;

    BondedSrt(Context app, String host, int port) throws IOException {
        if (host == null || host.trim().isEmpty() || host.contains("/") || port < 1 || port > 65535)
            throw new IOException(ObsLanguage.t(app,
                    "Receptor SRTLA inválido",
                    "Receptor SRTLA inválido",
                    "Invalid SRTLA receiver"));
        cm = app != null ? app.getSystemService(ConnectivityManager.class) : null;
        if (cm == null) {
            throw new IOException(ObsLanguage.t(app,
                    "Servicio de conectividad no disponible",
                    "Serviço de conectividade indisponível",
                    "Connectivity service unavailable"));
        }
        long h = 0L;
        try {
            h = NativeBridge.rustSrtlaCreate();
        } catch (UnsatisfiedLinkError ignored) {
            h = 0L;
        }
        if (h != 0L) {
            nativeHandle = h;
            fallbackSession = null;
        } else {
            nativeHandle = 0L;
            fallbackSession = new SrtlaSession();
            new Thread(fallbackSession, "OBS-SRTLA").start();
        }
        try {
            watch(0, NetworkCapabilities.TRANSPORT_WIFI, host, port);
            watch(1, NetworkCapabilities.TRANSPORT_CELLULAR, host, port);
        } catch (RuntimeException ex) {
            close();
            throw new IOException(ObsLanguage.t(app,
                    "No se pudo solicitar la red",
                    "Não foi possível solicitar a rede",
                    "Could not request network"), ex);
        }
    }

    private void watch(int index, int kind, String host, int port) {
        callbacks[index] = new ConnectivityManager.NetworkCallback() {
            volatile Network selected;
            @Override public void onAvailable(Network net) {
                if (closed) return;
                selected = net;
                // Resolve DNS off the packet/connectivity thread so cellular DNS never stalls Wi-Fi forwarding
                try {
                    dnsExec.execute(() -> {
                        if (closed || !net.equals(selected)) return;
                        try {
                            InetAddress addr = net.getByName(host);
                            synchronized (handleLock) {
                                if (closed || !net.equals(selected)) return;
                                if (nativeHandle != 0L) {
                                    NativeBridge.rustSrtlaSetRoute(nativeHandle, index, net.getNetworkHandle(),
                                            addr.getAddress(), port);
                                } else if (fallbackSession != null) {
                                    final InetSocketAddress target = new InetSocketAddress(addr, port);
                                    fallbackSession.route(index, channel -> {
                                        net.bindSocket(channel.socket());
                                        channel.connect(target);
                                    });
                                }
                            }
                        } catch (IOException | RuntimeException ignored) {}
                    });
                } catch (RuntimeException ignored) {}
            }
            @Override public void onLost(Network net) {
                synchronized (handleLock) {
                    if (!closed && net.equals(selected)) {
                        selected = null;
                        if (nativeHandle != 0L) {
                            NativeBridge.rustSrtlaSetRoute(nativeHandle, index, 0L, null, 0);
                        } else if (fallbackSession != null) {
                            fallbackSession.route(index, null);
                        }
                    }
                }
            }
        };
        NetworkRequest req = new NetworkRequest.Builder().addTransportType(kind)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
        cm.requestNetwork(req, callbacks[index]);
    }

    int port() {
        synchronized (handleLock) {
            if (closed) return 0;
            return nativeHandle != 0L ? NativeBridge.rustSrtlaPort(nativeHandle)
                    : (fallbackSession != null ? fallbackSession.port() : 0);
        }
    }

    int paths() {
        synchronized (handleLock) {
            if (closed) return 0;
            return nativeHandle != 0L ? NativeBridge.rustSrtlaActivePaths(nativeHandle)
                    : (fallbackSession != null ? fallbackSession.activePaths : 0);
        }
    }

    @Override public void close() {
        final long handleToDestroy;
        synchronized (handleLock) {
            if (closed) return;
            closed = true;
            handleToDestroy = nativeHandle;
            nativeHandle = 0L;
        }
        dnsExec.shutdownNow();
        for (ConnectivityManager.NetworkCallback cb : callbacks) {
            if (cb != null) try { cm.unregisterNetworkCallback(cb); } catch (RuntimeException ignored) {}
        }
        if (handleToDestroy != 0L) {
            NativeBridge.rustSrtlaDestroy(handleToDestroy);
        } else if (fallbackSession != null) {
            fallbackSession.close();
        }
    }
}
