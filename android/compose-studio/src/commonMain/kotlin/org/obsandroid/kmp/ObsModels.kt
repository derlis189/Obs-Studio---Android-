// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.runtime.Immutable

@Immutable
data class ObsSourceItem(
    val id: Long,
    val name: String,
    val visible: Boolean,
    val locked: Boolean = false,
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 0f,
    val h: Float = 0f,
    val srcW: Int = 0,
    val srcH: Int = 0,
    val cropLeft: Int = 0,
    val cropRight: Int = 0,
    val cropTop: Int = 0,
    val cropBottom: Int = 0,
)

@Immutable
data class ObsSceneCollection(val id: String, val name: String)

data class ObsSceneTemplate(val id: String, val name: String, val description: String)

data class ObsSceneCollections(
    val current: String = "",
    val collections: List<ObsSceneCollection> = emptyList(),
    val templates: List<ObsSceneTemplate> = emptyList(),
)

@Immutable
data class ObsAudioChannel(
    val name: String,
    val volume: Float,
    val muted: Boolean,
    val balance: Float = .5f,
    val syncOffsetMs: Int = 0,
    val audioMixers: Int = 1,
)

@Immutable
data class ObsAudioLevel(
    val magL: Float = -60f,
    val magR: Float = -60f,
    val peakL: Float = -60f,
    val peakR: Float = -60f,
)

@Immutable
data class ObsTypeEntry(
    val id: String,
    val name: String,
    val video: Boolean = false,
    val audio: Boolean = false,
)

@Immutable
data class ObsFilterItem(
    val name: String,
    val id: String,
    val video: Boolean = false,
    val audio: Boolean = false,
    val enabled: Boolean = true,
)

@Immutable
data class ObsBugSlot(
    val index: Int,
    val assigned: Boolean = false,
    val visible: Boolean = false,
    val label: String = "Sin asignar",
    val uuid: String = "",
    val sourceName: String = "",
    val filePath: String = "",
    val isVideo: Boolean = false,
    val x: Int = 82,
    val y: Int = 6,
    val width: Int = 16,
    val height: Int = 16,
)

@Immutable
data class ObsVideoSourceRef(
    val name: String,
    val uuid: String,
)

@Immutable
data class ObsPropertyOption(
    val label: String,
    val stringValue: String? = null,
    val intValue: Long? = null,
    val doubleValue: Double? = null,
    val boolValue: Boolean? = null,
)

@Immutable
data class ObsProperty(
    val name: String,
    val label: String,
    val type: String, // bool, int, float, text, path, list, button, info
    val enabled: Boolean = true,
    val slider: Boolean = false,
    val password: Boolean = false,
    val multiline: Boolean = false,
    val min: Double = 0.0,
    val max: Double = 100.0,
    val step: Double = 1.0,
    val suffix: String = "",
    val format: String = "string",
    val boolValue: Boolean = false,
    val intValue: Long = 0L,
    val doubleValue: Double = 0.0,
    val stringValue: String = "",
    val options: List<ObsPropertyOption> = emptyList(),
)

@Immutable
data class ObsDirectSettings(
    val platform: String = "custom_rtmp",
    val server: String = "",
    val key: String = "",
    val reconnect: Boolean = true,
    val vBitrate: Int = 6000,
    val aBitrate: Int = 160,
    val encoder: String = "android_mediacodec_h264",
    val recFormat: String = "mp4",
    val recPath: String = "/storage/emulated/0/Movies/OBS Studio",
    val baseW: Int = 1280,
    val baseH: Int = 720,
    val outW: Int = 1280,
    val outH: Int = 720,
    val fps: Int = 30,
    val graphicsRenderer: String = "",
)

@Immutable
data class ObsStudioState(
    val connected: Boolean = false,
    val streaming: Boolean = false,
    val recording: Boolean = false,
    val studioMode: Boolean = false,
    val reconnecting: Boolean = false,
    val fps: Double = 0.0,
    val renderMs: Double = 0.0,
    val streamSec: Int = 0,
    val recSec: Int = 0,
    val streamBitrateKbps: Double = 0.0,
    val droppedFrames: Int = 0,
    val baseW: Int = 1920,
    val baseH: Int = 1080,
    val tempC: Double = 0.0,
    val battery: Int = -1,
    val charging: Boolean = false,
    val ramMb: Int = 0,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val screenCaptureStatus: String = "stopped",
    val appVersion: String = "",
    val activeScene: String = "",
    val previewScene: String = "",
    val scenes: List<String> = emptyList(),
    val sources: List<ObsSourceItem> = emptyList(),
    val audio: List<ObsAudioChannel> = emptyList(),
    val bugs: List<ObsBugSlot> = emptyList(),
    val allVideoSources: List<ObsVideoSourceRef> = emptyList(),
    val streamError: String = "",
    val recError: String = "",
)

@Immutable
data class ObsCatalog(
    val sources: List<ObsTypeEntry> = emptyList(),
    val filters: List<ObsTypeEntry> = emptyList(),
)

@Immutable
data class ObsActionResult(
    val ok: Boolean,
    val error: String = "",
    val name: String = "",
)

// ==================== Live Graphics (Lower Third, Bible, Timer, Scoreboard, Ticker) ====================

@Immutable
data class LowerThirdPreset(val badge: String, val title: String, val subtitle: String)

@Immutable
data class LowerThirdState(
    val visible: Boolean = false,
    val badge: String = "EN VIVO",
    val title: String = "",
    val subtitle: String = "",
    val accentColor: String = "#2563EB",
    val style: Int = 0,
    val presets: List<LowerThirdPreset> = emptyList(),
)

@Immutable
data class BibleState(
    val visible: Boolean = false,
    val book: Int = 42,
    val chapter: Int = 3,
    val verse: Int = 16,
    val verseEnd: Int = 16,
    val style: Int = 0,
    val ref: String = "",
    val text: String = "",
    val chapters: Int = 1,
    val verses: Int = 1,
)

@Immutable
data class BibleSearchResult(
    val book: Int,
    val chapter: Int,
    val verse: Int,
    val ref: String,
    val text: String,
)

@Immutable
data class TimerState(
    val visible: Boolean = false,
    val style: Int = 0,
    val mode: String = "countdown",
    val label: String = "",
    val doneText: String = "¡INICIAMOS!",
    val durationSec: Int = 300,
    val running: Boolean = false,
    val currentText: String = "05:00",
)

@Immutable
data class ScoreboardState(
    val visible: Boolean = false,
    val style: Int = 0,
    val homeName: String = "LOCAL",
    val awayName: String = "VISITA",
    val league: String = "EN VIVO",
    val period: String = "1T",
    val homeScore: Int = 0,
    val awayScore: Int = 0,
    val clockRunning: Boolean = false,
    val clockText: String = "00:00",
)

@Immutable
data class AdvancedTitleState(
    val onAir: Boolean = false,
    val template: Int = 0,
    val badge: String = "EN VIVO",
    val title: String = "",
    val subtitle: String = "",
    val ticker: String = "",
    val shimmer: Boolean = true,
)

@Immutable
data class LiveGraphicsState(
    val lowerThird: LowerThirdState = LowerThirdState(),
    val bible: BibleState = BibleState(),
    val timer: TimerState = TimerState(),
    val scoreboard: ScoreboardState = ScoreboardState(),
    val advancedTitle: AdvancedTitleState = AdvancedTitleState(),
)

// ==================== Multistream & Custom Browser Docks ====================

@Immutable
data class ObsMultistreamTarget(
    val id: String,
    val name: String,
    val server: String,
    val key: String,
    val bitrate: Int = 4000,
    val vertical: Boolean = false,
    val active: Boolean = false,
    val reconnecting: Boolean = false,
)

@Immutable
data class ObsVerticalStreamState(
    val configured: Boolean = false,
    val server: String = "",
    val key: String = "",
    val bitrate: Int = 3500,
    val res: Int = 0, // 0=720x1280, 1=1080x1920
    val scene: String = "",
    val sceneChoices: List<String> = emptyList(),
    val active: Boolean = false,
    val reconnecting: Boolean = false,
)

@Immutable
data class ObsMultistreamState(
    val targets: List<ObsMultistreamTarget> = emptyList(),
    val vertical: ObsVerticalStreamState = ObsVerticalStreamState(),
    val extraActiveCount: Int = 0,
)

@Immutable
data class ObsBrowserDock(
    val uuid: String,
    val title: String,
    val url: String,
    val desktop: Boolean = true,
) {
    val nativeId: Long
        get() {
            var h = 2166136261L
            for (ch in uuid) {
                h = ((h xor ch.code.toLong()) * 16777619L) and 0x7FFFFFFFL
            }
            return if (h == 0L) 1L else h
        }
}

@Immutable
data class PickedBugMedia(
    val path: String,
    val isVideo: Boolean,
)

/**
 * Pure Kotlin Multiplatform bridge contract between Compose Studio UI (commonMain)
 * and the native OBS C++ engine on Android (or future Desktop/iOS targets).
 */
interface ObsStudioBridge {
    suspend fun getState(): ObsStudioState
    suspend fun getAudioLevels(): Map<String, ObsAudioLevel>
    suspend fun executeAction(action: String, params: Map<String, Any?> = emptyMap()): ObsActionResult
    suspend fun sceneSourceAction(action: String, params: Map<String, Any?> = emptyMap()): ObsActionResult
    suspend fun getCollections(): ObsSceneCollections = ObsSceneCollections()
    suspend fun getCatalog(): ObsCatalog
    suspend fun getProperties(sourceName: String, filterName: String = ""): List<ObsProperty>
    suspend fun updateProperties(
        sourceName: String,
        values: Map<String, Any?>,
        filterName: String = "",
    ): List<ObsProperty>?
    suspend fun clickPropertyButton(
        sourceName: String,
        propName: String,
        filterName: String = "",
    ): List<ObsProperty>?
    suspend fun getFilters(sourceName: String): List<ObsFilterItem>
    suspend fun filterAction(action: String, params: Map<String, Any?> = emptyMap()): ObsActionResult
    suspend fun getSettings(): ObsDirectSettings
    suspend fun saveSettings(settings: ObsDirectSettings): Boolean

    // Live Graphics (Lower Third, Bible, Timer, Scoreboard, Advanced Titles/Ticker)
    suspend fun getGraphicsState(): LiveGraphicsState
    suspend fun executeGraphicsAction(action: String, params: Map<String, Any?> = emptyMap()): LiveGraphicsState
    suspend fun getBibleBooks(): List<String>
    suspend fun searchBible(query: String): List<BibleSearchResult>

    // Multistream & Vertical 9:16
    suspend fun getMultistream(): ObsMultistreamState
    suspend fun multistreamAction(action: String, params: Map<String, Any?> = emptyMap()): ObsActionResult

    // Custom Browser Docks (GeckoView — inline docked like Flutter)
    suspend fun getBrowserDocks(): List<ObsBrowserDock>
    suspend fun saveBrowserDocks(docks: List<ObsBrowserDock>): Boolean
    fun upsertBrowserDock(id: Long, url: String, desktop: Boolean)
    fun setBrowserDockBounds(id: Long, x: Int, y: Int, w: Int, h: Int, visible: Boolean)
    fun navigateBrowserDock(id: Long, action: Int) // 0=back, 1=forward, 2=reload
    fun destroyBrowserDock(id: Long)

    // Corner Logo / Bug Media Picker & General Property File Picker (Videos, Images, VTuber, LUTs, etc.)
    suspend fun pickBugMedia(): PickedBugMedia?
    suspend fun pickFile(
        mimeTypes: List<String> = emptyList(),
        extensions: List<String> = emptyList(),
    ): String? = null

    fun setEditorBackHandler(handler: (() -> Unit)?) {}
    fun requestScreenCapture() {}
    fun triggerVtuberGesture(id: String) {}
    fun setVtuberExpression(key: String, active: Boolean) {}
    fun setVtuberFraming(framing: String) {}
    fun openFloatingChat()
    fun toggleFloatingSceneOverlay()
    fun openWebRemoteQr()
    fun openGraphicsDriverSettings(): Boolean = false
    fun isEcoMode(): Boolean = false
    fun setEcoMode(enabled: Boolean) {}
    fun setSafeLockMode(locked: Boolean, pausePreview: Boolean, dimScreen: Boolean) {}
    fun getCurrentClockText(): String = ""
    fun getDefaultUiMode(): String = "compose"
    fun setDefaultUiMode(mode: String) {}
    fun switchUiMode(mode: String)
}
