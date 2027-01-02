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
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import org.obsandroid.port.NativeChatRenderer.ChatMessage;
import org.obsandroid.port.NativeChatRenderer.Config;
import org.obsandroid.port.NativeChatRenderer.Segment;

/**
 * Native Live Chat Engine for OBS Android.
 * - Twitch: pure native RFC 6455 TLS WebSocket (zero FirefoxPage, zero login, real-time badges & emotes).
 * - Kick: negotiated Centrifugo TLS WebSocket with an ephemeral guest token (web fallback for blocked channel lookup).
 * - YouTube / Generic chats: lightweight headless DOM MutationObserver extractor (no VirtualDisplay/PixelCopy).
 * - Rendering: 100% native Android Canvas -> ARGB_8888 Bitmap -> OBS texture via NativeBridge.pushBrowserBitmap.
 */
public final class NativeChatManager {
    private static final String TAG = "ObsNativeChat";
    private static final int MAX_MESSAGES = 36;
    private static final String MULTICHAT_PREFIX = "obs-multichat:";
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final IdleWorkers sRender = new IdleWorkers("OBS-NativeChat");

    private static final Map<Long, ChatInstance> sInstances = new ConcurrentHashMap<>();

    private static volatile boolean studioIdle;
    static void setStudioIdle(boolean idle) {
        if (studioIdle == idle) return;
        studioIdle = idle;
        if (sInstances.isEmpty()) return;
        sRender.post(() -> {
            for (ChatInstance inst : sInstances.values()) {
                if (idle) inst.checkHidden();
                else { inst.updateTransport(false); inst.requestRender(); }
            }
        });
    }

    static void trimMemory(boolean critical) {
        NativeChatRenderer.trimCache(critical);
    }

    public static void createOrUpdate(long id, String url, int style, int fontPx, int bgOpacity,
                                      String accentHex, int width, int height, int renderScale, boolean visible) {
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
            inst.cfg.renderScale = Math.max(1, Math.min(3, renderScale));
            inst.visible = visible;

            String normUrl = url != null ? url.trim() : "";
            boolean urlChanged = isNew || !normUrl.equals(inst.rawUrl);
            inst.rawUrl = normUrl;

            inst.updateTransport(urlChanged);
            inst.requestRender();
        });
    }

    public static void setVisible(long id, boolean visible) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed) return;
            inst.visible = visible;
            inst.updateTransport(false);
            if (visible) inst.requestRender();
        });
    }

    public static void reload(long id) {
        sRender.post(() -> {
            ChatInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed) return;
            if (inst.dormant) return;
            if (inst.multiMode) {
                for (ChatInstance channel : inst.channels.values()) channel.restartTransport();
            } else inst.restartTransport();
            inst.requestRender();
        });
    }

    public static void interact(long id) {
        sMain.post(() -> {
            Activity act = ObsHost.getActiveActivity();
            ChatInstance inst = sInstances.get(id);
            if (act == null || act.isFinishing() || inst == null || inst.destroyed) return;
            if (inst.dormant) {
                sRender.post(() -> {
                    if (inst.destroyed || !inst.dormant) return;
                    inst.dormant = false;
                    inst.restartTransport();
                    sRender.postDelayed(inst.sleep, 30000);
                    sMain.post(() -> interact(id));
                });
                return;
            }
            if (inst.multiMode) {
                inst.openChannelsDialog(act);
                return;
            }
            if (inst.extractorWebView == null) {
                Toast.makeText(act, inst.rawUrl.isEmpty()
                    ? ObsLanguage.t(act,
                        "Pega primero una URL de chat en Propiedades",
                        "Cole primeiro uma URL de chat em Propriedades",
                        "Paste a chat URL in Properties first")
                    : ObsLanguage.t(act,
                        "Conectado por WebSocket nativo (no requiere iniciar sesión)",
                        "Conectado via WebSocket nativo (não requer login)",
                        "Connected via native WebSocket (no sign-in required)"),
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
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        sRender.post(() -> {
            try {
                List<ChatInstance> all = new ArrayList<>(sInstances.values());
                sInstances.clear();
                for (ChatInstance inst : all) inst.shutdown();
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static JSONObject getDiagnosticSnapshot() {
        JSONObject snap = new JSONObject();
        try {
            int total = 0;
            int visibleCount = 0;
            JSONArray items = new JSONArray();
            for (ChatInstance inst : sInstances.values()) {
                if (inst == null || inst.destroyed) continue;
                total++;
                if (inst.visible && !inst.dormant) visibleCount++;
                if (items.length() < 8) {
                    JSONObject item = new JSONObject();
                    item.put("id", inst.id);
                    item.put("multichat", inst.multiMode);
                    item.put("visible", inst.visible);
                    item.put("dormant", inst.dormant);
                    item.put("size", inst.cfg.width + "x" + inst.cfg.height + "@" + inst.cfg.renderScale + "x");
                    item.put("submittedFrames", inst.submittedFrames);
                    item.put("status", inst.status);
                    if (inst.multiMode) {
                        JSONArray chs = new JSONArray();
                        for (ChatInstance ch : inst.channels.values()) {
                            JSONObject co = new JSONObject();
                            co.put("platform", ch.platform);
                            co.put("received", ch.receivedMessages);
                            co.put("transport", ch.activeWs != null ? ch.protocol : ch.extractorWebView != null ? "web" : "connecting");
                            co.put("status", ch.status);
                            chs.put(co);
                        }
                        item.put("channels", chs);
                    } else {
                        item.put("platform", inst.rawUrl.isEmpty() ? "demo" : platformForUrl(inst.rawUrl.contains("://") ? inst.rawUrl : "https://" + inst.rawUrl));
                        item.put("transport", inst.activeWs != null ? inst.protocol : inst.extractorWebView != null ? "web" : (inst.rawUrl.isEmpty() ? "demo" : "connecting"));
                    }
                    items.put(item);
                }
            }
            snap.put("totalChatSources", total);
            snap.put("activeChatSources", visibleCount);
            snap.put("studioIdle", studioIdle);
            snap.put("instances", items);
        } catch (Throwable ignored) {}
        return snap;
    }

    static void inspect(long id, java.util.function.Consumer<JSONObject> callback) {
        sRender.post(() -> {
            JSONObject result = new JSONObject();
            ChatInstance instance = sInstances.get(id);
            try {
                result.put("id", id).put("exists", instance != null && !instance.destroyed);
                if (instance != null) {
                    result.put("multichat", instance.multiMode);
                    result.put("messages", instance.messages.size());
                    result.put("visible", instance.visible).put("submitted_frames", instance.submittedFrames);
                    result.put("logical_width", instance.cfg.width).put("logical_height", instance.cfg.height)
                        .put("render_scale", instance.cfg.renderScale)
                        .put("frame_width", instance.frameBitmap != null ? instance.frameBitmap.getWidth() : 0)
                        .put("frame_height", instance.frameBitmap != null ? instance.frameBitmap.getHeight() : 0)
                        .put("rendered_emotes", instance.renderer.renderedEmotes)
                        .put("animated_emotes", instance.renderer.animatedEmotes);
                    JSONObject messageChannels = new JSONObject();
                    for (ChatMessage message : instance.messages) if (!message.isSystemStatus)
                        messageChannels.put(message.channelKey, messageChannels.optInt(message.channelKey) + 1);
                    result.put("messages_by_channel", messageChannels);
                    JSONArray connections = new JSONArray();
                    for (ChatInstance channel : instance.channels.values()) {
                        connections.put(new JSONObject().put("key", channel.channelKey)
                            .put("platform", channel.platform).put("channel", channel.channelName)
                            .put("received", channel.receivedMessages).put("last_message_ms", channel.lastMessageAtMs)
                            .put("session", System.identityHashCode(channel)).put("generation", channel.transportGen)
                            .put("status", channel.status)
                            .put("transport", channel.activeWs != null ? channel.protocol : channel.extractorWebView != null ? "web" : "connecting"));
                    }
                    result.put("channels", connections);
                }
            } catch (Exception ignored) { }
            callback.accept(result);
        });
    }

    static void sourceIds(java.util.function.Consumer<List<Long>> callback) {
        sRender.post(() -> callback.accept(new ArrayList<>(sInstances.keySet())));
    }

    static void copyFrame(long id, java.util.function.Consumer<Bitmap> callback) {
        sRender.post(() -> {
            ChatInstance instance = sInstances.get(id);
            callback.accept(instance != null && instance.frameBitmap != null && !instance.frameBitmap.isRecycled()
                ? instance.frameBitmap.copy(Bitmap.Config.ARGB_8888, false) : null);
        });
    }

    private static int parseHexColor(String hex, int fallback) {
        if (hex == null || hex.isEmpty()) return fallback;
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        if (clean.length() == 6) {
            try {
                return 0xFF000000 | Integer.parseInt(clean, 16);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        if (clean.length() == 8) {
            try {
                return (int) Long.parseLong(clean, 16);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    // ==================== Chat Instance ====================

    private static final class ChatInstance {
        final long id;
        final Config cfg = new Config();
        final NativeChatRenderer renderer = new NativeChatRenderer();
        final LinkedList<ChatMessage> messages = new LinkedList<>();
        final Set<String> seenIds = new HashSet<>();
        final Map<String, ChatInstance> channels = new LinkedHashMap<>();
        final ChatInstance owner;
        String channelKey = "";
        String channelName = "";
        String platform = "";
        volatile String status = "Conectando…";
        long receivedMessages, lastMessageAtMs;
        volatile boolean multiMode;

        volatile boolean visible = true;
        volatile boolean destroyed = false;
        String rawUrl = "";
        volatile int transportGen = 0;

        Bitmap frameBitmap;
        long submittedFrames;
        boolean renderQueued = false;

        // Transports
        Thread wsThread;
        volatile SimpleWebSocket activeWs;
        volatile SSLSocket pendingSocket;
        volatile HttpURLConnection activeHttp;
        volatile String protocol = "websocket";
        long kickChannelId;
        FirefoxPage extractorWebView;
        Runnable extractorRetry;
        int extractorRetries;
        boolean extractorMainFrameError;
        volatile Dialog interactDialog;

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
                if (destroyed || dormant || !visible) return;
                renderNow();
            }
        };

        ChatInstance(long id) {
            this(id, null);
        }

        ChatInstance(long id, ChatInstance owner) {
            this.id = id;
            this.owner = owner;
        }

        void requestRender() {
            if (owner != null || dormant || destroyed || !visible) return;
            if (!renderQueued) {
                renderQueued = true;
                sRender.post(renderRunnable);
            }
        }

        int lastWidth, lastHeight;

        void renderNow() {
            int[] size = NativeChatRenderer.frameSize(cfg);
            int w = size[0], h = size[1];
            if (frameBitmap == null || frameBitmap.isRecycled() ||
                    frameBitmap.getWidth() != w || frameBitmap.getHeight() != h) {
                if (frameBitmap != null && !frameBitmap.isRecycled()) frameBitmap.recycle();
                frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            }
            long now = SystemClock.uptimeMillis();
            boolean stillAnimating = renderer.render(frameBitmap, messages, cfg, now, imageReady);
            boolean submitted = NativeBridge.pushBrowserBitmap(id, frameBitmap, false, false);
            if (submitted) {
                submittedFrames++;
                if (lastWidth != w || lastHeight != h) {
                    Log.i(TAG, "Chat " + id + " raster " + w + "x" + h + " logical " + cfg.width + "x" + cfg.height);
                    lastWidth = w; lastHeight = h;
                }
            }
            if (stillAnimating && !destroyed && visible && !renderQueued) {
                renderQueued = true;
                sRender.postDelayed(renderRunnable, 33); // Entrance transitions and visible animated emotes only.
            }
        }

        final Runnable imageReady = () -> sRender.post(this::requestRender);

        void setStatus(String text) {
            sRender.post(() -> {
                if (destroyed) return;
                status = text;
                if (owner != null) {
                    if (owner.channels.get(channelKey) == this) owner.updateChannelStatus();
                    return;
                }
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
            pushMessage(msg, transportGen);
        }

        void pushMessage(ChatMessage msg, int generation) {
            sRender.post(() -> {
                if (destroyed || transportGen != generation) return;
                if (owner != null) {
                    if (!owner.destroyed && owner.channels.get(channelKey) == this) {
                        String rawId = msg.id != null ? msg.id : "";
                        if (owner.acceptMessage(new ChatMessage(channelKey + "\u001f" + rawId,
                            msg.author, msg.authorColor, msg.badge, msg.avatarUrl, msg.segments,
                            SystemClock.uptimeMillis(), msg.isSystemStatus, platform, channelName, channelKey))) {
                            receivedMessages++;
                            lastMessageAtMs = SystemClock.uptimeMillis();
                            status = "Recibiendo mensajes";
                        }
                    }
                    return;
                }
                acceptMessage(msg);
            });
        }

        boolean acceptMessage(ChatMessage msg) {
                if (msg.id != null && !msg.id.isEmpty() && !seenIds.add(msg.id)) return false;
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
                return true;
        }

        volatile boolean dormant;
        final Runnable sleep = this::checkHidden;
        void checkHidden() {
            if (destroyed || (visible && !studioIdle) || dormant) return;
            if (interactDialog != null || FloatingChatOverlay.isShowing()) {
                sRender.postDelayed(sleep, 30000);
                return;
            }
            dormant = true;
            stopChannels();
            stopTransports();
            if (frameBitmap != null) { frameBitmap.recycle(); frameBitmap = null; }
        }

        void updateTransport(boolean changed) {
            sRender.removeCallbacks(sleep);
            if (visible && !studioIdle) {
                if (changed || dormant) restartTransport();
                dormant = false;
            } else if (changed) {
                stopChannels();
                stopTransports();
                dormant = true;
            } else if (!dormant) sRender.postDelayed(sleep, 30000);
        }

        void stopTransports() {
            transportGen++;
            sRender.removeCallbacks(demoTick);
            SimpleWebSocket ws = activeWs;
            activeWs = null;
            if (ws != null) ws.closeQuietly();
            SSLSocket connecting = pendingSocket;
            pendingSocket = null;
            if (connecting != null) try { connecting.close(); } catch (IOException ignored) { }
            HttpURLConnection request = activeHttp;
            activeHttp = null;
            if (request != null) request.disconnect();
            if (wsThread != null) {
                wsThread.interrupt();
                wsThread = null;
            }
            final int stoppedGeneration = transportGen;
            sMain.post(() -> {
                if (destroyed || transportGen == stoppedGeneration) destroyExtractorOnMain();
            });
        }

        void restartTransport() {
            if (owner == null && rawUrl.startsWith(MULTICHAT_PREFIX)) {
                configureMultichat();
                return;
            }
            stopChannels();
            multiMode = false;
            cfg.showPlatform = cfg.showChannel = false;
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
            sRender.removeCallbacks(sleep);
            sRender.removeCallbacks(renderRunnable);
            stopChannels();
            stopTransports();
            if (frameBitmap != null && !frameBitmap.isRecycled()) {
                frameBitmap.recycle();
                frameBitmap = null;
            }
        }

        void stopChannels() {
            for (ChatInstance channel : channels.values()) channel.shutdown();
            channels.clear();
        }

        void configureMultichat() {
            if (!multiMode) {
                stopTransports();
                messages.clear(); seenIds.clear();
            }
            multiMode = true;
            Map<String, ChatInstance> wanted = new LinkedHashMap<>();
            try {
                JSONObject config = new JSONObject(rawUrl.substring(MULTICHAT_PREFIX.length()));
                cfg.showPlatform = config.optBoolean("show_platform", true);
                cfg.showChannel = config.optBoolean("show_channel", true);
                JSONArray list = config.optJSONArray("channels");
                for (int i = 0; list != null && i < Math.min(6, list.length()); ++i) {
                    JSONObject entry = list.optJSONObject(i);
                    if (entry == null || !entry.optBoolean("enabled", true)) continue;
                    String url = entry.optString("url", "").trim();
                    if (url.isEmpty() || url.length() > 4096) continue;
                    if (!url.contains("://")) url = "https://" + url;
                    Uri parsed = Uri.parse(url);
                    String scheme = parsed.getScheme(), host = parsed.getHost();
                    if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || host == null) continue;
                    String key = canonicalChannel(url);
                    if (wanted.containsKey(key)) continue;
                    ChatInstance channel = channels.get(key);
                    if (channel != null && !channel.rawUrl.equals(url)) {
                        channel.shutdown(); channel = null;
                    }
                    if (channel == null) {
                        channel = new ChatInstance(id, this);
                        channel.rawUrl = url;
                        channel.channelKey = key;
                        channel.platform = platformForUrl(url);
                        channel.channelName = channelLabel(url);
                        wanted.put(key, channel);
                        // Publish before starting, so early messages can be attributed.
                        channels.put(key, channel);
                        channel.restartTransport();
                    } else wanted.put(key, channel);
                }
            } catch (Exception error) {
                Log.w(TAG, "Invalid Multichat configuration id=" + id);
            }
            for (String key : new ArrayList<>(channels.keySet())) if (!wanted.containsKey(key)) {
                channels.get(key).shutdown();
                messages.removeIf(message -> key.equals(message.channelKey));
                seenIds.removeIf(messageId -> messageId.startsWith(key + "\u001f"));
            }
            channels.clear(); channels.putAll(wanted);
            updateChannelStatus();
            requestRender();
        }

        void updateChannelStatus() {
            if (!multiMode || destroyed) return;
            boolean hasReal = false;
            for (ChatMessage message : messages) if (!message.isSystemStatus) { hasReal = true; break; }
            if (hasReal) { requestRender(); return; }
            StringBuilder label = new StringBuilder(channels.isEmpty()
                ? "Multichat: agrega las URLs en Propiedades" : "Multichat · ");
            for (ChatInstance channel : channels.values()) {
                if (label.length() > 14) label.append(" · ");
                label.append(platformLabel(channel.platform)).append(": ").append(channel.status);
            }
            messages.clear();
            messages.add(new ChatMessage("multichat-status", "", cfg.accentColor, "", "",
                Collections.singletonList(Segment.text(label.toString())), SystemClock.uptimeMillis(), true));
            requestRender();
        }

        void openChannelsDialog(Activity activity) {
            sRender.post(() -> {
                List<ChatInstance> current = new ArrayList<>(channels.values());
                String[] labels = new String[current.size()];
                for (int i = 0; i < current.size(); ++i) {
                    ChatInstance channel = current.get(i);
                    labels[i] = platformLabel(channel.platform) + " · " + channel.channelName + "\n" + channel.status;
                }
                sMain.post(() -> {
                    if (destroyed || activity.isFinishing()) return;
                    if (current.isEmpty()) {
                        Toast.makeText(activity, ObsLanguage.t(activity,
                            "Agrega las URLs de los canales en Propiedades",
                            "Adicione as URLs dos canais em Propriedades",
                            "Add channel URLs in Properties"), Toast.LENGTH_LONG).show();
                        return;
                    }
                    String closeLabel = ObsLanguage.t(activity, "Cerrar", "Fechar", "Close");
                    new android.app.AlertDialog.Builder(activity)
                        .setTitle(ObsLanguage.t(activity, "Canales de Multichat", "Canais do Multichat", "Multichat Channels"))
                        .setItems(labels, (dialog, index) -> {
                            ChatInstance channel = current.get(index);
                            if (channel.destroyed) return;
                            if (channel.extractorWebView != null) channel.openInteractDialog(activity);
                            else new android.app.AlertDialog.Builder(activity).setTitle(labels[index])
                                .setPositiveButton(ObsLanguage.t(activity, "Reconectar canal", "Reconectar canal", "Reconnect channel"),
                                    (d, w) -> sRender.post(() -> {
                                        if (!channel.destroyed) channel.restartTransport();
                                    }))
                                .setNegativeButton(closeLabel, null).show();
                        }).setNegativeButton(closeLabel, null).show();
                });
            });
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
                        ws = SimpleWebSocket.connect("irc-ws.chat.twitch.tv", 443, "/", this, gen);
                        activeWs = ws;
                        int anon = 10000 + new Random().nextInt(89999);
                        ws.sendText("CAP REQ :twitch.tv/tags twitch.tv/commands");
                        ws.sendText("PASS SCHMOOPIIE");
                        ws.sendText("NICK justinfan" + anon);
                        ws.sendText("JOIN #" + channel);
                        backoffMs = 1500;
                        setStatus("Conectando a Twitch (#" + channel + ")…");

                        String frame;
                        while (!destroyed && transportGen == gen && (frame = ws.readTextFrame()) != null) {
                            for (String line : frame.split("\r?\n")) {
                                if (line.isEmpty()) continue;
                                if (line.startsWith("PING")) {
                                    ws.sendText("PONG" + line.substring(4));
                                } else if (line.contains(" PRIVMSG ")) {
                                    ChatMessage parsed = parseTwitchPrivMsg(line);
                                    if (parsed != null) pushMessage(parsed, gen);
                                } else if (line.contains(" ROOMSTATE ") || line.contains(" 001 ")) {
                                    setStatus("Conectado a Twitch (#" + channel + ") — esperando mensajes…");
                                } else if (line.contains("Login authentication failed")) {
                                    setStatus("Abriendo chat web de Twitch…");
                                    sMain.post(() -> startExtractorOnMain("https://www.twitch.tv/popout/" + channel + "/chat?popout=", gen));
                                    return;
                                }
                            }
                        }
                    } catch (Throwable err) {
                        if (!destroyed && transportGen == gen) {
                            Log.w(TAG, "Twitch WS reconnecting (" + err.getClass().getSimpleName() + ")");
                            setStatus("Reconectando a Twitch…");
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
            if (line == null || line.length() < 12) return null;
            try {
                byte[] utf8 = line.getBytes(StandardCharsets.UTF_8);
                int[] meta = new int[12];
                if (NativeBridge.rustParseTwitchIrc(utf8, utf8.length, meta)) {
                    int badgeKind = meta[1];
                    boolean hasColor = meta[2] != 0;
                    int colorArgb = meta[3];
                    String author = meta[5] > 0
                        ? new String(utf8, meta[4], meta[5], StandardCharsets.UTF_8)
                        : "Usuario";
                    String text = meta[7] > 0
                        ? new String(utf8, meta[6], meta[7], StandardCharsets.UTF_8)
                        : "";
                    String msgId = meta[9] > 0
                        ? new String(utf8, meta[8], meta[9], StandardCharsets.UTF_8)
                        : ("tw-" + SystemClock.uptimeMillis() + "-" + author);
                    String emotesTag = meta[11] > 0
                        ? new String(utf8, meta[10], meta[11], StandardCharsets.UTF_8)
                        : null;
                    int color = hasColor ? colorArgb : NativeChatRenderer.colorForName(author);
                    String badge = badgeKind == 1 ? "HOST"
                        : badgeKind == 2 ? "MOD"
                        : badgeKind == 3 ? "VIP"
                        : badgeKind == 4 ? "SUB" : "";
                    List<Segment> segs = NativeChatEmotes.twitch(text, emotesTag);
                    return new ChatMessage(msgId, author, color, badge, "", segs, SystemClock.uptimeMillis(), false);
                }
            } catch (Throwable ignored) {
                // Fall back to Java IRCv3 parser when running off-device/without native lib.
            }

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

            List<Segment> segs = NativeChatEmotes.twitch(text, tags.get("emotes"));
            String msgId = tags.get("id");
            if (msgId == null || msgId.isEmpty()) msgId = "tw-" + SystemClock.uptimeMillis() + "-" + author;
            return new ChatMessage(msgId, author, color, badge, "", segs, SystemClock.uptimeMillis(), false);
        }

        // ---------- Kick negotiated Centrifugo WebSocket (+ Headless Fallback) ----------
        void startKickWebSocketOrFallback(String channel, int gen) {
            Thread t = new Thread(() -> {
                long chatroomId = fetchKickChatroomId(channel);
                if (destroyed || transportGen != gen) return;
                if (chatroomId <= 0) {
                    setStatus("Abriendo chat web de Kick…");
                    sMain.post(() -> startExtractorOnMain("https://kick.com/popout/" + channel + "/chat", gen));
                    return;
                }
                long backoffMs = 2000;
                boolean historyLoaded = false;
                while (!destroyed && transportGen == gen) {
                    SimpleWebSocket ws = null;
                    try {
                        String clientId = java.util.UUID.randomUUID().toString();
                        JSONObject descriptor = kickJsonRequest("https://web.kick.com/api/v1/realtime/connection",
                            new JSONObject().put("client", new JSONObject().put("id", clientId).put("type", "web"))
                                .put("capabilities", new JSONObject().put("accepted_providers", new JSONArray()
                                    .put(new JSONObject().put("provider", "centrifugo")))));
                        JSONObject descriptorData = descriptor.optJSONObject("data");
                        JSONArray connections = descriptorData != null ? descriptorData.optJSONArray("connections") : null;
                        JSONObject credentials = null;
                        for (int i = 0; connections != null && i < connections.length(); ++i) {
                            JSONObject connection = connections.optJSONObject(i);
                            if (connection != null && "centrifugo".equals(connection.optString("provider"))) {
                                credentials = connection.optJSONObject("credentials"); break;
                            }
                        }
                        if (credentials == null) throw new IOException("Kick realtime provider unavailable");
                        Uri endpoint = Uri.parse(credentials.optString("url"));
                        String host = endpoint.getHost();
                        if (!"wss".equals(endpoint.getScheme()) || host == null || !host.endsWith(".platform.kick.com"))
                            throw new IOException("Invalid Kick realtime endpoint");
                        JSONObject auth = kickJsonRequest("https://web.kick.com/api/v1/realtime/auth/connection",
                            new JSONObject().put("client_id", clientId));
                        JSONObject authData = auth.optJSONObject("data");
                        String token = authData != null ? authData.optString("token") : "";
                        if (token.isEmpty()) throw new IOException("Kick guest connection unavailable");
                        String path = endpoint.getEncodedPath();
                        if (endpoint.getEncodedQuery() != null) path += "?" + endpoint.getEncodedQuery();
                        ws = SimpleWebSocket.connect(host, endpoint.getPort() > 0 ? endpoint.getPort() : 443, path, this, gen);
                        activeWs = ws;
                        protocol = "centrifugo";
                        ws.sendText(new JSONObject().put("id", 1).put("connect", new JSONObject().put("token", token)).toString());
                        setStatus("Conectando a Kick (" + channel + ")…");
                        String frame;
                        while (!destroyed && transportGen == gen && (frame = ws.readTextFrame()) != null) {
                            for (String packet : frame.split("\n")) {
                                if (packet.trim().isEmpty()) continue;
                                JSONObject response = new JSONObject(packet);
                                if (response.length() == 0) { ws.sendText("{}"); continue; }
                                JSONObject error = response.optJSONObject("error");
                                if (error != null) throw new IOException("Kick realtime error " + error.optInt("code"));
                                if (response.optInt("id") == 1 && response.has("connect")) {
                                    ws.sendText(new JSONObject().put("id", 2).put("subscribe", new JSONObject()
                                        .put("channel", "chatrooms." + chatroomId + ".v2").put("flag", 1)).toString());
                                } else if (response.optInt("id") == 2 && response.has("subscribe")) {
                                    backoffMs = 2000;
                                    setStatus("Conectado a Kick (" + channel + ") — esperando mensajes…");
                                    Log.i(TAG, "Kick Centrifugo subscription confirmed id=" + id + " channel=" + channel);
                                    if (!historyLoaded) { historyLoaded = true; fetchKickHistory(gen); }
                                }
                                JSONObject push = response.optJSONObject("push");
                                if (push != null) {
                                    if (push.has("disconnect")) throw new IOException("Kick realtime disconnected");
                                    JSONObject publication = push.optJSONObject("pub");
                                    if (publication != null) parseKickPublication(publication.opt("data"), gen);
                                }
                            }
                        }
                    } catch (Throwable error) {
                        if (!destroyed && transportGen == gen) {
                            Log.w(TAG, "Kick realtime reconnecting (" + error.getClass().getSimpleName() + ")");
                            setStatus("Reconectando a Kick…");
                        }
                    } finally {
                        if (ws != null) ws.closeQuietly();
                        if (activeWs == ws) activeWs = null;
                    }
                    if (destroyed || transportGen != gen) break;
                    try { Thread.sleep(backoffMs); } catch (InterruptedException interrupted) { break; }
                    backoffMs = Math.min(15000, backoffMs * 2);
                }
            }, "OBS-KickChat-" + id);
            t.setDaemon(true);
            wsThread = t;
            t.start();
        }

        private JSONObject kickJsonRequest(String endpoint, JSONObject payload) throws Exception {
            HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
            activeHttp = connection;
            try {
                connection.setConnectTimeout(5000); connection.setReadTimeout(6000);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("User-Agent", "OBS-Android/1.0");
                connection.setRequestProperty("Origin", "https://kick.com");
                if (payload != null) {
                    connection.setRequestMethod("POST"); connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream output = connection.getOutputStream()) { output.write(payload.toString().getBytes(StandardCharsets.UTF_8)); }
                }
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) throw new IOException("Kick HTTP " + code);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[4096]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (bytes.size() + count > 2 * 1024 * 1024) throw new IOException("Kick response too large");
                        bytes.write(buffer, 0, count);
                    }
                }
                return new JSONObject(bytes.toString("UTF-8"));
            } finally {
                connection.disconnect();
                if (activeHttp == connection) activeHttp = null;
            }
        }

        private long fetchKickChatroomId(String channel) {
            try {
                JSONObject data = kickJsonRequest("https://kick.com/api/v2/channels/" + Uri.encode(channel), null);
                kickChannelId = data.optLong("id");
                JSONObject room = data.optJSONObject("chatroom");
                return room != null ? room.optLong("id", -1) : -1;
            } catch (Exception error) { return -1; }
        }

        private void fetchKickHistory(int generation) {
            if (kickChannelId <= 0 || destroyed || transportGen != generation) return;
            try {
                JSONObject data = kickJsonRequest("https://kick.com/api/v2/channels/" + kickChannelId + "/messages", null).optJSONObject("data");
                JSONArray recent = data != null ? data.optJSONArray("messages") : null;
                for (int index = recent != null ? Math.min(12, recent.length()) - 1 : -1; index >= 0; --index) {
                    JSONObject message = recent.optJSONObject(index);
                    if (message != null) parseKickPusherFrame(new JSONObject().put("event", "App\\Events\\ChatMessageEvent").put("data", message).toString(), generation);
                }
            } catch (Exception ignored) { /* Live subscription remains the primary path. */ }
        }

        private void parseKickPublication(Object payload, int generation) {
            try {
                for (int depth = 0; depth < 4 && payload != null; ++depth) {
                    JSONObject data = payload instanceof JSONObject ? (JSONObject) payload : new JSONObject(payload.toString());
                    if (data.has("event")) { parseKickPusherFrame(data.toString(), generation); return; }
                    if (data.has("sender") && data.has("content")) {
                        parseKickPusherFrame(new JSONObject().put("event", "ChatMessageEvent").put("data", data).toString(), generation); return;
                    }
                    payload = data.opt("data");
                }
            } catch (Exception ignored) { }
        }

        private void parseKickPusherFrame(String frame, int generation) {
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
                List<Segment> segs = NativeChatEmotes.kick(content);
                pushMessage(new ChatMessage(msgId, author, color, badge, "", segs, SystemClock.uptimeMillis(), false), generation);
            } catch (Throwable ignored) {}
        }

        // ---------- Zero-Render Headless DOM Extractor (YouTube / Kick fallback / Generic) ----------
        @SuppressLint("SetJavaScriptEnabled")
        void startExtractorOnMain(String url, int gen) {
            if (destroyed || transportGen != gen) return;
            destroyExtractorOnMain();
            Context ctx = ObsHost.getActiveActivity();
            if (ctx == null) ctx = ObsHost.getAppContext();
            if (ctx == null) return;

            FirefoxPage wv = new FirefoxPage(ctx);
            final int myGen = gen;
            wv.chat = json -> {
                if (!destroyed && transportGen == myGen) { extractorRetries = 0; parseExtractedJson(json, myGen); }
            };
            wv.status = text -> {
                if (!destroyed && transportGen == myGen && !text.isEmpty()) setStatus(text);
            };
            wv.finished = () -> {
                    if (destroyed || transportGen != myGen) return;
                    extractorMainFrameError = false;
                    setStatus("Página cargada; esperando mensajes…");
                    wv.startChat();
            };
            wv.failed = () -> retryExtractor(wv, url, myGen);
            extractorWebView = wv;
            wv.loadUrl(url);
        }

        void retryExtractor(FirefoxPage view, String url, int generation) {
            if (destroyed || transportGen != generation || extractorWebView != view) return;
            extractorMainFrameError = true;
            setStatus("Reconectando al chat web…");
            if (extractorRetry != null) sMain.removeCallbacks(extractorRetry);
            long delay = Math.min(15000L, 1500L << Math.min(4, extractorRetries++));
            extractorRetry = () -> {
                if (!destroyed && transportGen == generation && extractorWebView == view) view.loadUrl(url);
            };
            sMain.postDelayed(extractorRetry, delay);
        }

        void destroyExtractorOnMain() {
            if (extractorRetry != null) { sMain.removeCallbacks(extractorRetry); extractorRetry = null; }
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
            title.setText(ObsLanguage.t(act,
                "Iniciar sesión / Verificar chat",
                "Entrar / Verificar chat",
                "Sign in / Verify chat"));
            title.setTextColor(Color.WHITE);
            title.setTextSize(14f);
            bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button reloadBtn = new Button(act);
            reloadBtn.setText(ObsLanguage.t(act, "Recargar", "Recarregar", "Reload"));
            reloadBtn.setOnClickListener(v -> {
                if (extractorWebView != null) extractorWebView.reload();
            });
            bar.addView(reloadBtn);

            Button closeBtn = new Button(act);
            closeBtn.setText(ObsLanguage.t(act, "Cerrar", "Fechar", "Close"));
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
                    extractorWebView.startChat();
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

        private void parseExtractedJson(String json, int generation) {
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
                pushMessage(new ChatMessage(msgId, author, color, badge, avatar, segs, SystemClock.uptimeMillis(), false), generation);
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

    private static boolean hostIs(String url, String domain) {
        String host = Uri.parse(url).getHost();
        return host != null && (host.equalsIgnoreCase(domain) || host.toLowerCase(Locale.US).endsWith("." + domain));
    }

    private static String platformForUrl(String url) {
        if (hostIs(url, "youtube.com") || hostIs(url, "youtu.be")) return "youtube";
        if (hostIs(url, "twitch.tv")) return "twitch";
        if (hostIs(url, "kick.com")) return "kick";
        return "web";
    }

    private static String platformLabel(String platform) {
        switch (platform) {
            case "youtube": return "YouTube";
            case "twitch": return "Twitch";
            case "kick": return "Kick";
            default: return "Chat web";
        }
    }

    private static String channelLabel(String url) {
        String twitch = extractTwitchChannel(url);
        if (twitch != null) return "#" + twitch;
        String kick = extractKickChannel(url);
        if (kick != null) return kick;
        Uri parsed = Uri.parse(normalizeYoutubeChatUrl(url));
        String video = parsed.getQueryParameter("v");
        if (video != null && !video.isEmpty()) return video;
        String path = parsed.getLastPathSegment();
        return path != null && !path.isEmpty() ? path : parsed.getHost();
    }

    private static String canonicalChannel(String url) {
        String platform = platformForUrl(url);
        if (!"web".equals(platform)) return platform + ":" + channelLabel(url);
        return "web:" + url;
    }

    private static String extractTwitchChannel(String url) {
        if (!hostIs(url, "twitch.tv")) return null;
        String lower = url.toLowerCase(Locale.US);
        int idx = lower.indexOf("twitch.tv/");
        if (idx < 0) return null;
        String rest = url.substring(idx + 10);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);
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
        ch = ch.replaceAll("[^a-z0-9_]", "");
        return ch.isEmpty() ? null : ch;
    }

    private static String extractKickChannel(String url) {
        if (!hostIs(url, "kick.com")) return null;
        String lower = url.toLowerCase(Locale.US);
        int idx = lower.indexOf("kick.com/");
        if (idx < 0) return null;
        String rest = url.substring(idx + 9);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);
        String[] parts = rest.split("/");
        List<String> clean = new ArrayList<>();
        for (String p : parts) if (!p.isEmpty()) clean.add(p);
        if (clean.isEmpty()) return null;
        String ch = "popout".equalsIgnoreCase(clean.get(0)) && clean.size() >= 2 ? clean.get(1) : clean.get(0);
        ch = ch.toLowerCase(Locale.US);
        if (ch.equals("categories") || ch.equals("browse")) return null;
        ch = ch.replaceAll("[^a-z0-9_-]", "");
        return ch.isEmpty() ? null : ch;
    }

    private static String normalizeYoutubeChatUrl(String url) {
        if (url.contains("youtube.com/watch") || url.contains("youtu.be/")
                || url.contains("youtube.com/live/") || url.contains("youtube.com/live_chat")) {
            String vid = "";
            int pos = url.indexOf("?v=");
            if (pos < 0) pos = url.indexOf("&v=");
            if (pos >= 0) {
                vid = url.substring(pos + 3);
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

        static SimpleWebSocket connect(String host, int port, String path, ChatInstance owner, int generation) throws IOException {
            SSLSocket sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            owner.pendingSocket = sock;
            try {
            if (owner.destroyed || owner.transportGen != generation) throw new IOException("Chat connection cancelled");
            sock.connect(new java.net.InetSocketAddress(host, port), 8000);
            sock.setSoTimeout(15000);
            javax.net.ssl.SSLParameters parameters = sock.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            sock.setSSLParameters(parameters);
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
                + (host.endsWith(".platform.kick.com") ? "Origin: https://kick.com\r\n" : "")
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
            sock.setSoTimeout(70000);
            if (owner.pendingSocket == sock) owner.pendingSocket = null;
            return ws;
            } catch (IOException | RuntimeException error) {
                try { sock.close(); } catch (IOException ignored) { }
                if (owner.pendingSocket == sock) owner.pendingSocket = null;
                throw error;
            }
        }

        private static String readHttpLine(InputStream in) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
            int prev = -1, cur;
            while ((cur = in.read()) != -1) {
                if (prev == '\r' && cur == '\n') {
                    byte[] arr = bos.toByteArray();
                    return new String(arr, 0, Math.max(0, arr.length - 1), StandardCharsets.US_ASCII);
                }
                if (bos.size() >= 16384) throw new IOException("HTTP header line too long");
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
            System.arraycopy(payload, 0, masked, 0, len);
            int maskLe = (mask[0] & 0xFF)
                | ((mask[1] & 0xFF) << 8)
                | ((mask[2] & 0xFF) << 16)
                | ((mask[3] & 0xFF) << 24);
            boolean rustMasked = false;
            try { rustMasked = NativeBridge.rustWsMaskInplace(masked, len, maskLe); } catch (Throwable ignored) {}
            if (!rustMasked) {
                for (int i = 0; i < len; i++) masked[i] = (byte) (masked[i] ^ mask[i & 3]);
            }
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
                    byte[] ext = readExact(in, 2);
                    len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
                } else if (len == 127) {
                    byte[] ext = readExact(in, 8);
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (ext[i] & 0xFF);
                }
                if (len < 0 || len > 2 * 1024 * 1024) throw new IOException("Frame too large");
                byte[] mask = masked ? readExact(in, 4) : null;
                byte[] data = readExact(in, (int) len);
                if (masked && mask != null) {
                    int maskLe = (mask[0] & 0xFF)
                        | ((mask[1] & 0xFF) << 8)
                        | ((mask[2] & 0xFF) << 16)
                        | ((mask[3] & 0xFF) << 24);
                    boolean rustUnmasked = false;
                    try { rustUnmasked = NativeBridge.rustWsMaskInplace(data, data.length, maskLe); } catch (Throwable ignored) {}
                    if (!rustUnmasked) {
                        for (int i = 0; i < data.length; i++) data[i] = (byte) (data[i] ^ mask[i & 3]);
                    }
                }
                if (opcode == 0x8) return null; // Close
                if (opcode == 0x9) { sendPong(data); continue; } // Ping
                if (opcode == 0xA) continue; // Pong
                if (opcode == 0x1 || opcode == 0x0) {
                    if (message.size() + data.length > 2 * 1024 * 1024) {
                        throw new IOException("Fragmented frame too large");
                    }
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
