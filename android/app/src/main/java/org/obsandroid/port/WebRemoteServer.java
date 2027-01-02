// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

public final class WebRemoteServer {
    private static final String TAG = "ObsWebRemote";
    private static final String PREFS = "obs_web_remote";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_PORT = "port";
    private static final int DEFAULT_PORT = 4455;

    private static Context sAppCtx;
    private static ServerSocket sSocket;
    private static Thread sAcceptThread;
    private static ExecutorService sWorkers;
    private static ExecutorService sLoopbackWorkers;
    private static final java.util.Set<Socket> sActiveClients = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile boolean sRunning = false;
    private static volatile boolean sHlsLanEnabled = false;
    private static volatile int sPort = DEFAULT_PORT;
    private static volatile String sToken = "";
    private static final String LOCAL_TOKEN = generateToken();
    private static final java.util.regex.Pattern IPV4_PATTERN =
        java.util.regex.Pattern.compile("^(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])$");

    static String getLocalToken() {
        return LOCAL_TOKEN;
    }

    private static boolean tokenMatches(String expected, String supplied) {
        if (supplied == null || expected.isEmpty()) return false;
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = supplied.getBytes(StandardCharsets.UTF_8);
        return java.security.MessageDigest.isEqual(a, b);
    }

    public static synchronized void ensureStarted(Context ctx) {
        ensureStarted(ctx, false);
    }

    private static synchronized void ensureStarted(Context ctx, boolean lan) {
        if (ctx != null) sAppCtx = ctx.getApplicationContext();
        if (sAppCtx == null) return;
        if (sRunning) {
            if (!lan || sSocket.getInetAddress().isAnyLocalAddress()) return;
            stop();
        }
        SharedPreferences prefs = sAppCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sPort = prefs.getInt(KEY_PORT, DEFAULT_PORT);
        // Ephemeral per-session LAN token: clear any legacy persisted token and rotate when LAN opens
        if (prefs.contains(KEY_TOKEN)) {
            prefs.edit().remove(KEY_TOKEN).apply();
        }
        if (lan || sToken == null || sToken.length() < 32) {
            sToken = generateToken();
        }
        try {
            ServerSocket listener = new ServerSocket(sPort, 32,
                lan ? null : InetAddress.getByName("127.0.0.1"));
            sSocket = listener;
            sRunning = true;
            java.util.concurrent.ThreadPoolExecutor workers = new java.util.concurrent.ThreadPoolExecutor(
                2, 12, 15, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(48));
            workers.allowCoreThreadTimeOut(true);
            sWorkers = workers;
            java.util.concurrent.ThreadPoolExecutor loopbackWorkers = new java.util.concurrent.ThreadPoolExecutor(
                2, 8, 15, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(64));
            loopbackWorkers.allowCoreThreadTimeOut(true);
            sLoopbackWorkers = loopbackWorkers;
            sAcceptThread = new Thread(() -> {
                while (!listener.isClosed()) {
                    try {
                        Socket client = listener.accept();
                        sActiveClients.add(client);
                        boolean loopback = client.getInetAddress() != null && client.getInetAddress().isLoopbackAddress();
                        ExecutorService pool = loopback ? loopbackWorkers : workers;
                        try {
                            pool.execute(() -> handleClient(client));
                        } catch (java.util.concurrent.RejectedExecutionException busy) {
                            sActiveClients.remove(client);
                            client.close();
                        }
                    } catch (IOException e) {
                        if (!listener.isClosed()) Log.w(TAG, "Accept error: " + e.getMessage());
                    }
                }
            }, "obs-web-remote");
            sAcceptThread.start();
        } catch (IOException e) {
            Log.e(TAG, "Failed to bind Web Remote on port " + sPort, e);
            sRunning = false;
        }
    }

    private static void closeActiveClients() {
        for (Socket client : sActiveClients) {
            try { client.close(); } catch (IOException ignored) {}
        }
        sActiveClients.clear();
    }

    public static synchronized void stop() {
        sRunning = false;
        if (sSocket != null) {
            try { sSocket.close(); } catch (IOException ignored) {}
            sSocket = null;
        }
        closeActiveClients();
        if (sWorkers != null) {
            sWorkers.shutdownNow();
            sWorkers = null;
        }
        if (sLoopbackWorkers != null) {
            sLoopbackWorkers.shutdownNow();
            sLoopbackWorkers = null;
        }
        synchronized (sProgJpgLock) {
            if (sProgramBitmap != null) {
                sProgramBitmap.recycle();
                sProgramBitmap = null;
            }
            sLastProgJpg = null;
            sLastProgJpgMs = 0L;
        }
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static int getPort() {
        return sPort;
    }

    public static String getLocalLoopbackBase() {
        return "http://127.0.0.1:" + sPort;
    }

    private static String generateToken() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        return sb.toString();
    }

    public static synchronized String regenerateToken() {
        sToken = generateToken();
        closeActiveClients();
        return getRemoteUrl();
    }

    public static String getLanIpAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.US);
                boolean preferred = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap");
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (preferred) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            if (fallback != null) return fallback;
        } catch (Throwable ignored) {}
        return "127.0.0.1";
    }

    public static String getRemoteUrl() {
        return "http://" + getLanIpAddress() + ":" + sPort + "/#token=" + sToken;
    }

    public static String getHlsBaseUrl() {
        return "http://" + getLanIpAddress() + ":" + sPort + "/hls/";
    }

    public static void setHlsLanEnabled(Context ctx, boolean enabled) {
        sHlsLanEnabled = enabled;
        if (enabled && ctx != null) {
            ensureStarted(ctx, true);
        }
    }

    public static void showQrDialog(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            ensureStarted(activity, true);
            if (!isRunning()) {
                Toast.makeText(activity, "No se pudo iniciar el control remoto", Toast.LENGTH_LONG).show();
                ensureStarted(activity);
                return;
            }
            float d = activity.getResources().getDisplayMetrics().density;
            int pad = Math.round(14 * d);

            ScrollView scroll = new ScrollView(activity);
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);
            root.setPadding(pad, pad, pad, pad);
            scroll.addView(root);

            TextView subtitle = new TextView(activity);
            org.json.JSONObject netDiag = DeviceDiagnostics.getNetworkDiagnostics(activity);
            String cgnatWarn = netDiag.optString("cgnatWarning", "");
            subtitle.setText("Escanea el código QR desde otro teléfono, tablet o PC en la misma red Wi-Fi para controlar escenas, transmisión, grabación y audio en vivo.\nUsa solo una red Wi-Fi de confianza (HTTP local).");
            subtitle.setTextSize(13f);
            subtitle.setTextColor(Color.parseColor("#D0D4DC"));
            root.addView(subtitle);

            if (!cgnatWarn.isEmpty()) {
                TextView warnView = new TextView(activity);
                warnView.setText("⚠ " + cgnatWarn);
                warnView.setTextSize(12f);
                warnView.setTextColor(Color.parseColor("#FBBF24"));
                LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                wlp.topMargin = Math.round(8 * d);
                root.addView(warnView, wlp);
            }

            ImageView qrView = new ImageView(activity);
            qrView.setBackgroundColor(Color.WHITE);
            qrView.setContentDescription("Código QR de Control Remoto Web");
            int qrPx = Math.round(200 * d);
            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrPx, qrPx);
            qrLp.topMargin = Math.round(10 * d);
            qrLp.bottomMargin = Math.round(8 * d);
            root.addView(qrView, qrLp);

            TextView urlText = new TextView(activity);
            urlText.setTextSize(13f);
            urlText.setTextColor(Color.parseColor("#6EA8FE"));
            urlText.setGravity(Gravity.CENTER);
            urlText.setTextIsSelectable(true);
            root.addView(urlText);

            Runnable refreshUi = () -> {
                String lanIp = getLanIpAddress();
                boolean hasLan = !"127.0.0.1".equals(lanIp);
                String url = getRemoteUrl();
                if (!sRunning) {
                    urlText.setText("Servidor detenido");
                    urlText.setTextColor(Color.parseColor("#F87171"));
                    qrView.setImageBitmap(null);
                } else if (!hasLan) {
                    urlText.setText("Sin conexión Wi-Fi/LAN detectada.\nConecta el teléfono a una red Wi-Fi y pulsa 'Nuevo QR'.");
                    urlText.setTextColor(Color.parseColor("#FBBF24"));
                    qrView.setImageBitmap(null);
                } else {
                    urlText.setText(url);
                    urlText.setTextColor(Color.parseColor("#6EA8FE"));
                    qrView.setImageBitmap(QrCodeGenerator.generateBitmap(url, 520));
                }
            };
            refreshUi.run();

            LinearLayout btnRow1 = new LinearLayout(activity);
            btnRow1.setOrientation(LinearLayout.HORIZONTAL);
            btnRow1.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = Math.round(10 * d);

            Button copyBtn = new Button(activity);
            copyBtn.setText("Copiar enlace");
            copyBtn.setOnClickListener(v -> {
                String url = getRemoteUrl();
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("OBS Control Remoto", url));
                    Toast.makeText(activity, "Enlace copiado al portapapeles", Toast.LENGTH_SHORT).show();
                }
            });

            Button shareBtn = new Button(activity);
            shareBtn.setText("Enviar enlace");
            shareBtn.setOnClickListener(v -> {
                String url = getRemoteUrl();
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("text/plain");
                share.putExtra(Intent.EXTRA_SUBJECT, "Control Remoto OBS Studio");
                share.putExtra(Intent.EXTRA_TEXT, "Controla OBS Studio desde tu navegador:\n" + url);
                activity.startActivity(Intent.createChooser(share, "Enviar enlace de Control Remoto OBS"));
            });

            Button regenBtn = new Button(activity);
            regenBtn.setText("Nuevo QR / Actualizar IP");
            regenBtn.setOnClickListener(v -> {
                regenerateToken();
                refreshUi.run();
                Toast.makeText(activity, "Clave y QR actualizados", Toast.LENGTH_SHORT).show();
            });

            LinearLayout.LayoutParams halfLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            btnRow1.addView(copyBtn, halfLp);
            btnRow1.addView(shareBtn, halfLp);
            root.addView(btnRow1, rowLp);
            LinearLayout.LayoutParams regenLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            regenLp.topMargin = Math.round(6 * d);
            root.addView(regenBtn, regenLp);

            AlertDialog dlg = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setIcon(R.mipmap.ic_launcher)
                .setTitle("Control Remoto Web (QR)")
                .setView(scroll)
                .setPositiveButton("Cerrar", null)
                .setNeutralButton("Desactivar LAN", (dialog, button) -> {
                    stop();
                    ensureStarted(activity);
                    Toast.makeText(activity, "Acceso LAN desactivado (solo modo local)", Toast.LENGTH_SHORT).show();
                })
                .create();
            dlg.setOnDismissListener(x -> {
                ObsHost.reapplyImmersiveMode(activity);
            });
            dlg.show();
        });
    }

    private static void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(3000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            final long headerDeadlineMs = System.currentTimeMillis() + 3000L;
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int tail = 0, cur, headerEnd = -1;
            int totalRead = 0;
            while (totalRead < 16384 && (cur = in.read()) != -1) {
                if (System.currentTimeMillis() > headerDeadlineMs) return;
                headerBuf.write(cur);
                totalRead++;
                tail = (tail << 8) | cur;
                if (tail == 0x0d0a0d0a) {
                    headerEnd = totalRead;
                    break;
                }
            }
            if (headerEnd <= 0) return;

            String headerText = new String(headerBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = headerText.split("\r\n");
            if (lines.length == 0) return;
            String[] reqParts = lines[0].split(" ");
            if (reqParts.length < 2) return;
            String method = reqParts[0];
            String fullTarget = reqParts[1];
            String path = fullTarget;
            String query = "";
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                query = fullTarget.substring(qIdx + 1);
            }

            int contentLength = 0;
            String authToken = null;
            String hostHeader = null;
            String originHeader = null;
            String upgradeHeader = null;
            String wsKeyHeader = null;
            boolean jsonSubprotocol = false;
            for (int i = 1; i < lines.length; ++i) {
                String l = lines[i];
                int colon = l.indexOf(':');
                if (colon <= 0) continue;
                String k = l.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = l.substring(colon + 1).trim();
                if ("content-length".equals(k)) {
                    try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                } else if (("x-obs-token".equals(k) || "x-tcstudio-token".equals(k))
                        && (authToken == null || authToken.isEmpty())) {
                    authToken = v;
                } else if ("host".equals(k)) {
                    hostHeader = v.toLowerCase(Locale.US);
                } else if ("origin".equals(k)) {
                    originHeader = v;
                } else if ("upgrade".equals(k)) {
                    upgradeHeader = v.toLowerCase(Locale.US);
                } else if ("sec-websocket-protocol".equals(k)) {
                    jsonSubprotocol = java.util.Arrays.stream(v.split(",")).anyMatch(protocol -> protocol.trim().equals("obswebsocket.json"));
                } else if ("sec-websocket-key".equals(k)) {
                    wsKeyHeader = v;
                }
            }

            if (hostHeader == null || hostHeader.isEmpty() || !isAllowedHostHeader(hostHeader)) {
                sendResponse(out, 403, "text/plain", "Forbidden Host".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("GET".equals(method) && "websocket".equals(upgradeHeader) && wsKeyHeader != null) {
                if (originHeader != null && !isAllowedWsOrigin(originHeader, hostHeader)) {
                    sendResponse(out, 403, "text/plain", "Forbidden Origin".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                ObsWebSocketV5.handleSession(s, in, out, wsKeyHeader, sToken, jsonSubprotocol);
                return;
            }

            boolean isLoopback = s.getInetAddress() != null && s.getInetAddress().isLoopbackAddress();

            // Local LAN HLS live playlist & segment serving (/hls/live.m3u8, /hls/master.m3u8, /hls/*.ts)
            if (path.startsWith("/hls/")) {
                if ("OPTIONS".equals(method)) {
                    String optHdrs = "HTTP/1.1 204 No Content\r\n"
                        + "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"
                        + "Access-Control-Allow-Headers: X-OBS-Token, Range\r\n"
                        + "Connection: close\r\n\r\n";
                    out.write(optHdrs.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                if (!"GET".equals(method) && !"HEAD".equals(method)) {
                    sendResponse(out, 405, "text/plain", "Method Not Allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String qToken = extractQueryParam(query, "token");
                boolean hlsAuthed = sHlsLanEnabled || tokenMatches(sToken, authToken) || tokenMatches(sToken, qToken);
                if (!hlsAuthed) {
                    sendResponse(out, 403, "text/plain", "HLS LAN not active".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String segName = path.substring(5);
                if (segName.matches("[A-Za-z0-9._-]+\\.(m3u8|ts|m4s)") && !segName.contains("..")) {
                    Context ctx = sAppCtx;
                    if (ctx != null) {
                        java.io.File hlsFile = new java.io.File(new java.io.File(ctx.getFilesDir(), "hls"), segName);
                        if (hlsFile.isFile()) {
                            try (FileInputStream fis = new FileInputStream(hlsFile)) {
                                long len = hlsFile.length();
                                if (len > 0 && len <= 32L * 1024L * 1024L) {
                                    String mime = segName.endsWith(".m3u8") ? "application/vnd.apple.mpegurl"
                                        : segName.endsWith(".ts") ? "video/mp2t" : "video/iso.segment";
                                    String hdrs = "HTTP/1.1 200 OK\r\n"
                                        + "Content-Type: " + mime + "\r\n"
                                        + "Content-Length: " + len + "\r\n"
                                        + "Cache-Control: no-cache, no-store\r\n"
                                        + "Connection: close\r\n\r\n";
                                    out.write(hdrs.getBytes(StandardCharsets.UTF_8));
                                    if ("GET".equals(method)) {
                                        byte[] chunk = new byte[65536];
                                        long remaining = len;
                                        int n;
                                        while (remaining > 0 && (n = fis.read(chunk, 0, (int) Math.min(chunk.length, remaining))) > 0) {
                                            out.write(chunk, 0, n);
                                            remaining -= n;
                                        }
                                    }
                                    out.flush();
                                    return;
                                }
                            } catch (java.io.FileNotFoundException ignored) {}
                        }
                    }
                }
                sendResponse(out, 404, "text/plain", "HLS segment not found".getBytes(StandardCharsets.UTF_8));
                return;
            }

            // Local loopback-only raw RGBA frame receiver from VTuber WebGL2 engine (VRM / Live2D)
            if (isLoopback && tokenMatches(LOCAL_TOKEN, authToken) && "POST".equals(method) && path.startsWith("/vtuber-frame/")) {
                long instId = 0;
                int fw = 0, fh = 0;
                boolean flip = false;
                try {
                    instId = Long.parseLong(path.substring(14));
                    fw = Integer.parseInt(extractQueryParam(query, "w"));
                    fh = Integer.parseInt(extractQueryParam(query, "h"));
                    flip = "1".equals(extractQueryParam(query, "flip"));
                } catch (Exception ignored) {}
                long expected = fw > 16384 || fh > 16384 ? -1 : 4L * fw * fh;
                if (instId > 0 && fw > 0 && fh > 0 && contentLength == expected && expected <= 16 * 1024 * 1024) {
                    byte[] raw = new byte[contentLength];
                    int off = 0;
                    while (off < contentLength) {
                        int r = in.read(raw, off, contentLength - off);
                        if (r < 0) break;
                        off += r;
                    }
                    if (off == contentLength) {
                        VtuberSourceManager.onWebGlRgbaFrame(instId, raw, fw, fh, flip);
                    }
                }
                sendResponse(out, 204, "text/plain", new byte[0]);
                return;
            }

            String body = "";
            if (contentLength > 0 && contentLength < 262144) {
                byte[] b = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int r = in.read(b, off, contentLength - off);
                    if (r < 0) break;
                    off += r;
                }
                body = new String(b, 0, off, StandardCharsets.UTF_8);
            }

            // Local loopback-only static file server for VTuber offline WebGL engine (VRM / Live2D / PNG)
            if (isLoopback && "GET".equals(method) && path.equals("/chat/preview.html")) {
                if (!serveAsset("chat/preview.html", "text/html; charset=utf-8", out))
                    sendResponse(out, 404, "text/plain", new byte[0]);
                return;
            }
            String docPrefix = "/obs-document/" + LOCAL_TOKEN + "/";
            if (isLoopback && "GET".equals(method) && path.startsWith(docPrefix)) {
                byte[] documentBytes = FirefoxPage.documents.get(path);
                sendResponse(out, documentBytes == null ? 404 : 200, "text/html; charset=utf-8", documentBytes == null ? new byte[0] : documentBytes);
                return;
            }
            String localPrefix = "/obs-local/" + LOCAL_TOKEN + "/";
            if (isLoopback && "GET".equals(method) && path.startsWith(localPrefix)) {
                serveLocalBrowserFile(path.substring(localPrefix.length()), out);
                return;
            }
            if (isLoopback && path.startsWith("/vtuber/")) {
                serveVtuberAsset(path.substring(8), out);
                return;
            }
            String modelPrefix = "/vtuber-file/" + LOCAL_TOKEN + "/";
            if (isLoopback && "GET".equals(method) && path.startsWith(modelPrefix)) {
                serveVtuberUserFile(path.substring(modelPrefix.length()), out);
                return;
            }

            if ("OPTIONS".equals(method)) {
                sendResponse(out, 204, "text/plain", new byte[0]);
                return;
            }

            if ("GET".equals(method) && !path.startsWith("/api/")) {
                if ("/".equals(path) || "/index.html".equals(path)) {
                    if (!serveWebRemoteAsset("index.html", out, false)) {
                        serveAsset("web-remote/legacy.html", "text/html; charset=utf-8", out);
                    }
                    return;
                }
                if ("/legacy".equals(path) || "/legacy.html".equals(path)) {
                    serveAsset("web-remote/legacy.html", "text/html; charset=utf-8", out);
                    return;
                }
                if ("/logo.png".equals(path) || "/favicon.ico".equals(path)) {
                    if (!serveWebRemoteAsset("favicon.png", out, true)) {
                        serveAsset("web-remote/logo.png", "image/png", out);
                    }
                    return;
                }
                String relAsset = path.startsWith("/") ? path.substring(1) : path;
                if (!relAsset.isEmpty() && serveWebRemoteAsset(relAsset, out, true)) {
                    return;
                }
            }

            String effectiveToken = authToken;
            if (effectiveToken == null || effectiveToken.isEmpty()) {
                String qTok = extractQueryParam(query, "token");
                if (!qTok.isEmpty()) {
                    try { effectiveToken = URLDecoder.decode(qTok, "UTF-8"); }
                    catch (Throwable ignored) { effectiveToken = qTok; }
                }
            }

            if (!tokenMatches(sToken, effectiveToken)) {
                sendResponse(out, 401, "application/json; charset=utf-8",
                    "{\"error\":\"Token inválido\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if (("/api/program.jpg".equals(path) || "/api/frame/program".equals(path)) && "GET".equals(method)) {
                String quality = extractQueryParam(query, "quality");
                byte[] jpg = captureProgramJpeg(quality);
                if (jpg != null && jpg.length > 0) {
                    sendResponse(out, 200, "image/jpeg", jpg);
                } else {
                    sendResponse(out, 204, "text/plain", new byte[0]);
                }
                return;
            }

            if ("/api/state".equals(path) && "GET".equals(method)) {
                String json = NativeBridge.remoteGetState();
                if (json == null || json.isEmpty()) json = "{}";
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/audio-levels".equals(path) && "GET".equals(method)) {
                String json = "{}";
                try {
                    String raw = NativeBridge.flutterGetAudioLevels();
                    if (raw != null && !raw.isEmpty()) json = raw;
                } catch (Throwable ignored) {}
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/action".equals(path) && "POST".equals(method)) {
                String res = NativeBridge.remoteExecuteAction(body);
                if (res == null || res.isEmpty()) res = "{\"ok\":false}";
                sendResponse(out, 200, "application/json; charset=utf-8", res.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/scene-source".equals(path) && "POST".equals(method)) {
                String res = "{\"ok\":false}";
                try {
                    String r = NativeBridge.flutterSceneSourceAction(body);
                    if (r != null && !r.isEmpty()) res = r;
                } catch (Throwable ignored) {}
                sendResponse(out, 200, "application/json; charset=utf-8", res.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/multistream".equals(path) && "GET".equals(method)) {
                String json = "{}";
                try {
                    String r = NativeBridge.flutterGetMultistream();
                    if (r != null && !r.isEmpty()) json = r;
                } catch (Throwable ignored) {}
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/multistream".equals(path) && "POST".equals(method)) {
                String res = "{\"ok\":false}";
                try {
                    String r = NativeBridge.flutterMultistreamAction(body);
                    if (r != null && !r.isEmpty()) res = r;
                } catch (Throwable ignored) {}
                sendResponse(out, 200, "application/json; charset=utf-8", res.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/vtuber".equals(path) && "POST".equals(method)) {
                String res = handleVtuberRemoteAction(body);
                sendResponse(out, 200, "application/json; charset=utf-8", res.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/graphics".equals(path) && "GET".equals(method)) {
                String json = LiveGraphicsManager.buildStateJsonObject(sAppCtx).toString();
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/graphics".equals(path) && "POST".equals(method)) {
                if (!isLoopback && body != null && body.contains("\"bb_import\"")) {
                    sendResponse(out, 403, "application/json; charset=utf-8",
                        "{\"ok\":false,\"message\":\"bb_import solo permitido localmente\"}".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String res = LiveGraphicsManager.executeActionJson(sAppCtx, body);
                sendResponse(out, 200, "application/json; charset=utf-8", res.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/bible/books".equals(path) && "GET".equals(method)) {
                sendResponse(out, 200, "application/json; charset=utf-8",
                    LiveGraphicsManager.getBibleBooksJson().getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/bible/chapters".equals(path) && "GET".equals(method)) {
                int book = parseIntSafe(extractQueryParam(query, "book"), 0);
                int count = Math.max(1, BibleDatabase.getChapterCount(sAppCtx, book));
                String json = "{\"book\":" + book + ",\"chapters\":" + count + "}";
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/bible/verses".equals(path) && "GET".equals(method)) {
                int book = parseIntSafe(extractQueryParam(query, "book"), 0);
                int chapter = Math.max(1, parseIntSafe(extractQueryParam(query, "chapter"), 1));
                String json = buildBibleChapterVersesJson(book, chapter);
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/api/bible/search".equals(path) && "GET".equals(method)) {
                String q = URLDecoder.decode(extractQueryParam(query, "q").replace("+", "%20"), "UTF-8");
                sendResponse(out, 200, "application/json; charset=utf-8",
                    LiveGraphicsManager.searchBibleJson(sAppCtx, q).getBytes(StandardCharsets.UTF_8));
                return;
            }

            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.d(TAG, "Client handler ended: " + t.getMessage());
        } finally {
            sActiveClients.remove(sock);
        }
    }

    private static void serveVtuberAsset(String relPath, OutputStream out) throws IOException {
        if (sAppCtx == null || relPath.contains("..")) {
            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (serveAsset("vtuber/" + relPath, guessMime(relPath), out)) return;
        File customFile = "live2dcubismcore.min.js".equals(relPath) ? vtuberFile(relPath) : null;
        if (customFile != null && customFile.isFile()) {
            sendFileResponse(out, customFile);
            return;
        }
        sendResponse(out, 404, "text/plain", "Asset Not Found".getBytes(StandardCharsets.UTF_8));
    }

    private static boolean serveAsset(String path, String contentType, OutputStream out)
        throws IOException {
        InputStream asset;
        try {
            asset = sAppCtx.getAssets().open(path);
        } catch (IOException missing) {
            if (path.startsWith("web-remote/")) {
                sendResponse(out, 404, "text/plain", new byte[0]);
            }
            return false;
        }
        try (InputStream in = asset; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            sendResponse(out, 200, contentType, bytes.toByteArray());
            return true;
        }
    }

    private static final java.util.Map<String, File> registeredModels = new java.util.LinkedHashMap<>();

    static synchronized String registerVtuberModel(File model) {
        String name = model.getName().toLowerCase(Locale.ROOT);
        if (!model.isFile() || !(name.endsWith(".vrm") || name.endsWith(".glb") ||
                name.endsWith(".vrma") || name.endsWith(".inp") || name.endsWith(".inx") ||
                name.endsWith(".model3.json"))) return "";
        String key = generateToken();
        if (registeredModels.size() >= 256) {
            registeredModels.remove(registeredModels.keySet().iterator().next());
        }
        registeredModels.put(key, model);
        return getLocalLoopbackBase() + "/vtuber-file/" + LOCAL_TOKEN + "/registered/" + key + "/" + android.net.Uri.encode(model.getName());
    }

    private static synchronized File registeredModelFile(String path) throws IOException {
        String[] parts = path.split("/", 3);
        if (parts.length != 3) return null;
        File model = registeredModels.get(parts[1]);
        if (model == null) return null;
        if (parts[2].equals(model.getName())) return model;
        if (!model.getName().toLowerCase(Locale.ROOT).endsWith(".model3.json")) return null;
        String name = parts[2].toLowerCase(Locale.ROOT);
        if (!(name.endsWith(".png") || name.endsWith(".webp") || name.endsWith(".jpg") || name.endsWith(".jpeg") ||
              name.endsWith(".moc3") || name.endsWith(".motion3.json") ||
              name.endsWith(".exp3.json") || name.endsWith(".physics3.json") ||
              name.endsWith(".pose3.json") || name.endsWith(".cdi3.json") ||
              name.endsWith(".userdata3.json"))) return null;
        File parent = model.getParentFile();
        File file = new File(parent, parts[2]).getCanonicalFile();
        return file.getPath().startsWith(parent.getPath() + File.separator) ? file : null;
    }

    private static void serveVtuberUserFile(String encodedPath, OutputStream out) throws IOException {
        if (sAppCtx == null) {
            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String path = URLDecoder.decode(encodedPath.replace("+", "%2B"), "UTF-8");
        File f = path.startsWith("registered/") ? registeredModelFile(path) : vtuberFile(path);
        if (f == null || !f.isFile() || !f.canRead()) {
            sendResponse(out, 404, "text/plain", "File Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        sendFileResponse(out, f);
    }

    private static File vtuberFile(String relative) throws IOException {
        File root = new File(sAppCtx.getFilesDir(), "obs-studio/vtuber").getCanonicalFile();
        File file = new File(root, relative).getCanonicalFile();
        return file.getPath().startsWith(root.getPath() + File.separator) ? file : null;
    }

    private static void serveLocalBrowserFile(String encodedRest, OutputStream out) throws IOException {
        if (encodedRest == null || encodedRest.isEmpty()) {
            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        int slash = encodedRest.indexOf('/');
        if (slash <= 0 || slash + 1 >= encodedRest.length()) {
            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String token = encodedRest.substring(0, slash);
        File root = FirefoxPage.localRoots.get(token);
        if (root == null || !root.isDirectory()) {
            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String rel;
        try {
            rel = URLDecoder.decode(encodedRest.substring(slash + 1).replace("+", "%2B"), "UTF-8");
        } catch (Throwable ignored) {
            sendResponse(out, 400, "text/plain", "Bad Path".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (rel.isEmpty() || rel.indexOf('\0') >= 0 || rel.contains("..") || rel.contains("\\") || rel.startsWith("/")) {
            sendResponse(out, 403, "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        File canonicalRoot = root.getCanonicalFile();
        File target = new File(canonicalRoot, rel).getCanonicalFile();
        String rootPrefix = canonicalRoot.getPath();
        if (!rootPrefix.endsWith(File.separator)) rootPrefix = rootPrefix + File.separator;
        if (!target.getPath().startsWith(rootPrefix) || !target.isFile() || !target.canRead()
                || target.length() > 32L * 1024L * 1024L) {
            sendResponse(out, 404, "text/plain", "File Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        sendFileResponse(out, target);
    }

    private static boolean isAllowedHostHeader(String hostHeader) {
        String h = hostHeader;
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            if (end > 1) h = h.substring(1, end);
        } else {
            int colon = h.lastIndexOf(':');
            if (colon > 0) h = h.substring(0, colon);
        }
        if ("127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h)) return true;
        // Allow direct IPv4 literals (LAN IPs) and block external DNS rebinding hostnames
        return IPV4_PATTERN.matcher(h).matches();
    }

    private static boolean isAllowedWsOrigin(String originHeader, String hostHeader) {
        if (originHeader == null || originHeader.isEmpty() || "null".equalsIgnoreCase(originHeader.trim())) {
            return false;
        }
        try {
            java.net.URI u = java.net.URI.create(originHeader.trim());
            String scheme = u.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            String origHost = u.getHost();
            if (origHost == null || origHost.isEmpty()) return false;
            int origPort = u.getPort();
            String origAuthority = origPort > 0
                ? (origHost.toLowerCase(Locale.US) + ":" + origPort)
                : origHost.toLowerCase(Locale.US);
            return origAuthority.equals(hostHeader) && isAllowedHostHeader(origAuthority);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void sendFileResponse(OutputStream out, File f) throws IOException {
        String mime = guessMime(f.getName());
        String hdr = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: " + mime + "\r\n"
            + "Content-Length: " + f.length() + "\r\n"
            + "X-Content-Type-Options: nosniff\r\n"
            + "X-Frame-Options: SAMEORIGIN\r\n"
            + "Cache-Control: no-cache\r\n"
            + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
        out.flush();
    }

    private static boolean serveWebRemoteAsset(String relPath, OutputStream out, boolean allowCache)
        throws IOException {
        if (sAppCtx == null || relPath == null || relPath.isEmpty()) return false;
        String clean = relPath;
        if (clean.contains("..") || clean.contains("\\") || clean.startsWith("/")) return false;
        try {
            clean = URLDecoder.decode(clean.replace("+", "%2B"), "UTF-8");
        } catch (Throwable ignored) {}
        if (clean.contains("..") || clean.contains("\\") || clean.startsWith("/")) return false;
        final String assetPath = "web-remote/" + clean;
        final boolean cacheable = allowCache
            && !clean.endsWith(".html")
            && !clean.equals("flutter_bootstrap.js")
            && !clean.equals("manifest.json");
        final String cacheHeader = cacheable ? "public, max-age=3600" : "no-cache";
        // Fast streaming path for uncompressed APK assets (zero 2x ByteArrayOutputStream RAM peak).
        try (android.content.res.AssetFileDescriptor afd = sAppCtx.getAssets().openFd(assetPath)) {
            long len = afd.getLength();
            if (len >= 0) {
                String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: " + guessMime(clean) + "\r\n"
                    + "Content-Length: " + len + "\r\n"
                    + "X-Content-Type-Options: nosniff\r\n"
                    + "X-Frame-Options: SAMEORIGIN\r\n"
                    + "Cache-Control: " + cacheHeader + "\r\n"
                    + "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                try (InputStream in = afd.createInputStream()) {
                    byte[] buf = new byte[32768];
                    long rem = len;
                    while (rem > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, rem));
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        rem -= n;
                    }
                }
                out.flush();
                return true;
            }
        } catch (IOException ignored) {
            // Asset is compressed inside APK; fall back to streaming open().
        }
        InputStream asset;
        try {
            asset = sAppCtx.getAssets().open(assetPath);
        } catch (IOException missing) {
            return false;
        }
        try (InputStream in = asset; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            byte[] payload = bytes.toByteArray();
            String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + guessMime(clean) + "\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "X-Frame-Options: SAMEORIGIN\r\n"
                + "Cache-Control: " + cacheHeader + "\r\n"
                + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            if (payload.length > 0) out.write(payload);
            out.flush();
            return true;
        }
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static String buildBibleChapterVersesJson(int book, int chapter) {
        org.json.JSONArray arr = new org.json.JSONArray();
        try {
            int count = BibleDatabase.getVerseCount(sAppCtx, book, chapter);
            for (int v = 1; v <= count; v++) {
                String text = BibleDatabase.getRangeText(sAppCtx, book, chapter, v, v);
                org.json.JSONObject item = new org.json.JSONObject();
                item.put("book", book);
                item.put("chapter", chapter);
                item.put("verse", v);
                item.put("ref", BibleDatabase.formatRef(book, chapter, v, v));
                item.put("text", text != null ? text : "");
                arr.put(item);
            }
        } catch (Throwable ignored) {}
        return arr.toString();
    }

    private static String handleVtuberRemoteAction(String body) {
        try {
            org.json.JSONObject req = new org.json.JSONObject(body != null && !body.isEmpty() ? body : "{}");
            String op = req.optString("action", "");
            if ("gesture".equals(op)) {
                String gesture = req.optString("gesture", "reset");
                int durationMs = Math.max(300, Math.min(15000, req.optInt("durationMs", 4500)));
                VtuberSourceManager.triggerQuickGesture(gesture, durationMs);
                return "{\"ok\":true}";
            }
            if ("expression".equals(op)) {
                String expr = req.optString("expression", "");
                boolean active = req.optBoolean("active", false);
                if (!expr.isEmpty()) {
                    VtuberSourceManager.triggerLive2dExpression(expr, active);
                    return "{\"ok\":true}";
                }
            }
            if ("framing".equals(op)) {
                String framing = req.optString("framing", "portrait");
                NativeBridge.setVtuberFraming(framing);
                return "{\"ok\":true}";
            }
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + t.getMessage() + "\"}";
        }
        return "{\"ok\":false,\"error\":\"Acción VTuber desconocida\"}";
    }

    private static String guessMime(String name) {
        String l = name.toLowerCase(Locale.US);
        if (l.endsWith(".html") || l.endsWith(".htm")) return "text/html; charset=utf-8";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (l.endsWith(".json") || l.endsWith(".model3.json") || l.endsWith(".physics3.json")) return "application/json; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".ico")) return "image/x-icon";
        if (l.endsWith(".ttf")) return "font/ttf";
        if (l.endsWith(".otf")) return "font/otf";
        if (l.endsWith(".woff")) return "font/woff";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                return pair.substring(eq + 1);
            }
        }
        return "";
    }

    private static void sendResponse(OutputStream out, int code, String contentType, byte[] body) throws IOException {
        String status = code == 200 ? "OK" : code == 204 ? "No Content" : code == 401 ? "Unauthorized" : code == 403 ? "Forbidden" : "Not Found";
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "X-Content-Type-Options: nosniff\r\n"
            + "X-Frame-Options: SAMEORIGIN\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static long sLastProgJpgMs;
    private static byte[] sLastProgJpg;
    private static Bitmap sProgramBitmap;
    private static final Object sProgJpgLock = new Object();

    private static byte[] captureProgramJpeg(String qualityMode) {
        final int jpegQ;
        final long minIntervalMs;
        if ("high".equalsIgnoreCase(qualityMode)) {
            jpegQ = 84;
            minIntervalMs = 90L;
        } else if ("low".equalsIgnoreCase(qualityMode)) {
            jpegQ = 55;
            minIntervalMs = 220L;
        } else {
            jpegQ = 72;
            minIntervalMs = 140L;
        }
        synchronized (sProgJpgLock) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (sLastProgJpg != null && (now - sLastProgJpgMs) < minIntervalMs) return sLastProgJpg;
            try {
                int[] dims = new int[2];
                byte[] rgba = NativeBridge.captureProgramRgba(dims);
                int w = dims[0], h = dims[1];
                if (rgba == null || w <= 0 || h <= 0 || rgba.length < 4L * w * h) return null;
                if (sProgramBitmap == null || sProgramBitmap.getWidth() != w || sProgramBitmap.getHeight() != h) {
                    if (sProgramBitmap != null) sProgramBitmap.recycle();
                    sProgramBitmap = null;
                    sProgramBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                }
                sProgramBitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(rgba, 0, w * h * 4));
                ByteArrayOutputStream out = new ByteArrayOutputStream(24576);
                if (!sProgramBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQ, out)) return null;
                sLastProgJpg = out.toByteArray();
                sLastProgJpgMs = now;
                return sLastProgJpg;
            } catch (Exception e) {
                return null;
            }
        }
    }


    private WebRemoteServer() {}
}
