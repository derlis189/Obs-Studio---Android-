// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.util.Log;
import org.json.JSONObject;
import org.mozilla.geckoview.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** One Firefox session per source. Only this session receives its native bridge. */
final class FirefoxPage extends GeckoView {
    static final ConcurrentHashMap<String,byte[]> documents = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<String,java.io.File> localRoots = new ConcurrentHashMap<>();
    private static GeckoResult<WebExtension> extension;
    private final GeckoSession session = new GeckoSession();
    private WebExtension.Port port;
    private boolean destroyed, ready, back, active = true, chatRequested;
    private String pendingUrl, document, localToken, sourceCss, currentUrl;
    private Consumer<String> measured;
    private final java.util.ArrayDeque<String> pendingScripts = new java.util.ArrayDeque<>();
    long sourceId;
    String apiScript, audioScript;
    Runnable finished, failed;
    Consumer<String> chat, status;
    BiConsumer<String,Consumer<String>> query;
    interface Audio { void pcm(String data, int rate, int channels); }
    Audio audio;

    FirefoxPage(Context context) {
        super(context);
        setViewBackend(BACKEND_TEXTURE_VIEW);
        for (int i=0; i<getChildCount(); i++)
            if (getChildAt(i) instanceof android.view.TextureView)
                ((android.view.TextureView)getChildAt(i)).setOpaque(false);
        GeckoRuntime runtime = CustomBrowserDockManager.ensureRuntime(context);
        if (runtime == null) throw new IllegalStateException("Firefox unavailable");
        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override public void onCanGoBack(GeckoSession s, boolean enabled) { back = enabled; }
            @Override public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession s, LoadRequest request) {
                String uri = request != null ? request.uri : null;
                if (isAllowedUri(uri)) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                Log.w("ObsFirefox", "Blocked disallowed URI scheme in FirefoxPage: " + uri);
                return GeckoResult.fromValue(AllowOrDeny.DENY);
            }
        });
        session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override public void onPageStart(GeckoSession s, String url) { currentUrl = url; }
            @Override public void onPageStop(GeckoSession s, boolean ok) {
                if (destroyed) return;
                if ("about:blank".equals(currentUrl) && !"about:blank".equals(pendingUrl)) return;
                Runnable callback = ok ? finished : failed;
                if (callback != null) callback.run();
            }
        });
        session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override public GeckoResult<Integer> onContentPermissionRequest(GeckoSession s, ContentPermission permission) {
                if (permission.permission == PERMISSION_AUTOPLAY_AUDIBLE ||
                        permission.permission == PERMISSION_AUTOPLAY_INAUDIBLE) {
                    boolean allow = !destroyed && (permission.permission == PERMISSION_AUTOPLAY_INAUDIBLE ||
                            (sourceId > 0 && audioScript != null));
                    return GeckoResult.fromValue(allow ? ContentPermission.VALUE_ALLOW : ContentPermission.VALUE_DENY);
                }
                return null;
            }
            @Override public void onAndroidPermissionsRequest(GeckoSession s, String[] perms, Callback cb) {
                for (String p : perms) if (context.checkSelfPermission(p) != 0) { cb.reject(); return; }
                cb.grant();
            }
            @Override public void onMediaPermissionRequest(GeckoSession s, String uri, MediaSource[] video,
                                                           MediaSource[] mic, MediaCallback cb) {
                Activity activity = ObsHost.getActiveActivity();
                if (sourceId <= 0 || destroyed || activity == null || activity.isFinishing() || currentUrl == null
                        || !BrowserSourceManager.sameOrigin(Uri.parse(uri), Uri.parse(currentUrl))) {
                    cb.reject(); return;
                }
                String host = Uri.parse(uri).getHost();
                new android.app.AlertDialog.Builder(activity)
                    .setTitle(ObsLanguage.t(activity,
                        "Fuente Navegador " + sourceId,
                        "Fonte Navegador " + sourceId,
                        "Browser Source " + sourceId))
                    .setMessage(ObsLanguage.t(activity,
                        host + " solicita cámara o micrófono.",
                        host + " solicita câmera ou microfone.",
                        host + " is requesting camera or microphone access."))
                    .setPositiveButton(ObsLanguage.t(activity, "Permitir", "Permitir", "Allow"), (d, i) -> {
                        if (destroyed || !BrowserSourceManager.sameOrigin(Uri.parse(uri),Uri.parse(currentUrl))) cb.reject();
                        else cb.grant(video == null || video.length == 0 ? null : video[0],
                                      mic == null || mic.length == 0 ? null : mic[0]);
                    })
                    .setNegativeButton(ObsLanguage.t(activity, "Cancelar", "Cancelar", "Cancel"), (d, i) -> cb.reject())
                    .setOnCancelListener(d -> cb.reject()).show();
            }
        });
        if (extension == null) extension = runtime.getWebExtensionController().ensureBuiltIn(
            "resource://android/assets/obs-gecko/", "sources@obsandroid.local");
        extension.accept(ext -> {
            if (destroyed) return;
            session.getWebExtensionController().setMessageDelegate(ext, new WebExtension.MessageDelegate() {
                @Override public void onConnect(WebExtension.Port p) { connect(p); }
            }, "obs_source");
            session.open(runtime);
            setSession(session);
            session.getCompositorController().setClearColor(android.graphics.Color.TRANSPARENT);
            session.setActive(active);
            ready = true;
            if (pendingUrl != null) session.loadUri(pendingUrl);
        }, error -> {
            extension = null;
            Log.e("ObsFirefox", "Source bridge unavailable", error);
            if (!destroyed && failed != null) failed.run();
        });
    }

    private void connect(WebExtension.Port p) {
        if (destroyed || !p.sender.isTopLevel()) { p.disconnect(); return; }
        port = p;
        p.setDelegate(new WebExtension.PortDelegate() {
            @Override public void onDisconnect(WebExtension.Port old) { if (port == old) port = null; }
            @Override public void onPortMessage(Object raw, WebExtension.Port from) {
                if (destroyed || from != port || !(raw instanceof JSONObject)) return;
                JSONObject m = (JSONObject)raw;
                String data = m.optString("data");
                if (data.length() > 262144) return;
                switch (m.optString("type")) {
                    case "chat": if (chat != null) chat.accept(data); break;
                    case "retry": if (chat != null && failed != null) failed.run(); break;
                    case "status": if (status != null) status.accept(data); break;
                    case "query": if (query != null) query.accept(data, reply -> {
                        if (from == port) send("reply",reply);
                    }); break;
                    case "pcm": if (audio != null && audioScript != null)
                        audio.pcm(data,m.optInt("rate"),m.optInt("channels")); break;
                    case "size": if (measured != null) { Consumer<String> cb = measured; measured = null; cb.accept(data); } break;
                }
            }
        });
        try {
            p.postMessage(new JSONObject().put("type","init").put("api",apiScript).put("audio",audioScript));
        } catch (Exception e) { Log.w("ObsFirefox","Bridge initialization failed",e); }
        if (sourceCss != null) css(sourceCss);
        if (chatRequested) startChat();
        while (!pendingScripts.isEmpty()) send("script",pendingScripts.removeFirst());
    }

    private void send(String type, String data) {
        if (port == null || destroyed) return;
        try { port.postMessage(new JSONObject().put("type",type).put("data",data)); }
        catch (Exception ignored) { }
    }
    void css(String value) { sourceCss = value; send("css",value); }
    void startChat() { chatRequested = true; send("chat",""); }
    void evaluateJavascript(String js, Consumer<String> callback) {
        if (destroyed) return;
        if (callback != null) { measured = callback; send("measure",""); return; }
        if (port == null) {
            if (pendingScripts.size() == 8) pendingScripts.removeFirst();
            pendingScripts.addLast(js);
        } else send("script",js);
    }
    static boolean isAllowedUri(String uri) {
        if (uri == null || uri.isEmpty()) return false;
        String lower = uri.trim().toLowerCase(java.util.Locale.US);
        return lower.startsWith("https://")
                || lower.startsWith("http://")
                || lower.equals("about:blank")
                || lower.startsWith("blob:")
                || lower.startsWith("data:");
    }

    void loadUrl(String url) {
        if (destroyed) return;
        if (document != null) { documents.remove(document); document = null; }
        if (localToken != null) { localRoots.remove(localToken); localToken = null; }
        if (url != null && url.startsWith("file:///android_asset/chat/preview.html")) {
            WebRemoteServer.ensureStarted(getContext());
            url = WebRemoteServer.getLocalLoopbackBase() + url.substring("file:///android_asset".length());
        } else if (url != null && url.startsWith("file://")) {
            String path = null;
            try {
                path = Uri.parse(url).getPath();
            } catch (Throwable ignored) {}
            if (path == null || path.isEmpty()) {
                path = url.substring("file://".length());
            }
            try {
                java.io.File target = new java.io.File(path).getCanonicalFile();
                java.io.File parent = target.getParentFile();
                if (target.isFile() && target.canRead() && parent != null && parent.isDirectory()) {
                    WebRemoteServer.ensureStarted(getContext());
                    String tok = java.util.UUID.randomUUID().toString();
                    localRoots.put(tok, parent);
                    localToken = tok;
                    url = WebRemoteServer.getLocalLoopbackBase()
                        + "/obs-local/" + WebRemoteServer.getLocalToken()
                        + "/" + tok + "/" + Uri.encode(target.getName());
                } else {
                    Log.w("ObsFirefox", "Local browser file not readable: " + path);
                    url = "about:blank";
                }
            } catch (Throwable e) {
                Log.w("ObsFirefox", "Failed to prepare local browser file", e);
                url = "about:blank";
            }
        }
        if (!isAllowedUri(url)) {
            Log.w("ObsFirefox", "Rejected disallowed URL in loadUrl: " + url);
            return;
        }
        pendingUrl = url;
        port = null;
        pendingScripts.clear();
        if (ready) session.loadUri(url);
    }
    void loadDataWithBaseURL(String base, String html, String mime, String charset, String unused) {
        if (destroyed) return;
        WebRemoteServer.ensureStarted(getContext());
        String key = "/obs-document/" + WebRemoteServer.getLocalToken() + "/" + java.util.UUID.randomUUID();
        String prefix = "<meta name=referrer content=no-referrer><base href='" + android.text.TextUtils.htmlEncode(base) + "'>";
        documents.put(key,(prefix + html).getBytes(StandardCharsets.UTF_8));
        loadUrl(WebRemoteServer.getLocalLoopbackBase() + key);
        document = key;
    }
    void onPause() { if (active && ready) session.setActive(false); active = false; }
    void onResume() { if (!active && ready) session.setActive(true); active = true; }
    void reload() { if (ready) session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE); }
    boolean canGoBack() { return back; }
    void goBack() { if (ready) session.goBack(); }
    void stopLoading() { if (ready) session.stop(); }
    void destroy() {
        destroyed = true;
        if (document != null) { documents.remove(document); document = null; }
        if (localToken != null) { localRoots.remove(localToken); localToken = null; }
        if (port != null) port.disconnect();
        port = null;
        if (ready) { releaseSession(); session.close(); ready = false; }
    }
}
