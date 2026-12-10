// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.system.Os
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.obsandroid.kmp.*
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin + Compose Multiplatform (KMP) Studio Activity running DIRECTLY on libobs.
 * Loads ZERO Flutter engine and ZERO Qt6 libraries into RAM.
 */
class ComposeStudioActivity : ComponentActivity() {
    companion object {
        private const val TAG = "ComposeStudioActivity"
        private const val PREFS_NAME = "obs_android_prefs"
        private const val KEY_UI_MODE = "ui_mode"
        private const val REQ_PICK_BUG_MEDIA = 610
        private const val REQ_PICK_IMPORT_FILE = 611

        @Volatile
        private var sForeground = false

        @JvmStatic
        fun isForeground(): Boolean = sForeground
    }

    private val engineExec = Executors.newSingleThreadExecutor { r -> Thread(r, "OBS-KmpEngine") }
    private val meterExec = Executors.newSingleThreadExecutor { r -> Thread(r, "OBS-KmpMeter") }
    private val importExec = Executors.newSingleThreadExecutor { r -> Thread(r, "OBS-KmpImport") }
    private val engineDispatcher = engineExec.asCoroutineDispatcher()
    private val meterDispatcher = meterExec.asCoroutineDispatcher()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var editorBackCallback: androidx.activity.OnBackPressedCallback? = null
    private val foregroundState = mutableStateOf(true)

    @Volatile private var engineReady = false
    @Volatile private var switchingMode = false
    @Volatile private var safeLockActive = false
    @Volatile private var previewPausedByLock = false
    @Volatile private var pendingBugPick: CompletableDeferred<PickedBugMedia?>? = null
    @Volatile private var pendingFilePick: CompletableDeferred<String?>? = null
    @Volatile private var pendingFileExtensions: List<String> = emptyList()

    /**
     * Generational retired-queue controller for TextureView-backed OBS displays.
     * Guarantees Surface/SurfaceTexture.release() runs ONLY after libobs synchronously completes
     * obs_display_destroy() + eglDestroySurface() on engineExec, preventing EGL_BAD_SURFACE / SIGSEGV.
     */
    private inner class PreviewChannel(
        private val attachFn: (Surface, Int, Int) -> Boolean,
        private val detachFn: () -> Unit,
    ) {
        private val generation = AtomicLong(0L)
        private val retiredLock = Any()
        private val retired = ArrayDeque<Pair<Long, () -> Unit>>()
        @Volatile private var pendingSurface: Surface? = null
        @Volatile private var pendingW = 0
        @Volatile private var pendingH = 0
        @Volatile private var pendingGen = 0L

        fun onReady(surfaceObj: Any, w: Int, h: Int) {
            val surface = surfaceObj as? Surface ?: return
            val g = generation.incrementAndGet()
            pendingSurface = surface
            pendingW = w
            pendingH = h
            pendingGen = g
            try {
                engineExec.execute {
                    if (generation.get() == g && engineReady && !switchingMode && !previewPausedByLock &&
                        surface.isValid && w > 0 && h > 0
                    ) {
                        try { attachFn(surface, w, h) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        fun onDestroyed(releaseRetired: () -> Unit) {
            val g = generation.incrementAndGet()
            pendingSurface = null
            pendingW = 0
            pendingH = 0
            pendingGen = g
            synchronized(retiredLock) { retired.addLast(g to releaseRetired) }
            try {
                engineExec.execute {
                    try { detachFn() } catch (_: Throwable) {}
                    drainRetiredUpTo(g)
                }
            } catch (_: Throwable) {
                drainRetiredUpTo(Long.MAX_VALUE)
            }
        }

        fun attachPendingLocked() {
            val surf = pendingSurface
            val w = pendingW
            val h = pendingH
            val g = pendingGen
            if (engineReady && !switchingMode && !previewPausedByLock &&
                surf != null && surf.isValid && w > 0 && h > 0 && generation.get() == g
            ) {
                try { attachFn(surf, w, h) } catch (_: Throwable) {}
            }
        }

        fun detachLocked() {
            try { detachFn() } catch (_: Throwable) {}
        }

        fun detachAndDrainAllLocked() {
            pendingSurface = null
            pendingW = 0
            pendingH = 0
            try { detachFn() } catch (_: Throwable) {}
            drainRetiredUpTo(Long.MAX_VALUE)
        }

        private fun drainRetiredUpTo(maxGen: Long) {
            val toRelease = ArrayList<() -> Unit>()
            synchronized(retiredLock) {
                while (retired.isNotEmpty() && retired.first().first <= maxGen) {
                    toRelease.add(retired.removeFirst().second)
                }
            }
            for (release in toRelease) {
                try { release() } catch (_: Throwable) {}
            }
        }
    }

    private val programPreview = PreviewChannel(
        attachFn = { s, w, h -> NativeBridge.attachFlutterPreview(s, w, h) },
        detachFn = { NativeBridge.detachFlutterPreview() },
    )
    private val studioPreview = PreviewChannel(
        attachFn = { s, w, h -> NativeBridge.attachFlutterStudioPreview(s, w, h) },
        detachFn = { NativeBridge.detachFlutterStudioPreview() },
    )

    private val bridge = object : ObsStudioBridge {
        override suspend fun getState(): ObsStudioState = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext ObsStudioState(connected = false)
            val raw = try { NativeBridge.flutterGetState() } catch (_: Throwable) { "" }
            parseState(raw)
        }

        override suspend fun getCollections(): ObsSceneCollections = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext ObsSceneCollections()
            val data = JSONObject(NativeBridge.flutterGetCollections())
            val entries = data.optJSONArray("collections")
            val collections = (0 until (entries?.length() ?: 0)).mapNotNull { index ->
                val entry = entries?.optJSONObject(index) ?: return@mapNotNull null
                ObsSceneCollection(entry.optString("id"), entry.optString("name"))
            }
            val templates = data.optJSONArray("templates")
            val catalog = (0 until (templates?.length() ?: 0)).mapNotNull { index ->
                val entry = templates?.optJSONObject(index) ?: return@mapNotNull null
                val id = entry.optString("id")
                val name = entry.optString("name")
                if (id.isBlank() || name.isBlank()) return@mapNotNull null
                ObsSceneTemplate(id, name, entry.optString("description"))
            }
            ObsSceneCollections(data.optString("current"), collections, catalog)
        }

        override suspend fun getAudioLevels(): Map<String, ObsAudioLevel> = withContext(meterDispatcher) {
            if (!engineReady || switchingMode) return@withContext emptyMap()
            val raw = try { NativeBridge.flutterGetAudioLevels() } catch (_: Throwable) { "" }
            parseAudioLevels(raw)
        }

        override suspend fun executeAction(action: String, params: Map<String, Any?>): ObsActionResult =
            withContext(engineDispatcher) {
                if (!engineReady || switchingMode) return@withContext ObsActionResult(false, "Motor no listo")
                val payload = mapToJson(params + ("action" to action)).toString()
                val raw = try { NativeBridge.flutterExecuteAction(payload) } catch (t: Throwable) {
                    return@withContext ObsActionResult(false, t.message ?: "Error")
                }
                parseActionResult(raw)
            }

        override suspend fun sceneSourceAction(action: String, params: Map<String, Any?>): ObsActionResult =
            withContext(engineDispatcher) {
                if (!engineReady || switchingMode) return@withContext ObsActionResult(false, "Motor no listo")
                val payload = mapToJson(params + ("action" to action)).toString()
                val raw = try { NativeBridge.flutterSceneSourceAction(payload) } catch (t: Throwable) {
                    return@withContext ObsActionResult(false, t.message ?: "Error")
                }
                parseActionResult(raw)
            }

        override suspend fun getCatalog(): ObsCatalog = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext ObsCatalog()
            val raw = try { NativeBridge.flutterGetCatalog() } catch (_: Throwable) { "" }
            parseCatalog(raw)
        }

        override suspend fun getProperties(sourceName: String, filterName: String): List<ObsProperty> =
            withContext(engineDispatcher) {
                if (!engineReady || switchingMode) return@withContext emptyList()
                val raw = try { NativeBridge.flutterGetProperties(sourceName, filterName) } catch (_: Throwable) { "" }
                parseProperties(raw)
            }

        override suspend fun updateProperties(
            sourceName: String,
            values: Map<String, Any?>,
            filterName: String,
        ): List<ObsProperty>? = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext null
            val raw = try {
                NativeBridge.flutterUpdateProperties(sourceName, filterName, mapToJson(values).toString())
            } catch (_: Throwable) { "" }
            if (raw.isNullOrEmpty()) return@withContext null
            val obj = try { JSONObject(raw) } catch (_: Throwable) { return@withContext null }
            if (!obj.optBoolean("ok", false)) return@withContext null
            parsePropertiesArray(obj.optJSONArray("properties"))
        }

        override suspend fun clickPropertyButton(
            sourceName: String,
            propName: String,
            filterName: String,
        ): List<ObsProperty>? = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext null
            val raw = try {
                NativeBridge.flutterClickPropertyButton(sourceName, filterName, propName)
            } catch (_: Throwable) { "" }
            if (raw.isNullOrEmpty()) return@withContext null
            val obj = try { JSONObject(raw) } catch (_: Throwable) { return@withContext null }
            parsePropertiesArray(obj.optJSONArray("properties"))
        }

        override suspend fun getFilters(sourceName: String): List<ObsFilterItem> = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext emptyList()
            val raw = try { NativeBridge.flutterGetFilters(sourceName) } catch (_: Throwable) { "" }
            parseFilters(raw)
        }

        override suspend fun filterAction(action: String, params: Map<String, Any?>): ObsActionResult =
            withContext(engineDispatcher) {
                if (!engineReady || switchingMode) return@withContext ObsActionResult(false)
                val payload = mapToJson(params + ("action" to action)).toString()
                val raw = try { NativeBridge.flutterFilterAction(payload) } catch (_: Throwable) { "" }
                parseActionResult(raw)
            }

        override suspend fun getSettings(): ObsDirectSettings = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext ObsDirectSettings()
            val raw = try { NativeBridge.flutterGetSettings() } catch (_: Throwable) { "" }
            parseSettings(raw)
        }

        override suspend fun saveSettings(settings: ObsDirectSettings): Boolean = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext false
            val obj = JSONObject().apply {
                put("platform", settings.platform)
                put("server", settings.server)
                put("key", settings.key)
                put("reconnect", settings.reconnect)
                put("vBitrate", settings.vBitrate)
                put("aBitrate", settings.aBitrate)
                put("encoder", settings.encoder)
                put("recFormat", settings.recFormat)
                put("recPath", settings.recPath)
                put("baseW", settings.baseW)
                put("baseH", settings.baseH)
                put("outW", settings.outW)
                put("outH", settings.outH)
                put("fps", settings.fps)
            }
            val raw = try { NativeBridge.flutterSaveSettings(obj.toString()) } catch (_: Throwable) { "" }
            try { JSONObject(raw).optBoolean("ok", false) } catch (_: Throwable) { false }
        }

        // ---- Live Graphics (Lower Third, Bible, Timer, Scoreboard, Advanced Titles) ----
        override suspend fun getGraphicsState(): LiveGraphicsState = withContext(engineDispatcher) {
            val obj = try { LiveGraphicsManager.buildStateJsonObject(applicationContext) } catch (_: Throwable) { JSONObject() }
            parseGraphicsState(obj)
        }

        override suspend fun executeGraphicsAction(action: String, params: Map<String, Any?>): LiveGraphicsState =
            withContext(engineDispatcher) {
                val payload = mapToJson(params + ("action" to action)).toString()
                try { LiveGraphicsManager.executeActionJson(applicationContext, payload) } catch (_: Throwable) {}
                val obj = try { LiveGraphicsManager.buildStateJsonObject(applicationContext) } catch (_: Throwable) { JSONObject() }
                parseGraphicsState(obj)
            }

        override suspend fun getBibleBooks(): List<String> = withContext(engineDispatcher) {
            val raw = try { LiveGraphicsManager.getBibleBooksJson() } catch (_: Throwable) { "[]" }
            val out = mutableListOf<String>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) out.add(arr.optString(i, ""))
            } catch (_: Throwable) {}
            out
        }

        override suspend fun searchBible(query: String): List<BibleSearchResult> = withContext(engineDispatcher) {
            val raw = try { LiveGraphicsManager.searchBibleJson(applicationContext, query) } catch (_: Throwable) { "[]" }
            val out = mutableListOf<BibleSearchResult>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        BibleSearchResult(
                            book = o.optInt("book", 0),
                            chapter = o.optInt("chapter", 1),
                            verse = o.optInt("verse", 1),
                            ref = o.optString("ref", ""),
                            text = o.optString("text", ""),
                        ),
                    )
                }
            } catch (_: Throwable) {}
            out
        }

        // ---- Multistream & Vertical 9:16 ----
        override suspend fun getMultistream(): ObsMultistreamState = withContext(engineDispatcher) {
            if (!engineReady || switchingMode) return@withContext ObsMultistreamState()
            val raw = try { NativeBridge.flutterGetMultistream() } catch (_: Throwable) { "" }
            parseMultistream(raw)
        }

        override suspend fun multistreamAction(action: String, params: Map<String, Any?>): ObsActionResult =
            withContext(engineDispatcher) {
                if (!engineReady || switchingMode) return@withContext ObsActionResult(false, "Motor no listo")
                val payload = mapToJson(params + ("action" to action)).toString()
                val raw = try { NativeBridge.flutterMultistreamAction(payload) } catch (_: Throwable) { "" }
                parseActionResult(raw)
            }

        // ---- Custom Browser Docks (GeckoView) ----
        override suspend fun getBrowserDocks(): List<ObsBrowserDock> = withContext(engineDispatcher) {
            val raw = try { NativeBridge.flutterGetBrowserDocks() } catch (_: Throwable) { "[]" }
            val out = mutableListOf<ObsBrowserDock>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "")
                    val url = o.optString("url", "")
                    if (title.isNotEmpty() && url.isNotEmpty()) {
                        out.add(
                            ObsBrowserDock(
                                uuid = o.optString("uuid", UUID.randomUUID().toString()),
                                title = title,
                                url = url,
                                desktop = o.optBoolean("desktop", true),
                            ),
                        )
                    }
                }
            } catch (_: Throwable) {}
            out
        }

        override suspend fun saveBrowserDocks(docks: List<ObsBrowserDock>): Boolean = withContext(engineDispatcher) {
            val arr = JSONArray()
            for (d in docks) {
                arr.put(
                    JSONObject().apply {
                        put("uuid", d.uuid)
                        put("title", d.title)
                        put("url", d.url)
                        put("desktop", d.desktop)
                    },
                )
            }
            try { NativeBridge.flutterSaveBrowserDocks(arr.toString()) } catch (_: Throwable) { false }
        }

        override fun upsertBrowserDock(id: Long, url: String, desktop: Boolean) {
            mainHandler.post {
                try { CustomBrowserDockManager.createOrUpdate(id, url, desktop) } catch (_: Throwable) {}
            }
        }

        override fun setBrowserDockBounds(id: Long, x: Int, y: Int, w: Int, h: Int, visible: Boolean) {
            mainHandler.post {
                try { CustomBrowserDockManager.setBounds(id, x, y, w, h, visible) } catch (_: Throwable) {}
            }
        }

        override fun navigateBrowserDock(id: Long, action: Int) {
            mainHandler.post {
                try { CustomBrowserDockManager.navigate(id, action) } catch (_: Throwable) {}
            }
        }

        override fun destroyBrowserDock(id: Long) {
            mainHandler.post {
                try { CustomBrowserDockManager.destroy(id) } catch (_: Throwable) {}
            }
        }

        // ---- Corner Logo / Bug Media Picker & General File Picker (Video/Image/Audio/VTuber/LUT) ----
        override suspend fun pickBugMedia(): PickedBugMedia? {
            val deferred = CompletableDeferred<PickedBugMedia?>()
            pendingBugPick?.cancel()
            pendingBugPick = deferred
            mainHandler.post {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(pick, REQ_PICK_BUG_MEDIA)
                } catch (_: Throwable) {
                    pendingBugPick = null
                    deferred.complete(null)
                }
            }
            return deferred.await()
        }

        override suspend fun pickFile(mimeTypes: List<String>, extensions: List<String>): String? {
            val deferred = CompletableDeferred<String?>()
            pendingFilePick?.complete(null)
            pendingFilePick = deferred
            pendingFileExtensions = extensions.map { it.trim().trimStart('.').lowercase(Locale.US) }.filter { it.isNotEmpty() }
            mainHandler.post {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    if (mimeTypes.size == 1) {
                        type = mimeTypes[0]
                    } else if (mimeTypes.size > 1) {
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                    } else {
                        type = "*/*"
                    }
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(pick, REQ_PICK_IMPORT_FILE)
                } catch (_: Throwable) {
                    pendingFilePick = null
                    pendingFileExtensions = emptyList()
                    deferred.complete(null)
                }
            }
            return deferred.await()
        }

        override fun triggerVtuberGesture(id: String) {
            mainHandler.post { VtuberSourceManager.triggerQuickGesture(id, 4500) }
        }
        override fun setVtuberExpression(key: String, active: Boolean) {
            mainHandler.post { VtuberSourceManager.triggerLive2dExpression(key, active) }
        }
        override fun setVtuberFraming(framing: String) {
            engineExec.execute { NativeBridge.setVtuberFraming(framing) }
        }
        override fun requestScreenCapture() { ScreenCaptureController.request(this@ComposeStudioActivity) }
        override fun setEditorBackHandler(handler: (() -> Unit)?) {
            mainHandler.post {
                editorBackCallback?.remove()
                editorBackCallback = null
                if (handler != null) {
                    val callback = object : androidx.activity.OnBackPressedCallback(true) {
                        override fun handleOnBackPressed() { handler() }
                    }
                    onBackPressedDispatcher.addCallback(this@ComposeStudioActivity, callback)
                    editorBackCallback = callback
                }
            }
        }
        override fun openFloatingChat() {
            mainHandler.post { FloatingChatOverlay.openConfig(this@ComposeStudioActivity) }
        }

        override fun toggleFloatingSceneOverlay() {
            mainHandler.post { FloatingSceneOverlay.toggleFromTools(this@ComposeStudioActivity) }
        }

        override fun openWebRemoteQr() {
            mainHandler.post { WebRemoteServer.showQrDialog(this@ComposeStudioActivity) }
        }

        override fun openGraphicsDriverSettings(): Boolean {
            mainHandler.post { ObsHost.openGraphicsDriverSettings(this@ComposeStudioActivity) }
            return true
        }

        override fun isEcoMode(): Boolean = ThermalController.isEcoMode(this@ComposeStudioActivity)

        override fun setEcoMode(enabled: Boolean) {
            mainHandler.post { ThermalController.setEcoMode(this@ComposeStudioActivity, enabled) }
        }

        override fun setSafeLockMode(locked: Boolean, pausePreview: Boolean, dimScreen: Boolean) {
            safeLockActive = locked
            mainHandler.post {
                try {
                    val lp = window.attributes
                    val targetBrightness = if (locked && dimScreen) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    if (lp != null && lp.screenBrightness != targetBrightness) {
                        lp.screenBrightness = targetBrightness
                        window.attributes = lp
                    }
                    if (locked) ObsHost.reapplyImmersiveMode(this@ComposeStudioActivity)
                } catch (_: Throwable) {}
            }
            engineExec.execute {
                val wantPause = locked && pausePreview
                if (wantPause) {
                    if (!previewPausedByLock) {
                        previewPausedByLock = true
                        programPreview.detachLocked()
                        studioPreview.detachLocked()
                    }
                } else {
                    if (previewPausedByLock) {
                        previewPausedByLock = false
                        programPreview.attachPendingLocked()
                        studioPreview.attachPendingLocked()
                    }
                }
            }
        }

        override fun getCurrentClockText(): String {
            return try {
                SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            } catch (_: Throwable) {
                ""
            }
        }

        override fun getDefaultUiMode(): String {
            return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_UI_MODE, "compose") ?: "compose"
        }

        override fun setDefaultUiMode(mode: String) {
            if (mode == "compose" || mode == "flutter" || mode == "qt") {
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_UI_MODE, mode).apply()
            }
        }

        override fun switchUiMode(mode: String) {
            if (mode != "qt" && mode != "flutter") return
            performUiSwitch(mode)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        sForeground = true
        ObsHost.setActiveActivity(this)
        super.onCreate(savedInstanceState)
        ObsHost.publishExistingFlutterRecordings()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                OnBackInvokedCallback {
                    if (!safeLockActive) moveTaskToBack(true)
                },
            )
        }

        setContent {
            ObsStudioApp(
                bridge = bridge,
                isForeground = foregroundState.value,
                onPreviewSurfaceReady = { surfaceObj, w, h ->
                    programPreview.onReady(surfaceObj, w, h)
                },
                onPreviewSurfaceDestroyed = { releaseRetired ->
                    programPreview.onDestroyed(releaseRetired)
                },
                onStudioPreviewSurfaceReady = { surfaceObj, w, h ->
                    studioPreview.onReady(surfaceObj, w, h)
                },
                onStudioPreviewSurfaceDestroyed = { releaseRetired ->
                    studioPreview.onDestroyed(releaseRetired)
                },
            )
        }

        bootDirectLibObsAsync()
    }

    private fun bootDirectLibObsAsync() {
        engineExec.execute {
            try {
                ObsHost.prepareObsAssets(this)
                val files = filesDir
                val data = File(files, "obs-data")
                val frontendData = File(data, "obs-studio")
                val libs = applicationInfo.nativeLibraryDir

                try {
                    Os.setenv("HOME", files.absolutePath, true)
                    Os.setenv("OBS_DATA_PATH", frontendData.absolutePath + "/", true)
                    Os.setenv("OBS_ANDROID_FILES_PATH", files.absolutePath, true)
                    Os.setenv("OBS_ANDROID_DATA_PATH", data.absolutePath, true)
                    Os.setenv("OBS_ANDROID_LIBRARIES_PATH", libs, true)
                    val omtStorage = File(files, "omt")
                    if (File(libs, "libomtplugin.so").isFile &&
                        (omtStorage.isDirectory || omtStorage.mkdirs())
                    ) {
                        Os.setenv("OMT_STORAGE_PATH", omtStorage.absolutePath, true)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "setenv warning: ${t.message}")
                }

                CaptureService.resetForNewSession()
                NativeBridge.reopenSession()
                NativeBridge.configurePaths(files.absolutePath, data.absolutePath, libs)
                NativeBridge.registerCaptureHost(ObsHost::class.java)
                NativeBridge.registerActivityHost(ObsHost::class.java)
                NativeBridge.registerBrowserHost(BrowserSourceManager::class.java)
                NativeBridge.registerChatHost(NativeChatManager::class.java)
                NativeBridge.registerBrowserDockHost(CustomBrowserDockManager::class.java)
                NativeBridge.registerNdiHost(ObsHost::class.java)
                NativeBridge.registerVtuberHost(ObsHost::class.java)
                NativeBridge.registerGraphicsHost(LiveGraphicsManager::class.java)
                NativeBridge.registerBgSegmenterHost(BgSegmenterManager::class.java)

                // Initialize LiveGraphicsManager synchronously BEFORE libobs restores Moscas / graphic sources
                LiveGraphicsManager.init(this@ComposeStudioActivity)
                mainHandler.post {
                    ThermalController.start(this@ComposeStudioActivity)
                    PtzControlManager.init(this@ComposeStudioActivity)
                }

                val ok = NativeBridge.flutterStartEngine(files.absolutePath, data.absolutePath, libs)
                engineReady = ok
                Log.i(TAG, "Direct libobs boot in KMP Compose (zero Flutter, zero Qt6) ok=$ok")
                if (ok) {
                    programPreview.attachPendingLocked()
                    studioPreview.attachPendingLocked()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Direct libobs boot failed", t)
            }
        }
    }

    fun applyGraphicsDriverAndRestart(driverChoice: String) {
        if (!ObsHost.reserveUiSwitch()) {
            Toast.makeText(this, "Esperá a que terminen las exportaciones antes de cambiar el controlador gráfico.", Toast.LENGTH_LONG).show()
            return
        }
        switchingMode = true
        engineExec.execute {
            val ready = try { NativeBridge.beginUiSwitch() } catch (e: Throwable) {
                Log.e(TAG, "Driver restart preflight failed", e); false
            }
            if (!ready) {
                ObsHost.cancelUiSwitch()
                mainHandler.post {
                    switchingMode = false
                    Toast.makeText(this, "Detené las salidas y esperá las operaciones pendientes antes de cambiar el controlador gráfico.", Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            val previousChoice = GraphicsDriverSelector.currentChoice(applicationContext)
            var applyError = if (previousChoice == null) {
                "No se pudo leer el controlador anterior."
            } else {
                GraphicsDriverSelector.applyChoice(applicationContext, driverChoice)
            }
            if (applyError == null) {
                applyError = GraphicsDiagnostics.validateBlocking(applicationContext, driverChoice)
                if (applyError != null) {
                    val rollback = GraphicsDriverSelector.applyChoice(applicationContext, previousChoice)
                    if (rollback != null) applyError += " No se pudo restaurar la selección anterior: $rollback"
                }
            }
            val failure = applyError
            if (failure != null) {
                NativeBridge.reopenSession()
                ObsHost.cancelUiSwitch()
                Log.e(TAG, "Graphics driver preflight failed: $failure")
                mainHandler.post {
                    switchingMode = false
                    Toast.makeText(this, failure, Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            shutdownDirectRuntimeLocked()
            NativeBridge.prepareUiSwitch()
            mainHandler.post {
                ObsHost.switchUiProcess(this@ComposeStudioActivity, "compose")
            }
        }
    }

    private fun performUiSwitch(targetMode: String) {
        if (!ObsHost.reserveUiSwitch()) {
            mainHandler.post {
                Toast.makeText(this, "Esperá a que terminen las operaciones antes de cambiar de interfaz.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        switchingMode = true
        engineExec.execute {
            val ready = try { NativeBridge.beginUiSwitch() } catch (_: Throwable) { false }
            if (!ready) {
                ObsHost.cancelUiSwitch()
                switchingMode = false
                mainHandler.post {
                    Toast.makeText(this, "Detené la transmisión o grabación antes de cambiar de interfaz.", Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_UI_MODE, targetMode).apply()
            shutdownDirectRuntimeLocked()
            NativeBridge.prepareUiSwitch()
            mainHandler.post {
                ObsHost.switchUiProcess(this@ComposeStudioActivity, targetMode)
            }
        }
    }

    private fun shutdownDirectRuntimeLocked() {
        engineReady = false
        programPreview.detachAndDrainAllLocked()
        studioPreview.detachAndDrainAllLocked()
        try { NativeBridge.quiesceCallbacks() } catch (_: Throwable) {}
        try { CaptureService.prepareForNativeShutdown() } catch (_: Throwable) {}
        try { FloatingSceneOverlay.hide() } catch (_: Throwable) {}
        try { FloatingChatOverlay.hide() } catch (_: Throwable) {}
        try { WebRemoteServer.stop() } catch (_: Throwable) {}
        try { VtuberSourceManager.destroyAll() } catch (_: Throwable) {}
        try { LiveGraphicsManager.destroyAll() } catch (_: Throwable) {}
        try { PtzControlManager.shutdown() } catch (_: Throwable) {}
        try { BrowserSourceManager.destroyAll() } catch (_: Throwable) {}
        try { NativeChatManager.destroyAll() } catch (_: Throwable) {}
        try { CustomBrowserDockManager.destroyAll() } catch (_: Throwable) {}
        try { ThermalController.stop() } catch (_: Throwable) {}
        try { NativeBridge.flutterStopEngine() } catch (_: Throwable) {}
        try { stopService(Intent(this, CaptureService::class.java)) } catch (_: Throwable) {}
    }

    private fun copyBugMediaUri(uri: Uri): PickedBugMedia? {
        return try {
            val mime = contentResolver.getType(uri)
            var name = ""
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: ""
            }
            var ext = ""
            val dot = name.lastIndexOf('.')
            if (dot >= 0 && dot + 1 < name.length) ext = name.substring(dot + 1).lowercase(Locale.US)
            val isVideo = (mime != null && mime.startsWith("video/")) ||
                ext in setOf("mp4", "mov", "webm", "mkv")
            if (ext.isEmpty()) ext = if (isVideo) "mp4" else "png"
            val dir = File(filesDir, "obs-studio/overlay-media")
            if (!dir.exists()) dir.mkdirs()
            val dst = File(dir, "${UUID.randomUUID()}.$ext")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dst).use { out -> input.copyTo(out) }
            } ?: return null
            PickedBugMedia(dst.absolutePath, isVideo)
        } catch (t: Throwable) {
            Log.w(TAG, "copyBugMediaUri failed: ${t.message}")
            null
        }
    }

    private fun copyImportedFile(uri: Uri, allowedExtensions: List<String>): String? {
        var dst: File? = null
        return try {
            var name = ""
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: ""
            }
            if (name.isBlank()) {
                val mime = contentResolver.getType(uri) ?: ""
                name = when {
                    mime.startsWith("video/") -> "video.mp4"
                    mime.startsWith("image/") -> "imagen.png"
                    mime.startsWith("audio/") -> "audio.mp3"
                    else -> "archivo"
                }
            }
            val lowerName = name.lowercase(Locale.US)
            if (allowedExtensions.isNotEmpty() && allowedExtensions.none { lowerName.endsWith(".$it") }) {
                mainHandler.post {
                    Toast.makeText(
                        this,
                        "Formato no compatible. Extensiones válidas: ${allowedExtensions.joinToString(", ")}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return null
            }
            val safeName = buildString(name.length) {
                for (ch in name) {
                    append(if (ch in "/\\:*?\"<>|") '_' else ch)
                }
            }.trim().ifEmpty { "archivo" }
            val dir = File(filesDir, "obs-studio/imports")
            if (!dir.exists()) dir.mkdirs()
            dst = File(dir, "${UUID.randomUUID()}_$safeName")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dst).use { out ->
                    val buf = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > 512L * 1024L * 1024L) {
                            throw IllegalArgumentException("El archivo supera el límite de 512 MiB.")
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: run {
                dst?.delete()
                return null
            }
            dst.absolutePath
        } catch (t: Throwable) {
            dst?.delete()
            Log.w(TAG, "copyImportedFile failed: ${t.message}")
            mainHandler.post {
                Toast.makeText(this, "No se pudo importar el archivo: ${t.message}", Toast.LENGTH_LONG).show()
            }
            null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_BUG_MEDIA) {
            val def = pendingBugPick
            pendingBugPick = null
            if (def != null) {
                val uri = if (resultCode == RESULT_OK) data?.data else null
                if (uri == null) {
                    def.complete(null)
                } else {
                    importExec.execute { def.complete(copyBugMediaUri(uri)) }
                }
            }
            return
        }
        if (requestCode == REQ_PICK_IMPORT_FILE) {
            val def = pendingFilePick
            val exts = pendingFileExtensions
            pendingFilePick = null
            pendingFileExtensions = emptyList()
            if (def != null) {
                val uri = if (resultCode == RESULT_OK) data?.data else null
                if (uri == null) {
                    def.complete(null)
                } else {
                    importExec.execute { def.complete(copyImportedFile(uri, exts)) }
                }
            }
            return
        }
        ObsHost.handleActivityResult(this, requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        ObsHost.handlePermissionResult(this, requestCode, grantResults)
    }

    override fun onResume() {
        sForeground = true
        ObsHost.setActiveActivity(this)
        super.onResume()
        CustomBrowserDockManager.onActivityPaused(false)
        FloatingSceneOverlay.onAppForegrounded(this)
        if (CaptureService.sessionBgActive) {
            try {
                startService(Intent(this, CaptureService::class.java)
                    .setAction(CaptureService.SESSION_KEEPALIVE)
                    .putExtra("active", false))
            } catch (_: Throwable) {}
        }
        if (CaptureService.needsCameraRecovery()) {
            try {
                CaptureService.startAction(this, Intent(this, CaptureService::class.java)
                    .setAction(CaptureService.CAMERA_RECOVER), true)
            } catch (_: Throwable) {}
        }
    }

    override fun onStart() {
        super.onStart()
        foregroundState.value = true
        NativeBridge.setAppForeground(true)
    }

    override fun onPause() {
        // Promote SPECIAL_USE session keepalive while Activity still holds TOP/foreground state on Android 14-17.
        if (!switchingMode && !isFinishing && !CaptureService.hasHardwareOrBroadcastForeground()) {
            try {
                val keepalive = Intent(this, CaptureService::class.java)
                    .setAction(CaptureService.SESSION_KEEPALIVE)
                    .putExtra("active", true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(keepalive)
                else startService(keepalive)
            } catch (_: Throwable) {}
        }
        super.onPause()
    }

    override fun onStop() {
        sForeground = false
        foregroundState.value = false
        NativeBridge.setAppForeground(false)
        CustomBrowserDockManager.onActivityPaused(true)
        if (!switchingMode && !isFinishing) {
            FloatingSceneOverlay.onAppBackgrounded(this)
        }
        super.onStop()
    }

    override fun onDestroy() {
        sForeground = false
        safeLockActive = false
        previewPausedByLock = false
        try {
            val lp = window.attributes
            if (lp != null && lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
        } catch (_: Throwable) {}
        ObsHost.clearIfMatches(this)
        if (isFinishing && !switchingMode) {
            engineExec.execute { shutdownDirectRuntimeLocked() }
        } else if (!switchingMode) {
            engineExec.execute {
                programPreview.detachAndDrainAllLocked()
                studioPreview.detachAndDrainAllLocked()
            }
        }
        engineExec.shutdown()
        meterExec.shutdown()
        importExec.shutdown()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!safeLockActive) {
            moveTaskToBack(true)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MemoryTrimController.onTrimMemory(level)
    }

    // ==================== JSON Helpers ====================

    private fun mapToJson(map: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) {
            when (v) {
                null -> obj.put(k, JSONObject.NULL)
                else -> obj.put(k, v)
            }
        }
        return obj
    }

    private fun parseActionResult(raw: String?): ObsActionResult {
        if (raw.isNullOrEmpty()) return ObsActionResult(false)
        return try {
            val o = JSONObject(raw)
            ObsActionResult(
                ok = o.optBoolean("ok", false),
                error = o.optString("error", ""),
                name = o.optString("name", ""),
            )
        } catch (_: Throwable) {
            ObsActionResult(false)
        }
    }

    private fun parseState(raw: String?): ObsStudioState {
        if (raw.isNullOrEmpty()) return ObsStudioState(connected = false)
        return try {
            val j = JSONObject(raw)
            val health = j.optJSONObject("health")
            val scenes = mutableListOf<String>()
            val scArr = j.optJSONArray("scenes")
            if (scArr != null) {
                for (i in 0 until scArr.length()) {
                    val s = scArr.optString(i, "")
                    if (s.isNotEmpty()) scenes.add(s)
                }
            }
            val sources = mutableListOf<ObsSourceItem>()
            val srcArr = j.optJSONArray("sources")
            if (srcArr != null) {
                for (i in 0 until srcArr.length()) {
                    val o = srcArr.optJSONObject(i) ?: continue
                    sources.add(
                        ObsSourceItem(
                            id = o.optLong("id", -1),
                            name = o.optString("name", ""),
                            visible = o.optBoolean("visible", true),
                            locked = o.optBoolean("locked", false),
                            x = o.optDouble("x", 0.0).toFloat(),
                            y = o.optDouble("y", 0.0).toFloat(),
                            w = o.optDouble("w", 0.0).toFloat(),
                            h = o.optDouble("h", 0.0).toFloat(),
                            srcW = o.optInt("srcW", 0),
                            srcH = o.optInt("srcH", 0),
                            cropLeft = o.optInt("cropLeft", 0),
                            cropRight = o.optInt("cropRight", 0),
                            cropTop = o.optInt("cropTop", 0),
                            cropBottom = o.optInt("cropBottom", 0),
                        ),
                    )
                }
                // obs_scene_enum_items returns bottom-to-top draw order; reverse so index 0 is topmost layer
                // (matching OBS Desktop layer stack and top-down preview touch hit-testing).
                sources.reverse()
            }
            val audio = mutableListOf<ObsAudioChannel>()
            val audArr = j.optJSONArray("audio")
            if (audArr != null) {
                for (i in 0 until audArr.length()) {
                    val o = audArr.optJSONObject(i) ?: continue
                    audio.add(
                        ObsAudioChannel(
                            name = o.optString("name", ""),
                            volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f),
                            muted = o.optBoolean("muted", false),
                            balance = o.optDouble("balance", .5).toFloat(),
                            syncOffsetMs = o.optInt("syncOffsetMs", 0),
                            audioMixers = o.optInt("audioMixers", 1),
                        ),
                    )
                }
            }
            val bugs = mutableListOf<ObsBugSlot>()
            val bugArr = j.optJSONArray("bugs")
            if (bugArr != null) {
                for (i in 0 until bugArr.length()) {
                    val o = bugArr.optJSONObject(i) ?: continue
                    bugs.add(
                        ObsBugSlot(
                            index = o.optInt("index", i),
                            assigned = o.optBoolean("assigned", false),
                            visible = o.optBoolean("visible", false),
                            label = o.optString("label", "Sin asignar"),
                            uuid = o.optString("uuid", ""),
                            sourceName = o.optString("sourceName", ""),
                            filePath = o.optString("filePath", ""),
                            isVideo = o.optBoolean("isVideo", false),
                            x = o.optInt("x", 82),
                            y = o.optInt("y", 6),
                            width = o.optInt("width", 16),
                            height = o.optInt("height", 16),
                        ),
                    )
                }
            }
            val allVids = mutableListOf<ObsVideoSourceRef>()
            val vidArr = j.optJSONArray("allVideoSources")
            if (vidArr != null) {
                for (i in 0 until vidArr.length()) {
                    val o = vidArr.optJSONObject(i) ?: continue
                    allVids.add(ObsVideoSourceRef(o.optString("name", ""), o.optString("uuid", "")))
                }
            }

            val pss = health?.optInt("process_pss_mb", 0) ?: 0
            val fallbackRam = (health?.optInt("java_heap_mb", 0) ?: 0) + (health?.optInt("native_heap_mb", 0) ?: 0)
            ObsStudioState(
                connected = true,
                streaming = j.optBoolean("streaming", false),
                recording = j.optBoolean("recording", false),
                studioMode = j.optBoolean("studioMode", false),
                reconnecting = j.optBoolean("reconnecting", false),
                fps = j.optDouble("fps", 0.0),
                renderMs = j.optDouble("render_ms", 0.0),
                streamSec = j.optInt("streamSec", 0),
                recSec = j.optInt("recSec", 0),
                streamBitrateKbps = j.optDouble("streamBitrateKbps", 0.0),
                droppedFrames = j.optInt("droppedFrames", 0),
                baseW = j.optInt("baseW", 1920),
                baseH = j.optInt("baseH", 1080),
                tempC = health?.optDouble("temp_c", 0.0) ?: 0.0,
                battery = health?.optInt("battery", -1) ?: -1,
                charging = health?.optBoolean("charging", false) ?: false,
                ramMb = if (pss > 0) pss else fallbackRam,
                canUndo = j.optBoolean("canUndo", false),
                canRedo = j.optBoolean("canRedo", false),
                screenCaptureStatus = health?.optString("screen_capture", "stopped") ?: "stopped",
                appVersion = health?.optString("app_version", "") ?: "",
                activeScene = j.optString("activeScene", ""),
                previewScene = j.optString("previewScene", ""),
                scenes = scenes,
                sources = sources,
                audio = audio,
                bugs = bugs,
                allVideoSources = allVids,
                streamError = j.optString("streamError", ""),
                recError = j.optString("recError", ""),
            )
        } catch (_: Throwable) {
            ObsStudioState(connected = false)
        }
    }

    private fun parseGraphicsState(root: JSONObject): LiveGraphicsState {
        val ltObj = root.optJSONObject("lowerthird")
        val ltPresets = mutableListOf<LowerThirdPreset>()
        ltObj?.optJSONArray("presets")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                ltPresets.add(LowerThirdPreset(p.optString("badge", ""), p.optString("title", ""), p.optString("subtitle", "")))
            }
        }
        val lt = if (ltObj != null) LowerThirdState(
            visible = ltObj.optBoolean("visible", false),
            badge = ltObj.optString("badge", "EN VIVO"),
            title = ltObj.optString("title", ""),
            subtitle = ltObj.optString("subtitle", ""),
            accentColor = ltObj.optString("accentColor", "#2563EB"),
            style = ltObj.optInt("style", 0),
            presets = ltPresets,
        ) else LowerThirdState()

        val bbObj = root.optJSONObject("bible")
        val bb = if (bbObj != null) BibleState(
            visible = bbObj.optBoolean("visible", false),
            book = bbObj.optInt("book", 42),
            chapter = bbObj.optInt("chapter", 3),
            verse = bbObj.optInt("verse", 16),
            verseEnd = bbObj.optInt("verseEnd", 16),
            style = bbObj.optInt("style", 0),
            ref = bbObj.optString("ref", ""),
            text = bbObj.optString("text", ""),
            chapters = bbObj.optInt("chapters", 1),
            verses = bbObj.optInt("verses", 1),
        ) else BibleState()

        val tmObj = root.optJSONObject("timer")
        val tm = if (tmObj != null) TimerState(
            visible = tmObj.optBoolean("visible", false),
            style = tmObj.optInt("style", 0),
            mode = tmObj.optString("mode", "countdown"),
            label = tmObj.optString("label", ""),
            doneText = tmObj.optString("doneText", "¡INICIAMOS!"),
            durationSec = tmObj.optInt("durationSec", 300),
            running = tmObj.optBoolean("running", false),
            currentText = tmObj.optString("currentText", "05:00"),
        ) else TimerState()

        val sbObj = root.optJSONObject("scoreboard")
        val sb = if (sbObj != null) ScoreboardState(
            visible = sbObj.optBoolean("visible", false),
            style = sbObj.optInt("style", 0),
            homeName = sbObj.optString("homeName", "LOCAL"),
            awayName = sbObj.optString("awayName", "VISITA"),
            league = sbObj.optString("league", "EN VIVO"),
            period = sbObj.optString("period", "1T"),
            homeScore = sbObj.optInt("homeScore", 0),
            awayScore = sbObj.optInt("awayScore", 0),
            clockRunning = sbObj.optBoolean("clockRunning", false),
            clockText = sbObj.optString("clockText", "00:00"),
        ) else ScoreboardState()

        val atObj = root.optJSONObject("advancedTitle")
        val at = if (atObj != null) AdvancedTitleState(
            onAir = atObj.optBoolean("onAir", false),
            template = atObj.optInt("template", 0),
            badge = atObj.optString("badge", "EN VIVO"),
            title = atObj.optString("title", ""),
            subtitle = atObj.optString("subtitle", ""),
            ticker = atObj.optString("ticker", ""),
            shimmer = atObj.optBoolean("shimmer", true),
        ) else AdvancedTitleState()

        return LiveGraphicsState(lt, bb, tm, sb, at)
    }

    private fun parseMultistream(raw: String?): ObsMultistreamState {
        if (raw.isNullOrEmpty()) return ObsMultistreamState()
        return try {
            val j = JSONObject(raw)
            val targets = mutableListOf<ObsMultistreamTarget>()
            j.optJSONArray("targets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    targets.add(
                        ObsMultistreamTarget(
                            id = o.optString("id", ""),
                            name = o.optString("name", "Destino"),
                            server = o.optString("server", ""),
                            key = o.optString("key", ""),
                            bitrate = o.optInt("bitrate", 4000),
                            vertical = o.optBoolean("vertical", false),
                            active = o.optBoolean("active", false),
                            reconnecting = o.optBoolean("reconnecting", false),
                        ),
                    )
                }
            }
            val vo = j.optJSONObject("vertical")
            val vert = if (vo != null) ObsVerticalStreamState(
                configured = vo.optBoolean("configured", false),
                server = vo.optString("server", ""),
                key = vo.optString("key", ""),
                bitrate = vo.optInt("bitrate", 3500),
                res = vo.optInt("res", 0),
                scene = vo.optString("scene"),
                sceneChoices = vo.optJSONArray("sceneChoices")?.let { entries ->
                    (0 until entries.length()).map { entries.optString(it) }.filter { it.isNotEmpty() }
                } ?: emptyList(),
                active = vo.optBoolean("active", false),
                reconnecting = vo.optBoolean("reconnecting", false),
            ) else ObsVerticalStreamState()
            ObsMultistreamState(targets, vert, j.optInt("extraActiveCount", 0))
        } catch (_: Throwable) {
            ObsMultistreamState()
        }
    }

    private fun parseAudioLevels(raw: String?): Map<String, ObsAudioLevel> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            val j = JSONObject(raw)
            val out = HashMap<String, ObsAudioLevel>()
            val keys = j.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = j.optJSONArray(k) ?: continue
                if (arr.length() >= 4) {
                    out[k] = ObsAudioLevel(
                        magL = arr.optDouble(0, -60.0).toFloat(),
                        magR = arr.optDouble(1, -60.0).toFloat(),
                        peakL = arr.optDouble(2, -60.0).toFloat(),
                        peakR = arr.optDouble(3, -60.0).toFloat(),
                    )
                }
            }
            out
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun parseCatalog(raw: String?): ObsCatalog {
        if (raw.isNullOrEmpty()) return ObsCatalog()
        return try {
            val j = JSONObject(raw)
            fun parseArr(arr: JSONArray?): List<ObsTypeEntry> {
                val out = mutableListOf<ObsTypeEntry>()
                if (arr == null) return out
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        ObsTypeEntry(
                            id = o.optString("id", ""),
                            name = o.optString("name", ""),
                            video = o.optBoolean("video", false),
                            audio = o.optBoolean("audio", false),
                        ),
                    )
                }
                return out
            }
            ObsCatalog(parseArr(j.optJSONArray("sources")), parseArr(j.optJSONArray("filters")))
        } catch (_: Throwable) {
            ObsCatalog()
        }
    }

    private fun parseProperties(raw: String?): List<ObsProperty> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            parsePropertiesArray(JSONObject(raw).optJSONArray("properties"))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parsePropertiesArray(arr: JSONArray?): List<ObsProperty> {
        if (arr == null) return emptyList()
        val out = mutableListOf<ObsProperty>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optString("type", "")
            val fmt = o.optString("format", "string")
            val opts = mutableListOf<ObsPropertyOption>()
            o.optJSONArray("options")?.let { optArr ->
                for (k in 0 until optArr.length()) {
                    val op = optArr.optJSONObject(k) ?: continue
                    opts.add(
                        ObsPropertyOption(
                            label = op.optString("label", ""),
                            stringValue = if (fmt == "string") op.optString("value", "") else null,
                            intValue = if (fmt == "int") op.optLong("value", 0L) else null,
                            doubleValue = if (fmt == "float") op.optDouble("value", 0.0) else null,
                            boolValue = if (fmt == "bool") op.optBoolean("value", false) else null,
                        ),
                    )
                }
            }
            out.add(
                ObsProperty(
                    name = o.optString("name", ""),
                    label = o.optString("label", ""),
                    type = type,
                    enabled = o.optBoolean("enabled", true),
                    slider = o.optBoolean("slider", false),
                    password = o.optBoolean("password", false),
                    multiline = o.optBoolean("multiline", false),
                    min = o.optDouble("min", 0.0),
                    max = o.optDouble("max", 100.0),
                    step = o.optDouble("step", 1.0),
                    suffix = o.optString("suffix", ""),
                    format = fmt,
                    boolValue = if (type == "bool" || (type == "list" && fmt == "bool")) o.optBoolean("value", false) else false,
                    intValue = if (type == "int" || (type == "list" && fmt == "int")) o.optLong("value", 0L) else 0L,
                    doubleValue = if (type == "float" || (type == "list" && fmt == "float")) o.optDouble("value", 0.0) else 0.0,
                    stringValue = if (type == "text" || type == "path" || type == "info" || (type == "list" && fmt == "string"))
                        o.optString("value", "") else "",
                    options = opts,
                ),
            )
        }
        return out
    }

    private fun parseFilters(raw: String?): List<ObsFilterItem> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<ObsFilterItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    ObsFilterItem(
                        name = o.optString("name", ""),
                        id = o.optString("id", ""),
                        video = o.optBoolean("video", false),
                        audio = o.optBoolean("audio", false),
                        enabled = o.optBoolean("enabled", true),
                    ),
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseSettings(raw: String?): ObsDirectSettings {
        if (raw.isNullOrEmpty()) return ObsDirectSettings()
        return try {
            val j = JSONObject(raw)
            ObsDirectSettings(
                platform = j.optString("platform", "custom_rtmp"),
                server = j.optString("server", ""),
                key = j.optString("key", ""),
                reconnect = j.optBoolean("reconnect", true),
                vBitrate = j.optInt("vBitrate", 6000),
                aBitrate = j.optInt("aBitrate", 160),
                encoder = j.optString("encoder", "android_mediacodec_h264"),
                recFormat = j.optString("recFormat", "mp4"),
                recPath = j.optString("recPath", "/storage/emulated/0/Movies/OBS Studio"),
                baseW = j.optInt("baseW", 1280),
                baseH = j.optInt("baseH", 720),
                outW = j.optInt("outW", 1280),
                outH = j.optInt("outH", 720),
                fps = j.optInt("fps", 30),
                graphicsRenderer = j.optString("graphicsRenderer", ""),
            )
        } catch (_: Throwable) {
            ObsDirectSettings()
        }
    }
}
