// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import org.obsandroid.port.NativeChatRenderer.ChatMessage;
import org.obsandroid.port.NativeChatRenderer.Config;
import org.obsandroid.port.NativeChatRenderer.Segment;

/**
 * Native Live Chat Engine for OBS Android.
 * - Twitch: pure native RFC 6455 TLS WebSocket (zero WebView, zero login, real-time badges & emotes).
 * - Kick: pure native Pusher TLS WebSocket (auto-falls back to headless DOM extractor if Cloudflare blocks API).
 * - YouTube / Generic chats: lightweight headless DOM MutationObserver extractor (no VirtualDisplay/PixelCopy).
 * - Rendering: 100% native Android Canvas -> ARGB_8888 Bitmap -> OBS texture via NativeBridge.pushBrowserBitmap.
 */
public final class NativeChatManager {
    private static final String TAG = "ObsNativeChat";
    private static final int MAX_MESSAGES = 36;
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final HandlerThread sRenderThread = new HandlerThread("OBS-NativeChat");
    private static final Handler sRender;

    static {
        sRenderThread.start();
        sRender = new Handler(sRenderThread.getLooper());
    }

    private static final Map<Long, ChatInstance> sInstances = new ConcurrentHashMap<>();

    static void trimMemory(boolean critical) {
        NativeChatRenderer.trimCache(critical);
    }

    public static void createOrUpdate(long id, String url, int style, int fontPx, int bgOpacity,
                                      String accentHex, int width, int height, boolean visible) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.get(id);
            boolean isNew = (inst == null);
            if (isNew) {
                inst = new ChatInstance(id);
                sInstances.put(id, inst);
            }
            inst.cfg.style = Math.max(0, Math.min(9, style));
            inst.cfg.fontPx = Math.max(12, Math.min(72, fontPx));
            inst.cfg.bgOpacity = Math.max(0, Math.min(100, bgOpacity));
            inst.cfg.accentColor = parseHexColor(accentHex, Color.rgb(56, 189, 248));
            inst.cfg.width = Math.max(120, Math.min(1920, width));
            inst.cfg.height = Math.max(120, Math.min(1920, height));
            inst.visible = visible;

            String normUrl = url != null ? url.trim() : "";
            boolean urlChanged = isNew || !normUrl.equals(inst.rawUrl);
            inst.rawUrl = normUrl;

            if (urlChanged) {
                inst.restartTransport();
            }
            inst.requestRender();
        });
    }

    public static void setVisible(long id, boolean visible) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed) return;
            inst.visible = visible;
            if (visible) inst.requestRender();
        });
    }

    public static void reload(long id) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed) return;
            inst.restartTransport();
            inst.requestRender();
        });
    }

    public static void interact(long id) {
        sMain.post(() -> {
            Activity act = ObsHost.getActiveActivity();
            ChatInstance inst = sInstances.get(id);
            if (act == null || act.isFinishing() || inst == null || inst.destroyed) return;
            if (inst.extractorWebView == null) {
                Toast.makeText(act, inst.rawUrl.isEmpty()
                    ? "Pega primero una URL de chat en Propiedades"
                    : "Conectado por WebSocket nativo (no requiere iniciar sesión)",
                    Toast.LENGTH_SHORT).show();
                return;
            }
            inst.openInteractDialog(act);
        });
    }

    public static void destroy(long id) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.remove(id);
            if (inst != null) inst.shutdown();
        });
    }

    public static void destroyAll() {
        sRender.post(() -> {
            List<ChatInstance> all = new ArrayList<>(sInstances.values());
            sInstances.clear();
            for (ChatInstance inst : all) inst.shutdown();
        });
    }

    private static int parseHexColor(String hex, int fallback) {
        if (hex == null || hex.isEmpty()) return fallback;
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        if (clean.length() != 6) return fallback;
        try {
            return 0xFF000000 | Integer.parseInt(clean, 16);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    // ==================== Chat Instance ====================

    private static final class ChatInstance {
        final long id;
        final Config cfg = new Config();
        final NativeChatRenderer renderer = new NativeChatRenderer();
        final LinkedList<ChatMessage> messages = new LinkedList<>();
        final Set<String> seenIds = new HashSet<>();

        volatile boolean visible = true;
        volatile boolean destroyed = false;
        String rawUrl = "";
        int transportGen = 0;

        Bitmap frameBitmap;
        boolean renderQueued = false;

        // Transports
        Thread wsThread;
        volatile SimpleWebSocket activeWs;
        WebView extractorWebView;
        Dialog interactDialog;

        int demoIndex = 0;
        final Runnable demoTick = new Runnable() {
            @Override
            public void run() {
                if (destroyed || !rawUrl.isEmpty()) return;
                pushDemoMessage();
                sRender.postDelayed(this, 3400);
            }
        };

        final Runnable renderRunnable = new Runnable() {
            @Override
            public void run() {
                renderQueued = false;
                if (destroyed || !visible) return;
                renderNow();
            }
        };

        ChatInstance(long id) {
            this.id = id;
        }

        void requestRender() {
            if (destroyed || !visible) return;
            if (!renderQueued) {
                renderQueued = true;
                sRender.post(renderRunnable);
            }
        }

        void renderNow() {
            int w = Math.max(120, Math.min(1920, cfg.width));
            int h = Math.max(120, Math.min(1920, cfg.height));
            if (frameBitmap == null || frameBitmap.isRecycled() ||
                    frameBitmap.getWidth() != w || frameBitmap.getHeight() != h) {
                if (frameBitmap != null && !frameBitmap.isRecycled()) frameBitmap.recycle();
                frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            }
            long now = SystemClock.uptimeMillis();
            boolean stillAnimating = renderer.render(frameBitmap, messages, cfg, now, this::requestRender);
            NativeBridge.pushBrowserBitmap(id, frameBitmap);
            if (stillAnimating && !destroyed && visible && !renderQueued) {
                renderQueued = true;
                sRender.postDelayed(renderRunnable, 33); // ~30 FPS only during 280ms entrance animation
            }
        }

        void setStatus(String text) {
            sRender.post(() -> {
                if (destroyed) return;
                // Only show status pill while no real chat messages have arrived yet
                boolean hasReal = false;
                for (ChatMessage m : messages) {
                    if (!m.isSystemStatus) { hasReal = true; break; }
                }
                if (hasReal) return;
                messages.clear();
                messages.add(new ChatMessage("status", "", cfg.accentColor, "", "",
                    Collections.singletonList(Segment.text(text)), SystemClock.uptimeMillis(), true));
                requestRender();
            });
        }

        void pushMessage(ChatMessage msg) {
            sRender.post(() -> {
                if (destroyed) return;
                if (msg.id != null && !msg.id.isEmpty() && !seenIds.add(msg.id)) return;
                // Clear status pill on first real message
                if (!msg.isSystemStatus) {
                    messages.removeIf(m -> m.isSystemStatus);
                }
                messages.addLast(msg);
                while (messages.size() > MAX_MESSAGES) {
                    messages.removeFirst();
                }
                if (seenIds.size() > 400) {
                    seenIds.clear();
                    for (ChatMessage m : messages) {
                        if (m.id != null && !m.id.isEmpty()) seenIds.add(m.id);
                    }
                }
                requestRender();
            });
        }

        void stopTransports() {
            transportGen++;
            sRender.removeCallbacks(demoTick);
            SimpleWebSocket ws = activeWs;
            activeWs = null;
            if (ws != null) ws.closeQuietly();
            if (wsThread != null) {
                wsThread.interrupt();
                wsThread = null;
            }
            sMain.post(this::destroyExtractorOnMain);
        }

        void restartTransport() {
            stopTransports();
            messages.clear();
            seenIds.clear();
            final int gen = transportGen;

            if (rawUrl.isEmpty()) {
                demoIndex = 0;
                for (int i = 0; i < 4; i++) pushDemoMessage();
                sRender.postDelayed(demoTick, 3400);
                return;
            }

            String url = rawUrl.contains("://") ? rawUrl : ("https://" + rawUrl);
            String twitchChannel = extractTwitchChannel(url);
            if (twitchChannel != null) {
                Log.i(TAG, "Starting native Twitch WebSocket id=" + id + " channel=" + twitchChannel);
                setStatus("Conectando a Twitch (#" + twitchChannel + ")...");
                startTwitchWebSocket(twitchChannel, gen);
                return;
            }

            String kickChannel = extractKickChannel(url);
            if (kickChannel != null) {
                Log.i(TAG, "Starting native Kick WebSocket id=" + id + " channel=" + kickChannel);
                setStatus("Conectando a Kick (" + kickChannel + ")...");
                startKickWebSocketOrFallback(kickChannel, gen);
                return;
            }

            String targetUrl = normalizeYoutubeChatUrl(url);
            String host = "";
            try { host = Uri.parse(targetUrl).getHost(); } catch (Throwable ignored) {}
            Log.i(TAG, "Starting headless DOM chat extractor id=" + id + " host=" + host);
            setStatus("Conectando al chat (" + (host != null && !host.isEmpty() ? host : "en vivo") + ")...");
            sMain.post(() -> startExtractorOnMain(targetUrl, gen));
        }

        void shutdown() {
            destroyed = true;
            sRender.removeCallbacks(renderRunnable);
            stopTransports();
            if (frameBitmap != null && !frameBitmap.isRecycled()) {
                frameBitmap.recycle();
                frameBitmap = null;
            }
        }

        // ---------- Demo Messages ----------
        private static final String[][] DEMO_ITEMS = {
            {"MOD", "AlexGG", "#38BDF8", "¡Bienvenidos al directo! 🔥"},
            {"VIP", "LunaPlay", "#A855F7", "Motor nativo a 60 FPS sin recortes ✨"},
            {"", "Carlos_99", "#22C55E", "Pega tu link de Twitch, YouTube o Kick en Propiedades 🎮"},
            {"SUB", "SofiStream", "#EC4899", "¡Todos los diseños se ven idénticos ahora! 👏"}
        };

        void pushDemoMessage() {
            String[] d = DEMO_ITEMS[demoIndex % DEMO_ITEMS.length];
            int idx = demoIndex++;
            ChatMessage m = new ChatMessage(
                "demo-" + idx, d[1], parseHexColor(d[2], cfg.accentColor), d[0], "",
                Collections.singletonList(Segment.text(d[3])), SystemClock.uptimeMillis(), false);
            pushMessage(m);
        }

        // ---------- Twitch Pure Native WebSocket ----------
        void startTwitchWebSocket(String channel, int gen) {
            Thread t = new Thread(() -> {
                long backoffMs = 1500;
                while (!destroyed && transportGen == gen) {
                    SimpleWebSocket ws = null;
                    try {
                        ws = SimpleWebSocket.connect("irc-ws.chat.twitch.tv", 443, "/");
                        activeWs = ws;
                        int anon = 10000 + new Random().nextInt(89999);
                        ws.sendText("CAP REQ :twitch.tv/tags twitch.tv/commands");
                        ws.sendText("PASS SCHMOOPIIE");
                        ws.sendText("NICK justinfan" + anon);
                        ws.sendText("JOIN #" + channel);
                        backoffMs = 1500;
                        setStatus("Conectado a Twitch (#" + channel + ") — esperando mensajes...");

                        String frame;
                        while (!destroyed && transportGen == gen && (frame = ws.readTextFrame()) != null) {
                            for (String line : frame.split("\r?\n")) {
                                if (line.isEmpty()) continue;
                                if (line.startsWith("PING")) {
                                    ws.sendText("PONG" + line.substring(4));
                                } else if (line.contains(" PRIVMSG ")) {
                                    ChatMessage parsed = parseTwitchPrivMsg(line);
                                    if (parsed != null) pushMessage(parsed);
                                }
                            }
                        }
                    } catch (Throwable err) {
                        if (!destroyed && transportGen == gen) {
                            Log.w(TAG, "Twitch WS reconnecting (" + err.getClass().getSimpleName() + ")");
                        }
                    } finally {
                        if (ws != null) ws.closeQuietly();
                        if (activeWs == ws) activeWs = null;
                    }
                    if (destroyed || transportGen != gen) break;
                    try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                    backoffMs = Math.min(15000, backoffMs * 2);
                }
            }, "OBS-TwitchChat-" + id);
            t.setDaemon(true);
            wsThread = t;
            t.start();
        }

        private ChatMessage parseTwitchPrivMsg(String line) {
            Map<String, String> tags = new HashMap<>();
            int pos = 0;
            if (line.startsWith("@")) {
                int sp = line.indexOf(' ');
                if (sp < 0) return null;
                String tagStr = line.substring(1, sp);
                for (String kv : tagStr.split(";")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) tags.put(kv.substring(0, eq), kv.substring(eq + 1));
                }
                pos = sp + 1;
            }
            int privIdx = line.indexOf(" PRIVMSG ", pos);
            if (privIdx < 0) return null;
            int msgColon = line.indexOf(" :", privIdx + 9);
            if (msgColon < 0) return null;
            String text = line.substring(msgColon + 2);
            if (text.startsWith("\u0001ACTION ") && text.endsWith("\u0001")) {
                text = text.substring(8, text.length() - 1);
            }

            String author = tags.get("display-name");
            if (author == null || author.isEmpty()) {
                int bang = line.indexOf('!', pos);
                if (bang > pos + 1 && line.charAt(pos) == ':') {
                    author = line.substring(pos + 1, bang);
                } else {
                    author = "Usuario";
                }
            }

            int color = parseHexColor(tags.get("color"), NativeChatRenderer.colorForName(author));
            String badge = "";
            String badges = tags.get("badges");
            if (badges != null) {
                if (badges.contains("broadcaster/")) badge = "HOST";
                else if (badges.contains("moderator/")) badge = "MOD";
                else if (badges.contains("vip/")) badge = "VIP";
                else if (badges.contains("subscriber/") || badges.contains("founder/")) badge = "SUB";
            }

            List<Segment> segs = parseTwitchEmotes(text, tags.get("emotes"));
            String msgId = tags.get("id");
            if (msgId == null || msgId.isEmpty()) msgId = "tw-" + SystemClock.uptimeMillis() + "-" + author;
            return new ChatMessage(msgId, author, color, badge, "", segs, SystemClock.uptimeMillis(), false);
        }

        private static List<Segment> parseTwitchEmotes(String text, String emotesTag) {
            if (emotesTag == null || emotesTag.isEmpty()) {
                return Collections.singletonList(Segment.text(text));
            }
            List<int[]> spans = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (String entry : emotesTag.split("/")) {
                int colon = entry.indexOf(':');
                if (colon <= 0) continue;
                String emoteId = entry.substring(0, colon);
                for (String range : entry.substring(colon + 1).split(",")) {
                    int dash = range.indexOf('-');
                    if (dash <= 0) continue;
                    try {
                        int s = Integer.parseInt(range.substring(0, dash));
                        int e = Integer.parseInt(range.substring(dash + 1));
                        if (s >= 0 && e >= s && e < text.length()) {
                            spans.add(new int[]{s, e, ids.size()});
                            ids.add(emoteId);
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (spans.isEmpty()) return Collections.singletonList(Segment.text(text));
            spans.sort(Comparator.comparingInt(a -> a[0]));

            List<Segment> out = new ArrayList<>();
            int cursor = 0;
            for (int[] sp : spans) {
                int s = sp[0], e = sp[1];
                if (s < cursor) continue;
                if (s > cursor) out.add(Segment.text(text.substring(cursor, s)));
                String eid = ids.get(sp[2]);
                String url = "https://static-cdn.jtvnw.net/emoticons/v2/" + eid + "/default/dark/2.0";
                out.add(Segment.emote(url, text.substring(s, e + 1)));
                cursor = e + 1;
            }
            if (cursor < text.length()) out.add(Segment.text(text.substring(cursor)));
            return out;
        }

        // ---------- Kick Pure Native Pusher WebSocket (+ Headless Fallback) ----------
        private static final Pattern KICK_EMOTE_RE = Pattern.compile("\\[emote:(\\d+):([^\\]]+)\\]");

        void startKickWebSocketOrFallback(String channel, int gen) {
            Thread t = new Thread(() -> {
                long chatroomId = fetchKickChatroomId(channel);
                if (destroyed || transportGen != gen) return;
                if (chatroomId <= 0) {
                    Log.i(TAG, "Kick REST blocked/unavailable, falling back to headless DOM extractor for " + channel);
                    String popout = "https://kick.com/popout/" + channel + "/chat";
                    sMain.post(() -> startExtractorOnMain(popout, gen));
                    return;
                }
                long backoffMs = 2000;
                while (!destroyed && transportGen == gen) {
                    SimpleWebSocket ws = null;
                    try {
                        ws = SimpleWebSocket.connect("ws-us2.pusher.com", 443,
                            "/app/32cbd69e4b950bf97679?protocol=7&client=js&version=8.4.0&flash=false");
                        activeWs = ws;
                        ws.sendText("{\"event\":\"pusher:subscribe\",\"data\":{\"auth\":\"\",\"channel\":\"chatrooms."
                            + chatroomId + ".v2\"}}");
                        backoffMs = 2000;
                        setStatus("Conectado a Kick (" + channel + ") — esperando mensajes...");

                        long lastPing = SystemClock.uptimeMillis();
                        String frame;
                        while (!destroyed && transportGen == gen && (frame = ws.readTextFrame()) != null) {
                            if (SystemClock.uptimeMillis() - lastPing > 55000) {
                                ws.sendText("{\"event\":\"pusher:ping\",\"data\":{}}");
                                lastPing = SystemClock.uptimeMillis();
                            }
                            parseKickPusherFrame(frame);
                        }
                    } catch (Throwable err) {
                        if (!destroyed && transportGen == gen) {
                            Log.w(TAG, "Kick WS reconnecting (" + err.getClass().getSimpleName() + ")");
                        }
                    } finally {
                        if (ws != null) ws.closeQuietly();
                        if (activeWs == ws) activeWs = null;
                    }
                    if (destroyed || transportGen != gen) break;
                    try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                    backoffMs = Math.min(15000, backoffMs * 2);
                }
            }, "OBS-KickChat-" + id);
            t.setDaemon(true);
            wsThread = t;
            t.start();
        }

        private static long fetchKickChatroomId(String channel) {
            HttpURLConnection conn = null;
            try {
                URL u = new URL("https://kick.com/api/v2/channels/" + Uri.encode(channel));
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36");
                if (conn.getResponseCode() != 200) return -1;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream is = conn.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                }
                JSONObject obj = new JSONObject(bos.toString("UTF-8"));
                JSONObject cr = obj.optJSONObject("chatroom");
                return cr != null ? cr.optLong("id", -1) : -1;
            } catch (Throwable ignored) {
                return -1;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private void parseKickPusherFrame(String frame) {
            try {
                JSONObject root = new JSONObject(frame);
                String ev = root.optString("event", "");
                if (!ev.contains("ChatMessageEvent")) return;
                String dataStr = root.optString("data", "");
                if (dataStr.isEmpty()) return;
                JSONObject data = new JSONObject(dataStr);
                String msgId = data.optString("id", "kick-" + SystemClock.uptimeMillis());
                String content = data.optString("content", "");
                JSONObject sender = data.optJSONObject("sender");
                String author = sender != null ? sender.optString("username", "Usuario") : "Usuario";
                String colorStr = "";
                String badge = "";
                if (sender != null) {
                    JSONObject ident = sender.optJSONObject("identity");
                    if (ident != null) {
                        colorStr = ident.optString("color", "");
                        JSONArray badges = ident.optJSONArray("badges");
                        if (badges != null) {
                            for (int i = 0; i < badges.length(); i++) {
                                JSONObject b = badges.optJSONObject(i);
                                String type = b != null ? b.optString("type", "") : "";
                                if ("broadcaster".equals(type)) { badge = "HOST"; break; }
                                if ("moderator".equals(type)) badge = "MOD";
                                else if ("vip".equals(type) && badge.isEmpty()) badge = "VIP";
                                else if (type.contains("sub") && badge.isEmpty()) badge = "SUB";
                            }
                        }
                    }
                }
                int color = parseHexColor(colorStr, NativeChatRenderer.colorForName(author));
                List<Segment> segs = parseKickEmotes(content);
                pushMessage(new ChatMessage(msgId, author, color, badge, "", segs, SystemClock.uptimeMillis(), false));
            } catch (Throwable ignored) {}
        }

        private static List<Segment> parseKickEmotes(String content) {
            List<Segment> out = new ArrayList<>();
            Matcher m = KICK_EMOTE_RE.matcher(content);
            int last = 0;
            while (m.find()) {
                if (m.start() > last) out.add(Segment.text(content.substring(last, m.start())));
                String eid = m.group(1);
                String name = m.group(2);
                out.add(Segment.emote("https://files.kick.com/emotes/" + eid + "/fullsize", ":" + name + ":"));
                last = m.end();
            }
            if (last < content.length()) out.add(Segment.text(content.substring(last)));
            if (out.isEmpty()) out.add(Segment.text(content));
            return out;
        }

        // ---------- Zero-Render Headless DOM Extractor (YouTube / Kick fallback / Generic) ----------
        @SuppressLint("SetJavaScriptEnabled")
        void startExtractorOnMain(String url, int gen) {
            destroyExtractorOnMain();
            if (destroyed || transportGen != gen) return;
            Context ctx = ObsHost.getActiveActivity();
            if (ctx == null) ctx = ObsHost.getAppContext();
            if (ctx == null) return;

            WebView wv = new WebView(ctx);
            WebSettings ws = wv.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setDatabaseEnabled(true);
            ws.setMediaPlaybackRequiresUserGesture(true);
            String ua = ws.getUserAgentString();
            if (ua != null) {
                ws.setUserAgentString(ua.replace("Mobile ", "").replace("; wv", ""));
            }
            try {
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(wv, true);
            } catch (Throwable ignored) {}

            final int myGen = gen;
            wv.addJavascriptInterface(new Object() {
                @JavascriptInterface
                public void onMessage(String json) {
                    if (destroyed || transportGen != myGen || json == null) return;
                    parseExtractedJson(json);
                }

                @JavascriptInterface
                public void onStatus(String text) {
                    if (destroyed || transportGen != myGen || text == null || text.isEmpty()) return;
                    setStatus(text);
                }
            }, "ObsNativeChat");

            wv.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String loadedUrl) {
                    super.onPageFinished(view, loadedUrl);
                    if (destroyed || transportGen != myGen) return;
                    view.evaluateJavascript(DOM_EXTRACTOR_JS, null);
                    // Re-ensure observer after SPA hydration
                    sMain.postDelayed(() -> {
                        if (!destroyed && transportGen == myGen && extractorWebView == view) {
                            view.evaluateJavascript(DOM_EXTRACTOR_JS, null);
                        }
                    }, 2200);
                }
            });

            extractorWebView = wv;
            wv.loadUrl(url);
        }

        void destroyExtractorOnMain() {
            if (interactDialog != null && interactDialog.isShowing()) {
                try { interactDialog.dismiss(); } catch (Throwable ignored) {}
                interactDialog = null;
            }
            if (extractorWebView != null) {
                try {
                    ViewGroup p = (ViewGroup) extractorWebView.getParent();
                    if (p != null) p.removeView(extractorWebView);
                    extractorWebView.stopLoading();
                    extractorWebView.loadUrl("about:blank");
                    extractorWebView.destroy();
                } catch (Throwable ignored) {}
                extractorWebView = null;
            }
        }

        void openInteractDialog(Activity act) {
            if (extractorWebView == null) return;
            if (interactDialog != null && interactDialog.isShowing()) return;

            float d = act.getResources().getDisplayMetrics().density;
            int pad = Math.round(8 * d);

            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.parseColor("#1D1F27"));

            LinearLayout bar = new LinearLayout(act);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(pad, Math.round(4 * d), pad, Math.round(4 * d));
            bar.setBackgroundColor(Color.parseColor("#2A2E39"));

            TextView title = new TextView(act);
            title.setText("Iniciar sesión / Verificar chat");
            title.setTextColor(Color.WHITE);
            title.setTextSize(14f);
            bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button reloadBtn = new Button(act);
            reloadBtn.setText("Recargar");
            reloadBtn.setOnClickListener(v -> {
                if (extractorWebView != null) extractorWebView.reload();
            });
            bar.addView(reloadBtn);

            Button closeBtn = new Button(act);
            closeBtn.setText("Cerrar");
            bar.addView(closeBtn);
            root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout slot = new FrameLayout(act);
            root.addView(slot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            ViewGroup prev = (ViewGroup) extractorWebView.getParent();
            if (prev != null) prev.removeView(extractorWebView);
            extractorWebView.setFocusable(true);
            extractorWebView.setFocusableInTouchMode(true);
            slot.addView(extractorWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            Dialog dlg = new Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar);
            dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dlg.setContentView(root);
            dlg.setCancelable(true);
            closeBtn.setOnClickListener(v -> dlg.dismiss());
            dlg.setOnDismissListener(x -> {
                interactDialog = null;
                if (extractorWebView != null) {
                    ViewGroup cp = (ViewGroup) extractorWebView.getParent();
                    if (cp != null) cp.removeView(extractorWebView);
                    extractorWebView.evaluateJavascript(DOM_EXTRACTOR_JS, null);
                }
                ObsHost.reapplyImmersiveMode(act);
            });

            Window w = dlg.getWindow();
            if (w != null) {
                DisplayMetrics dm = act.getResources().getDisplayMetrics();
                w.setLayout(Math.round(dm.widthPixels * 0.92f), Math.round(dm.heightPixels * 0.88f));
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            interactDialog = dlg;
            dlg.show();
        }

        private void parseExtractedJson(String json) {
            try {
                JSONObject o = new JSONObject(json);
                String msgId = o.optString("id", "dom-" + SystemClock.uptimeMillis());
                String author = o.optString("author", "").trim();
                if (author.isEmpty()) return;
                String colorStr = o.optString("color", "");
                int color = parseCssColor(colorStr, NativeChatRenderer.colorForName(author));
                String badge = o.optString("badge", "").trim();
                String avatar = o.optString("avatar", "").trim();

                List<Segment> segs = new ArrayList<>();
                JSONArray arr = o.optJSONArray("segments");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject s = arr.optJSONObject(i);
                        if (s == null) continue;
                        String em = s.optString("emote", "");
                        String tx = s.optString("text", "");
                        if (!em.isEmpty()) segs.add(Segment.emote(em, tx));
                        else if (!tx.isEmpty()) segs.add(Segment.text(tx));
                    }
                }
                if (segs.isEmpty()) {
                    String plain = o.optString("text", "").trim();
                    if (plain.isEmpty()) return;
                    segs.add(Segment.text(plain));
                }
                pushMessage(new ChatMessage(msgId, author, color, badge, avatar, segs, SystemClock.uptimeMillis(), false));
            } catch (Throwable ignored) {}
        }
    }

    private static int parseCssColor(String css, int fallback) {
        if (css == null || css.isEmpty()) return fallback;
        String s = css.trim();
        if (s.startsWith("#")) return parseHexColor(s, fallback);
        if (s.startsWith("rgb")) {
            try {
                int l = s.indexOf('('), r = s.indexOf(')');
                if (l > 0 && r > l) {
                    String[] parts = s.substring(l + 1, r).split(",");
                    if (parts.length >= 3) {
                        int cr = Integer.parseInt(parts[0].trim());
                        int cg = Integer.parseInt(parts[1].trim());
                        int cb = Integer.parseInt(parts[2].trim());
                        // Ignore near-black or near-white default YouTube light-mode author colors
                        if ((cr < 40 && cg < 40 && cb < 40) || (cr > 240 && cg > 240 && cb > 240)) {
                            return fallback;
                        }
                        return Color.rgb(cr, cg, cb);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return fallback;
    }

    // ==================== URL Normalizers ====================

    private static String extractTwitchChannel(String url) {
        String lower = url.toLowerCase(Locale.US);
        int idx = lower.indexOf("twitch.tv/");
        if (idx < 0) return null;
        String rest = url.substring(idx + 10);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        String[] parts = rest.split("/");
        List<String> clean = new ArrayList<>();
        for (String p : parts) if (!p.isEmpty()) clean.add(p);
        if (clean.isEmpty()) return null;
        String ch;
        if (("popout".equalsIgnoreCase(clean.get(0)) || "embed".equalsIgnoreCase(clean.get(0))) && clean.size() >= 2) {
            ch = clean.get(1);
        } else {
            ch = clean.get(0);
        }
        ch = ch.toLowerCase(Locale.US);
        if (ch.equals("videos") || ch.equals("directory") || ch.equals("moderator") || ch.equals("settings")) {
            return null;
        }
        return ch.replaceAll("[^a-z0-9_]", "");
    }

    private static String extractKickChannel(String url) {
        String lower = url.toLowerCase(Locale.US);
        int idx = lower.indexOf("kick.com/");
        if (idx < 0) return null;
        String rest = url.substring(idx + 9);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        String[] parts = rest.split("/");
        List<String> clean = new ArrayList<>();
        for (String p : parts) if (!p.isEmpty()) clean.add(p);
        if (clean.isEmpty()) return null;
        String ch = "popout".equalsIgnoreCase(clean.get(0)) && clean.size() >= 2 ? clean.get(1) : clean.get(0);
        ch = ch.toLowerCase(Locale.US);
        if (ch.equals("categories") || ch.equals("browse")) return null;
        return ch.replaceAll("[^a-z0-9_-]", "");
    }

    private static String normalizeYoutubeChatUrl(String url) {
        if (url.contains("youtube.com/watch") || url.contains("youtu.be/") || url.contains("youtube.com/live/")) {
            String vid = "";
            int pos = url.indexOf("v=");
            if (pos >= 0) {
                vid = url.substring(pos + 2);
            } else if ((pos = url.indexOf("youtu.be/")) >= 0) {
                vid = url.substring(pos + 9);
            } else if ((pos = url.indexOf("youtube.com/live/")) >= 0) {
                vid = url.substring(pos + 17);
            }
            int end = -1;
            for (int i = 0; i < vid.length(); i++) {
                char c = vid.charAt(i);
                if (c == '&' || c == '?' || c == '#' || c == '/') { end = i; break; }
            }
            if (end >= 0) vid = vid.substring(0, end);
            if (!vid.isEmpty()) {
                return "https://www.youtube.com/live_chat?is_popout=1&v=" + vid;
            }
        }
        return url;
    }

    // ==================== Headless DOM Extractor Script ====================

    private static final String DOM_EXTRACTOR_JS =
        "(function(){"
        + "if(window.__obsNativeChatInstalled) return;"
        + "window.__obsNativeChatInstalled = true;"
        + "var seen = new Set();"
        + "function extractSegments(root){"
        + "  var segs = [];"
        + "  if(!root) return segs;"
        + "  function walk(n){"
        + "    if(n.nodeType === 3){"
        + "      var t = n.nodeValue;"
        + "      if(t && t.length) segs.push({text: t});"
        + "    } else if(n.nodeType === 1){"
        + "      if(n.tagName === 'IMG'){"
        + "        var src = n.currentSrc || n.src || n.getAttribute('src') || '';"
        + "        var alt = n.getAttribute('alt') || '';"
        + "        if(src && src.indexOf('http') === 0) segs.push({emote: src, text: alt});"
        + "        else if(alt) segs.push({text: alt});"
        + "      } else {"
        + "        var kids = n.childNodes;"
        + "        for(var i=0;i<kids.length;i++) walk(kids[i]);"
        + "      }"
        + "    }"
        + "  }"
        + "  walk(root);"
        + "  return segs;"
        + "}"
        + "function sendMsg(id, author, color, badge, avatar, segs){"
        + "  if(!author || !segs || !segs.length) return;"
        + "  if(seen.has(id)) return;"
        + "  seen.add(id);"
        + "  if(seen.size > 500) seen.clear();"
        + "  try{ ObsNativeChat.onMessage(JSON.stringify({id:id, author:author, color:color||'', badge:badge||'', avatar:avatar||'', segments:segs})); }catch(e){}"
        + "}"
        + "function inspectYouTube(el){"
        + "  var id = el.id || ('yt-' + (el.getAttribute('id')||'') + '-' + (el.textContent||'').slice(0,32));"
        + "  var authEl = el.querySelector('#author-name');"
        + "  var msgEl = el.querySelector('#message');"
        + "  if(!authEl) return;"
        + "  var author = (authEl.textContent||'').trim();"
        + "  var badge = '';"
        + "  var atype = authEl.getAttribute('type') || '';"
        + "  if(atype === 'owner') badge = 'HOST';"
        + "  else if(atype === 'moderator') badge = 'MOD';"
        + "  else if(atype === 'member') badge = 'SUB';"
        + "  else if(el.querySelector('yt-live-chat-author-badge-renderer[type=moderator]')) badge = 'MOD';"
        + "  else if(el.querySelector('yt-live-chat-author-badge-renderer[type=owner]')) badge = 'HOST';"
        + "  else if(el.querySelector('yt-live-chat-author-badge-renderer[type=member]')) badge = 'SUB';"
        + "  var img = el.querySelector('#author-photo img');"
        + "  var avatar = img ? (img.currentSrc || img.src || '') : '';"
        + "  var segs = [];"
        + "  var amt = el.querySelector('#purchase-amount');"
        + "  if(amt && amt.textContent) segs.push({text: '[' + amt.textContent.trim() + '] '});"
        + "  var bodySegs = extractSegments(msgEl);"
        + "  for(var i=0;i<bodySegs.length;i++) segs.push(bodySegs[i]);"
        + "  if(segs.length) sendMsg(id, author, '', badge, avatar, segs);"
        + "}"
        + "function inspectGeneric(el){"
        + "  var authEl = el.querySelector('.chat-author__display-name,.chat-entry-username,button[title],.username,.author,[data-a-target=chat-message-username]');"
        + "  if(!authEl) return;"
        + "  var author = (authEl.textContent||'').trim();"
        + "  var msgEl = el.querySelector('[data-a-target=chat-line-message-body],.chat-entry-content,.message,.text-fragment');"
        + "  var segs = msgEl ? extractSegments(msgEl) : [];"
        + "  if(!segs.length){"
        + "    var full = (el.textContent||'').trim();"
        + "    var idx = full.indexOf(author);"
        + "    var rest = idx >= 0 ? full.slice(idx + author.length).replace(/^[:\\s]+/,'') : full;"
        + "    if(rest) segs = [{text: rest}];"
        + "  }"
        + "  var col = '';"
        + "  try{ col = getComputedStyle(authEl).color || ''; }catch(e){}"
        + "  var id = el.getAttribute('data-index') || el.getAttribute('data-message-id') || ('g-' + author + '-' + (el.textContent||'').slice(0,40));"
        + "  sendMsg(id, author, col, '', '', segs);"
        + "}"
        + "function scan(root){"
        + "  if(!root || !root.querySelectorAll) return;"
        + "  var yts = root.querySelectorAll('yt-live-chat-text-message-renderer,yt-live-chat-paid-message-renderer');"
        + "  if(yts.length){"
        + "    try{ ObsNativeChat.onStatus('Conectado a YouTube Live Chat — esperando mensajes...'); }catch(e){}"
        + "    for(var i=Math.max(0,yts.length-15);i<yts.length;i++) inspectYouTube(yts[i]);"
        + "    return;"
        + "  }"
        + "  var gens = root.querySelectorAll('.chat-line__message,.chat-entry,.message-row,.chat-message,[data-index]');"
        + "  for(var j=Math.max(0,gens.length-15);j<gens.length;j++) inspectGeneric(gens[j]);"
        + "}"
        + "scan(document);"
        + "var mo = new MutationObserver(function(muts){"
        + "  for(var i=0;i<muts.length;i++){"
        + "    var added = muts[i].addedNodes;"
        + "    for(var j=0;j<added.length;j++){"
        + "      var n = added[j];"
        + "      if(n.nodeType !== 1) continue;"
        + "      var tag = n.tagName ? n.tagName.toLowerCase() : '';"
        + "      if(tag === 'yt-live-chat-text-message-renderer' || tag === 'yt-live-chat-paid-message-renderer') inspectYouTube(n);"
        + "      else scan(n);"
        + "    }"
        + "  }"
        + "});"
        + "if(document.body) mo.observe(document.body, {childList:true, subtree:true});"
        + "setInterval(function(){ scan(document); }, 1000);"
        + "})();";

    // ==================== Minimal RFC 6455 TLS WebSocket Client ====================

    private static final class SimpleWebSocket {
        private final SSLSocket socket;
        private final InputStream in;
        private final OutputStream out;
        private final SecureRandom rng = new SecureRandom();

        private SimpleWebSocket(SSLSocket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 8192);
            this.out = socket.getOutputStream();
        }

        static SimpleWebSocket connect(String host, int port, String path) throws IOException {
            SSLSocket sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, port);
            sock.setSoTimeout(70000);
            sock.startHandshake();
            SimpleWebSocket ws = new SimpleWebSocket(sock);

            byte[] keyBytes = new byte[16];
            ws.rng.nextBytes(keyBytes);
            String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "User-Agent: OBS-Android/1.0\r\n\r\n";
            ws.out.write(req.getBytes(StandardCharsets.US_ASCII));
            ws.out.flush();

            String status = readHttpLine(ws.in);
            if (status == null || !status.contains("101")) {
                ws.closeQuietly();
                throw new IOException("WebSocket handshake failed: " + status);
            }
            String hdr;
            while ((hdr = readHttpLine(ws.in)) != null && !hdr.isEmpty()) {
                // consume response headers
            }
            return ws;
        }

        private static String readHttpLine(InputStream in) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
            int prev = -1, cur;
            while ((cur = in.read()) != -1) {
                if (prev == '\r' && cur == '\n') {
                    byte[] arr = bos.toByteArray();
                    return new String(arr, 0, Math.max(0, arr.length - 1), StandardCharsets.US_ASCII);
                }
                bos.write(cur);
                prev = cur;
            }
            return null;
        }

        synchronized void sendText(String text) throws IOException {
            sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void sendPong(byte[] payload) throws IOException {
            sendFrame(0xA, payload != null ? payload : new byte[0]);
        }

        private void sendFrame(int opcode, byte[] payload) throws IOException {
            int len = payload.length;
            out.write(0x80 | (opcode & 0x0F));
            if (len <= 125) {
                out.write(0x80 | len);
            } else if (len <= 65535) {
                out.write(0x80 | 126);
                out.write((len >> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) out.write((int) (((long) len >> (8 * i)) & 0xFF));
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            out.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            out.write(masked);
            out.flush();
        }

        String readTextFrame() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int b0 = in.read();
                if (b0 < 0) return null;
                int b1 = in.read();
                if (b1 < 0) return null;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
                }
                if (len < 0 || len > 2 * 1024 * 1024) throw new IOException("Frame too large");
                byte[] mask = masked ? readExact(in, 4) : null;
                byte[] data = readExact(in, (int) len);
                if (masked && mask != null) {
                    for (int i = 0; i < data.length; i++) data[i] = (byte) (data[i] ^ mask[i & 3]);
                }
                if (opcode == 0x8) return null; // Close
                if (opcode == 0x9) { sendPong(data); continue; } // Ping
                if (opcode == 0xA) continue; // Pong
                if (opcode == 0x1 || opcode == 0x0) {
                    message.write(data);
                    if (fin) return message.toString("UTF-8");
                }
            }
        }

        private static byte[] readExact(InputStream in, int n) throws IOException {
            byte[] buf = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(buf, off, n - off);
                if (r < 0) throw new EOFException();
                off += r;
            }
            return buf;
        }

        void closeQuietly() {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private NativeChatManager() {}
}
