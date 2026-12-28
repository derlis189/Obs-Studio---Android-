// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Full OBS WebSocket v5 (RPC v1) RFC 6455 client that turns Android OBS Studio (Flutter, Compose,
 * and Qt) into a unified remote mirror of a desktop PC running OBS Studio:
 * PC scenes, sources, transforms, live VU audio mixer, Studio Mode, Program/Preview screenshots,
 * common + PC-plugin filters, dynamic source/filter properties, collections, profiles, and settings.
 */
public final class ObsPcRemoteClient {
    private static final String TAG = "ObsPcRemoteClient";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String PREFS_NAME = "obs_pc_remote_prefs";
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    // General..Transitions (2047) | High-volume InputVolumeMeters (1 << 16 = 65536)
    private static final int EVENT_SUBSCRIPTIONS = 2047 | (1 << 16);
    private static final ObsPcRemoteClient INSTANCE = new ObsPcRemoteClient();

    private static final Map<String, String[]> KNOWN_FILTERS = new LinkedHashMap<>();
    private static final Set<String> BUILTIN_COMMON_FILTERS = new HashSet<>();
    private static final Map<String, Object[]> KNOWN_INPUTS = new LinkedHashMap<>();

    static {
        // Common video filters (present in OBS Desktop and OBS Android libobs)
        registerKnownFilter("color_filter_v2", "Corrección de color", "video", true);
        registerKnownFilter("chroma_key_filter_v2", "Clave cromática (Chroma Key)", "video", true);
        registerKnownFilter("color_key_filter_v2", "Clave de color (Color Key)", "video", true);
        registerKnownFilter("luma_key_filter", "Clave de luminancia (Luma Key)", "video", true);
        registerKnownFilter("sharpness_filter_v2", "Enfocar / Nitidez", "video", true);
        registerKnownFilter("crop_filter", "Recortar / Acolchar", "video", true);
        registerKnownFilter("scale_filter", "Escalado / Relación de aspecto", "video", true);
        registerKnownFilter("scroll_filter", "Desplazamiento (Scroll)", "video", true);
        registerKnownFilter("mask_filter", "Imagen máscara / Mezcla", "video", true);
        registerKnownFilter("clut_filter", "Aplicar LUT", "video", true);
        registerKnownFilter("hdr_tonemap_filter", "Mapeo de tonos HDR (Override)", "video", true);
        registerKnownFilter("gpu_delay", "Retardo de renderizado", "video", true);
        registerKnownFilter("async_delay_filter", "Retardo de video (asíncrono)", "video", true);
        // Common audio filters
        registerKnownFilter("gain_filter", "Ganancia de audio", "audio", true);
        registerKnownFilter("noise_suppress_filter_v2", "Eliminación de ruido", "audio", true);
        registerKnownFilter("noise_gate_filter", "Puerta antirruidos", "audio", true);
        registerKnownFilter("compressor_filter", "Compresor", "audio", true);
        registerKnownFilter("limiter_filter", "Limitador", "audio", true);
        registerKnownFilter("expander_filter", "Expansor", "audio", true);
        registerKnownFilter("eq_3band_filter", "Ecualizador 3 bandas", "audio", true);
        registerKnownFilter("invert_polarity_filter", "Invertir polaridad", "audio", true);
        registerKnownFilter("upward_compressor_filter", "Compresor ascendente", "audio", true);
        // Common OBS Android / PC plugin filters
        registerKnownFilter("advanced_masks_filter", "Máscaras avanzadas", "video", true);
        registerKnownFilter("stroke_glow_shadow_filter", "Borde / Brillo / Sombra", "video", true);
        registerKnownFilter("composite_blur_filter", "Desenfoque compuesto", "video", true);
        // Desktop-only well-known filters
        registerKnownFilter("vst_filter", "Plugin VST 2.x", "audio", false);
        registerKnownFilter("nv_greenscreen_filter", "NVIDIA Broadcast Fondo", "video", false);
        registerKnownFilter("nv_noise_suppress_filter", "NVIDIA Broadcast Audio", "audio", false);
        registerKnownFilter("move_source_filter", "Move Source", "video", false);
        registerKnownFilter("move_value_filter", "Move Value", "video", false);
        registerKnownFilter("shader_filter", "User-defined Shader", "video", false);

        // Well-known PC input kinds
        registerKnownInput("dshow_input", "Dispositivo de captura de video", true, true);
        registerKnownInput("game_capture", "Captura de juego", true, false);
        registerKnownInput("window_capture", "Captura de ventana", true, false);
        registerKnownInput("monitor_capture", "Captura de pantalla", true, false);
        registerKnownInput("display_capture", "Captura de pantalla", true, false);
        registerKnownInput("screen_capture", "Captura de pantalla", true, false);
        registerKnownInput("browser_source", "Navegador", true, true);
        registerKnownInput("image_source", "Imagen", true, false);
        registerKnownInput("slideshow", "Galería de imágenes", true, false);
        registerKnownInput("slideshow_v2", "Galería de imágenes", true, false);
        registerKnownInput("ffmpeg_source", "Fuente multimedia", true, true);
        registerKnownInput("vlc_source", "Fuente de video VLC", true, true);
        registerKnownInput("color_source_v3", "Origen de color", true, false);
        registerKnownInput("color_source", "Origen de color", true, false);
        registerKnownInput("text_gdiplus_v3", "Texto (GDI+)", true, false);
        registerKnownInput("text_gdiplus_v2", "Texto (GDI+)", true, false);
        registerKnownInput("text_ft2_source_v2", "Texto (FreeType 2)", true, false);
        registerKnownInput("wasapi_input_capture", "Captura de entrada de audio", false, true);
        registerKnownInput("wasapi_output_capture", "Captura de salida de audio", false, true);
        registerKnownInput("wasapi_process_output_capture", "Captura de audio de aplicación", false, true);
        registerKnownInput("coreaudio_input_capture", "Captura de entrada de audio", false, true);
        registerKnownInput("coreaudio_output_capture", "Captura de salida de audio", false, true);
        registerKnownInput("pulse_input_capture", "Captura de entrada de audio", false, true);
        registerKnownInput("pulse_output_capture", "Captura de salida de audio", false, true);
        registerKnownInput("ndi_source", "Fuente NDI", true, true);
    }

    private static void registerKnownFilter(String id, String label, String category, boolean common) {
        KNOWN_FILTERS.put(id, new String[]{label, category});
        if (common) BUILTIN_COMMON_FILTERS.add(id);
    }

    private static void registerKnownInput(String id, String label, boolean video, boolean audio) {
        KNOWN_INPUTS.put(id, new Object[]{label, video, audio});
    }

    public static ObsPcRemoteClient get() {
        return INSTANCE;
    }

    public static Set<String> parseLocalFilterIds(String catalogJson) {
        Set<String> out = new HashSet<>();
        if (catalogJson == null || catalogJson.isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(catalogJson);
            JSONArray filters = root.optJSONArray("filters");
            if (filters != null) {
                for (int i = 0; i < filters.length(); ++i) {
                    JSONObject f = filters.optJSONObject(i);
                    if (f != null) {
                        String id = f.optString("id", "");
                        if (!id.isEmpty()) out.add(id);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static final class ClipboardFilter {
        final String kind;
        final String name;
        final JSONObject settings;
        final boolean enabled;

        ClipboardFilter(String kind, String name, JSONObject settings, boolean enabled) {
            this.kind = kind;
            this.name = name;
            this.settings = settings;
            this.enabled = enabled;
        }
    }

    private final Object connLock = new Object();
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private final AtomicInteger reqSeq = new AtomicInteger(1);
    private final AtomicLong eventSeq = new AtomicLong(0);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<byte[]>> pendingShot = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, double[]> liveAudioLevels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> defaultFilterSettingsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> defaultInputSettingsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> cachedTransforms = new ConcurrentHashMap<>();
    private volatile long lastTransformWriteMs = 0L;

    private volatile Socket socket;
    private volatile OutputStream outStream;
    private volatile Thread readerThread;
    private volatile String host = "";
    private volatile int port = 4455;
    private volatile boolean useTls = false;
    private volatile String obsVersion = "";
    private volatile String obsWsVersion = "";
    private volatile String lastError = "";
    private volatile List<String> cachedPcFilterKinds = null;
    private volatile List<String> cachedPcInputKinds = null;
    private volatile ClipboardFilter filterClipboard = null;

    // Cached studio navigation context for local-compatible actions that omit sceneName
    private volatile boolean lastStudioMode = false;
    private volatile String lastProgramScene = "";
    private volatile String lastPreviewScene = "";
    private volatile String lastTargetScene = "";
    private volatile int lastBaseW = 1920;
    private volatile int lastBaseH = 1080;

    public ObsPcRemoteClient() {}

    public boolean isConnected() {
        return connected.get();
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getObsVersion() {
        return obsVersion;
    }

    public String getStatusJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("connected", connected.get());
            j.put("host", host);
            j.put("port", port);
            j.put("useTls", useTls);
            j.put("obsVersion", obsVersion);
            j.put("obsWebSocketVersion", obsWsVersion);
            j.put("error", lastError);
            j.put("eventSeq", eventSeq.get());
        } catch (Throwable ignored) {}
        return j.toString();
    }

    public static String loadSavedConfigJson(Context ctx) {
        JSONObject j = new JSONObject();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            j.put("host", sp.getString("host", ""));
            j.put("port", sp.getInt("port", 4455));
            j.put("password", SecretStore.decrypt(sp.getString("password", "")));
            j.put("recent", new JSONArray(sp.getString("recent", "[]")));
        } catch (Throwable t) {
            try {
                j.put("host", "");
                j.put("port", 4455);
                j.put("password", "");
                j.put("recent", new JSONArray());
            } catch (Throwable ignored) {}
        }
        return j.toString();
    }

    public static void saveConfig(Context ctx, String host, int port, String password) {
        if (ctx == null || host == null || host.trim().isEmpty()) return;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String cleanHost = host.trim();
            JSONArray prev = new JSONArray(sp.getString("recent", "[]"));
            JSONArray next = new JSONArray();
            String entry = cleanHost + ":" + port;
            next.put(entry);
            for (int i = 0; i < prev.length() && next.length() < 6; ++i) {
                String v = prev.optString(i, "");
                if (!v.isEmpty() && !v.equalsIgnoreCase(entry)) next.put(v);
            }
            sp.edit()
                .putString("host", cleanHost)
                .putInt("port", port)
                .putString("password", SecretStore.encrypt(password != null ? password : ""))
                .putString("recent", next.toString())
                .apply();
        } catch (Throwable ignored) {}
    }

    public String connect(String rawHost, int rawPort, String password) {
        synchronized (connLock) {
            disconnectLocked();
            lastError = "";
            String h = rawHost != null ? rawHost.trim() : "";
            int p = rawPort > 0 && rawPort <= 65535 ? rawPort : 4455;
            boolean tls = false;

            if (h.toLowerCase(Locale.US).startsWith("wss://")) {
                tls = true;
                h = h.substring(6);
            } else if (h.toLowerCase(Locale.US).startsWith("ws://")) {
                h = h.substring(5);
            }
            int slash = h.indexOf('/');
            if (slash >= 0) h = h.substring(0, slash);
            int colon = h.lastIndexOf(':');
            if (colon > 0 && !h.contains("]")) {
                try {
                    p = Integer.parseInt(h.substring(colon + 1));
                    h = h.substring(0, colon);
                } catch (NumberFormatException ignored) {}
            }
            if (h.isEmpty()) {
                lastError = "Ingresá la dirección IP del PC (ej. 192.168.1.50).";
                return errorResult(lastError);
            }

            this.host = h;
            this.port = p;
            this.useTls = tls;
            this.obsVersion = "";
            this.obsWsVersion = "";
            this.cachedPcFilterKinds = null;
            this.cachedPcInputKinds = null;
            this.defaultFilterSettingsCache.clear();
            this.defaultInputSettingsCache.clear();
            this.liveAudioLevels.clear();

            Socket s = null;
            try {
                if (tls) {
                    SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
                    SSLParameters sslParams = ssl.getSSLParameters();
                    sslParams.setEndpointIdentificationAlgorithm("HTTPS");
                    ssl.setSSLParameters(sslParams);
                    s = ssl;
                } else {
                    s = new Socket();
                }
                s.setTcpNoDelay(true);
                try { s.setReceiveBufferSize(512 * 1024); } catch (Throwable ignored) {}
                s.connect(new InetSocketAddress(h, p), 5000);
                s.setSoTimeout(5000);
                if (tls) {
                    SSLSocket ssl = (SSLSocket) s;
                    ssl.startHandshake();
                    if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(h, ssl.getSession())) {
                        throw new IOException("Certificado TLS no coincide con el host: " + h);
                    }
                }

                InputStream in = new BufferedInputStream(s.getInputStream(), 262144);
                OutputStream out = s.getOutputStream();

                // RFC 6455 HTTP Upgrade handshake
                byte[] nonce = new byte[16];
                rng.nextBytes(nonce);
                String wsKey = Base64.encodeToString(nonce, Base64.NO_WRAP);
                String req = "GET / HTTP/1.1\r\n"
                    + "Host: " + h + ":" + p + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: obswebsocket.json\r\n"
                    + "\r\n";
                out.write(req.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String headerBlock = readHttpHeaders(in);
                if (headerBlock == null || !headerBlock.startsWith("HTTP/1.1 101")) {
                    throw new IOException("El servidor no aceptó WebSocket (respuesta: "
                        + (headerBlock == null ? "vacía" : headerBlock.split("\r\n")[0]) + ")");
                }
                String expectedAccept = computeWsAccept(wsKey);
                if (!headerBlock.contains(expectedAccept)) {
                    throw new IOException("Sec-WebSocket-Accept inválido");
                }

                // Read Op 0 Hello
                Rfc6455Transport.WsFrame helloFrame = readMessage(in);
                if (helloFrame == null || helloFrame.opcode != 0x1) {
                    throw new IOException("No se recibió saludo Hello de OBS WebSocket v5");
                }
                JSONObject hello = new JSONObject(new String(helloFrame.payload, StandardCharsets.UTF_8));
                if (hello.optInt("op", -1) != 0) {
                    throw new IOException("Protocolo inesperado (op=" + hello.optInt("op", -1) + "). Requiere OBS 28+ con WebSocket v5.");
                }
                JSONObject hd = hello.optJSONObject("d");
                if (hd == null) hd = new JSONObject();
                this.obsWsVersion = hd.optString("obsWebSocketVersion", "5.x");

                JSONObject identifyD = new JSONObject();
                identifyD.put("rpcVersion", 1);
                identifyD.put("eventSubscriptions", EVENT_SUBSCRIPTIONS);
                JSONObject authObj = hd.optJSONObject("authentication");
                if (authObj != null) {
                    String challenge = authObj.optString("challenge", "");
                    String salt = authObj.optString("salt", "");
                    String pwd = password != null ? password : "";
                    if (pwd.isEmpty()) {
                        throw new IOException("El OBS de tu PC requiere contraseña WebSocket.");
                    }
                    identifyD.put("authentication", computeObsAuth(pwd, salt, challenge));
                }
                JSONObject identify = new JSONObject();
                identify.put("op", 1);
                identify.put("d", identifyD);
                sendClientFrame(out, 0x1, identify.toString().getBytes(StandardCharsets.UTF_8));

                // Wait for Op 2 Identified
                Rfc6455Transport.WsFrame idFrame = readMessage(in);
                if (idFrame == null) {
                    throw new IOException("OBS cerró la conexión durante la autenticación.");
                }
                if (idFrame.opcode == 0x8) {
                    int closeCode = parseCloseCode(idFrame.payload);
                    if (closeCode == 4009) {
                        throw new IOException("Contraseña incorrecta del servidor WebSocket de OBS en el PC.");
                    }
                    throw new IOException("OBS rechazó la conexión (código " + closeCode + ").");
                }
                if (idFrame.opcode != 0x1) {
                    throw new IOException("Respuesta inesperada tras Identify.");
                }
                JSONObject idMsg = new JSONObject(new String(idFrame.payload, StandardCharsets.UTF_8));
                if (idMsg.optInt("op", -1) != 2) {
                    throw new IOException("Autenticación fallida (op=" + idMsg.optInt("op", -1) + ").");
                }

                s.setSoTimeout(15000);
                this.socket = s;
                this.outStream = out;
                this.connected.set(true);

                final Socket activeSock = s;
                final InputStream activeIn = in;
                Thread t = new Thread(() -> readerLoop(activeSock, activeIn), "OBS-PcRemoteReader");
                t.setDaemon(true);
                this.readerThread = t;
                t.start();

                try {
                    JSONObject ver = callRequest("GetVersion", null, 4000);
                    if (ver != null) {
                        this.obsVersion = ver.optString("obsVersion", "");
                        if (ver.has("obsWebSocketVersion")) {
                            this.obsWsVersion = ver.optString("obsWebSocketVersion", this.obsWsVersion);
                        }
                    }
                } catch (Throwable ignored) {}

                JSONObject ok = new JSONObject(getStatusJson());
                ok.put("ok", true);
                return ok.toString();
            } catch (Throwable t) {
                if (s != null) {
                    try { s.close(); } catch (Throwable ignored) {}
                }
                disconnectLocked();
                String msg = t.getMessage();
                if (msg == null || msg.isEmpty()) msg = t.getClass().getSimpleName();
                if (msg.contains("ECONNREFUSED") || msg.contains("failed to connect") || msg.contains("timed out")) {
                    msg = "No se pudo conectar a " + h + ":" + p
                        + ". Activá en OBS de PC: Herramientas → Ajustes del servidor WebSocket (puerto " + p + ").";
                }
                lastError = msg;
                return errorResult(msg);
            }
        }
    }

    public String disconnect() {
        synchronized (connLock) {
            disconnectLocked();
        }
        return getStatusJson();
    }

    private void disconnectLocked() {
        connected.set(false);
        Socket s = this.socket;
        this.socket = null;
        this.outStream = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        for (Map.Entry<String, CompletableFuture<JSONObject>> e : pending.entrySet()) {
            e.getValue().completeExceptionally(new IOException("Desconectado de OBS PC"));
        }
        pending.clear();
        for (Map.Entry<String, CompletableFuture<byte[]>> e : pendingShot.entrySet()) {
            e.getValue().complete(null);
        }
        pendingShot.clear();
        this.cachedPcFilterKinds = null;
        this.cachedPcInputKinds = null;
        this.defaultFilterSettingsCache.clear();
        this.defaultInputSettingsCache.clear();
        this.cachedTransforms.clear();
        this.liveAudioLevels.clear();
        this.lastStudioMode = false;
        this.lastProgramScene = "";
        this.lastPreviewScene = "";
        this.lastTargetScene = "";
    }

    private void readerLoop(Socket activeSock, InputStream in) {
        try {
            while (connected.get() && !activeSock.isClosed()) {
                Rfc6455Transport.WsFrame frame;
                try {
                    frame = readMessage(in);
                } catch (java.net.SocketTimeoutException timeout) {
                    try {
                        sendClientFrameLocked(0x9, new byte[]{0x4F, 0x42, 0x53});
                    } catch (IOException ioe) {
                        break;
                    }
                    continue;
                }
                if (frame == null) break;
                if (frame.opcode == 0x8) {
                    int code = parseCloseCode(frame.payload);
                    if (code > 0 && code != 1000) lastError = "Conexión cerrada por OBS PC (código " + code + ")";
                    break;
                }
                if (frame.opcode == 0x9) {
                    try { sendClientFrameLocked(0xA, frame.payload); } catch (IOException ignored) {}
                    continue;
                }
                if (frame.opcode == 0xA) continue;
                if (frame.opcode != 0x1) continue;

                // Zero-GC Rust fast path for GetSourceScreenshot: avoid new String + JSONObject + substring + Java Base64!
                if (!pendingShot.isEmpty() && frame.payload.length > 64) {
                    String shotReqId = peekShotRequestId(frame.payload);
                    if (shotReqId != null) {
                        CompletableFuture<byte[]> shotFut = pendingShot.remove(shotReqId);
                        if (shotFut != null) {
                            byte[] jpeg = null;
                            try {
                                jpeg = NativeBridge.rustExtractJsonImageB64(frame.payload);
                            } catch (UnsatisfiedLinkError ignored) {}
                            if (jpeg != null) {
                                shotFut.complete(jpeg);
                                continue;
                            }
                            // Fallback if response had an error or no native lib
                            try {
                                JSONObject m = new JSONObject(new String(frame.payload, StandardCharsets.UTF_8));
                                JSONObject dd = m.optJSONObject("d");
                                JSONObject rd = dd != null ? dd.optJSONObject("responseData") : null;
                                String raw = rd != null ? rd.optString("imageData", "") : "";
                                int comma = raw.indexOf(',');
                                String b64 = (comma >= 0) ? raw.substring(comma + 1) : raw;
                                shotFut.complete(!b64.isEmpty() ? Base64.decode(b64, Base64.DEFAULT) : null);
                            } catch (Throwable ignored) {
                                shotFut.complete(null);
                            }
                            continue;
                        }
                    }
                }

                String text = new String(frame.payload, StandardCharsets.UTF_8);
                JSONObject msg = new JSONObject(text);
                int op = msg.optInt("op", -1);
                JSONObject d = msg.optJSONObject("d");
                if (d == null) continue;

                if (op == 7 || op == 9) {
                    String reqId = d.optString("requestId", "");
                    CompletableFuture<JSONObject> fut = pending.remove(reqId);
                    if (fut != null) fut.complete(d);
                } else if (op == 5) {
                    eventSeq.incrementAndGet();
                    handleEvent(d);
                }
            }
        } catch (Throwable t) {
            if (connected.get()) {
                lastError = "Se perdió la conexión con OBS PC: " + t.getMessage();
                Log.d(TAG, "Reader loop ended: " + t.getMessage());
            }
        } finally {
            synchronized (connLock) {
                if (this.socket == activeSock) {
                    disconnectLocked();
                }
            }
        }
    }

    private volatile boolean pcStateDirty = true;
    private volatile String cachedUnifiedStateJson = null;
    private volatile long cachedUnifiedStateAtMs = 0L;

    private void handleEvent(JSONObject d) {
        String eventType = d.optString("eventType", "");
        if (!"InputVolumeMeters".equals(eventType)) {
            pcStateDirty = true;
            return;
        }
        if ("InputVolumeMeters".equals(eventType)) {
            JSONObject ed = d.optJSONObject("eventData");
            if (ed == null) return;
            JSONArray inputs = ed.optJSONArray("inputs");
            if (inputs == null) return;
            for (int i = 0; i < inputs.length(); ++i) {
                JSONObject inp = inputs.optJSONObject(i);
                if (inp == null) continue;
                String name = inp.optString("inputName", "");
                if (name.isEmpty()) continue;
                JSONArray chs = inp.optJSONArray("inputLevelsMul");
                double[] slot = liveAudioLevels.computeIfAbsent(name, k -> new double[]{-60.0, -60.0, -60.0, -60.0});
                if (chs == null || chs.length() == 0) {
                    slot[0] = -60.0; slot[1] = -60.0; slot[2] = -60.0; slot[3] = -60.0;
                    continue;
                }
                double magL = -60.0, peakL = -60.0, magR = -60.0, peakR = -60.0;
                JSONArray c0 = chs.optJSONArray(0);
                if (c0 != null) {
                    magL = mulToDb(c0.optDouble(0, 0.0));
                    peakL = mulToDb(c0.length() > 1 ? c0.optDouble(1, 0.0) : c0.optDouble(0, 0.0));
                }
                if (chs.length() > 1) {
                    JSONArray c1 = chs.optJSONArray(1);
                    if (c1 != null) {
                        magR = mulToDb(c1.optDouble(0, 0.0));
                        peakR = mulToDb(c1.length() > 1 ? c1.optDouble(1, 0.0) : c1.optDouble(0, 0.0));
                    }
                } else {
                    magR = magL;
                    peakR = peakL;
                }
                slot[0] = magL; slot[1] = magR; slot[2] = peakL; slot[3] = peakR;
            }
        }
    }

    private static double mulToDb(double mul) {
        if (mul <= 0.001) return -60.0;
        double db = 20.0 * Math.log10(mul);
        if (Double.isNaN(db) || Double.isInfinite(db)) return -60.0;
        return Math.max(-60.0, Math.min(0.0, db));
    }

    private void sendClientFrameLocked(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            OutputStream out = this.outStream;
            if (out == null) throw new IOException("No conectado");
            sendClientFrame(out, opcode, payload);
        }
    }

    public JSONObject callRequest(String requestType, JSONObject requestData, long timeoutMs) throws Exception {
        if (!connected.get()) throw new IOException("No conectado a OBS PC");
        String reqId = "r" + reqSeq.getAndIncrement();
        JSONObject d = new JSONObject();
        d.put("requestType", requestType);
        d.put("requestId", reqId);
        if (requestData != null) d.put("requestData", requestData);
        JSONObject env = new JSONObject();
        env.put("op", 6);
        env.put("d", d);

        CompletableFuture<JSONObject> fut = new CompletableFuture<>();
        pending.put(reqId, fut);
        try {
            sendClientFrameLocked(0x1, env.toString().getBytes(StandardCharsets.UTF_8));
            JSONObject resp = fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            JSONObject st = resp.optJSONObject("requestStatus");
            if (st != null && !st.optBoolean("result", false)) {
                int code = st.optInt("code", 0);
                String comment = st.optString("comment", "Error OBS (" + code + ")");
                throw new IOException(requestType + ": " + comment + " [" + code + "]");
            }
            JSONObject rd = resp.optJSONObject("responseData");
            return rd != null ? rd : new JSONObject();
        } finally {
            pending.remove(reqId);
        }
    }

    private JSONArray callBatch(List<JSONObject> requests, long timeoutMs) throws Exception {
        if (!connected.get()) throw new IOException("No conectado a OBS PC");
        String reqId = "b" + reqSeq.getAndIncrement();
        JSONArray arr = new JSONArray();
        for (JSONObject r : requests) arr.put(r);
        JSONObject d = new JSONObject();
        d.put("requestId", reqId);
        d.put("haltOnFailure", false);
        d.put("requests", arr);
        JSONObject env = new JSONObject();
        env.put("op", 8);
        env.put("d", d);

        CompletableFuture<JSONObject> fut = new CompletableFuture<>();
        pending.put(reqId, fut);
        try {
            sendClientFrameLocked(0x1, env.toString().getBytes(StandardCharsets.UTF_8));
            JSONObject resp = fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            JSONArray results = resp.optJSONArray("results");
            return results != null ? results : new JSONArray();
        } finally {
            pending.remove(reqId);
        }
    }

    private static JSONObject batchReq(String type, JSONObject data) throws Exception {
        JSONObject r = new JSONObject();
        r.put("requestType", type);
        if (data != null) r.put("requestData", data);
        return r;
    }

    // -------------------------------------------------------------------------
    // 1. Unified Studio State + Audio Meters (100% compatible with local libobs)
    // -------------------------------------------------------------------------

    public String getAudioLevelsJson() {
        if (!connected.get()) return "{}";
        JSONObject out = new JSONObject();
        try {
            for (Map.Entry<String, double[]> e : liveAudioLevels.entrySet()) {
                double[] v = e.getValue();
                if (v == null || v.length < 4) continue;
                JSONArray a = new JSONArray();
                a.put(v[0]);
                a.put(v[1]);
                a.put(v[2]);
                a.put(v[3]);
                out.put(e.getKey(), a);
            }
        } catch (Throwable ignored) {}
        return out.toString();
    }

    /**
     * Returns the full studio state in the EXACT JSON contract of NativeBridge.flutterGetState()
     * so Flutter, Compose, and Qt can mirror PC OBS seamlessly inside their own native Studio UI.
     */
    public String getUnifiedStudioStateJson(Set<String> localFilterKinds) {
        long now = System.currentTimeMillis();
        String cached = cachedUnifiedStateJson;
        if (!pcStateDirty && cached != null && (now - cachedUnifiedStateAtMs) < 2500L) {
            return cached;
        }
        pcStateDirty = false;
        String fresh = buildStudioStateInternal("", localFilterKinds, false);
        if (connected.get() && fresh != null && !fresh.isEmpty()) {
            cachedUnifiedStateJson = fresh;
            cachedUnifiedStateAtMs = System.currentTimeMillis();
        }
        return fresh;
    }

    /** Backwards-compatible studio state API (also includes filterKinds array). */
    public String getStudioStateJson(String requestedScene, Set<String> localFilterKinds) {
        return buildStudioStateInternal(requestedScene, localFilterKinds, true);
    }

    private String buildStudioStateInternal(String requestedScene, Set<String> localFilterKinds, boolean includeFilterKinds) {
        if (!connected.get()) {
            return getStatusJson();
        }
        try {
            List<JSONObject> batch = new ArrayList<>();
            batch.add(batchReq("GetSceneList", null));               // 0
            batch.add(batchReq("GetStudioModeEnabled", null));       // 1
            batch.add(batchReq("GetStreamStatus", null));            // 2
            batch.add(batchReq("GetRecordStatus", null));            // 3
            batch.add(batchReq("GetStats", null));                   // 4
            batch.add(batchReq("GetInputList", null));               // 5
            batch.add(batchReq("GetVideoSettings", null));           // 6
            batch.add(batchReq("GetSceneCollectionList", null));     // 7
            batch.add(batchReq("GetReplayBufferStatus", null));      // 8
            batch.add(batchReq("GetStreamServiceSettings", null));   // 9

            JSONArray results = callBatch(batch, 6000);
            JSONObject sceneList = batchResponseData(results, 0);
            JSONObject studioModeObj = batchResponseData(results, 1);
            JSONObject streamStatus = batchResponseData(results, 2);
            JSONObject recordStatus = batchResponseData(results, 3);
            JSONObject stats = batchResponseData(results, 4);
            JSONObject inputList = batchResponseData(results, 5);
            JSONObject videoSettings = batchResponseData(results, 6);
            JSONObject collList = batchResponseData(results, 7);
            JSONObject replayStatus = batchResponseData(results, 8);
            JSONObject streamSvc = batchResponseData(results, 9);

            int baseW = videoSettings.optInt("baseWidth", lastBaseW > 0 ? lastBaseW : 1920);
            int baseH = videoSettings.optInt("baseHeight", lastBaseH > 0 ? lastBaseH : 1080);
            if (baseW > 0) lastBaseW = baseW;
            if (baseH > 0) lastBaseH = baseH;

            String programScene = sceneList.optString("currentProgramSceneName", "");
            boolean studioMode = studioModeObj.optBoolean("studioModeEnabled", false);
            String previewScene = studioMode ? sceneList.optString("currentPreviewSceneName", "") : "";
            if (previewScene == null || "null".equals(previewScene)) previewScene = "";
            if (!studioMode || previewScene.isEmpty()) previewScene = programScene;

            JSONArray rawScenes = sceneList.optJSONArray("scenes");
            JSONArray scenesOut = new JSONArray();
            List<String> sceneNames = new ArrayList<>();
            if (rawScenes != null) {
                for (int i = rawScenes.length() - 1; i >= 0; --i) {
                    JSONObject sc = rawScenes.optJSONObject(i);
                    if (sc == null) continue;
                    String nm = sc.optString("sceneName", "");
                    if (!nm.isEmpty()) {
                        scenesOut.put(nm);
                        sceneNames.add(nm);
                    }
                }
            }

            String targetScene = (requestedScene != null && !requestedScene.isEmpty() && sceneNames.contains(requestedScene))
                ? requestedScene
                : (studioMode && !previewScene.isEmpty() ? previewScene : programScene);

            lastStudioMode = studioMode;
            lastProgramScene = programScene;
            lastPreviewScene = previewScene;
            lastTargetScene = targetScene;

            // Second fast batch: scene items + full audio mixer state per input
            List<JSONObject> detailBatch = new ArrayList<>();
            int itemsBatchIdx = -1;
            if (!targetScene.isEmpty()) {
                itemsBatchIdx = detailBatch.size();
                detailBatch.add(batchReq("GetSceneItemList", new JSONObject().put("sceneName", targetScene)));
            }

            JSONArray rawInputs = inputList.optJSONArray("inputs");
            List<JSONObject> allInputs = new ArrayList<>();
            JSONArray allVideoSources = new JSONArray();
            if (rawInputs != null) {
                for (int i = 0; i < rawInputs.length(); ++i) {
                    JSONObject inp = rawInputs.optJSONObject(i);
                    if (inp == null) continue;
                    String nm = inp.optString("inputName", "");
                    if (nm.isEmpty()) continue;
                    allInputs.add(inp);
                    String kind = inp.optString("inputKind", "");
                    if (isInputVideoCapable(kind)) {
                        JSONObject vs = new JSONObject();
                        vs.put("name", nm);
                        vs.put("uuid", inp.optString("inputUuid", nm));
                        allVideoSources.put(vs);
                    }
                }
            }

            int audioStartIdx = detailBatch.size();
            final int AUDIO_STRIDE = 6;
            for (JSONObject inp : allInputs) {
                String nm = inp.optString("inputName", "");
                JSONObject ref = new JSONObject().put("inputName", nm);
                detailBatch.add(batchReq("GetInputMute", ref));
                detailBatch.add(batchReq("GetInputVolume", ref));
                detailBatch.add(batchReq("GetInputAudioBalance", ref));
                detailBatch.add(batchReq("GetInputAudioSyncOffset", ref));
                detailBatch.add(batchReq("GetInputAudioMonitorType", ref));
                detailBatch.add(batchReq("GetInputAudioTracks", ref));
            }

            JSONArray detailRes = detailBatch.isEmpty() ? new JSONArray() : callBatch(detailBatch, 6000);

            JSONArray sourcesOut = new JSONArray();
            if (itemsBatchIdx >= 0) {
                JSONObject itemsData = batchResponseData(detailRes, itemsBatchIdx);
                JSONArray rawItems = itemsData.optJSONArray("sceneItems");
                if (rawItems != null) {
                    // Unified mode returns libobs native bottom-to-top order (index length-1 = topmost visual layer)
                    // matching NativeBridge.flutterGetState() for Flutter, Compose, and Qt hit-testing & layer stacks.
                    int start = includeFilterKinds ? (rawItems.length() - 1) : 0;
                    int end = includeFilterKinds ? -1 : rawItems.length();
                    int step = includeFilterKinds ? -1 : 1;
                    for (int i = start; i != end; i += step) {
                        JSONObject item = rawItems.optJSONObject(i);
                        if (item == null) continue;
                        JSONObject sOut = new JSONObject();
                        sOut.put("id", item.optInt("sceneItemId", -1));
                        sOut.put("name", item.optString("sourceName", ""));
                        sOut.put("kind", item.optString("inputKind", item.optString("sourceType", "")));
                        sOut.put("visible", item.optBoolean("sceneItemEnabled", true));
                        sOut.put("locked", item.optBoolean("sceneItemLocked", false));
                        sOut.put("index", item.optInt("sceneItemIndex", i));
                        sOut.put("isGroup", item.optBoolean("isGroup", false));
                        JSONObject tr = item.optJSONObject("sceneItemTransform");
                        if (tr != null) {
                            if ((System.currentTimeMillis() - lastTransformWriteMs) > 650L) {
                                try {
                                    cachedTransforms.put(targetScene + "\u0000" + item.optInt("sceneItemId", -1),
                                        new JSONObject(tr.toString()));
                                } catch (Throwable ignored) {}
                            }
                            double posX = tr.optDouble("positionX", 0.0);
                            double posY = tr.optDouble("positionY", 0.0);
                            double w = tr.optDouble("width", 0.0);
                            double h = tr.optDouble("height", 0.0);
                            double boundsW = tr.optDouble("boundsWidth", 0.0);
                            double boundsH = tr.optDouble("boundsHeight", 0.0);
                            int boundsType = parseBoundsType(tr.optString("boundsType", "OBS_BOUNDS_NONE"));
                            double boxW = (boundsType != 0 && boundsW > 0.0) ? boundsW : w;
                            double boxH = (boundsType != 0 && boundsH > 0.0) ? boundsH : h;
                            int align = tr.optInt("alignment", 5); // OBS_ALIGN_TOP | OBS_ALIGN_LEFT = 5
                            int boundsAlign = tr.optInt("boundsAlignment", 0);
                            double boxX = posX;
                            double boxY = posY;
                            if ((align & 1) == 0 && (align & 2) == 0) boxX = posX - boxW * 0.5;
                            else if ((align & 2) != 0) boxX = posX - boxW;
                            if ((align & 4) == 0 && (align & 8) == 0) boxY = posY - boxH * 0.5;
                            else if ((align & 8) != 0) boxY = posY - boxH;

                            sOut.put("x", boxX);
                            sOut.put("y", boxY);
                            sOut.put("w", boxW);
                            sOut.put("h", boxH);
                            sOut.put("posX", posX);
                            sOut.put("posY", posY);
                            sOut.put("scaleX", tr.optDouble("scaleX", 1.0));
                            sOut.put("scaleY", tr.optDouble("scaleY", 1.0));
                            sOut.put("rot", tr.optDouble("rotation", 0.0));
                            sOut.put("alignment", align);
                            sOut.put("boundsType", boundsType);
                            sOut.put("boundsW", boundsW);
                            sOut.put("boundsH", boundsH);
                            sOut.put("boundsAlignment", boundsAlign);
                            sOut.put("cropLeft", tr.optInt("cropLeft", 0));
                            sOut.put("cropRight", tr.optInt("cropRight", 0));
                            sOut.put("cropTop", tr.optInt("cropTop", 0));
                            sOut.put("cropBottom", tr.optInt("cropBottom", 0));
                            sOut.put("srcW", (int) Math.round(tr.optDouble("sourceWidth", 0.0)));
                            sOut.put("srcH", (int) Math.round(tr.optDouble("sourceHeight", 0.0)));
                        }
                        sourcesOut.put(sOut);
                    }
                }
            }

            JSONArray audioOut = new JSONArray();
            for (int i = 0; i < allInputs.size(); ++i) {
                int base = audioStartIdx + i * AUDIO_STRIDE;
                if (!batchResponseOk(detailRes, base) || !batchResponseOk(detailRes, base + 1)) {
                    continue;
                }
                JSONObject muteData = batchResponseData(detailRes, base);
                JSONObject volData = batchResponseData(detailRes, base + 1);
                JSONObject balData = batchResponseOk(detailRes, base + 2) ? batchResponseData(detailRes, base + 2) : null;
                JSONObject syncData = batchResponseOk(detailRes, base + 3) ? batchResponseData(detailRes, base + 3) : null;
                JSONObject monData = batchResponseOk(detailRes, base + 4) ? batchResponseData(detailRes, base + 4) : null;
                JSONObject trkData = batchResponseOk(detailRes, base + 5) ? batchResponseData(detailRes, base + 5) : null;

                JSONObject ch = new JSONObject();
                ch.put("name", allInputs.get(i).optString("inputName", ""));
                ch.put("kind", allInputs.get(i).optString("inputKind", ""));
                ch.put("muted", muteData.optBoolean("inputMuted", false));
                double volMul = volData.optDouble("inputVolumeMul", 1.0);
                ch.put("volume", Math.max(0.0, Math.min(1.0, volMul)));
                ch.put("volumeDb", volData.optDouble("inputVolumeDb", 0.0));
                ch.put("balance", balData != null ? balData.optDouble("inputAudioBalance", 0.5) : 0.5);
                ch.put("syncOffsetMs", syncData != null ? syncData.optInt("inputAudioSyncOffset", 0) : 0);
                ch.put("monitoring", monData != null ? parseMonitorType(monData.optString("monitorType", "")) : 0);
                ch.put("audioMixers", trkData != null ? parseAudioTracksMask(trkData.optJSONObject("inputAudioTracks")) : 63);
                audioOut.put(ch);
            }

            JSONObject svcSettings = streamSvc.optJSONObject("streamServiceSettings");
            String svcServer = svcSettings != null ? svcSettings.optString("server", "") : "";
            String svcType = streamSvc.optString("streamServiceType", "rtmp_custom");
            String svcName = svcSettings != null ? svcSettings.optString("service", "") : "";

            int streamSec = parseOutputSeconds(streamStatus);
            int recSec = parseOutputSeconds(recordStatus);

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("connected", true);
            out.put("engineMode", "pc_remote");
            out.put("pcRemoteMode", true);
            out.put("pcRemoteHost", host);
            out.put("pcRemotePort", port);
            out.put("pcObsVersion", obsVersion);
            out.put("host", host);
            out.put("port", port);
            out.put("obsVersion", obsVersion);
            out.put("obsWebSocketVersion", obsWsVersion);
            out.put("studioMode", studioMode);
            out.put("activeScene", programScene);
            out.put("programScene", programScene);
            out.put("previewScene", previewScene);
            out.put("inspectedScene", targetScene);
            out.put("sceneCollection", collList.optString("currentSceneCollectionName", ""));
            out.put("streaming", streamStatus.optBoolean("outputActive", false));
            out.put("reconnecting", streamStatus.optBoolean("outputReconnecting", false));
            out.put("streamSec", streamSec);
            out.put("streamTimecode", streamStatus.optString("outputTimecode", ""));
            out.put("recording", recordStatus.optBoolean("outputActive", false));
            out.put("recordPaused", recordStatus.optBoolean("outputPaused", false));
            out.put("recSec", recSec);
            out.put("recordTimecode", recordStatus.optString("outputTimecode", ""));
            out.put("replayActive", replayStatus.optBoolean("outputActive", false));
            out.put("hasStreamConfig", !svcServer.isEmpty() || !svcName.isEmpty());
            out.put("platform", svcName.isEmpty() ? svcType : svcName);
            out.put("server", svcServer);
            out.put("fps", stats.optDouble("activeFps", 0.0));
            out.put("cpu", stats.optDouble("cpuUsage", 0.0));
            out.put("cpuUsage", stats.optDouble("cpuUsage", 0.0));
            out.put("render_ms", stats.optDouble("averageFrameRenderTime", 0.0));
            out.put("ramMb", (int) Math.round(stats.optDouble("memoryUsage", 0.0)));
            out.put("memoryUsage", stats.optDouble("memoryUsage", 0.0));
            out.put("droppedFrames", streamStatus.optInt("outputSkippedFrames", 0));
            out.put("totalStreamFrames", streamStatus.optInt("outputTotalFrames", 0));
            out.put("laggedFrames", stats.optInt("renderSkippedFrames", 0));
            out.put("totalRenderedFrames", stats.optInt("renderTotalFrames", 0));
            out.put("skippedFrames", stats.optInt("outputSkippedFrames", 0));
            out.put("totalEncodedFrames", stats.optInt("outputTotalFrames", 0));
            out.put("baseW", baseW);
            out.put("baseH", baseH);
            out.put("appVersion", "OBS PC " + (obsVersion.isEmpty() ? "" : obsVersion));
            out.put("canUndo", false);
            out.put("canRedo", false);
            out.put("streamError", "");
            out.put("recError", "");
            out.put("scenes", scenesOut);
            out.put("sources", sourcesOut);
            out.put("audio", audioOut);
            out.put("bugs", new JSONArray());
            out.put("allVideoSources", allVideoSources);
            if (includeFilterKinds) {
                out.put("filterKinds", buildFilterKindsArray(localFilterKinds));
            }
            out.put("eventSeq", eventSeq.get());
            return out.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    private static int parseOutputSeconds(JSONObject st) {
        if (st == null || !st.optBoolean("outputActive", false)) return 0;
        long ms = st.optLong("outputDuration", -1L);
        if (ms >= 0) return (int) (ms / 1000L);
        String tc = st.optString("outputTimecode", "");
        if (tc.length() >= 8) {
            try {
                String[] parts = tc.split(":");
                int h = Integer.parseInt(parts[0]);
                int m = Integer.parseInt(parts[1]);
                double s = Double.parseDouble(parts[2]);
                return h * 3600 + m * 60 + (int) s;
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // 2. Unified Collections & Catalog (PC Sources + Common & PC-Plugin Filters)
    // -------------------------------------------------------------------------

    public String getCollectionsJson() {
        JSONObject out = new JSONObject();
        try {
            if (!connected.get()) {
                out.put("current", "");
                out.put("collections", new JSONArray());
                out.put("templates", new JSONArray());
                return out.toString();
            }
            JSONObject resp = callRequest("GetSceneCollectionList", null, 5000);
            String cur = resp.optString("currentSceneCollectionName", "");
            JSONArray raw = resp.optJSONArray("sceneCollections");
            JSONArray colls = new JSONArray();
            if (raw != null) {
                for (int i = 0; i < raw.length(); ++i) {
                    String nm = raw.optString(i, "");
                    if (nm.isEmpty()) continue;
                    colls.put(new JSONObject().put("id", nm).put("name", nm));
                }
            }
            out.put("current", cur);
            out.put("collections", colls);
            out.put("templates", new JSONArray());
        } catch (Throwable t) {
            try {
                out.put("current", "");
                out.put("collections", new JSONArray());
                out.put("templates", new JSONArray());
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    public String getCatalogJson(Set<String> localFilterKinds) {
        JSONObject out = new JSONObject();
        try {
            JSONArray sources = new JSONArray();
            JSONArray filters = new JSONArray();
            if (connected.get()) {
                List<String> inputKinds = getOrFetchPcInputKinds();
                List<JSONObject> srcList = new ArrayList<>();
                for (String id : inputKinds) {
                    if (id == null || id.isEmpty()) continue;
                    Object[] known = KNOWN_INPUTS.get(id);
                    String label = known != null ? (String) known[0] : prettifyId(id);
                    boolean video = known != null ? (Boolean) known[1] : isInputVideoCapable(id);
                    boolean audio = known != null ? (Boolean) known[2] : isInputAudioCapable(id);
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("name", label + " (PC)");
                    o.put("video", video);
                    o.put("audio", audio);
                    srcList.add(o);
                }
                Collections.sort(srcList, (a, b) -> a.optString("name", "").compareToIgnoreCase(b.optString("name", "")));
                for (JSONObject o : srcList) sources.put(o);

                JSONArray fk = buildFilterKindsArray(localFilterKinds);
                for (int i = 0; i < fk.length(); ++i) {
                    JSONObject f = fk.optJSONObject(i);
                    if (f == null) continue;
                    String id = f.optString("id", "");
                    String label = f.optString("label", id);
                    String cat = f.optString("category", "video");
                    boolean common = f.optBoolean("common", false);
                    boolean isAudio = "audio".equals(cat);
                    JSONObject item = new JSONObject();
                    item.put("id", id);
                    item.put("name", label + (common ? " · Común" : " · PC"));
                    item.put("video", !isAudio);
                    item.put("audio", isAudio);
                    item.put("common", common);
                    filters.put(item);
                }
            }
            out.put("sources", sources);
            out.put("filters", filters);
        } catch (Throwable ignored) {}
        return out.toString();
    }

    // -------------------------------------------------------------------------
    // 3. Screenshot (Program & Preview live feed)
    // -------------------------------------------------------------------------

    private String fetchScreenshotBase64(String sourceName, int width, int height, int quality) throws Exception {
        JSONObject req = new JSONObject();
        req.put("sourceName", sourceName);
        req.put("imageFormat", "jpg");
        int targetW = Math.max(160, Math.min(width > 0 ? width : 1280, 1920));
        if (height > 0) {
            req.put("imageWidth", targetW);
            req.put("imageHeight", Math.max(90, Math.min(height, 1920)));
        } else if (lastBaseH > lastBaseW) {
            // Vertical PC canvas: size by height so 9:16 stays full HD without shrinking width
            req.put("imageHeight", targetW);
        } else {
            req.put("imageWidth", targetW);
        }
        req.put("imageCompressionQuality", Math.max(30, Math.min(quality > 0 ? quality : 88, 95)));
        JSONObject resp = callRequest("GetSourceScreenshot", req, 3500);
        String raw = resp.optString("imageData", "");
        int comma = raw.indexOf(',');
        return (comma >= 0) ? raw.substring(comma + 1) : raw;
    }

    private static String peekShotRequestId(byte[] payload) {
        // Scan first 384 bytes for "requestId":"s..." without allocating a full 300 KB String
        int lim = Math.min(payload.length, 384);
        String head = new String(payload, 0, lim, StandardCharsets.US_ASCII);
        int idx = head.indexOf("\"requestId\"");
        if (idx < 0) return null;
        int q1 = head.indexOf('"', idx + 11);
        if (q1 < 0 || q1 + 2 >= head.length() || head.charAt(q1 + 1) != 's') return null;
        int q2 = head.indexOf('"', q1 + 1);
        return (q2 > q1 + 1) ? head.substring(q1 + 1, q2) : null;
    }

    /** Fast binary JPEG path (Rust streaming JSON+Base64 decode: zero 300KB String/JSONObject GC). */
    public byte[] getScreenshotBytes(String sourceName, int width, int height, int quality) {
        if (!connected.get() || sourceName == null || sourceName.isEmpty()) return null;
        String reqId = "s" + reqSeq.getAndIncrement();
        CompletableFuture<byte[]> fut = new CompletableFuture<>();
        pendingShot.put(reqId, fut);
        try {
            JSONObject req = new JSONObject();
            req.put("sourceName", sourceName);
            req.put("imageFormat", "jpg");
            int targetW = Math.max(160, Math.min(width > 0 ? width : 1280, 1920));
            if (height > 0) {
                req.put("imageWidth", targetW);
                req.put("imageHeight", Math.max(90, Math.min(height, 1920)));
            } else if (lastBaseH > lastBaseW) {
                req.put("imageHeight", targetW);
            } else {
                req.put("imageWidth", targetW);
            }
            req.put("imageCompressionQuality", Math.max(30, Math.min(quality > 0 ? quality : 88, 95)));
            JSONObject d = new JSONObject();
            d.put("requestType", "GetSourceScreenshot");
            d.put("requestId", reqId);
            d.put("requestData", req);
            JSONObject env = new JSONObject();
            env.put("op", 6);
            env.put("d", d);
            sendClientFrameLocked(0x1, env.toString().getBytes(StandardCharsets.UTF_8));
            return fut.get(3500, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            return null;
        } finally {
            pendingShot.remove(reqId);
        }
    }

    public String getScreenshotJson(String sourceName, int width, int height, int quality) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        if (sourceName == null || sourceName.isEmpty()) return errorResult("Falta nombre de escena/fuente");
        try {
            String b64 = fetchScreenshotBase64(sourceName, width, height, quality);
            JSONObject out = new JSONObject();
            out.put("ok", b64 != null && !b64.isEmpty());
            out.put("source", sourceName);
            out.put("imageBase64", b64 != null ? b64 : "");
            return out.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 4. Unified Actions (executeAction + sceneSourceAction)
    // -------------------------------------------------------------------------

    private String resolveTargetScene(JSONObject req) {
        String sc = req != null ? req.optString("scene", "") : "";
        if (!sc.isEmpty()) return sc;
        if (!lastTargetScene.isEmpty()) return lastTargetScene;
        if (lastStudioMode && !lastPreviewScene.isEmpty()) return lastPreviewScene;
        if (!lastProgramScene.isEmpty()) return lastProgramScene;
        try {
            JSONObject sl = callRequest("GetSceneList", null, 3000);
            String prog = sl.optString("currentProgramSceneName", "");
            String prev = sl.optString("currentPreviewSceneName", "");
            if (prev != null && !prev.isEmpty() && !"null".equals(prev)) {
                lastTargetScene = prev;
                return prev;
            }
            lastTargetScene = prog;
            return prog;
        } catch (Throwable ignored) {}
        return "";
    }

    public String executeActionJson(String jsonStr) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject req = new JSONObject(jsonStr != null ? jsonStr : "{}");
            String action = req.optString("action", "");
            switch (action) {
                case "switch_scene": {
                    String scene = req.optString("scene", "");
                    if (lastStudioMode) {
                        callRequest("SetCurrentPreviewScene", new JSONObject().put("sceneName", scene), 5000);
                        lastPreviewScene = scene;
                        lastTargetScene = scene;
                    } else {
                        callRequest("SetCurrentProgramScene", new JSONObject().put("sceneName", scene), 5000);
                        lastProgramScene = scene;
                        lastPreviewScene = scene;
                        lastTargetScene = scene;
                    }
                    break;
                }
                case "set_program_scene": {
                    String scene = req.optString("scene", "");
                    callRequest("SetCurrentProgramScene", new JSONObject().put("sceneName", scene), 5000);
                    lastProgramScene = scene;
                    if (!lastStudioMode) {
                        lastPreviewScene = scene;
                        lastTargetScene = scene;
                    }
                    break;
                }
                case "set_preview_scene": {
                    String scene = req.optString("scene", "");
                    callRequest("SetCurrentPreviewScene", new JSONObject().put("sceneName", scene), 5000);
                    lastPreviewScene = scene;
                    lastTargetScene = scene;
                    break;
                }
                case "toggle_studio": {
                    JSONObject cur = callRequest("GetStudioModeEnabled", null, 4000);
                    boolean next = !cur.optBoolean("studioModeEnabled", false);
                    callRequest("SetStudioModeEnabled", new JSONObject().put("studioModeEnabled", next), 5000);
                    lastStudioMode = next;
                    break;
                }
                case "set_studio_mode": {
                    boolean en = req.optBoolean("enabled", false);
                    callRequest("SetStudioModeEnabled", new JSONObject().put("studioModeEnabled", en), 5000);
                    lastStudioMode = en;
                    break;
                }
                case "transition":
                    callRequest("TriggerStudioModeTransition", null, 5000);
                    break;
                case "set_transition": {
                    String tid = req.optString("id", "").trim();
                    if (!tid.isEmpty()) {
                        String resolvedName = tid;
                        try {
                            JSONObject tList = callRequest("GetSceneTransitionList", null, 3000);
                            JSONArray arr = tList != null ? tList.optJSONArray("transitions") : null;
                            if (arr != null) {
                                boolean exact = false;
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject tObj = arr.optJSONObject(i);
                                    if (tObj == null) continue;
                                    String tName = tObj.optString("transitionName", "");
                                    String tKind = tObj.optString("transitionKind", "");
                                    if (tid.equals(tName)) { exact = true; resolvedName = tName; break; }
                                    if (tid.equals(tKind)) { resolvedName = tName; }
                                }
                                if (!exact && resolvedName.equals(tid)) {
                                    return errorResult("Transición '" + tid + "' no disponible en OBS PC.");
                                }
                            }
                        } catch (Throwable ignored) {}
                        callRequest("SetCurrentSceneTransition", new JSONObject().put("transitionName", resolvedName), 4000);
                    }
                    if (req.has("duration")) {
                        callRequest("SetCurrentSceneTransitionDuration",
                            new JSONObject().put("transitionDuration", Math.max(50, Math.min(req.optInt("duration", 300), 20000))), 4000);
                    }
                    pcStateDirty = true;
                    break;
                }
                case "set_transition_duration":
                    callRequest("SetCurrentSceneTransitionDuration",
                        new JSONObject().put("transitionDuration", Math.max(50, Math.min(req.optInt("duration", 300), 20000))), 4000);
                    break;
                case "toggle_stream":
                    callRequest("ToggleStream", null, 5000);
                    break;
                case "start_stream": {
                    String srv = req.optString("server", "").trim();
                    String key = req.optString("key", "").trim();
                    if (!srv.isEmpty() || !key.isEmpty()) {
                        JSONObject sSet = new JSONObject();
                        if (!srv.isEmpty()) sSet.put("server", srv);
                        if (!key.isEmpty()) sSet.put("key", key);
                        callRequest("SetStreamServiceSettings", new JSONObject()
                            .put("streamServiceType", "rtmp_custom")
                            .put("streamServiceSettings", sSet), 5000);
                    }
                    callRequest("StartStream", null, 5000);
                    break;
                }
                case "stop_stream":
                    callRequest("StopStream", null, 5000);
                    break;
                case "toggle_record":
                    callRequest("ToggleRecord", null, 5000);
                    break;
                case "start_record":
                    callRequest("StartRecord", null, 5000);
                    break;
                case "stop_record":
                    callRequest("StopRecord", null, 5000);
                    break;
                case "toggle_record_pause":
                    callRequest("ToggleRecordPause", null, 5000);
                    break;
                case "toggle_replay":
                    callRequest("ToggleReplayBuffer", null, 5000);
                    break;
                case "save_replay":
                    callRequest("SaveReplayBuffer", null, 5000);
                    break;
                case "save_collection":
                    // OBS Desktop persists scene collections automatically
                    break;
                case "set_source_visible":
                    callRequest("SetSceneItemEnabled", new JSONObject()
                        .put("sceneName", resolveTargetScene(req))
                        .put("sceneItemId", req.optInt("id", -1))
                        .put("sceneItemEnabled", req.optBoolean("visible", true)), 5000);
                    break;
                case "set_source_lock":
                case "set_source_locked":
                    callRequest("SetSceneItemLocked", new JSONObject()
                        .put("sceneName", resolveTargetScene(req))
                        .put("sceneItemId", req.optInt("id", -1))
                        .put("sceneItemLocked", req.optBoolean("locked", false)), 5000);
                    break;
                case "move_source":
                    callRequest("SetSceneItemIndex", new JSONObject()
                        .put("sceneName", resolveTargetScene(req))
                        .put("sceneItemId", req.optInt("id", -1))
                        .put("sceneItemIndex", Math.max(0, req.optInt("index", 0))), 5000);
                    break;
                case "remove_source":
                    callRequest("RemoveSceneItem", new JSONObject()
                        .put("sceneName", resolveTargetScene(req))
                        .put("sceneItemId", req.optInt("id", -1)), 5000);
                    break;
                case "set_mute":
                    callRequest("SetInputMute", new JSONObject()
                        .put("inputName", req.optString("source", ""))
                        .put("inputMuted", req.optBoolean("muted", false)), 5000);
                    break;
                case "set_volume":
                    callRequest("SetInputVolume", new JSONObject()
                        .put("inputName", req.optString("source", ""))
                        .put("inputVolumeMul", Math.max(0.0, Math.min(req.optDouble("volume", 1.0), 4.0))), 5000);
                    break;
                case "set_audio_advanced": {
                    String src = req.optString("source", "");
                    if (src.isEmpty()) return errorResult("Falta fuente de audio");
                    if (req.has("balance")) {
                        double bal = Math.max(0.0, Math.min(1.0, req.optDouble("balance", 0.5)));
                        callRequest("SetInputAudioBalance", new JSONObject()
                            .put("inputName", src).put("inputAudioBalance", bal), 5000);
                    }
                    if (req.has("syncOffsetMs")) {
                        int ms = Math.max(-950, Math.min(20000, req.optInt("syncOffsetMs", 0)));
                        callRequest("SetInputAudioSyncOffset", new JSONObject()
                            .put("inputName", src).put("inputAudioSyncOffset", ms), 5000);
                    }
                    if (req.has("monitoring")) {
                        int m = req.optInt("monitoring", 0);
                        String mt = m == 1 ? "OBS_MONITORING_TYPE_MONITOR_ONLY"
                            : (m == 2 ? "OBS_MONITORING_TYPE_MONITOR_AND_OUTPUT" : "OBS_MONITORING_TYPE_NONE");
                        callRequest("SetInputAudioMonitorType", new JSONObject()
                            .put("inputName", src).put("monitorType", mt), 5000);
                    }
                    if (req.has("audioMixers")) {
                        int mask = req.optInt("audioMixers", 63);
                        JSONObject tracks = new JSONObject();
                        for (int t = 1; t <= 6; ++t) {
                            tracks.put(String.valueOf(t), (mask & (1 << (t - 1))) != 0);
                        }
                        callRequest("SetInputAudioTracks", new JSONObject()
                            .put("inputName", src).put("inputAudioTracks", tracks), 5000);
                    }
                    break;
                }
                case "set_transform":
                    callRequest("SetSceneItemTransform", new JSONObject()
                        .put("sceneName", resolveTargetScene(req))
                        .put("sceneItemId", req.optInt("id", -1))
                        .put("sceneItemTransform", req.optJSONObject("transform") != null
                            ? req.optJSONObject("transform") : new JSONObject()), 5000);
                    break;
                default:
                    return errorResult("Acción no soportada en OBS PC: " + action);
            }
            pcStateDirty = true;
            return new JSONObject().put("ok", true).toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    public String sceneSourceActionJson(String jsonStr) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject req = new JSONObject(jsonStr != null ? jsonStr : "{}");
            String act = req.optString("action", "");
            String createdName = "";
            switch (act) {
                case "create_scene": {
                    String nm = req.optString("name", "Escena").trim();
                    if (nm.isEmpty()) nm = "Escena";
                    callRequest("CreateScene", new JSONObject().put("sceneName", nm), 5000);
                    try {
                        if (lastStudioMode) {
                            callRequest("SetCurrentPreviewScene", new JSONObject().put("sceneName", nm), 4000);
                        } else {
                            callRequest("SetCurrentProgramScene", new JSONObject().put("sceneName", nm), 4000);
                        }
                    } catch (Throwable ignored) {}
                    createdName = nm;
                    break;
                }
                case "rename_scene": {
                    String oldNm = req.optString("oldName", "");
                    String newNm = req.optString("newName", "").trim();
                    if (oldNm.isEmpty() || newNm.isEmpty()) return errorResult("Falta nombre de escena");
                    callRequest("SetSceneName", new JSONObject()
                        .put("sceneName", oldNm)
                        .put("newSceneName", newNm), 5000);
                    break;
                }
                case "delete_scene":
                case "remove_scene": {
                    String nm = req.optString("name", "");
                    if (nm.isEmpty()) return errorResult("Falta nombre de escena");
                    callRequest("RemoveScene", new JSONObject().put("sceneName", nm), 5000);
                    break;
                }
                case "add_source": {
                    String scene = resolveTargetScene(req);
                    String typeId = req.optString("typeId", "");
                    String baseName = req.optString("name", "").trim();
                    if (scene.isEmpty() || typeId.isEmpty()) return errorResult("Falta escena o tipo de fuente");
                    if (baseName.isEmpty()) {
                        Object[] known = KNOWN_INPUTS.get(typeId);
                        baseName = known != null ? (String) known[0] : prettifyId(typeId);
                    }
                    String uniqueName = baseName;
                    try {
                        JSONObject inpResp = callRequest("GetInputList", null, 4000);
                        JSONArray arr = inpResp.optJSONArray("inputs");
                        Set<String> existing = new HashSet<>();
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); ++i) {
                                JSONObject o = arr.optJSONObject(i);
                                if (o != null) existing.add(o.optString("inputName", ""));
                            }
                        }
                        int n = 2;
                        while (existing.contains(uniqueName)) uniqueName = baseName + " " + n++;
                    } catch (Throwable ignored) {}
                    callRequest("CreateInput", new JSONObject()
                        .put("sceneName", scene)
                        .put("inputName", uniqueName)
                        .put("inputKind", typeId)
                        .put("sceneItemEnabled", true), 5000);
                    createdName = uniqueName;
                    break;
                }
                case "remove_source": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    callRequest("RemoveSceneItem", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id), 5000);
                    break;
                }
                case "set_source_locked": {
                    String scene = resolveTargetScene(req);
                    callRequest("SetSceneItemLocked", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", req.optInt("id", -1))
                        .put("sceneItemLocked", req.optBoolean("locked", false)), 5000);
                    break;
                }
                case "move_source_order": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    String dir = req.optString("direction", "up");
                    JSONObject listResp = callRequest("GetSceneItemList", new JSONObject().put("sceneName", scene), 5000);
                    JSONArray items = listResp.optJSONArray("sceneItems");
                    if (items == null || items.length() == 0) return errorResult("Escena sin fuentes");
                    int curIdx = -1;
                    for (int i = 0; i < items.length(); ++i) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && it.optInt("sceneItemId", -1) == id) {
                            curIdx = it.optInt("sceneItemIndex", i);
                            break;
                        }
                    }
                    if (curIdx < 0) return errorResult("Fuente no encontrada");
                    // In OBS, higher sceneItemIndex = visually higher (top of list)
                    int maxIdx = items.length() - 1;
                    int nextIdx = curIdx;
                    if ("up".equals(dir)) nextIdx = Math.min(maxIdx, curIdx + 1);
                    else if ("down".equals(dir)) nextIdx = Math.max(0, curIdx - 1);
                    else if ("top".equals(dir)) nextIdx = maxIdx;
                    else if ("bottom".equals(dir)) nextIdx = 0;
                    callRequest("SetSceneItemIndex", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id)
                        .put("sceneItemIndex", nextIdx), 5000);
                    break;
                }
                case "fit_source": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    JSONObject tf = new JSONObject()
                        .put("positionX", 0.0)
                        .put("positionY", 0.0)
                        .put("scaleX", 1.0)
                        .put("scaleY", 1.0)
                        .put("rotation", 0.0)
                        .put("alignment", 5)
                        .put("boundsType", "OBS_BOUNDS_SCALE_INNER")
                        .put("boundsAlignment", 0)
                        .put("boundsWidth", Math.max(1, lastBaseW))
                        .put("boundsHeight", Math.max(1, lastBaseH));
                    callRequest("SetSceneItemTransform", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id)
                        .put("sceneItemTransform", tf), 5000);
                    break;
                }
                case "transform_delta": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    double dx = req.optDouble("dx", 0.0);
                    double dy = req.optDouble("dy", 0.0);
                    double sf = req.optDouble("scaleFactor", 1.0);
                    String cacheKey = scene + "\u0000" + id;
                    JSONObject cur = cachedTransforms.get(cacheKey);
                    if (cur == null) {
                        JSONObject curResp = callRequest("GetSceneItemTransform", new JSONObject()
                            .put("sceneName", scene).put("sceneItemId", id), 4000);
                        cur = curResp.optJSONObject("sceneItemTransform");
                        if (cur == null) return errorResult("No se pudo leer transformación");
                    }
                    double posX = cur.optDouble("positionX", 0.0) + dx;
                    double posY = cur.optDouble("positionY", 0.0) + dy;
                    int align = cur.optInt("alignment", 5);
                    JSONObject upd = new JSONObject();
                    if (Math.abs(sf - 1.0) > 0.0005) {
                        double csf = Math.max(0.25, Math.min(4.0, sf));
                        String bt = cur.optString("boundsType", "OBS_BOUNDS_NONE");
                        if (!"OBS_BOUNDS_NONE".equals(bt) && cur.optDouble("boundsWidth", 0.0) > 0.0) {
                            double oldW = cur.optDouble("boundsWidth", 100.0);
                            double oldH = cur.optDouble("boundsHeight", 100.0);
                            double newW = Math.max(24.0, Math.min(7680.0, oldW * csf));
                            double newH = Math.max(24.0, Math.min(4320.0, oldH * csf));
                            if ((align & 1) != 0) posX -= (newW - oldW) * 0.5;
                            else if ((align & 2) != 0) posX += (newW - oldW) * 0.5;
                            if ((align & 4) != 0) posY -= (newH - oldH) * 0.5;
                            else if ((align & 8) != 0) posY += (newH - oldH) * 0.5;
                            upd.put("boundsWidth", newW);
                            upd.put("boundsHeight", newH);
                            cur.put("boundsWidth", newW);
                            cur.put("boundsHeight", newH);
                        } else {
                            double sw = cur.optDouble("sourceWidth", 320.0);
                            double sh = cur.optDouble("sourceHeight", 180.0);
                            double effW = Math.max(1.0, sw - cur.optInt("cropLeft", 0) - cur.optInt("cropRight", 0));
                            double effH = Math.max(1.0, sh - cur.optInt("cropTop", 0) - cur.optInt("cropBottom", 0));
                            double curSx = cur.optDouble("scaleX", 1.0);
                            double curSy = cur.optDouble("scaleY", 1.0);
                            double oldW = Math.abs(curSx) * effW;
                            double oldH = Math.abs(curSy) * effH;
                            double newSx = (curSx < 0 ? -1.0 : 1.0) * Math.max(0.05, Math.min(20.0, Math.abs(curSx) * csf));
                            double newSy = (curSy < 0 ? -1.0 : 1.0) * Math.max(0.05, Math.min(20.0, Math.abs(curSy) * csf));
                            double newW = Math.abs(newSx) * effW;
                            double newH = Math.abs(newSy) * effH;
                            if ((align & 1) != 0) posX -= (newW - oldW) * 0.5;
                            else if ((align & 2) != 0) posX += (newW - oldW) * 0.5;
                            if ((align & 4) != 0) posY -= (newH - oldH) * 0.5;
                            else if ((align & 8) != 0) posY += (newH - oldH) * 0.5;
                            upd.put("scaleX", newSx);
                            upd.put("scaleY", newSy);
                            cur.put("scaleX", newSx);
                            cur.put("scaleY", newSy);
                        }
                    }
                    upd.put("positionX", posX);
                    upd.put("positionY", posY);
                    cur.put("positionX", posX);
                    cur.put("positionY", posY);
                    cachedTransforms.put(cacheKey, cur);
                    lastTransformWriteMs = System.currentTimeMillis();
                    callRequest("SetSceneItemTransform", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id)
                        .put("sceneItemTransform", upd), 4000);
                    break;
                }
                case "transform_set":
                case "set_crop": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    JSONObject upd = new JSONObject();
                    if (req.has("posX")) upd.put("positionX", req.optDouble("posX", 0.0));
                    if (req.has("posY")) upd.put("positionY", req.optDouble("posY", 0.0));
                    if (req.has("scaleX")) upd.put("scaleX", req.optDouble("scaleX", 1.0));
                    if (req.has("scaleY")) upd.put("scaleY", req.optDouble("scaleY", 1.0));
                    if (req.has("rot")) upd.put("rotation", req.optDouble("rot", 0.0));
                    if (req.has("alignment")) upd.put("alignment", req.optInt("alignment", 5));
                    int bType = req.has("boundsType") ? req.optInt("boundsType", 0) : -1;
                    if (bType >= 0) upd.put("boundsType", boundsTypeToString(bType));
                    if (req.has("boundsAlignment")) upd.put("boundsAlignment", req.optInt("boundsAlignment", 0));
                    if (bType != 0) {
                        if (req.has("boundsW") && req.optDouble("boundsW", 0.0) >= 1.0) upd.put("boundsWidth", req.optDouble("boundsW"));
                        if (req.has("boundsH") && req.optDouble("boundsH", 0.0) >= 1.0) upd.put("boundsHeight", req.optDouble("boundsH"));
                    }
                    if (req.has("cropLeft") || req.has("left")) upd.put("cropLeft", Math.max(0, req.has("cropLeft") ? req.optInt("cropLeft") : req.optInt("left")));
                    if (req.has("cropTop") || req.has("top")) upd.put("cropTop", Math.max(0, req.has("cropTop") ? req.optInt("cropTop") : req.optInt("top")));
                    if (req.has("cropRight") || req.has("right")) upd.put("cropRight", Math.max(0, req.has("cropRight") ? req.optInt("cropRight") : req.optInt("right")));
                    if (req.has("cropBottom") || req.has("bottom")) upd.put("cropBottom", Math.max(0, req.has("cropBottom") ? req.optInt("cropBottom") : req.optInt("bottom")));
                    String cacheKey = scene + "\u0000" + id;
                    JSONObject prev = cachedTransforms.get(cacheKey);
                    if (prev != null) {
                        Iterator<String> kit = upd.keys();
                        while (kit.hasNext()) {
                            String k = kit.next();
                            prev.put(k, upd.opt(k));
                        }
                    }
                    lastTransformWriteMs = System.currentTimeMillis();
                    callRequest("SetSceneItemTransform", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id)
                        .put("sceneItemTransform", upd), 4000);
                    break;
                }
                case "transform_preset": {
                    String scene = resolveTargetScene(req);
                    int id = req.optInt("id", -1);
                    String preset = req.optString("preset", "");
                    JSONObject curResp = callRequest("GetSceneItemTransform", new JSONObject()
                        .put("sceneName", scene).put("sceneItemId", id), 4000);
                    JSONObject cur = curResp.optJSONObject("sceneItemTransform");
                    if (cur == null) cur = new JSONObject();
                    JSONObject upd = new JSONObject();
                    if ("fit".equals(preset) || "stretch".equals(preset)) {
                        upd.put("positionX", 0.0).put("positionY", 0.0)
                            .put("scaleX", 1.0).put("scaleY", 1.0).put("rotation", 0.0)
                            .put("alignment", 5).put("boundsAlignment", 0)
                            .put("boundsType", "stretch".equals(preset) ? "OBS_BOUNDS_STRETCH" : "OBS_BOUNDS_SCALE_INNER")
                            .put("boundsWidth", Math.max(1, lastBaseW))
                            .put("boundsHeight", Math.max(1, lastBaseH));
                    } else if ("center".equals(preset)) {
                        double bw = cur.optDouble("width", 0.0);
                        double bh = cur.optDouble("height", 0.0);
                        upd.put("alignment", 5)
                            .put("positionX", Math.max(0.0, (lastBaseW - bw) * 0.5))
                            .put("positionY", Math.max(0.0, (lastBaseH - bh) * 0.5));
                    } else if ("flip_h".equals(preset)) {
                        upd.put("boundsType", "OBS_BOUNDS_NONE")
                            .put("scaleX", -cur.optDouble("scaleX", 1.0));
                    } else if ("flip_v".equals(preset)) {
                        upd.put("boundsType", "OBS_BOUNDS_NONE")
                            .put("scaleY", -cur.optDouble("scaleY", 1.0));
                    } else if ("rot90".equals(preset)) {
                        upd.put("rotation", (cur.optDouble("rotation", 0.0) + 90.0) % 360.0);
                    } else if ("reset".equals(preset)) {
                        upd.put("positionX", 0.0).put("positionY", 0.0)
                            .put("scaleX", 1.0).put("scaleY", 1.0).put("rotation", 0.0)
                            .put("alignment", 5).put("boundsType", "OBS_BOUNDS_NONE")
                            .put("cropLeft", 0).put("cropTop", 0).put("cropRight", 0).put("cropBottom", 0);
                    }
                    callRequest("SetSceneItemTransform", new JSONObject()
                        .put("sceneName", scene)
                        .put("sceneItemId", id)
                        .put("sceneItemTransform", upd), 5000);
                    break;
                }
                case "switch_collection": {
                    String nm = req.optString("name", req.optString("id", ""));
                    if (nm.isEmpty()) return errorResult("Falta nombre de colección");
                    callRequest("SetCurrentSceneCollection", new JSONObject().put("sceneCollectionName", nm), 6000);
                    break;
                }
                case "create_collection": {
                    String nm = req.optString("name", "").trim();
                    if (nm.isEmpty()) return errorResult("Falta nombre de colección");
                    callRequest("CreateSceneCollection", new JSONObject().put("sceneCollectionName", nm), 6000);
                    createdName = nm;
                    break;
                }
                default:
                    return errorResult("Acción de escena/fuente no soportada en OBS PC: " + act);
            }
            JSONObject resp = new JSONObject().put("ok", true);
            if (!createdName.isEmpty()) resp.put("name", createdName);
            return resp.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 5. Filters (both local JSON-Array format and extended object format)
    // -------------------------------------------------------------------------

    /** Matches NativeBridge.flutterGetFilters(source): returns JSON Array [{name, id, video, audio, enabled}]. */
    public String getFiltersArrayJson(String sourceName) {
        JSONArray outArr = new JSONArray();
        if (!connected.get() || sourceName == null || sourceName.isEmpty()) return outArr.toString();
        try {
            JSONObject resp = callRequest("GetSourceFilterList",
                new JSONObject().put("sourceName", sourceName), 5000);
            JSONArray raw = resp.optJSONArray("filters");
            if (raw != null) {
                for (int i = 0; i < raw.length(); ++i) {
                    JSONObject f = raw.optJSONObject(i);
                    if (f == null) continue;
                    String kind = f.optString("filterKind", "");
                    boolean isAudio = "audio".equals(filterCategory(kind));
                    JSONObject item = new JSONObject();
                    item.put("name", f.optString("filterName", ""));
                    item.put("id", kind);
                    item.put("video", !isAudio);
                    item.put("audio", isAudio);
                    item.put("enabled", f.optBoolean("filterEnabled", true));
                    outArr.put(item);
                }
            }
        } catch (Throwable ignored) {}
        return outArr.toString();
    }

    public String getSourceFiltersJson(String sourceName, Set<String> localFilterKinds) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject resp = callRequest("GetSourceFilterList",
                new JSONObject().put("sourceName", sourceName), 5000);
            JSONArray raw = resp.optJSONArray("filters");
            JSONArray outArr = new JSONArray();
            if (raw != null) {
                for (int i = 0; i < raw.length(); ++i) {
                    JSONObject f = raw.optJSONObject(i);
                    if (f == null) continue;
                    String kind = f.optString("filterKind", "");
                    JSONObject item = new JSONObject();
                    item.put("name", f.optString("filterName", ""));
                    item.put("kind", kind);
                    item.put("label", friendlyFilterLabel(kind));
                    item.put("category", filterCategory(kind));
                    item.put("common", isCommonFilter(kind, localFilterKinds));
                    item.put("enabled", f.optBoolean("filterEnabled", true));
                    item.put("index", f.optInt("filterIndex", i));
                    JSONObject st = f.optJSONObject("filterSettings");
                    item.put("settings", st != null ? st : new JSONObject());
                    outArr.put(item);
                }
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("source", sourceName);
            out.put("filters", outArr);
            out.put("availableKinds", buildFilterKindsArray(localFilterKinds));
            return out.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    public String getFilterDetailJson(String sourceName, String filterName, String filterKindHint) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject detail = callRequest("GetSourceFilter", new JSONObject()
                .put("sourceName", sourceName)
                .put("filterName", filterName), 5000);
            String kind = detail.optString("filterKind", filterKindHint != null ? filterKindHint : "");
            JSONObject currentSettings = detail.optJSONObject("filterSettings");
            if (currentSettings == null) currentSettings = new JSONObject();

            JSONObject defaults = getDefaultFilterSettings(kind);
            JSONObject merged = mergeJsonObjects(defaults, currentSettings);

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("source", sourceName);
            out.put("name", filterName);
            out.put("kind", kind);
            out.put("label", friendlyFilterLabel(kind));
            out.put("enabled", detail.optBoolean("filterEnabled", true));
            out.put("index", detail.optInt("filterIndex", 0));
            out.put("settings", currentSettings);
            out.put("defaults", defaults);
            out.put("merged", merged);
            return out.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    private String uniqueRemoteFilterName(String source, String baseName) {
        String uniqueName = baseName;
        try {
            JSONObject existing = callRequest("GetSourceFilterList",
                new JSONObject().put("sourceName", source), 4000);
            JSONArray arr = existing.optJSONArray("filters");
            Set<String> names = new HashSet<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); ++i) {
                    JSONObject f = arr.optJSONObject(i);
                    if (f != null) names.add(f.optString("filterName", ""));
                }
            }
            int n = 2;
            while (names.contains(uniqueName)) {
                uniqueName = baseName + " " + n++;
            }
        } catch (Throwable ignored) {}
        return uniqueName;
    }

    public String filterActionJson(String jsonStr) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject req = new JSONObject(jsonStr != null ? jsonStr : "{}");
            String action = req.optString("action", "");
            if ("filter_clipboard_status".equals(action)) {
                boolean avail = filterClipboard != null;
                return new JSONObject().put("ok", avail).put("available", avail).toString();
            }
            String source = req.optString("source", "");
            if (source.isEmpty()) return errorResult("Falta nombre de fuente/escena");
            String filterName = req.optString("filter", req.optString("name", ""));

            switch (action) {
                case "add":
                case "add_filter": {
                    String kind = req.optString("kind", req.optString("typeId", ""));
                    String name = req.optString("name", "").trim();
                    if (kind.isEmpty()) return errorResult("Falta tipo de filtro");
                    if (name.isEmpty()) name = friendlyFilterLabel(kind);
                    JSONObject settings = req.optJSONObject("settings");
                    String uniqueName = uniqueRemoteFilterName(source, name);
                    JSONObject createReq = new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", uniqueName)
                        .put("filterKind", kind);
                    if (settings != null && settings.length() > 0) {
                        createReq.put("filterSettings", settings);
                    }
                    callRequest("CreateSourceFilter", createReq, 5000);
                    return new JSONObject().put("ok", true).put("name", uniqueName).toString();
                }
                case "toggle":
                case "toggle_filter": {
                    callRequest("SetSourceFilterEnabled", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("filterEnabled", req.optBoolean("enabled", true)), 5000);
                    break;
                }
                case "update": {
                    JSONObject settings = req.optJSONObject("settings");
                    if (settings == null) settings = new JSONObject();
                    callRequest("SetSourceFilterSettings", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("filterSettings", settings)
                        .put("overlay", req.optBoolean("overlay", true)), 5000);
                    break;
                }
                case "reset_filter": {
                    JSONObject detail = callRequest("GetSourceFilter", new JSONObject()
                        .put("sourceName", source).put("filterName", filterName), 5000);
                    String kind = detail.optString("filterKind", "");
                    JSONObject defaults = getDefaultFilterSettings(kind);
                    callRequest("SetSourceFilterSettings", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("filterSettings", defaults)
                        .put("overlay", false), 5000);
                    break;
                }
                case "rename": {
                    callRequest("SetSourceFilterName", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("newFilterName", req.optString("newName", "")), 5000);
                    break;
                }
                case "remove":
                case "remove_filter": {
                    callRequest("RemoveSourceFilter", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName), 5000);
                    break;
                }
                case "reorder": {
                    callRequest("SetSourceFilterIndex", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("filterIndex", Math.max(0, req.optInt("index", 0))), 5000);
                    break;
                }
                case "move_filter_up":
                case "move_filter_down": {
                    JSONObject list = callRequest("GetSourceFilterList", new JSONObject().put("sourceName", source), 5000);
                    JSONArray arr = list.optJSONArray("filters");
                    if (arr == null || arr.length() <= 1) return errorResult("No hay más filtros para reordenar");
                    int curIdx = -1;
                    for (int i = 0; i < arr.length(); ++i) {
                        JSONObject f = arr.optJSONObject(i);
                        if (f != null && filterName.equals(f.optString("filterName", ""))) {
                            curIdx = f.optInt("filterIndex", i);
                            break;
                        }
                    }
                    if (curIdx < 0) return errorResult("Filtro no encontrado");
                    int nextIdx = "move_filter_up".equals(action)
                        ? Math.max(0, curIdx - 1)
                        : Math.min(arr.length() - 1, curIdx + 1);
                    if (nextIdx == curIdx) return errorResult("El filtro ya está en el límite");
                    callRequest("SetSourceFilterIndex", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", filterName)
                        .put("filterIndex", nextIdx), 5000);
                    break;
                }
                case "copy_filter": {
                    JSONObject detail = callRequest("GetSourceFilter", new JSONObject()
                        .put("sourceName", source).put("filterName", filterName), 5000);
                    String kind = detail.optString("filterKind", "");
                    JSONObject st = detail.optJSONObject("filterSettings");
                    filterClipboard = new ClipboardFilter(
                        kind, filterName, st != null ? new JSONObject(st.toString()) : new JSONObject(),
                        detail.optBoolean("filterEnabled", true));
                    break;
                }
                case "paste_filter": {
                    ClipboardFilter cb = filterClipboard;
                    if (cb == null || cb.kind.isEmpty()) return errorResult("No hay ningún filtro copiado");
                    String uniqueName = uniqueRemoteFilterName(source, cb.name);
                    callRequest("CreateSourceFilter", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", uniqueName)
                        .put("filterKind", cb.kind)
                        .put("filterSettings", cb.settings), 5000);
                    if (!cb.enabled) {
                        callRequest("SetSourceFilterEnabled", new JSONObject()
                            .put("sourceName", source).put("filterName", uniqueName).put("filterEnabled", false), 4000);
                    }
                    return new JSONObject().put("ok", true).put("name", uniqueName).toString();
                }
                case "duplicate_filter": {
                    JSONObject detail = callRequest("GetSourceFilter", new JSONObject()
                        .put("sourceName", source).put("filterName", filterName), 5000);
                    String kind = detail.optString("filterKind", "");
                    JSONObject st = detail.optJSONObject("filterSettings");
                    String uniqueName = uniqueRemoteFilterName(source, filterName);
                    callRequest("CreateSourceFilter", new JSONObject()
                        .put("sourceName", source)
                        .put("filterName", uniqueName)
                        .put("filterKind", kind)
                        .put("filterSettings", st != null ? st : new JSONObject()), 5000);
                    if (!detail.optBoolean("filterEnabled", true)) {
                        callRequest("SetSourceFilterEnabled", new JSONObject()
                            .put("sourceName", source).put("filterName", uniqueName).put("filterEnabled", false), 4000);
                    }
                    return new JSONObject().put("ok", true).put("name", uniqueName).toString();
                }
                default:
                    return errorResult("Acción de filtro desconocida: " + action);
            }
            pcStateDirty = true;
            return new JSONObject().put("ok", true).toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 6. Dynamic Properties (matches flutterGetProperties / flutterUpdateProperties)
    // -------------------------------------------------------------------------

    public String getPropertiesJson(String sourceName, String filterName) {
        JSONObject out = new JSONObject();
        try {
            out.put("sourceName", sourceName != null ? sourceName : "");
            out.put("filterName", filterName != null ? filterName : "");
            if (!connected.get() || sourceName == null || sourceName.isEmpty()) {
                out.put("properties", new JSONArray());
                return out.toString();
            }
            String typeId;
            JSONObject current;
            JSONObject defaults;
            if (filterName != null && !filterName.isEmpty()) {
                JSONObject detail = callRequest("GetSourceFilter", new JSONObject()
                    .put("sourceName", sourceName)
                    .put("filterName", filterName), 5000);
                typeId = detail.optString("filterKind", "");
                current = detail.optJSONObject("filterSettings");
                if (current == null) current = new JSONObject();
                defaults = getDefaultFilterSettings(typeId);
            } else {
                JSONObject detail = callRequest("GetInputSettings", new JSONObject()
                    .put("inputName", sourceName), 5000);
                typeId = detail.optString("inputKind", "");
                current = detail.optJSONObject("inputSettings");
                if (current == null) current = new JSONObject();
                defaults = getDefaultInputSettings(typeId);
            }
            JSONObject merged = mergeJsonObjects(defaults, current);
            out.put("typeId", typeId);
            out.put("properties", buildPropertiesArray(merged, defaults, typeId));
        } catch (Throwable t) {
            try {
                JSONArray props = new JSONArray();
                props.put(new JSONObject()
                    .put("name", "_pc_info")
                    .put("label", "OBS PC: " + (t.getMessage() != null ? t.getMessage() : "Sin propiedades disponibles"))
                    .put("type", "info")
                    .put("enabled", true));
                out.put("properties", props);
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    public String updatePropertiesJson(String sourceName, String filterName, String valuesJson) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject vals = new JSONObject(valuesJson != null && !valuesJson.isEmpty() ? valuesJson : "{}");
            if (filterName != null && !filterName.isEmpty()) {
                callRequest("SetSourceFilterSettings", new JSONObject()
                    .put("sourceName", sourceName)
                    .put("filterName", filterName)
                    .put("filterSettings", vals)
                    .put("overlay", true), 5000);
            } else {
                callRequest("SetInputSettings", new JSONObject()
                    .put("inputName", sourceName)
                    .put("inputSettings", vals)
                    .put("overlay", true), 5000);
            }
            JSONObject refreshed = new JSONObject(getPropertiesJson(sourceName, filterName));
            refreshed.put("ok", true);
            return refreshed.toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    private JSONArray buildPropertiesArray(JSONObject merged, JSONObject defaults, String typeId) throws Exception {
        JSONArray props = new JSONArray();
        List<String> keys = new ArrayList<>();
        Iterator<String> it = merged.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = merged.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            if (v instanceof JSONObject || v instanceof JSONArray) continue;
            keys.add(k);
        }
        Collections.sort(keys, String::compareToIgnoreCase);
        for (String k : keys) {
            Object v = merged.opt(k);
            Object dv = defaults != null ? defaults.opt(k) : null;
            JSONObject p = new JSONObject();
            p.put("name", k);
            p.put("label", prettifyId(k));
            p.put("enabled", true);
            if (v instanceof Boolean) {
                p.put("type", "bool");
                p.put("value", (Boolean) v);
            } else if (v instanceof Integer || v instanceof Long) {
                long lv = ((Number) v).longValue();
                long dlv = (dv instanceof Number) ? ((Number) dv).longValue() : lv;
                long[] rng = inferIntRange(k, lv, dlv);
                p.put("type", "int");
                p.put("value", lv);
                p.put("min", rng[0]);
                p.put("max", rng[1]);
                p.put("step", rng[2]);
                p.put("slider", rng[3] == 1L);
            } else if (v instanceof Number) {
                double fv = ((Number) v).doubleValue();
                double dfv = (dv instanceof Number) ? ((Number) dv).doubleValue() : fv;
                double[] rng = inferFloatRange(k, fv, dfv);
                p.put("type", "float");
                p.put("value", fv);
                p.put("min", rng[0]);
                p.put("max", rng[1]);
                p.put("step", rng[2]);
                p.put("slider", true);
            } else {
                String sv = String.valueOf(v);
                String lk = k.toLowerCase(Locale.US);
                p.put("type", "text");
                p.put("value", sv);
                p.put("multiline", lk.contains("text") || lk.contains("css") || sv.contains("\n"));
                p.put("password", lk.contains("password") || lk.contains("secret"));
            }
            props.put(p);
        }
        if (props.length() == 0) {
            props.put(new JSONObject()
                .put("name", "_pc_empty")
                .put("label", "OBS PC (" + (typeId == null || typeId.isEmpty() ? "fuente" : typeId)
                    + "): este elemento no expone ajustes editables por WebSocket.")
                .put("type", "info")
                .put("enabled", true));
        }
        return props;
    }

    private static long[] inferIntRange(String key, long cur, long def) {
        String lk = key.toLowerCase(Locale.US);
        if (lk.contains("color") || lk.contains("key_color")) {
            return new long[]{0L, 4294967295L, 1L, 0L};
        }
        if (lk.contains("similarity") || lk.contains("smoothness") || lk.contains("spill")) {
            return new long[]{1L, 1000L, 1L, 1L};
        }
        if (lk.contains("opacity") || lk.contains("percent")) {
            return new long[]{0L, 100L, 1L, 1L};
        }
        if (lk.contains("delay") || lk.contains("ms") || lk.contains("duration")) {
            long hi = Math.max(5000L, Math.max(cur, def) * 2L);
            return new long[]{0L, hi, 10L, 1L};
        }
        if (lk.contains("width") || lk.contains("height") || lk.equals("cx") || lk.equals("cy")
            || lk.contains("left") || lk.contains("right") || lk.contains("top") || lk.contains("bottom")) {
            long hi = Math.max(3840L, Math.max(cur, def) + 500L);
            return new long[]{0L, hi, 1L, 0L};
        }
        long ref = Math.max(Math.abs(cur), Math.abs(def));
        long lo = (cur < 0 || def < 0) ? -Math.max(100L, ref * 2L) : 0L;
        long hi = Math.max(100L, ref * 2L + 20L);
        boolean slider = (hi - lo) <= 1000L;
        return new long[]{lo, hi, 1L, slider ? 1L : 0L};
    }

    private static double[] inferFloatRange(String key, double cur, double def) {
        String lk = key.toLowerCase(Locale.US);
        if (lk.equals("gamma") || lk.equals("contrast") || lk.equals("brightness") || lk.equals("saturation")) {
            return new double[]{-3.0, 3.0, 0.05};
        }
        if (lk.contains("hue")) return new double[]{-180.0, 180.0, 1.0};
        if (lk.contains("opacity") || lk.contains("alpha") || lk.contains("amount") || lk.contains("sharpness")) {
            double hi = Math.max(1.0, Math.max(cur, def));
            return new double[]{0.0, hi, 0.01};
        }
        if (lk.contains("db") || lk.contains("threshold") || lk.contains("gain")) {
            return new double[]{-60.0, 30.0, 0.5};
        }
        if (lk.contains("ratio")) return new double[]{1.0, 32.0, 0.5};
        if (lk.contains("speed")) return new double[]{-500.0, 500.0, 1.0};
        double ref = Math.max(Math.abs(cur), Math.abs(def));
        double span = ref < 1.0 ? 2.0 : (ref < 10.0 ? 20.0 : ref * 2.5);
        double lo = (cur < 0.0 || def < 0.0) ? -span : 0.0;
        double hi = Math.max(span, Math.max(cur, def) + 1.0);
        double step = (hi - lo) <= 5.0 ? 0.01 : ((hi - lo) <= 50.0 ? 0.1 : 1.0);
        return new double[]{lo, hi, step};
    }

    // -------------------------------------------------------------------------
    // 7. Unified Settings (matches flutterGetSettings / flutterSaveSettings)
    // -------------------------------------------------------------------------

    public String getSettingsJson() {
        JSONObject out = new JSONObject();
        try {
            if (!connected.get()) return errorResult("No conectado a OBS PC");
            List<JSONObject> batch = new ArrayList<>();
            batch.add(batchReq("GetStreamServiceSettings", null)); // 0
            batch.add(batchReq("GetVideoSettings", null));         // 1
            batch.add(batchReq("GetRecordDirectory", null));       // 2
            batch.add(batchReq("GetProfileList", null));           // 3
            batch.add(batchReq("GetSceneCollectionList", null));   // 4

            JSONArray res = callBatch(batch, 6000);
            JSONObject streamSvc = batchResponseData(res, 0);
            JSONObject video = batchResponseData(res, 1);
            JSONObject recDir = batchResponseData(res, 2);
            JSONObject profList = batchResponseData(res, 3);
            JSONObject collList = batchResponseData(res, 4);

            String svcType = streamSvc.optString("streamServiceType", "rtmp_custom");
            JSONObject svcSet = streamSvc.optJSONObject("streamServiceSettings");
            if (svcSet == null) svcSet = new JSONObject();
            String server = svcSet.optString("server", "");
            String key = svcSet.optString("key", "");
            String service = svcSet.optString("service", "");

            String platform = "custom_rtmp";
            String lowerSvc = (service + " " + server).toLowerCase(Locale.US);
            if (lowerSvc.contains("youtube")) platform = "youtube";
            else if (lowerSvc.contains("twitch")) platform = "twitch";
            else if (lowerSvc.contains("facebook")) platform = "facebook";
            else if (lowerSvc.contains("kick") || lowerSvc.contains("live-video.net")) platform = "kick";

            int fpsNum = video.optInt("fpsNumerator", 30);
            int fpsDen = Math.max(1, video.optInt("fpsDenominator", 1));
            int fps = Math.max(1, (int) Math.round((double) fpsNum / fpsDen));

            out.put("ok", true);
            out.put("pcRemoteMode", true);
            out.put("platform", platform);
            out.put("serviceType", svcType);
            out.put("serviceName", service);
            out.put("server", server);
            out.put("key", key);
            out.put("reconnect", true);
            out.put("vBitrate", 6000);
            out.put("aBitrate", 160);
            out.put("encoder", "obs_pc_hardware");
            out.put("recFormat", "mkv");
            out.put("recPath", recDir.optString("recordDirectory", ""));
            out.put("recTracks", 1);
            out.put("baseW", video.optInt("baseWidth", 1920));
            out.put("baseH", video.optInt("baseHeight", 1080));
            out.put("outW", video.optInt("outputWidth", 1920));
            out.put("outH", video.optInt("outputHeight", 1080));
            out.put("fps", fps);
            out.put("sampleRate", 48000);
            out.put("channels", "Stereo");
            out.put("theme", "com.obsproject.Yami.Default");
            out.put("graphicsRenderer", "OBS Studio PC " + obsVersion + " (" + host + ":" + port + ")");
            out.put("profile", profList.optString("currentProfileName", ""));
            out.put("profiles", profList.optJSONArray("profiles") != null ? profList.optJSONArray("profiles") : new JSONArray());
            out.put("sceneCollection", collList.optString("currentSceneCollectionName", ""));
            out.put("sceneCollections", collList.optJSONArray("sceneCollections") != null ? collList.optJSONArray("sceneCollections") : new JSONArray());
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
        return out.toString();
    }

    public String saveSettingsJson(String jsonStr) {
        if (!connected.get()) return errorResult("No conectado a OBS PC");
        try {
            JSONObject req = new JSONObject(jsonStr != null ? jsonStr : "{}");
            // Read current settings to avoid touching video when streaming/unchanged
            JSONObject current = new JSONObject(getSettingsJson());

            // 1. Stream service settings
            String newServer = req.optString("server", current.optString("server", "")).trim();
            String newKey = req.optString("key", current.optString("key", "")).trim();
            boolean streamChanged = !newServer.equals(current.optString("server", ""))
                || !newKey.equals(current.optString("key", ""));
            if (streamChanged && (!newServer.isEmpty() || !newKey.isEmpty())) {
                JSONObject sSet = new JSONObject();
                sSet.put("server", newServer);
                sSet.put("key", newKey);
                callRequest("SetStreamServiceSettings", new JSONObject()
                    .put("streamServiceType", "rtmp_custom")
                    .put("streamServiceSettings", sSet), 5000);
            }

            // 2. Video settings (only call if actually changed)
            int baseW = req.optInt("baseW", current.optInt("baseW", 1920));
            int baseH = req.optInt("baseH", current.optInt("baseH", 1080));
            int outW = req.optInt("outW", current.optInt("outW", 1920));
            int outH = req.optInt("outH", current.optInt("outH", 1080));
            int fps = req.optInt("fps", current.optInt("fps", 30));
            boolean videoChanged = baseW != current.optInt("baseW", 1920)
                || baseH != current.optInt("baseH", 1080)
                || outW != current.optInt("outW", 1920)
                || outH != current.optInt("outH", 1080)
                || fps != current.optInt("fps", 30);
            if (videoChanged && baseW >= 16 && baseH >= 16 && outW >= 16 && outH >= 16 && fps >= 1) {
                callRequest("SetVideoSettings", new JSONObject()
                    .put("baseWidth", baseW)
                    .put("baseHeight", baseH)
                    .put("outputWidth", outW)
                    .put("outputHeight", outH)
                    .put("fpsNumerator", fps)
                    .put("fpsDenominator", 1), 5000);
                lastBaseW = baseW;
                lastBaseH = baseH;
            }

            // 3. Record directory
            String recPath = req.optString("recPath", "").trim();
            if (!recPath.isEmpty() && !recPath.equals(current.optString("recPath", ""))) {
                callRequest("SetRecordDirectory", new JSONObject().put("recordDirectory", recPath), 5000);
            }

            // 4. Optional profile switch
            String profile = req.optString("profile", "").trim();
            if (!profile.isEmpty() && !profile.equals(current.optString("profile", ""))) {
                callRequest("SetCurrentProfile", new JSONObject().put("profileName", profile), 6000);
            }

            // 5. Optional scene collection switch
            String coll = req.optString("sceneCollection", "").trim();
            if (!coll.isEmpty() && !coll.equals(current.optString("sceneCollection", ""))) {
                callRequest("SetCurrentSceneCollection", new JSONObject().put("sceneCollectionName", coll), 6000);
            }

            // Reject edits to encoder/audio/format fields that OBS WebSocket v5 cannot configure remotely
            List<String> unsupportedChanged = new ArrayList<>();
            if (req.has("vBitrate") && req.optInt("vBitrate", current.optInt("vBitrate", 6000)) != current.optInt("vBitrate", 6000)) unsupportedChanged.add("bitrate de video");
            if (req.has("aBitrate") && req.optInt("aBitrate", current.optInt("aBitrate", 160)) != current.optInt("aBitrate", 160)) unsupportedChanged.add("bitrate de audio");
            if (req.has("encoder") && !req.optString("encoder", current.optString("encoder", "")).equals(current.optString("encoder", ""))) unsupportedChanged.add("codificador");
            if (req.has("recFormat") && !req.optString("recFormat", current.optString("recFormat", "")).equals(current.optString("recFormat", ""))) unsupportedChanged.add("formato de grabación");
            if (req.has("sampleRate") && req.optInt("sampleRate", current.optInt("sampleRate", 48000)) != current.optInt("sampleRate", 48000)) unsupportedChanged.add("frecuencia de muestreo");
            if (req.has("channels") && !req.optString("channels", current.optString("channels", "")).equals(current.optString("channels", ""))) unsupportedChanged.add("canales de audio");

            pcStateDirty = true;
            if (!unsupportedChanged.isEmpty()) {
                return errorResult("Algunos ajustes no son editables remotamente en OBS PC: " + String.join(", ", unsupportedChanged));
            }
            return new JSONObject().put("ok", true).toString();
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 8. Unified Native / Qt Dispatcher (single JNI entrypoint)
    // -------------------------------------------------------------------------

    public String dispatchOp(Context ctx, String op, String a1, String a2, String a3, Set<String> localFilterIds) {
        if (op == null) return errorResult("Operación nula");
        try {
            switch (op) {
                case "status":
                    return getStatusJson();
                case "saved_config":
                    return ctx != null ? loadSavedConfigJson(ctx) : "{\"host\":\"\",\"port\":4455,\"password\":\"\",\"recent\":[]}";
                case "connect": {
                    int p = 4455;
                    try { if (a2 != null && !a2.isEmpty()) p = Integer.parseInt(a2.trim()); } catch (Throwable ignored) {}
                    String res = connect(a1 != null ? a1 : "", p, a3 != null ? a3 : "");
                    try {
                        JSONObject j = new JSONObject(res);
                        if (j.optBoolean("ok", false) && ctx != null) {
                            saveConfig(ctx, j.optString("host", a1), j.optInt("port", p), a3 != null ? a3 : "");
                        }
                    } catch (Throwable ignored) {}
                    return res;
                }
                case "disconnect":
                    return disconnect();
                case "state":
                    return getUnifiedStudioStateJson(localFilterIds);
                case "audio_levels":
                    return getAudioLevelsJson();
                case "screenshot": {
                    int w = 1280, q = 88;
                    try { if (a2 != null && !a2.isEmpty()) w = Integer.parseInt(a2.trim()); } catch (Throwable ignored) {}
                    try { if (a3 != null && !a3.isEmpty()) q = Integer.parseInt(a3.trim()); } catch (Throwable ignored) {}
                    return getScreenshotJson(a1 != null ? a1 : "", w, 0, q);
                }
                case "collections":
                    return getCollectionsJson();
                case "catalog":
                    return getCatalogJson(localFilterIds);
                case "filters":
                    return getFiltersArrayJson(a1 != null ? a1 : "");
                case "source_filters":
                    return getSourceFiltersJson(a1 != null ? a1 : "", localFilterIds);
                case "filter_detail":
                    return getFilterDetailJson(a1 != null ? a1 : "", a2 != null ? a2 : "", a3 != null ? a3 : "");
                case "filter_action":
                    return filterActionJson(a1 != null ? a1 : "{}");
                case "properties":
                    return getPropertiesJson(a1 != null ? a1 : "", a2 != null ? a2 : "");
                case "update_properties":
                    return updatePropertiesJson(a1 != null ? a1 : "", a2 != null ? a2 : "", a3 != null ? a3 : "{}");
                case "action":
                    return executeActionJson(a1 != null ? a1 : "{}");
                case "scene_source_action":
                    return sceneSourceActionJson(a1 != null ? a1 : "{}");
                case "settings":
                    return getSettingsJson();
                case "save_settings":
                    return saveSettingsJson(a1 != null ? a1 : "{}");
                default:
                    return errorResult("Operación remota desconocida: " + op);
            }
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private JSONObject getDefaultFilterSettings(String kind) {
        if (kind == null || kind.isEmpty()) return new JSONObject();
        JSONObject cached = defaultFilterSettingsCache.get(kind);
        if (cached != null) return cached;
        try {
            JSONObject resp = callRequest("GetSourceFilterDefaultSettings",
                new JSONObject().put("filterKind", kind), 4000);
            JSONObject def = resp.optJSONObject("defaultFilterSettings");
            if (def != null) {
                defaultFilterSettingsCache.put(kind, def);
                return def;
            }
        } catch (Throwable ignored) {}
        return new JSONObject();
    }

    private JSONObject getDefaultInputSettings(String kind) {
        if (kind == null || kind.isEmpty()) return new JSONObject();
        JSONObject cached = defaultInputSettingsCache.get(kind);
        if (cached != null) return cached;
        try {
            JSONObject resp = callRequest("GetInputDefaultSettings",
                new JSONObject().put("inputKind", kind), 4000);
            JSONObject def = resp.optJSONObject("defaultInputSettings");
            if (def != null) {
                defaultInputSettingsCache.put(kind, def);
                return def;
            }
        } catch (Throwable ignored) {}
        return new JSONObject();
    }

    private static JSONObject mergeJsonObjects(JSONObject defaults, JSONObject current) throws Exception {
        JSONObject merged = new JSONObject();
        if (defaults != null) {
            Iterator<String> defIt = defaults.keys();
            while (defIt.hasNext()) {
                String k = defIt.next();
                merged.put(k, defaults.opt(k));
            }
        }
        if (current != null) {
            Iterator<String> curIt = current.keys();
            while (curIt.hasNext()) {
                String k = curIt.next();
                merged.put(k, current.opt(k));
            }
        }
        return merged;
    }

    private List<String> getOrFetchPcFilterKinds() {
        List<String> cached = this.cachedPcFilterKinds;
        if (cached != null) return cached;
        LinkedHashSet<String> kinds = new LinkedHashSet<>();
        try {
            JSONObject resp = callRequest("GetSourceFilterKindList", null, 5000);
            JSONArray arr = resp.optJSONArray("sourceFilterKinds");
            if (arr != null) {
                for (int i = 0; i < arr.length(); ++i) {
                    String k = arr.optString(i, "");
                    if (!k.isEmpty()) kinds.add(k);
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "GetSourceFilterKindList unavailable, using fallback catalog: " + t.getMessage());
        }
        if (kinds.isEmpty()) {
            kinds.addAll(BUILTIN_COMMON_FILTERS);
        }
        List<String> list = new ArrayList<>(kinds);
        this.cachedPcFilterKinds = list;
        return list;
    }

    private List<String> getOrFetchPcInputKinds() {
        List<String> cached = this.cachedPcInputKinds;
        if (cached != null) return cached;
        LinkedHashSet<String> kinds = new LinkedHashSet<>();
        try {
            JSONObject resp = callRequest("GetInputKindList", new JSONObject().put("unversioned", false), 5000);
            JSONArray arr = resp.optJSONArray("inputKinds");
            if (arr != null) {
                for (int i = 0; i < arr.length(); ++i) {
                    String k = arr.optString(i, "");
                    if (!k.isEmpty()) kinds.add(k);
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "GetInputKindList unavailable, using fallback: " + t.getMessage());
        }
        if (kinds.isEmpty()) {
            kinds.addAll(KNOWN_INPUTS.keySet());
        }
        List<String> list = new ArrayList<>(kinds);
        this.cachedPcInputKinds = list;
        return list;
    }

    private JSONArray buildFilterKindsArray(Set<String> localFilterKinds) {
        List<String> kinds = getOrFetchPcFilterKinds();
        List<JSONObject> commonList = new ArrayList<>();
        List<JSONObject> pcOnlyList = new ArrayList<>();
        for (String id : kinds) {
            try {
                boolean isCommon = isCommonFilter(id, localFilterKinds);
                JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("label", friendlyFilterLabel(id));
                o.put("category", filterCategory(id));
                o.put("common", isCommon);
                if (isCommon) commonList.add(o);
                else pcOnlyList.add(o);
            } catch (Throwable ignored) {}
        }
        Collections.sort(commonList, (a, b) -> a.optString("label", "").compareToIgnoreCase(b.optString("label", "")));
        Collections.sort(pcOnlyList, (a, b) -> a.optString("label", "").compareToIgnoreCase(b.optString("label", "")));
        JSONArray out = new JSONArray();
        for (JSONObject o : commonList) out.put(o);
        for (JSONObject o : pcOnlyList) out.put(o);
        return out;
    }

    private static boolean isCommonFilter(String kind, Set<String> localFilterKinds) {
        if (kind == null || kind.isEmpty()) return false;
        if (localFilterKinds != null && localFilterKinds.contains(kind)) return true;
        return BUILTIN_COMMON_FILTERS.contains(kind);
    }

    private static String friendlyFilterLabel(String kind) {
        if (kind == null || kind.isEmpty()) return "Filtro";
        String[] known = KNOWN_FILTERS.get(kind);
        if (known != null) return known[0];
        String clean = kind;
        if (clean.endsWith("_filter_v2")) clean = clean.substring(0, clean.length() - 10);
        else if (clean.endsWith("_filter")) clean = clean.substring(0, clean.length() - 7);
        return prettifyId(clean);
    }

    private static String prettifyId(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String[] parts = raw.replace('.', '_').replace('-', '_').split("_+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) sb.append(p.substring(1));
        }
        return sb.length() > 0 ? sb.toString() : raw;
    }

    private static String filterCategory(String kind) {
        if (kind == null) return "video";
        String[] known = KNOWN_FILTERS.get(kind);
        if (known != null) return known[1];
        String lower = kind.toLowerCase(Locale.US);
        if (lower.contains("audio") || lower.contains("noise") || lower.contains("gain")
            || lower.contains("compressor") || lower.contains("limiter") || lower.contains("eq")
            || lower.contains("expander") || lower.contains("vst") || lower.contains("polarity")) {
            return "audio";
        }
        return "video";
    }

    private static boolean isInputVideoCapable(String kind) {
        if (kind == null) return true;
        Object[] known = KNOWN_INPUTS.get(kind);
        if (known != null) return (Boolean) known[1];
        String lower = kind.toLowerCase(Locale.US);
        return !(lower.contains("wasapi_") || lower.contains("coreaudio_") || lower.contains("pulse_")
            || lower.contains("alsa_") || lower.contains("jack_") || lower.contains("audio_input")
            || lower.contains("audio_output"));
    }

    private static boolean isInputAudioCapable(String kind) {
        if (kind == null) return false;
        Object[] known = KNOWN_INPUTS.get(kind);
        if (known != null) return (Boolean) known[2];
        String lower = kind.toLowerCase(Locale.US);
        return lower.contains("audio") || lower.contains("wasapi") || lower.contains("mic")
            || lower.contains("browser") || lower.contains("ffmpeg") || lower.contains("vlc")
            || lower.contains("ndi") || lower.contains("dshow");
    }

    private static int parseBoundsType(String s) {
        if (s == null) return 0;
        switch (s) {
            case "OBS_BOUNDS_STRETCH": return 1;
            case "OBS_BOUNDS_SCALE_INNER": return 2;
            case "OBS_BOUNDS_SCALE_OUTER": return 3;
            case "OBS_BOUNDS_SCALE_TO_WIDTH": return 4;
            case "OBS_BOUNDS_SCALE_TO_HEIGHT": return 5;
            case "OBS_BOUNDS_MAX_ONLY": return 6;
            default: return 0;
        }
    }

    private static String boundsTypeToString(int t) {
        switch (t) {
            case 1: return "OBS_BOUNDS_STRETCH";
            case 2: return "OBS_BOUNDS_SCALE_INNER";
            case 3: return "OBS_BOUNDS_SCALE_OUTER";
            case 4: return "OBS_BOUNDS_SCALE_TO_WIDTH";
            case 5: return "OBS_BOUNDS_SCALE_TO_HEIGHT";
            case 6: return "OBS_BOUNDS_MAX_ONLY";
            default: return "OBS_BOUNDS_NONE";
        }
    }

    private static int parseMonitorType(String s) {
        if ("OBS_MONITORING_TYPE_MONITOR_ONLY".equals(s)) return 1;
        if ("OBS_MONITORING_TYPE_MONITOR_AND_OUTPUT".equals(s)) return 2;
        return 0;
    }

    private static int parseAudioTracksMask(JSONObject tracks) {
        if (tracks == null) return 63;
        int mask = 0;
        for (int t = 1; t <= 6; ++t) {
            if (tracks.optBoolean(String.valueOf(t), false)) mask |= (1 << (t - 1));
        }
        return mask;
    }

    private static boolean batchResponseOk(JSONArray results, int idx) {
        if (results == null || idx < 0 || idx >= results.length()) return false;
        JSONObject r = results.optJSONObject(idx);
        if (r == null) return false;
        JSONObject st = r.optJSONObject("requestStatus");
        return st != null && st.optBoolean("result", false);
    }

    private static JSONObject batchResponseData(JSONArray results, int idx) {
        if (results == null || idx < 0 || idx >= results.length()) return new JSONObject();
        JSONObject r = results.optJSONObject(idx);
        if (r == null) return new JSONObject();
        JSONObject rd = r.optJSONObject("responseData");
        return rd != null ? rd : new JSONObject();
    }

    private static String errorResult(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("connected", false);
            o.put("error", msg != null && !msg.isEmpty() ? msg : "Error de conexión con OBS PC");
        } catch (Throwable ignored) {}
        return o.toString();
    }

    static String computeObsAuth(String password, String salt, String challenge) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String secret = Base64.encodeToString(
            sha.digest((password + salt).getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        sha.reset();
        return Base64.encodeToString(
            sha.digest((secret + challenge).getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    private static String computeWsAccept(String wsKey) throws Exception {
        return Rfc6455Transport.computeAccept(wsKey);
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (buf.size() < 16384) {
            int b = in.read();
            if (b < 0) return null;
            buf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        return buf.toString("ISO-8859-1");
    }

    private void sendClientFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        Rfc6455Transport.sendClientFrame(out, opcode, payload, rng);
    }

    private static Rfc6455Transport.WsFrame readMessage(InputStream in) throws IOException {
        return Rfc6455Transport.readMessage(in, MAX_FRAME_BYTES);
    }

    private static int parseCloseCode(byte[] payload) {
        return Rfc6455Transport.parseCloseCode(payload);
    }
}
