// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multiplatform expect composable for the native hardware OBS video preview surface.
 */
@Composable
expect fun ObsVideoPreview(
    modifier: Modifier,
    onSurfaceReady: (Any, Int, Int) -> Unit,
    onSurfaceDestroyed: (() -> Unit) -> Unit,
)

private enum class StudioTab(val label: String, val icon: ImageVector) {
    Scenes("Escenas", Icons.Default.Layers),
    Sources("Fuentes", Icons.Default.Widgets),
    Audio("Audio", Icons.Default.GraphicEq),
    Graphics("Gráficos", Icons.Default.TextFields),
    Panels("Paneles", Icons.Default.Web),
    Tools("Más", Icons.Default.Dashboard),
}

private data class FilterTarget(val sourceName: String, val audioFirst: Boolean)

@Composable
fun ObsStudioApp(
    bridge: ObsStudioBridge,
    isForeground: Boolean = true,
    onPreviewSurfaceReady: (Any, Int, Int) -> Unit,
    onPreviewSurfaceDestroyed: (() -> Unit) -> Unit,
    onStudioPreviewSurfaceReady: (Any, Int, Int) -> Unit = { _, _, _ -> },
    onStudioPreviewSurfaceDestroyed: (() -> Unit) -> Unit = { it() },
) {
    ObsStudioTheme {
        val scope = rememberCoroutineScope()
        var state by remember { mutableStateOf(ObsStudioState()) }
        var extraLiveCount by remember { mutableStateOf(0) }
        var levels by remember { mutableStateOf<Map<String, ObsAudioLevel>>(emptyMap()) }
        var catalog by remember { mutableStateOf(ObsCatalog()) }
        var activeTab by remember { mutableStateOf(StudioTab.Sources) }
        var selectedSourceId by remember { mutableStateOf<Long?>(null) }
        var canvasDragging by remember { mutableStateOf(false) }

        // Modals
        var propsSource by remember { mutableStateOf<String?>(null) }
        var showCollections by remember { mutableStateOf(false) }
        var showVtuber by remember { mutableStateOf(false) }
        var cropTarget by remember { mutableStateOf<Pair<ObsSourceItem, String>?>(null) }
        var filterTarget by remember { mutableStateOf<FilterTarget?>(null) }
        var showAddSource by remember { mutableStateOf(false) }
        var showAddScene by remember { mutableStateOf(false) }
        var showSettings by remember { mutableStateOf(false) }
        var showMultistream by remember { mutableStateOf(false) }
        var showUiSwitcher by remember { mutableStateOf(false) }
        var confirmSwitchTarget by remember { mutableStateOf<String?>(null) }
        var editingBugIndex by remember { mutableStateOf<Int?>(null) }
        var toastMsg by remember { mutableStateOf<String?>(null) }

        // Safe Live Lock (Modo Directo Seguro para eventos largos)
        var safeLockOpen by remember { mutableStateOf(false) }
        var safeLockPausePreview by remember { mutableStateOf(true) }
        var safeLockDimScreen by remember { mutableStateOf(true) }

        LaunchedEffect(safeLockOpen, safeLockPausePreview, safeLockDimScreen) {
            bridge.setSafeLockMode(
                locked = safeLockOpen,
                pausePreview = safeLockPausePreview,
                dimScreen = safeLockDimScreen,
            )
        }
        DisposableEffect(Unit) {
            onDispose {
                bridge.setSafeLockMode(locked = false, pausePreview = false, dimScreen = false)
            }
        }

        val anyModalOpen = showCollections || showVtuber || cropTarget != null || propsSource != null || filterTarget != null || showAddSource ||
            showAddScene || showSettings || showMultistream || showUiSwitcher ||
            confirmSwitchTarget != null || editingBugIndex != null || safeLockOpen

        fun executeUiSwitch(targetMode: String, stopOutputsFirst: Boolean) {
            val label = if (targetMode == "flutter") "Flutter Studio" else "Qt Escritorio"
            toastMsg = "Cambiando a $label..."
            scope.launch {
                if (stopOutputsFirst) {
                    bridge.multistreamAction("stop_all")
                    val st = bridge.getState()
                    if (st.recording) {
                        bridge.executeAction("stop_record")
                    }
                }
                bridge.switchUiMode(targetMode)
            }
        }

        fun requestUiSwitch(targetMode: String) {
            scope.launch {
                val ms = bridge.getMultistream()
                val active = state.streaming || state.recording ||
                    ms.extraActiveCount > 0 || ms.vertical.active
                if (active) {
                    confirmSwitchTarget = targetMode
                } else {
                    executeUiSwitch(targetMode, stopOutputsFirst = false)
                }
            }
        }

        suspend fun refreshNow(includeMultistream: Boolean = true) {
            val s = bridge.getState()
            state = s
            if (s.connected) {
                if (includeMultistream) {
                    extraLiveCount = bridge.getMultistream().extraActiveCount
                }
                if (catalog.sources.isEmpty()) {
                    catalog = bridge.getCatalog()
                }
            }
        }

        // Zero UI/JNI/disk polling while backgrounded; slower low-power polling while Safe Lock is active
        LaunchedEffect(isForeground, safeLockOpen) {
            if (!isForeground) return@LaunchedEffect
            var tick = 0
            while (true) {
                if (!canvasDragging) {
                    refreshNow(includeMultistream = (tick % (if (safeLockOpen) 3 else 5) == 0))
                    tick++
                }
                delay(if (safeLockOpen) 1500L else 650L)
            }
        }

        // Only poll stereo VU meters while foreground AND Audio tab is visible AND not locked (0% overhead otherwise)
        LaunchedEffect(isForeground, state.connected, activeTab, safeLockOpen) {
            if (!isForeground || !state.connected || activeTab != StudioTab.Audio || safeLockOpen) return@LaunchedEffect
            while (true) {
                levels = bridge.getAudioLevels()
                delay(75)
            }
        }

        LaunchedEffect(toastMsg) {
            if (toastMsg != null) {
                delay(3200)
                toastMsg = null
            }
        }

        val selectedSource = state.sources.firstOrNull { it.id == selectedSourceId }

        // Dialogs
        if (showCollections) SceneCollectionsDialog(bridge, onDismiss = {
            showCollections = false; scope.launch { refreshNow() }
        })
        if (showVtuber) VtuberControlsDialog(bridge, onDismiss = { showVtuber = false })
        @Composable fun CropPanel() {
            val target = cropTarget ?: return
            val current = state.sources.firstOrNull { it.id == target.first.id } ?: target.first
            SourceCropPanel(bridge, current, target.second, onDismiss = {
                cropTarget = null
                scope.launch { refreshNow() }
            })
        }
        if (propsSource != null) {
            PropertyInspectorDialog(
                bridge = bridge,
                sourceName = propsSource!!,
                onDismiss = {
                    propsSource = null
                    scope.launch { refreshNow() }
                },
            )
        }
        if (filterTarget != null) {
            SourceFiltersDialog(
                bridge = bridge,
                sourceName = filterTarget!!.sourceName,
                filterCatalog = catalog.filters,
                defaultAudioTab = filterTarget!!.audioFirst,
                onDismiss = { filterTarget = null },
            )
        }
        if (showAddSource) {
            AddSourceDialog(
                catalog = catalog.sources,
                onDismiss = { showAddSource = false },
                onPick = { entry ->
                    showAddSource = false
                    scope.launch {
                        val res = bridge.sceneSourceAction("add_source", mapOf("typeId" to entry.id))
                        refreshNow()
                        if (res.ok) {
                            toastMsg = "Fuente añadida: ${res.name.ifEmpty { entry.name }}"
                            if (res.name.isNotEmpty()) {
                                propsSource = res.name
                            }
                        } else {
                            toastMsg = res.error.ifEmpty { "Error al añadir" }
                        }
                    }
                },
            )
        }
        if (showAddScene) {
            AddSceneDialog(
                onDismiss = { showAddScene = false },
                onCreate = { name ->
                    showAddScene = false
                    scope.launch {
                        val res = bridge.sceneSourceAction("create_scene", mapOf("name" to name))
                        refreshNow()
                        if (!res.ok && res.error.isNotEmpty()) toastMsg = res.error
                    }
                },
            )
        }
        if (showSettings) {
            SettingsDialog(
                bridge = bridge,
                onDismiss = { showSettings = false },
                onSaved = {
                    showSettings = false
                    toastMsg = "Ajustes guardados"
                    scope.launch { refreshNow() }
                },
                onSwitchUi = { target ->
                    showSettings = false
                    requestUiSwitch(target)
                },
            )
        }
        if (showUiSwitcher) {
            UiSwitcherBottomSheet(
                onDismiss = { showUiSwitcher = false },
                onSwitchUi = { target ->
                    showUiSwitcher = false
                    requestUiSwitch(target)
                },
            )
        }
        if (confirmSwitchTarget != null) {
            val target = confirmSwitchTarget!!
            val label = if (target == "flutter") "Flutter Studio" else "Qt Escritorio"
            AlertDialog(
                onDismissRequest = { confirmSwitchTarget = null },
                containerColor = ObsColors.Surface,
                title = { Text("Transmisión o grabación activa", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        "La interfaz $label corre en un proceso independiente. Si cambiás ahora, se detendrá la transmisión o grabación actual.\n\n¿Deseás detenerla y abrir $label?",
                        color = ObsColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            confirmSwitchTarget = null
                            executeUiSwitch(target, stopOutputsFirst = true)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = ObsColors.LiveRed),
                    ) {
                        Text("Detener e ir a $label")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmSwitchTarget = null }) { Text("Cancelar") }
                },
            )
        }
        if (showMultistream) {
            MultistreamDialog(
                bridge = bridge,
                studioState = state,
                onStateChanged = { refreshNow() },
                onDismiss = {
                    showMultistream = false
                    scope.launch { refreshNow() }
                },
                onToast = { toastMsg = it },
            )
        }
        if (editingBugIndex != null) {
            BugConfigDialog(
                allSlots = state.bugs,
                initialIndex = editingBugIndex!!,
                videoSources = state.allVideoSources,
                bridge = bridge,
                onDismiss = { editingBugIndex = null },
                onSaved = { msg ->
                    editingBugIndex = null
                    toastMsg = msg
                    scope.launch { refreshNow() }
                },
            )
        }

        suspend fun sendTransformDeltaSync(id: Long, dx: Float, dy: Float, scaleFactor: Float, save: Boolean) {
            bridge.sceneSourceAction(
                "transform_delta",
                mapOf(
                    "id" to id,
                    "dx" to dx.toDouble(),
                    "dy" to dy.toDouble(),
                    "scaleFactor" to scaleFactor.toDouble(),
                    "save" to save,
                ),
            )
            if (save) {
                refreshNow(includeMultistream = false)
            }
        }

        fun historyAction(action: String) {
            scope.launch { bridge.sceneSourceAction(action); refreshNow() }
        }

        fun onToggleBug(slot: ObsBugSlot) {
            if (!slot.assigned) {
                editingBugIndex = slot.index
                return
            }
            scope.launch {
                val r = bridge.executeAction("toggle_bug", mapOf("index" to slot.index))
                refreshNow()
                toastMsg = if (r.ok) {
                    if (!slot.visible) "Mosca ${slot.index + 1} activada en Programa" else "Mosca ${slot.index + 1} ocultada"
                } else {
                    r.error.ifEmpty { "No se pudo cambiar Mosca ${slot.index + 1}" }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(if (safeLockOpen && safeLockDimScreen) Color.Black else ObsColors.BgCanvas),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val isLandscape = maxWidth > maxHeight && maxWidth >= 600.dp

                // Movable hardware TextureView slots so rotating or toggling Studio Mode moves the
                // underlying TextureView without destroying/recreating the EGLSwapChain unnecessarily.
                val programSurfaceSlot = remember {
                    movableContentOf<Modifier> { mod ->
                        ObsVideoPreview(
                            modifier = mod,
                            onSurfaceReady = onPreviewSurfaceReady,
                            onSurfaceDestroyed = onPreviewSurfaceDestroyed,
                        )
                    }
                }
                val studioSurfaceSlot = remember {
                    movableContentOf<Modifier> { mod ->
                        ObsVideoPreview(
                            modifier = mod,
                            onSurfaceReady = onStudioPreviewSurfaceReady,
                            onSurfaceDestroyed = onStudioPreviewSurfaceDestroyed,
                        )
                    }
                }

                @Composable
                fun PreviewArea(modifier: Modifier) {
                    if (state.studioMode) {
                        Row(
                            modifier = modifier,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            InteractivePreviewCard(
                                state = state,
                                selectedSourceId = if (cropTarget == null) selectedSourceId else null,
                                onSelectSource = { if (cropTarget == null) selectedSourceId = it },
                                onTransformDelta = ::sendTransformDeltaSync,
                                onDraggingChanged = { canvasDragging = it },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                surfaceContent = studioSurfaceSlot,
                                badgePrefix = "PREV",
                                badgeScene = state.previewScene.ifEmpty { state.activeScene },
                                badgeAccent = ObsColors.RecAmber,
                            )
                            ProgramMonitorCard(
                                state = state,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                surfaceContent = programSurfaceSlot,
                            )
                        }
                    } else {
                        InteractivePreviewCard(
                            state = state,
                            selectedSourceId = if (cropTarget == null) selectedSourceId else null,
                            onSelectSource = { if (cropTarget == null) selectedSourceId = it },
                            onTransformDelta = ::sendTransformDeltaSync,
                            onDraggingChanged = { canvasDragging = it },
                            modifier = modifier,
                            surfaceContent = programSurfaceSlot,
                        )
                    }
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    TopTelemetryBar(
                        state = state,
                        extraLiveCount = extraLiveCount,
                        onOpenUiSwitcher = { showUiSwitcher = true },
                        onOpenSafeLock = { safeLockOpen = true },
                        onOpenMultistream = { showMultistream = true },
                        onOpenDocks = { activeTab = StudioTab.Panels },
                        onOpenFloatingChat = { bridge.openFloatingChat() },
                        onOpenSettings = { showSettings = true },
                    )

                    if (state.screenCaptureStatus != "stopped" && state.screenCaptureStatus != "active") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (state.screenCaptureStatus == "denied") "Captura cancelada. Puedes reintentar." else if (state.screenCaptureStatus == "error") "No se pudo activar la captura." else "La fuente Pantalla necesita autorización", color = ObsColors.TextPrimary, modifier = Modifier.weight(1f))
                            TextButton(onClick = { bridge.requestScreenCapture() }, enabled = state.screenCaptureStatus != "requesting") {
                                Text(if (state.screenCaptureStatus == "requesting") "Esperando permiso" else "Activar pantalla")
                            }
                        }
                    }
                    if (isLandscape) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Left: Interactive Touch Program Preview + Selected Bar + Bugs + Stream/Rec
                            Column(
                                modifier = Modifier.weight(1.38f).fillMaxHeight(),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                PreviewArea(
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                )
                                if (selectedSource != null && cropTarget == null) {
                                    SelectedSourceBar(
                                        source = selectedSource,
                                        onUndo = if (state.canUndo) ({ historyAction("undo_transform") }) else null,
                                        onRedo = if (state.canRedo) ({ historyAction("redo_transform") }) else null,
                                        onToggleLock = {
                                            scope.launch {
                                                bridge.sceneSourceAction(
                                                    "set_source_locked",
                                                    mapOf("id" to selectedSource.id, "locked" to !selectedSource.locked),
                                                )
                                                refreshNow()
                                            }
                                        },
                                        onPreset = { preset ->
                                            scope.launch {
                                                bridge.sceneSourceAction(
                                                    "transform_preset",
                                                    mapOf("id" to selectedSource.id, "preset" to preset),
                                                )
                                                refreshNow()
                                            }
                                        },
                                        onMoveOrder = { dir ->
                                            scope.launch {
                                                bridge.sceneSourceAction(
                                                    "move_source_order",
                                                    mapOf("id" to selectedSource.id, "direction" to dir),
                                                )
                                                refreshNow()
                                            }
                                        },
                                        onOpenCrop = { cropTarget = selectedSource to
                                            (if (state.studioMode) state.previewScene else state.activeScene) },
                                        onOpenProps = { propsSource = selectedSource.name },
                                        onOpenFilters = { filterTarget = FilterTarget(selectedSource.name, false) },
                                    )
                                }
                                if (state.bugs.isNotEmpty() && cropTarget == null) {
                                    BugsQuickStrip(
                                        bugs = state.bugs,
                                        onToggle = ::onToggleBug,
                                        onConfigure = { editingBugIndex = it.index },
                                    )
                                }
                                if (cropTarget == null) PrimaryControlsStrip(
                                    state = state,
                                    extraLiveCount = extraLiveCount,
                                    onToggleStream = { showMultistream = true },
                                    onToggleRecord = {
                                        scope.launch {
                                            val r = bridge.executeAction("toggle_record")
                                            if (!r.ok && r.error.isNotEmpty()) toastMsg = r.error
                                            refreshNow()
                                        }
                                    },
                                    onToggleStudio = {
                                        scope.launch {
                                            bridge.executeAction("toggle_studio")
                                            refreshNow()
                                        }
                                    },
                                    onTransition = {
                                        scope.launch {
                                            bridge.executeAction("transition")
                                            refreshNow()
                                        }
                                    },
                                )
                            }

                            // Right: 5-tab Studio Dock
                            Surface(
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                shape = RoundedCornerShape(14.dp),
                                color = ObsColors.Surface,
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    if (cropTarget == null) DockTabStrip(activeTab = activeTab, onSelect = { activeTab = it })
                                    HorizontalDivider(color = ObsColors.SurfaceBorder)
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        if (cropTarget != null) CropPanel() else DockContent(
                                            tab = activeTab,
                                            state = state,
                                            levels = levels,
                                            selectedSourceId = selectedSourceId,
                                            onSelectSource = { selectedSourceId = it },
                                            bridge = bridge,
                                            onRefresh = { scope.launch { refreshNow() } },
                                            onOpenCollections = { showCollections = true },
                                            onOpenVtuber = { showVtuber = true },
                                            onAddScene = { showAddScene = true },
                                            onAddSource = { showAddSource = true },
                                            onOpenProps = { propsSource = it },
                                            onOpenFilters = { name, audioFirst -> filterTarget = FilterTarget(name, audioFirst) },
                                            onOpenSettings = { showSettings = true },
                                            onOpenSafeLock = { safeLockOpen = true },
                                            onOpenMultistream = { showMultistream = true },
                                            onOpenDocks = { activeTab = StudioTab.Panels },
                                            onConfigureBug = { editingBugIndex = it.index },
                                            onSwitchUi = ::requestUiSwitch,
                                            anyModalOpen = anyModalOpen,
                                            onToast = { toastMsg = it },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        // Portrait Mobile Studio
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            val aspect = if (state.baseW > 0 && state.baseH > 0) {
                                (state.baseW.toFloat() / state.baseH.toFloat()).coerceIn(0.65f, 1.9f)
                            } else 16f / 9f
                            PreviewArea(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 250.dp)
                                    .aspectRatio(
                                        if (state.studioMode) (aspect * 1.85f).coerceIn(1.2f, 2.6f) else aspect,
                                        matchHeightConstraintsFirst = false,
                                    ),
                            )

                            if (selectedSource != null && cropTarget == null) {
                                SelectedSourceBar(
                                    source = selectedSource,
                                    onUndo = if (state.canUndo) ({ historyAction("undo_transform") }) else null,
                                    onRedo = if (state.canRedo) ({ historyAction("redo_transform") }) else null,
                                    onToggleLock = {
                                        scope.launch {
                                            bridge.sceneSourceAction(
                                                "set_source_locked",
                                                mapOf("id" to selectedSource.id, "locked" to !selectedSource.locked),
                                            )
                                            refreshNow()
                                        }
                                    },
                                    onPreset = { preset ->
                                        scope.launch {
                                            bridge.sceneSourceAction(
                                                "transform_preset",
                                                mapOf("id" to selectedSource.id, "preset" to preset),
                                            )
                                            refreshNow()
                                        }
                                    },
                                    onMoveOrder = { dir ->
                                        scope.launch {
                                            bridge.sceneSourceAction(
                                                "move_source_order",
                                                mapOf("id" to selectedSource.id, "direction" to dir),
                                            )
                                            refreshNow()
                                        }
                                    },
                                    onOpenCrop = { cropTarget = selectedSource to
                                        (if (state.studioMode) state.previewScene else state.activeScene) },
                                    onOpenProps = { propsSource = selectedSource.name },
                                    onOpenFilters = { filterTarget = FilterTarget(selectedSource.name, false) },
                                )
                            }
                            if (state.bugs.isNotEmpty() && cropTarget == null) {
                                BugsQuickStrip(
                                    bugs = state.bugs,
                                    onToggle = ::onToggleBug,
                                    onConfigure = { editingBugIndex = it.index },
                                )
                            }

                            if (cropTarget == null) PrimaryControlsStrip(
                                state = state,
                                extraLiveCount = extraLiveCount,
                                onToggleStream = { showMultistream = true },
                                onToggleRecord = {
                                    scope.launch {
                                        val r = bridge.executeAction("toggle_record")
                                        if (!r.ok && r.error.isNotEmpty()) toastMsg = r.error
                                        refreshNow()
                                    }
                                },
                                onToggleStudio = {
                                    scope.launch {
                                        bridge.executeAction("toggle_studio")
                                        refreshNow()
                                    }
                                },
                                onTransition = {
                                    scope.launch {
                                        bridge.executeAction("transition")
                                        refreshNow()
                                    }
                                },
                            )

                            Surface(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = ObsColors.Surface,
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    if (cropTarget == null) DockTabStrip(activeTab = activeTab, onSelect = { activeTab = it })
                                    HorizontalDivider(color = ObsColors.SurfaceBorder)
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        if (cropTarget != null) CropPanel() else DockContent(
                                            tab = activeTab,
                                            state = state,
                                            levels = levels,
                                            selectedSourceId = selectedSourceId,
                                            onSelectSource = { selectedSourceId = it },
                                            bridge = bridge,
                                            onRefresh = { scope.launch { refreshNow() } },
                                            onOpenCollections = { showCollections = true },
                                            onOpenVtuber = { showVtuber = true },
                                            onAddScene = { showAddScene = true },
                                            onAddSource = { showAddSource = true },
                                            onOpenProps = { propsSource = it },
                                            onOpenFilters = { name, audioFirst -> filterTarget = FilterTarget(name, audioFirst) },
                                            onOpenSettings = { showSettings = true },
                                            onOpenSafeLock = { safeLockOpen = true },
                                            onOpenMultistream = { showMultistream = true },
                                            onOpenDocks = { activeTab = StudioTab.Panels },
                                            onConfigureBug = { editingBugIndex = it.index },
                                            onSwitchUi = ::requestUiSwitch,
                                            anyModalOpen = anyModalOpen,
                                            onToast = { toastMsg = it },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (toastMsg != null && !safeLockOpen) {
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    shape = RoundedCornerShape(999.dp),
                    color = ObsColors.SurfaceElevated,
                    shadowElevation = 8.dp,
                ) {
                    Text(
                        text = toastMsg!!,
                        color = ObsColors.TextPrimary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
            }

            // Fullscreen edge-to-edge Safe Live Lock overlay (blocks all touches, dims OLED, pauses preview)
            if (safeLockOpen) {
                SafeLiveLockOverlay(
                    state = state,
                    extraLiveCount = extraLiveCount,
                    bridge = bridge,
                    pausePreview = safeLockPausePreview,
                    dimScreen = safeLockDimScreen,
                    onPausePreviewChange = { safeLockPausePreview = it },
                    onDimScreenChange = { safeLockDimScreen = it },
                    onUnlock = {
                        safeLockOpen = false
                        toastMsg = "Pantalla desbloqueada"
                    },
                )
            }
        }
    }
}

@Composable
private fun TopTelemetryBar(
    state: ObsStudioState,
    extraLiveCount: Int,
    onOpenUiSwitcher: () -> Unit,
    onOpenSafeLock: () -> Unit,
    onOpenMultistream: () -> Unit,
    onOpenDocks: () -> Unit,
    onOpenFloatingChat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val totalLive = (if (state.streaming) 1 else 0) + extraLiveCount
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(ObsColors.Surface)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(Brush.horizontalGradient(listOf(ObsColors.Accent, ObsColors.Purple)))
                .clickable(onClick = onOpenUiSwitcher)
                .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            Text("OBS KMP", color = Color(0xFF060B14), fontWeight = FontWeight.ExtraBold, fontSize = 10.5.sp)
        }
        Spacer(Modifier.width(7.dp))

        if (totalLive > 0) {
            val liveLabel = when {
                state.streaming && totalLive > 1 -> "LIVE ×$totalLive ${formatTimer(state.streamSec)}"
                state.streaming -> "LIVE ${formatTimer(state.streamSec)}"
                totalLive > 1 -> "LIVE ×$totalLive"
                else -> "LIVE"
            }
            StatusPill(liveLabel, ObsColors.LiveRed)
            Spacer(Modifier.width(5.dp))
        }
        if (state.recording) {
            StatusPill("REC ${formatTimer(state.recSec)}", ObsColors.RecAmber)
            Spacer(Modifier.width(5.dp))
        }

        val fpsTxt = "${state.fps.roundToInt()} FPS"
        val ramTxt = if (state.ramMb > 0) " · ${state.ramMb} MB" else ""
        val tempTxt = if (state.tempC > 0) " · ${((state.tempC * 10).roundToInt() / 10.0)}°C" else ""
        Text(
            text = if (state.connected) "$fpsTxt$ramTxt$tempTxt" else "Iniciando libobs...",
            color = ObsColors.TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(ObsColors.SurfaceElevated)
                .border(1.dp, ObsColors.SurfaceBorder, RoundedCornerShape(8.dp))
                .clickable(onClick = onOpenUiSwitcher)
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.SwapHoriz, contentDescription = "Cambiar UI", tint = ObsColors.Accent, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(3.dp))
            Text("UI", color = ObsColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(2.dp))
        IconButton(onClick = onOpenSafeLock, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Lock, contentDescription = "Bloquear pantalla (Modo Directo Seguro)", tint = ObsColors.RecAmber, modifier = Modifier.size(17.dp))
        }
        IconButton(onClick = onOpenMultistream, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.CellTower, contentDescription = "Multistream", tint = ObsColors.Purple, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onOpenDocks, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Web, contentDescription = "Paneles Web", tint = ObsColors.OkGreen, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onOpenFloatingChat, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Forum, contentDescription = "Chat Flotante", tint = ObsColors.Accent, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onOpenSettings, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Settings, contentDescription = "Ajustes", tint = ObsColors.TextPrimary, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun StatusPill(label: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.2f))
            .border(1.dp, color, RoundedCornerShape(999.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(label, color = color, fontWeight = FontWeight.Bold, fontSize = 10.sp)
    }
}

/**
 * Interactive Hardware Preview Card with butter-smooth 1-finger Drag (grab & move),
 * 1-finger Corner-Handle Resize (opposite corner pinned, OBS PC style), 2-finger Pinch-Zoom,
 * coalesced non-blocking JNI updates (zero queue pileup), 120Hz live optimistic bounding box,
 * and center-alignment snap guides.
 */
@Composable
private fun InteractivePreviewCard(
    state: ObsStudioState,
    selectedSourceId: Long?,
    onSelectSource: (Long?) -> Unit,
    onTransformDelta: suspend (id: Long, dx: Float, dy: Float, scaleFactor: Float, save: Boolean) -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
    modifier: Modifier,
    surfaceContent: @Composable (Modifier) -> Unit,
    badgePrefix: String = "",
    badgeScene: String = state.activeScene,
    badgeAccent: Color = ObsColors.TextPrimary,
) {
    val scope = rememberCoroutineScope()
    val latestState by rememberUpdatedState(state)
    val latestSelectedId by rememberUpdatedState(selectedSourceId)
    val latestOnSelect by rememberUpdatedState(onSelectSource)
    val latestOnTransform by rememberUpdatedState(onTransformDelta)
    val latestOnDragging by rememberUpdatedState(onDraggingChanged)
    val density = LocalDensity.current

    // Live 120Hz optimistic overlay state anchored to drag-start snapshot (zero-flicker handoff on finger up)
    var activeDragId by remember { mutableStateOf<Long?>(null) }
    var liveOverlayId by remember { mutableStateOf<Long?>(null) }
    var dragBaseX by remember { mutableStateOf(0f) }
    var dragBaseY by remember { mutableStateOf(0f) }
    var dragBaseW by remember { mutableStateOf(0f) }
    var dragBaseH by remember { mutableStateOf(0f) }
    var liveDx by remember { mutableStateOf(0f) }
    var liveDy by remember { mutableStateOf(0f) }
    var liveScale by remember { mutableStateOf(1f) }
    var activeCorner by remember { mutableStateOf(-1) } // -1=none, 0=TL, 1=TR, 2=BL, 3=BR

    // Coalesced JNI sender state (at most 1 transform_delta in-flight at a time, zero backlog!)
    val senderState = remember {
        object {
            var targetId: Long = -1L
            var pendingDx: Float = 0f
            var pendingDy: Float = 0f
            var pendingScale: Float = 1f
            var pendingSave: Boolean = false
            var inFlight: Boolean = false
        }
    }

    fun enqueueDelta(id: Long, dx: Float, dy: Float, scaleFactor: Float, save: Boolean) {
        if (senderState.targetId != id && senderState.targetId != -1L && !senderState.inFlight) {
            senderState.pendingDx = 0f
            senderState.pendingDy = 0f
            senderState.pendingScale = 1f
        }
        senderState.targetId = id
        senderState.pendingDx += dx
        senderState.pendingDy += dy
        senderState.pendingScale *= scaleFactor
        if (save) senderState.pendingSave = true

        if (senderState.inFlight) return
        senderState.inFlight = true
        scope.launch {
            try {
                while (true) {
                    val sendId = senderState.targetId
                    val sDx = senderState.pendingDx
                    val sDy = senderState.pendingDy
                    val sSf = senderState.pendingScale
                    val sSave = senderState.pendingSave
                    senderState.pendingDx = 0f
                    senderState.pendingDy = 0f
                    senderState.pendingScale = 1f
                    senderState.pendingSave = false

                    val hasDelta = abs(sDx) > 0.05f || abs(sDy) > 0.05f || abs(sSf - 1f) > 0.0005f
                    if (sendId > 0L && (hasDelta || sSave)) {
                        latestOnTransform(sendId, sDx, sDy, sSf, sSave)
                    }

                    val moreWork = abs(senderState.pendingDx) > 0.05f ||
                        abs(senderState.pendingDy) > 0.05f ||
                        abs(senderState.pendingScale - 1f) > 0.0005f ||
                        senderState.pendingSave
                    if (!moreWork) {
                        if (activeDragId == null) {
                            liveOverlayId = null
                            liveDx = 0f
                            liveDy = 0f
                            liveScale = 1f
                        }
                        break
                    }
                }
            } finally {
                senderState.inFlight = false
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(
                width = if (state.streaming) 2.dp else 1.dp,
                color = if (state.streaming) ObsColors.LiveRed else ObsColors.SurfaceBorder,
                shape = RoundedCornerShape(14.dp),
            ),
    ) {
        val boxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val baseW = state.baseW.coerceAtLeast(1).toFloat()
        val baseH = state.baseH.coerceAtLeast(1).toFloat()
        val fitScale = min(boxW / baseW, boxH / baseH)
        val videoW = baseW * fitScale
        val videoH = baseH * fitScale
        val videoLeft = (boxW - videoW) * 0.5f
        val videoTop = (boxH - videoH) * 0.5f
        val videoWDp = with(density) { videoW.toDp() }
        val videoHDp = with(density) { videoH.toDp() }
        val cornerHitRadiusPx = with(density) { 28.dp.toPx() }
        val selPadPx = with(density) { 12.dp.toPx() }
        val slopPx = with(density) { 5.dp.toPx() }

        // 1. Live hardware OBS TextureView sized 1:1 with videoW/videoH for exact sub-pixel touch alignment
        surfaceContent(
            Modifier
                .align(Alignment.Center)
                .size(videoWDp, videoHDp),
        )

        // 2. Single Unified Touch Layer (zero gesture conflicts: tap, grab-and-drag, corner resize, 2-finger pinch)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(boxW, boxH, baseW, baseH) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downPos = down.position
                        val st = latestState
                        val curSelId = latestSelectedId
                        val curSel = st.sources.firstOrNull { it.id == curSelId && it.visible && it.w > 1f && it.h > 1f }

                        // Effective visual rect (uses live overlay if rapid consecutive drag before save finishes)
                        fun effectiveRect(src: ObsSourceItem): FloatArray {
                            return if (liveOverlayId == src.id) {
                                val ew = (dragBaseW * liveScale).coerceAtLeast(16f)
                                val eh = (dragBaseH * liveScale).coerceAtLeast(16f)
                                val ex = dragBaseX + liveDx - (ew - dragBaseW) * 0.5f
                                val ey = dragBaseY + liveDy - (eh - dragBaseH) * 0.5f
                                floatArrayOf(ex, ey, ew, eh)
                            } else {
                                floatArrayOf(src.x, src.y, src.w, src.h)
                            }
                        }

                        // Helper to find topmost source at screen point (optionally skipping locked sources like OBS PC!)
                        fun hitSourceAt(pt: Offset, unlockedOnly: Boolean): ObsSourceItem? {
                            val cx = (pt.x - videoLeft) / fitScale
                            val cy = (pt.y - videoTop) / fitScale
                            return st.sources.firstOrNull { src ->
                                if (!src.visible || src.w <= 1f || src.h <= 1f) return@firstOrNull false
                                if (unlockedOnly && src.locked) return@firstOrNull false
                                val r = effectiveRect(src)
                                cx >= r[0] && cx <= r[0] + r[2] && cy >= r[1] && cy <= r[1] + r[3]
                            }
                        }

                        // Check if touching one of the 4 corner handles of the currently selected unlocked source
                        var grabbedCorner = -1
                        var dragSource: ObsSourceItem? = null
                        if (curSel != null && !curSel.locked) {
                            val cr = effectiveRect(curSel)
                            val rL = videoLeft + cr[0] * fitScale
                            val rT = videoTop + cr[1] * fitScale
                            val rW = cr[2] * fitScale
                            val rH = cr[3] * fitScale
                            val corners = arrayOf(
                                Offset(rL, rT),             // 0: TL
                                Offset(rL + rW, rT),        // 1: TR
                                Offset(rL, rT + rH),        // 2: BL
                                Offset(rL + rW, rT + rH),   // 3: BR
                            )
                            var bestDist = cornerHitRadiusPx
                            for (i in corners.indices) {
                                val d = hypot(downPos.x - corners[i].x, downPos.y - corners[i].y)
                                if (d <= bestDist) {
                                    bestDist = d
                                    grabbedCorner = i
                                }
                            }
                            if (grabbedCorner >= 0) {
                                dragSource = curSel
                            }
                        }

                        val hitUnlockedAtDown = hitSourceAt(downPos, unlockedOnly = true)
                        val hitAnyAtDown = hitUnlockedAtDown ?: hitSourceAt(downPos, unlockedOnly = false)
                        if (dragSource == null) {
                            if (curSel != null && !curSel.locked) {
                                // Prefer currently selected source if touching inside it (with 12dp forgiveness margin)
                                val cr = effectiveRect(curSel)
                                val rL = videoLeft + cr[0] * fitScale - selPadPx
                                val rT = videoTop + cr[1] * fitScale - selPadPx
                                val rR = videoLeft + (cr[0] + cr[2]) * fitScale + selPadPx
                                val rB = videoTop + (cr[1] + cr[3]) * fitScale + selPadPx
                                if (downPos.x in rL..rR && downPos.y in rT..rB) {
                                    dragSource = curSel
                                }
                            }
                            if (dragSource == null && hitUnlockedAtDown != null) {
                                dragSource = hitUnlockedAtDown
                            }
                            // Trackpad nudge: dragging empty canvas / locked background slides currently selected unlocked source
                            if (dragSource == null && curSel != null && !curSel.locked) {
                                dragSource = curSel
                            }
                        }

                        var movedPastSlop = grabbedCorner >= 0
                        var startedDrag = false
                        var totalMoveDist = 0f
                        var curW = 0f
                        var curH = 0f
                        var prevAnchorDist = 0f
                        var anchorCanvasX = 0f
                        var anchorCanvasY = 0f

                        fun beginDragSession(target: ObsSourceItem, corner: Int) {
                            val r = effectiveRect(target)
                            dragBaseX = r[0]
                            dragBaseY = r[1]
                            dragBaseW = r[2]
                            dragBaseH = r[3]
                            liveDx = 0f
                            liveDy = 0f
                            liveScale = 1f
                            curW = r[2]
                            curH = r[3]
                            startedDrag = true
                            activeDragId = target.id
                            liveOverlayId = target.id
                            activeCorner = corner
                            if (latestSelectedId != target.id) latestOnSelect(target.id)
                            latestOnDragging(true)
                        }

                        if (grabbedCorner >= 0 && dragSource != null) {
                            val r = effectiveRect(dragSource)
                            // Opposite corner stays pinned while dragging this corner
                            anchorCanvasX = when (grabbedCorner) {
                                0, 2 -> r[0] + r[2] // dragging Left -> Right edge anchored
                                else -> r[0]        // dragging Right -> Left edge anchored
                            }
                            anchorCanvasY = when (grabbedCorner) {
                                0, 1 -> r[1] + r[3] // dragging Top -> Bottom edge anchored
                                else -> r[1]        // dragging Bottom -> Top edge anchored
                            }
                            val downCx = (downPos.x - videoLeft) / fitScale
                            val downCy = (downPos.y - videoTop) / fitScale
                            prevAnchorDist = hypot(downCx - anchorCanvasX, downCy - anchorCanvasY).coerceAtLeast(16f)
                            beginDragSession(dragSource, grabbedCorner)
                        }

                        var didAnyTransform = false

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                if (pressed.size >= 2) {
                                    // 2-finger Pinch-Zoom + Pan works anywhere on preview for the selected (or hit) unlocked source
                                    val target = dragSource ?: curSel?.takeIf { !it.locked }
                                    if (target != null) {
                                        if (!startedDrag) {
                                            movedPastSlop = true
                                            grabbedCorner = -1
                                            beginDragSession(target, -1)
                                        } else if (grabbedCorner >= 0) {
                                            grabbedCorner = -1
                                            activeCorner = -1
                                        }
                                        val zoom = event.calculateZoom().coerceIn(0.85f, 1.18f)
                                        val pan = event.calculatePan()
                                        val dx = pan.x / fitScale
                                        val dy = pan.y / fitScale
                                        if (abs(dx) > 0.1f || abs(dy) > 0.1f || abs(zoom - 1f) > 0.001f) {
                                            didAnyTransform = true
                                            liveDx += dx
                                            liveDy += dy
                                            liveScale = (liveScale * zoom).coerceIn(0.08f, 10f)
                                            curW *= zoom
                                            curH *= zoom
                                            enqueueDelta(target.id, dx, dy, zoom, save = false)
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                    continue
                                }

                                // Single-finger tracking
                                val ch = pressed.first()
                                val delta = ch.position - ch.previousPosition
                                totalMoveDist += hypot(delta.x, delta.y)

                                if (!movedPastSlop && totalMoveDist >= slopPx) {
                                    movedPastSlop = true
                                    val target = dragSource
                                    if (target != null && !target.locked) {
                                        beginDragSession(target, -1)
                                    }
                                }

                                if (startedDrag && dragSource != null) {
                                    ch.consume()
                                    if (grabbedCorner >= 0) {
                                        // 1-finger Corner Resize with opposite corner pinned!
                                        val curCx = (ch.position.x - videoLeft) / fitScale
                                        val curCy = (ch.position.y - videoTop) / fitScale
                                        val newDist = hypot(curCx - anchorCanvasX, curCy - anchorCanvasY).coerceAtLeast(24f)
                                        val sf = (newDist / prevAnchorDist).coerceIn(0.82f, 1.22f)
                                        if (abs(sf - 1f) > 0.0015f) {
                                            prevAnchorDist = newDist
                                            val newW = (curW * sf).coerceIn(32f, baseW * 4f)
                                            val newH = (curH * sf).coerceIn(24f, baseH * 4f)
                                            val actualSf = (newW / curW.coerceAtLeast(1f))
                                            val dW = newW - curW
                                            val dH = newH - curH
                                            // Compensate center-based C++ scaling so opposite corner stays fixed
                                            val shiftX = when (grabbedCorner) {
                                                0, 2 -> -dW * 0.5f // dragging Left -> expand leftward
                                                else -> +dW * 0.5f // dragging Right -> expand rightward
                                            }
                                            val shiftY = when (grabbedCorner) {
                                                0, 1 -> -dH * 0.5f // dragging Top -> expand upward
                                                else -> +dH * 0.5f // dragging Bottom -> expand downward
                                            }
                                            curW = newW
                                            curH = newH
                                            didAnyTransform = true
                                            liveDx += shiftX
                                            liveDy += shiftY
                                            liveScale *= actualSf
                                            enqueueDelta(dragSource.id, shiftX, shiftY, actualSf, save = false)
                                        }
                                    } else {
                                        // 1-finger Direct Move!
                                        val dx = delta.x / fitScale
                                        val dy = delta.y / fitScale
                                        if (abs(dx) > 0.08f || abs(dy) > 0.08f) {
                                            didAnyTransform = true
                                            liveDx += dx
                                            liveDy += dy
                                            enqueueDelta(dragSource.id, dx, dy, 1f, save = false)
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (startedDrag) {
                                val targetId = activeDragId
                                activeDragId = null
                                activeCorner = -1
                                latestOnDragging(false)
                                if (didAnyTransform && targetId != null) {
                                    enqueueDelta(targetId, 0f, 0f, 1f, save = true)
                                } else {
                                    liveOverlayId = null
                                    liveDx = 0f
                                    liveDy = 0f
                                    liveScale = 1f
                                }
                            } else if (!movedPastSlop) {
                                // Pure Tap: select tapped unlocked source (click-through locked), fallback to locked, or deselect
                                latestOnSelect(hitAnyAtDown?.id)
                            }
                        }
                    }
                },
        )

        // 3. Visual Selection Bounding Box, Corner Resize Handles & Center Snap Guides (120Hz glued to finger!)
        val sel = state.sources.firstOrNull { it.id == selectedSourceId && it.visible && it.w > 1f && it.h > 1f }
        if (sel != null) {
            val isLive = (liveOverlayId == sel.id)
            val baseX0 = if (isLive) dragBaseX else sel.x
            val baseY0 = if (isLive) dragBaseY else sel.y
            val baseW0 = if (isLive) dragBaseW else sel.w
            val baseH0 = if (isLive) dragBaseH else sel.h
            val dxC = if (isLive) liveDx else 0f
            val dyC = if (isLive) liveDy else 0f
            val sc = if (isLive) liveScale else 1f

            val drawWCanvas = (baseW0 * sc).coerceAtLeast(16f)
            val drawHCanvas = (baseH0 * sc).coerceAtLeast(16f)
            val drawXCanvas = baseX0 + dxC - (drawWCanvas - baseW0) * 0.5f
            val drawYCanvas = baseY0 + dyC - (drawHCanvas - baseH0) * 0.5f

            val rectL = videoLeft + drawXCanvas * fitScale
            val rectT = videoTop + drawYCanvas * fitScale
            val rectW = drawWCanvas * fitScale
            val rectH = drawHCanvas * fitScale
            val boxColor = if (sel.locked) ObsColors.RecAmber else ObsColors.Accent

            val centerAlignedX = abs((drawXCanvas + drawWCanvas * 0.5f) - baseW * 0.5f) < 16f
            val centerAlignedY = abs((drawYCanvas + drawHCanvas * 0.5f) - baseH * 0.5f) < 16f

            Canvas(modifier = Modifier.fillMaxSize()) {
                // Center alignment guides while actively dragging
                if (activeDragId == sel.id) {
                    if (centerAlignedX) {
                        val cxPx = videoLeft + videoW * 0.5f
                        drawLine(
                            color = ObsColors.OkGreen.copy(alpha = 0.85f),
                            start = Offset(cxPx, videoTop),
                            end = Offset(cxPx, videoTop + videoH),
                            strokeWidth = 2.5f,
                        )
                    }
                    if (centerAlignedY) {
                        val cyPx = videoTop + videoH * 0.5f
                        drawLine(
                            color = ObsColors.OkGreen.copy(alpha = 0.85f),
                            start = Offset(videoLeft, cyPx),
                            end = Offset(videoLeft + videoW, cyPx),
                            strokeWidth = 2.5f,
                        )
                    }
                }

                // Bounding box border
                drawRect(
                    color = boxColor,
                    topLeft = Offset(rectL, rectT),
                    size = Size(rectW, rectH),
                    style = Stroke(width = if (activeDragId == sel.id) 4.5f else 3f),
                )

                // Crisp interactive corner resize handles (white core + cyan ring)
                if (!sel.locked) {
                    val corners = listOf(
                        Offset(rectL, rectT),
                        Offset(rectL + rectW, rectT),
                        Offset(rectL, rectT + rectH),
                        Offset(rectL + rectW, rectT + rectH),
                    )
                    corners.forEachIndexed { idx, c ->
                        val active = activeCorner == idx
                        val r = if (active) 14f else 11f
                        drawCircle(Color.Black.copy(alpha = 0.7f), r + 3f, c)
                        drawCircle(boxColor, r, c)
                        drawCircle(Color.White, r * 0.48f, c)
                    }
                }
            }
        }

        if (!state.connected) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = ObsColors.Accent, strokeWidth = 3.dp)
                    Spacer(Modifier.height(10.dp))
                    Text("Cargando OBS nativo (Cero Flutter / Cero Qt)...", color = ObsColors.TextSecondary, fontSize = 12.sp)
                }
            }
        }

        // Scene badge + touch hint at BottomStart so top-left corner Moscas are never covered
        Row(
            modifier = Modifier.align(Alignment.BottomStart).padding(7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (badgeScene.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    val label = if (badgePrefix.isNotEmpty()) "$badgePrefix: $badgeScene" else badgeScene
                    Text(label, color = badgeAccent, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
            if (sel != null) {
                val badgeText = when {
                    sel.locked -> "🔒 ${sel.name}"
                    activeDragId == sel.id -> {
                        val wPx = (dragBaseW * liveScale).roundToInt()
                        val hPx = (dragBaseH * liveScale).roundToInt()
                        "${sel.name} · ${wPx}×${hPx}"
                    }
                    else -> "✋ Mover / esquinas: ${sel.name}"
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(ObsColors.Accent.copy(alpha = 0.88f))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        badgeText,
                        color = Color(0xFF05101D),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProgramMonitorCard(
    state: ObsStudioState,
    modifier: Modifier,
    surfaceContent: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(
                width = if (state.streaming) 2.dp else 1.dp,
                color = if (state.streaming) ObsColors.LiveRed else ObsColors.OkGreen.copy(alpha = 0.7f),
                shape = RoundedCornerShape(14.dp),
            ),
    ) {
        val boxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val baseW = state.baseW.coerceAtLeast(1).toFloat()
        val baseH = state.baseH.coerceAtLeast(1).toFloat()
        val fitScale = min(boxW / baseW, boxH / baseH)
        val videoWDp = with(density) { (baseW * fitScale).toDp() }
        val videoHDp = with(density) { (baseH * fitScale).toDp() }

        surfaceContent(
            Modifier
                .align(Alignment.Center)
                .size(videoWDp, videoHDp),
        )

        if (state.activeScene.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(7.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    "PGM: ${state.activeScene}",
                    color = if (state.streaming) ObsColors.LiveRed else ObsColors.OkGreen,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun BugsQuickStrip(
    bugs: List<ObsBugSlot>,
    onToggle: (ObsBugSlot) -> Unit,
    onConfigure: (ObsBugSlot) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(ObsColors.Surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Moscas:", color = ObsColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        bugs.forEach { slot ->
            val bg = when {
                slot.visible -> ObsColors.OkGreen.copy(alpha = 0.25f)
                slot.assigned -> ObsColors.SurfaceElevated
                else -> ObsColors.BgCanvas
            }
            val borderCol = if (slot.visible) ObsColors.OkGreen else ObsColors.SurfaceBorder
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .border(1.dp, borderCol, RoundedCornerShape(8.dp))
                    .clickable { onToggle(slot) }
                    .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "M${slot.index + 1}",
                    color = if (slot.visible) ObsColors.OkGreen else ObsColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.Default.Settings,
                    contentDescription = "Configurar Mosca",
                    tint = ObsColors.TextSecondary,
                    modifier = Modifier
                        .size(15.dp)
                        .clickable { onConfigure(slot) },
                )
            }
        }
    }
}

@Composable
private fun SelectedSourceBar(
    source: ObsSourceItem,
    onToggleLock: () -> Unit,
    onPreset: (String) -> Unit,
    onMoveOrder: (String) -> Unit,
    onOpenProps: () -> Unit,
    onOpenFilters: () -> Unit,
    onOpenCrop: () -> Unit,
    onUndo: (() -> Unit)? = null,
    onRedo: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(ObsColors.Surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(source.name, color = ObsColors.Accent, fontWeight = FontWeight.Bold,
            fontSize = 11.5.sp, maxLines = 1, modifier = Modifier.widthIn(max = 110.dp))
        OutlinedButton(onClick = onOpenCrop, modifier = Modifier.heightIn(min = 44.dp),
            contentPadding = PaddingValues(horizontal = 10.dp)) {
            Icon(Icons.Default.Crop, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("Recortar")
        }
        IconButton(onClick = { onUndo?.invoke() }, enabled = onUndo != null) { Icon(Icons.Default.Undo, "Deshacer edición") }
        IconButton(onClick = { onRedo?.invoke() }, enabled = onRedo != null) { Icon(Icons.Default.Redo, "Rehacer edición") }
        SmallChip("Subir", Icons.Default.ArrowUpward) { onMoveOrder("up") }
        SmallChip("Bajar", Icons.Default.ArrowDownward) { onMoveOrder("down") }
        SmallChip(if (source.locked) "Desbloquear" else "Bloquear", if (source.locked) Icons.Default.Lock else Icons.Default.LockOpen, onToggleLock)
        SmallChip("Propiedades", Icons.Default.Tune, onOpenProps)
        SmallChip("Filtros", Icons.Default.AutoFixHigh, onOpenFilters)
        SmallChip("Ajustar", Icons.Default.FitScreen) { onPreset("fit") }
        SmallChip("Centrar", Icons.Default.CenterFocusStrong) { onPreset("center") }
        SmallChip("Rotar 90°", Icons.AutoMirrored.Filled.RotateRight) { onPreset("rot90") }
        SmallChip("Espejo", Icons.Default.Flip) { onPreset("flip_h") }
    }
}

@Composable
private fun SmallChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(ObsColors.SurfaceElevated)
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = ObsColors.TextPrimary, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, color = ObsColors.TextPrimary, fontSize = 11.sp)
    }
}

@Composable
private fun PrimaryControlsStrip(
    state: ObsStudioState,
    extraLiveCount: Int,
    onToggleStream: () -> Unit,
    onToggleRecord: () -> Unit,
    onToggleStudio: () -> Unit,
    onTransition: () -> Unit,
) {
    val totalLive = (if (state.streaming) 1 else 0) + extraLiveCount
    val anyLive = totalLive > 0
    val streamLabel = when {
        totalLive > 1 -> "EN VIVO ($totalLive)"
        anyLive -> "EN VIVO"
        else -> "Transmitir"
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Button(
            onClick = onToggleStream,
            enabled = state.connected,
            modifier = Modifier.weight(1f).height(40.dp),
            shape = RoundedCornerShape(11.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (anyLive) ObsColors.LiveRed else ObsColors.Accent,
                contentColor = if (anyLive) Color.White else Color(0xFF04101E),
            ),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Icon(if (anyLive) Icons.Default.Sensors else Icons.Default.Podcasts, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
            Text(streamLabel, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1)
        }

        Button(
            onClick = onToggleRecord,
            enabled = state.connected,
            modifier = Modifier.weight(1f).height(40.dp),
            shape = RoundedCornerShape(11.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.recording) ObsColors.RecAmber else ObsColors.SurfaceElevated,
                contentColor = if (state.recording) Color(0xFF140D02) else ObsColors.TextPrimary,
            ),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Icon(
                if (state.recording) Icons.Default.StopCircle else Icons.Default.FiberManualRecord,
                contentDescription = null,
                tint = if (state.recording) Color(0xFF140D02) else ObsColors.LiveRed,
                modifier = Modifier.size(17.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(if (state.recording) "Parar REC" else "Grabar", fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1)
        }

        if (state.studioMode) {
            FilledTonalButton(
                onClick = onTransition,
                modifier = Modifier.height(40.dp),
                shape = RoundedCornerShape(11.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Icon(Icons.Default.SwapHoriz, contentDescription = "Transición", modifier = Modifier.size(17.dp))
            }
        }
        FilledTonalButton(
            onClick = onToggleStudio,
            modifier = Modifier.height(40.dp),
            shape = RoundedCornerShape(11.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = if (state.studioMode) ObsColors.Purple.copy(alpha = 0.35f) else ObsColors.SurfaceElevated,
            ),
            contentPadding = PaddingValues(horizontal = 9.dp),
        ) {
            Icon(Icons.Default.ViewColumn, contentDescription = "Modo Estudio", modifier = Modifier.size(17.dp))
        }
    }
}

@Composable
private fun DockTabStrip(activeTab: StudioTab, onSelect: (StudioTab) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        StudioTab.entries.forEach { tab ->
            val selected = tab == activeTab
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) ObsColors.Accent.copy(alpha = 0.18f) else Color.Transparent)
                    .clickable { onSelect(tab) }
                    .padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    tab.icon,
                    contentDescription = tab.label,
                    tint = if (selected) ObsColors.Accent else ObsColors.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    tab.label,
                    color = if (selected) ObsColors.Accent else ObsColors.TextSecondary,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 10.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DockContent(
    tab: StudioTab,
    state: ObsStudioState,
    levels: Map<String, ObsAudioLevel>,
    selectedSourceId: Long?,
    onSelectSource: (Long?) -> Unit,
    bridge: ObsStudioBridge,
    onRefresh: () -> Unit,
    onAddScene: () -> Unit,
    onAddSource: () -> Unit,
    onOpenProps: (String) -> Unit,
    onOpenFilters: (sourceName: String, audioFirst: Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSafeLock: () -> Unit,
    onOpenMultistream: () -> Unit,
    onOpenDocks: () -> Unit,
    onConfigureBug: (ObsBugSlot) -> Unit,
    onSwitchUi: (String) -> Unit,
    anyModalOpen: Boolean,
    onToast: (String) -> Unit,
    onOpenCollections: () -> Unit,
    onOpenVtuber: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    when (tab) {
        StudioTab.Scenes -> {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Escenas (${state.scenes.size})", color = ObsColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    SmallChip("Colección", Icons.Default.Folder, onOpenCollections)
                    SmallChip("Nueva", Icons.Default.Add, onAddScene)
                }
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(state.scenes, key = { it }) { sc ->
                        val active = sc == state.activeScene
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) ObsColors.Accent.copy(alpha = 0.22f) else ObsColors.SurfaceElevated)
                                .border(1.dp, if (active) ObsColors.Accent else Color.Transparent, RoundedCornerShape(10.dp))
                                .clickable {
                                    scope.launch {
                                        bridge.executeAction("switch_scene", mapOf("scene" to sc))
                                        onRefresh()
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (active) Icons.Default.PlayArrow else Icons.Default.Layers,
                                contentDescription = null,
                                tint = if (active) ObsColors.Accent else ObsColors.TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(sc, color = ObsColors.TextPrimary, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            if (state.scenes.size > 1) {
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            bridge.sceneSourceAction("delete_scene", mapOf("name" to sc))
                                            onRefresh()
                                        }
                                    },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Borrar", tint = ObsColors.TextSecondary, modifier = Modifier.size(17.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        StudioTab.Sources -> {
            ReorderableSourcesPane(
                sources = state.sources,
                selectedSourceId = selectedSourceId,
                onSelectSource = onSelectSource,
                bridge = bridge,
                onRefresh = onRefresh,
                onAddSource = onAddSource,
                onOpenProps = onOpenProps,
                onOpenFilters = onOpenFilters,
            )
        }

        StudioTab.Audio -> {
            var audioProperties by remember { mutableStateOf<ObsAudioChannel?>(null) }
            audioProperties?.let { channel ->
                AdvancedAudioDialog(bridge, channel, onDismiss = { audioProperties = null; onRefresh() })
            }
            LazyColumn(
                contentPadding = PaddingValues(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.audio, key = { it.name }) { ch ->
                    val lvl = levels[ch.name] ?: ObsAudioLevel()
                    var localVol by remember(ch.name, ch.volume) { mutableStateOf(ch.volume) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(ObsColors.SurfaceElevated)
                            .padding(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        bridge.executeAction("set_mute", mapOf("source" to ch.name, "muted" to !ch.muted))
                                        onRefresh()
                                    }
                                },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(
                                    if (ch.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = "Silenciar",
                                    tint = if (ch.muted) ObsColors.LiveRed else ObsColors.OkGreen,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            Text(
                                ch.name,
                                color = ObsColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text("${(localVol * 100f).roundToInt()}%", color = ObsColors.Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(4.dp))
                            IconButton(onClick = { audioProperties = ch }, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Default.Tune, contentDescription = "Ajustes avanzados de audio")
                            }
                            // Dedicated Audio Filters button opening Audio tab directly!
                            IconButton(
                                onClick = { onOpenFilters(ch.name, true) },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(Icons.Default.AutoFixHigh, contentDescription = "Filtros de audio", tint = ObsColors.OkGreen, modifier = Modifier.size(18.dp))
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        AudioVuMeterBar(level = lvl, muted = ch.muted)
                        Slider(
                            value = localVol.coerceIn(0f, 1f),
                            onValueChange = {
                                localVol = it
                                scope.launch {
                                    bridge.executeAction("set_volume", mapOf("source" to ch.name, "volume" to it.toDouble()))
                                }
                            },
                            modifier = Modifier.height(28.dp),
                        )
                    }
                }
            }
        }

        StudioTab.Graphics -> {
            LiveGraphicsDockContent(bridge = bridge, onToast = onToast)
        }

        StudioTab.Panels -> {
            InlineBrowserDocksContent(bridge = bridge, suspended = anyModalOpen, onToast = onToast)
        }

        StudioTab.Tools -> {
            var ecoOn by remember { mutableStateOf(bridge.isEcoMode()) }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Rendimiento y Temperatura", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (ecoOn) ObsColors.OkGreen.copy(alpha = 0.16f) else ObsColors.SurfaceElevated)
                        .border(1.dp, if (ecoOn) ObsColors.OkGreen else ObsColors.SurfaceBorder, RoundedCornerShape(12.dp))
                        .clickable {
                            ecoOn = !ecoOn
                            bridge.setEcoMode(ecoOn)
                            onToast(if (ecoOn) "Modo Frío activado (preview 15 FPS · cámara 720p@30 · pantalla máx 30 FPS)" else "Modo Frío desactivado")
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.AcUnit, contentDescription = null, tint = if (ecoOn) ObsColors.OkGreen else ObsColors.Accent, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Modo Frío (Ahorro térmico)", color = ObsColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text(
                            if (ecoOn) "Activo · cámara 720p@30, pantalla 30 FPS, preview 15 FPS" else "Reduce calor de cámara ISP, GPU y captura de pantalla",
                            color = ObsColors.TextSecondary,
                            fontSize = 11.5.sp,
                        )
                    }
                    Switch(
                        checked = ecoOn,
                        onCheckedChange = { v ->
                            ecoOn = v
                            bridge.setEcoMode(v)
                            onToast(if (v) "Modo Frío activado" else "Modo Frío desactivado")
                        },
                    )
                }
                ToolRow("Controlador Gráfico y ADPF", "Cambiar entre OpenGL ES nativo y Vulkan (ANGLE) + ADPF", Icons.Default.Memory) {
                    bridge.openGraphicsDriverSettings()
                }

                HorizontalDivider(color = ObsColors.SurfaceBorder, modifier = Modifier.padding(vertical = 2.dp))
                Text("Producción en Vivo", color = ObsColors.TextSecondary, fontSize = 12.sp)
                Text("Preparación: fuentes → destino → comprobación → inicio", color = ObsColors.TextSecondary, fontSize = 12.sp)
                listOf("camera" to "Crear Cámara + Micrófono", "screen_camera" to "Crear Pantalla + Cámara + Micrófono").forEach { (id, label) ->
                    var preparing by remember { mutableStateOf(false) }
                    ToolRow(label, "Cámara 720p30; conserva el lienzo y los destinos actuales", Icons.Default.Add) {
                        if (!preparing) {
                            preparing = true
                            scope.launch {
                                try {
                                    val result = bridge.sceneSourceAction("prepare_mobile_profile", mapOf("profile" to id))
                                    onToast(if (result.ok) "Escena preparada. Revisa los permisos y el destino en Ajustes de Emisión." else result.error)
                                    onRefresh()
                                } finally { preparing = false }
                            }
                        }
                    }
                }
                ToolRow("Colecciones de escenas", "Crear, elegir y renombrar colecciones", Icons.Default.Folder, onOpenCollections)
                ToolRow("Control VTuber", "Gestos, expresiones y encuadre", Icons.Default.Face, onOpenVtuber)
                Text("SRT, NDI de salida, ISO, Replay y PTZ: disponibles en Qt. El cambio de interfaz requiere detener las salidas.",
                    color = ObsColors.TextSecondary, fontSize = 12.sp)
                ToolRow(
                    "Modo Directo Seguro (Bloqueo)",
                    "Bloquea toques, pausa vista previa y atenúa brillo para eventos largos",
                    Icons.Default.Lock,
                    onOpenSafeLock,
                )
                ToolRow("Multistreaming y Vertical 9:16", "Transmite a varios RTMP + TikTok/Shorts a la vez", Icons.Default.CellTower, onOpenMultistream)
                ToolRow("Paneles Personalizados (Firefox)", "YouTube Studio, Twitch Dashboard, StreamElements", Icons.Default.Web, onOpenDocks)
                ToolRow("Logotipos en Esquina (Moscas 1–4)", "Configura logos PNG/GIF/MP4 sobre el Programa", Icons.Default.BrandingWatermark) {
                    val first = state.bugs.firstOrNull() ?: ObsBugSlot(index = 0)
                    onConfigureBug(first)
                }
                ToolRow("Chat Flotante (Modo Gaming)", "Overlay sobre juegos con click-through", Icons.Default.Forum) {
                    bridge.openFloatingChat()
                }
                ToolRow("Botón Flotante de Escenas", "Control rápido fuera de la app", Icons.Default.PictureInPictureAlt) {
                    bridge.toggleFloatingSceneOverlay()
                }
                ToolRow("Control Remoto Web (QR)", "Controla OBS desde otro celular o PC", Icons.Default.QrCode2) {
                    bridge.openWebRemoteQr()
                }
                ToolRow("Ajustes de Stream / Video / Encoder", "RTMP, bitrate, MediaCodec, CPU H.264, x264", Icons.Default.Settings, onOpenSettings)

                HorizontalDivider(color = ObsColors.SurfaceBorder, modifier = Modifier.padding(vertical = 4.dp))
                Text("Cambiar interfaz", color = ObsColors.TextSecondary, fontSize = 12.sp)
                ToolRow("Cambiar a Flutter Studio", "Interfaz móvil Flutter", Icons.Default.PhoneAndroid) {
                    onSwitchUi("flutter")
                }
                ToolRow("Cambiar a Qt Escritorio", "Interfaz clásica completa de OBS PC", Icons.Default.DesktopWindows) {
                    onSwitchUi("qt")
                }
            }
        }
    }
}

@Composable
private fun ReorderableSourcesPane(
    sources: List<ObsSourceItem>,
    selectedSourceId: Long?,
    onSelectSource: (Long?) -> Unit,
    bridge: ObsStudioBridge,
    onRefresh: () -> Unit,
    onAddSource: () -> Unit,
    onOpenProps: (String) -> Unit,
    onOpenFilters: (sourceName: String, audioFirst: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.toPx() }
    val defaultRowHeightPx = with(density) { 46.dp.toPx() + 6.dp.toPx() }

    var localList by remember { mutableStateOf(sources) }
    var draggingId by remember { mutableStateOf<Long?>(null) }
    var dragStartIndex by remember { mutableStateOf(-1) }
    var dragCurrentIndex by remember { mutableStateOf(-1) }
    var dragOffsetY by remember { mutableStateOf(0f) }
    var committing by remember { mutableStateOf(false) }
    var rowStridePx by remember { mutableStateOf(defaultRowHeightPx) }
    val latestLocalList by rememberUpdatedState(localList)

    LaunchedEffect(sources, draggingId, committing) {
        if (draggingId == null && !committing) {
            localList = sources
        }
    }

    fun startDragAtY(touchY: Float) {
        val layout = listState.layoutInfo
        val adjY = touchY - layout.beforeContentPadding
        val hit = layout.visibleItemsInfo.firstOrNull { info ->
            val top = info.offset.toFloat()
            val bottom = top + info.size.toFloat() + gapPx
            adjY >= top && adjY <= bottom
        } ?: return
        val idx = hit.index
        val list = latestLocalList
        if (idx !in list.indices) return
        val itemId = list[idx].id
        if (hit.size > 0) rowStridePx = hit.size.toFloat() + gapPx
        draggingId = itemId
        dragStartIndex = idx
        dragCurrentIndex = idx
        dragOffsetY = 0f
        onSelectSource(itemId)
    }

    fun updateDrag(deltaY: Float) {
        val id = draggingId ?: return
        dragOffsetY += deltaY
        val stride = rowStridePx.coerceAtLeast(36f)
        while (dragOffsetY > stride * 0.55f && dragCurrentIndex < localList.lastIndex) {
            val nextIdx = dragCurrentIndex + 1
            val mutable = localList.toMutableList()
            val item = mutable.removeAt(dragCurrentIndex)
            mutable.add(nextIdx, item)
            localList = mutable
            dragCurrentIndex = nextIdx
            dragOffsetY -= stride
        }
        while (dragOffsetY < -stride * 0.55f && dragCurrentIndex > 0) {
            val prevIdx = dragCurrentIndex - 1
            val mutable = localList.toMutableList()
            val item = mutable.removeAt(dragCurrentIndex)
            mutable.add(prevIdx, item)
            localList = mutable
            dragCurrentIndex = prevIdx
            dragOffsetY += stride
        }
        if (id != draggingId) return
    }

    fun finishDrag(cancelled: Boolean) {
        val id = draggingId ?: return
        val startIdx = dragStartIndex
        val endIdx = dragCurrentIndex
        val listSize = localList.size
        draggingId = null
        dragStartIndex = -1
        dragCurrentIndex = -1
        dragOffsetY = 0f
        if (cancelled || startIdx < 0 || endIdx < 0 || startIdx == endIdx) {
            localList = sources
            return
        }
        val delta = endIdx - startIdx // >0 = moved DOWN in UI (behind), <0 = moved UP in UI (front)
        committing = true
        scope.launch {
            try {
                when {
                    endIdx == 0 && delta < 0 -> {
                        bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "top"))
                    }
                    endIdx == listSize - 1 && delta > 0 -> {
                        bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "bottom"))
                    }
                    delta > 0 -> {
                        repeat(delta) {
                            bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "down"))
                        }
                    }
                    delta < 0 -> {
                        repeat(-delta) {
                            bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "up"))
                        }
                    }
                }
                onRefresh()
            } finally {
                delay(120)
                committing = false
            }
        }
    }

    val selIdx = localList.indexOfFirst { it.id == selectedSourceId }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Fuentes (${localList.size}) · Arrastrá ≡",
                color = ObsColors.TextSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selIdx >= 0) {
                IconButton(
                    onClick = {
                        val id = localList[selIdx].id
                        scope.launch {
                            bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "up"))
                            onRefresh()
                        }
                    },
                    enabled = selIdx > 0,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        Icons.Default.ArrowUpward,
                        contentDescription = "Subir capa",
                        tint = if (selIdx > 0) ObsColors.Accent else ObsColors.SurfaceBorder,
                        modifier = Modifier.size(17.dp),
                    )
                }
                IconButton(
                    onClick = {
                        val id = localList[selIdx].id
                        scope.launch {
                            bridge.sceneSourceAction("move_source_order", mapOf("id" to id, "direction" to "down"))
                            onRefresh()
                        }
                    },
                    enabled = selIdx < localList.lastIndex,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        Icons.Default.ArrowDownward,
                        contentDescription = "Bajar capa",
                        tint = if (selIdx < localList.lastIndex) ObsColors.Accent else ObsColors.SurfaceBorder,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
            SmallChip("Añadir", Icons.Default.Add, onAddSource)
        }

        if (localList.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No hay fuentes en esta escena", color = ObsColors.TextSecondary, fontSize = 13.sp)
            }
        } else {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    userScrollEnabled = draggingId == null,
                ) {
                    items(localList, key = { it.id }) { src ->
                        val isDragging = draggingId == src.id
                        val selected = src.id == selectedSourceId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (isDragging) 10f else 0f)
                                .graphicsLayer {
                                    if (isDragging) {
                                        translationY = dragOffsetY
                                        scaleX = 1.02f
                                        scaleY = 1.02f
                                        shadowElevation = 14f
                                    }
                                }
                                .onSizeChanged { sz ->
                                    if (sz.height > 0) rowStridePx = sz.height + gapPx
                                }
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        isDragging -> ObsColors.Accent.copy(alpha = 0.28f)
                                        selected -> ObsColors.Accent.copy(alpha = 0.16f)
                                        else -> ObsColors.SurfaceElevated
                                    },
                                )
                                .border(
                                    width = if (isDragging || selected) 1.5.dp else 1.dp,
                                    color = if (isDragging || selected) ObsColors.Accent else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .clickable { onSelectSource(if (selected) null else src.id) }
                                .padding(start = 2.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Drag handle affordance (touch handled by stationary left overlay strip for zero-jitter reorder)
                            Box(
                                modifier = Modifier.size(width = 30.dp, height = 34.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Default.DragHandle,
                                    contentDescription = "Arrastrar capa",
                                    tint = if (isDragging) ObsColors.Accent else ObsColors.TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }

                            IconButton(
                                onClick = {
                                    scope.launch {
                                        bridge.executeAction("set_source_visible", mapOf("id" to src.id, "visible" to !src.visible))
                                        onRefresh()
                                    }
                                },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    if (src.visible) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                    contentDescription = "Visibilidad",
                                    tint = if (src.visible) ObsColors.Accent else ObsColors.TextSecondary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                            Text(
                                src.name,
                                color = if (src.visible) ObsColors.TextPrimary else ObsColors.TextSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (isDragging || selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                            )
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        bridge.sceneSourceAction("set_source_locked", mapOf("id" to src.id, "locked" to !src.locked))
                                        onRefresh()
                                    }
                                },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    if (src.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                                    contentDescription = "Bloquear",
                                    tint = if (src.locked) ObsColors.RecAmber else ObsColors.TextSecondary,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                            IconButton(onClick = { onOpenProps(src.name) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Tune, contentDescription = "Propiedades", tint = ObsColors.Accent, modifier = Modifier.size(17.dp))
                            }
                            IconButton(onClick = { onOpenFilters(src.name, false) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.AutoFixHigh, contentDescription = "Filtros", tint = ObsColors.Purple, modifier = Modifier.size(17.dp))
                            }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        bridge.sceneSourceAction("remove_source", mapOf("id" to src.id))
                                        onRefresh()
                                    }
                                },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Eliminar", tint = ObsColors.LiveRed, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                // Stationary vertical drag overlay aligned directly over the left '≡' drag handles
                // (never moves when rows swap, guaranteeing zero-jitter smooth drag-to-reorder!)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 8.dp)
                        .width(34.dp)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { startOffset -> startDragAtY(startOffset.y) },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    updateDrag(dragAmount)
                                },
                                onDragEnd = { finishDrag(cancelled = false) },
                                onDragCancel = { finishDrag(cancelled = true) },
                            )
                        },
                )
            }
        }
    }
}

@Composable
private fun ToolRow(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ObsColors.SurfaceElevated)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = ObsColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Text(subtitle, color = ObsColors.TextSecondary, fontSize = 11.5.sp)
        }
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = ObsColors.TextSecondary)
    }
}

@Composable
private fun AudioVuMeterBar(level: ObsAudioLevel, muted: Boolean) {
    val normL = ((level.magL + 60f) / 60f).coerceIn(0f, 1f)
    val normR = ((level.magR + 60f) / 60f).coerceIn(0f, 1f)
    val pkL = ((level.peakL + 60f) / 60f).coerceIn(0f, 1f)
    val pkR = ((level.peakR + 60f) / 60f).coerceIn(0f, 1f)
    val meterBrush = remember {
        Brush.horizontalGradient(
            0.0f to ObsColors.OkGreen,
            0.72f to ObsColors.RecAmber,
            1.0f to ObsColors.LiveRed,
        )
    }

    Canvas(modifier = Modifier.fillMaxWidth().height(11.dp)) {
        val barH = (size.height - 3f) * 0.5f
        val r = CornerRadius(3f, 3f)
        drawRoundRect(Color(0xFF0A0F1A), Offset(0f, 0f), Size(size.width, barH), r)
        drawRoundRect(Color(0xFF0A0F1A), Offset(0f, barH + 3f), Size(size.width, barH), r)

        val alpha = if (muted) 0.30f else 1f
        if (normL > 0.01f) drawRoundRect(meterBrush, Offset(0f, 0f), Size(size.width * normL, barH), r, alpha = alpha)
        if (normR > 0.01f) drawRoundRect(meterBrush, Offset(0f, barH + 3f), Size(size.width * normR, barH), r, alpha = alpha)
        if (pkL > 0.02f) drawRect(Color.White.copy(alpha = alpha), Offset(size.width * pkL - 2f, 0f), Size(2.5f, barH))
        if (pkR > 0.02f) drawRect(Color.White.copy(alpha = alpha), Offset(size.width * pkR - 2f, barH + 3f), Size(2.5f, barH))
    }
}

@Composable
private fun AddSourceDialog(
    catalog: List<ObsTypeEntry>,
    onDismiss: () -> Unit,
    onPick: (ObsTypeEntry) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsColors.Surface,
        title = { Text("Añadir fuente OBS", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                items(catalog, key = { it.id }) { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onPick(entry) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            when {
                                entry.id.contains("chat") -> Icons.Default.Forum
                                entry.id.contains("camera") -> Icons.Default.Videocam
                                entry.id.contains("screen") -> Icons.AutoMirrored.Filled.ScreenShare
                                entry.id.contains("browser") -> Icons.Default.Public
                                entry.audio && !entry.video -> Icons.Default.Mic
                                else -> Icons.Default.Widgets
                            },
                            contentDescription = null,
                            tint = ObsColors.Accent,
                            modifier = Modifier.size(19.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(entry.name, color = ObsColors.TextPrimary, fontSize = 14.sp)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun AddSceneDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("Escena nueva") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsColors.Surface,
        title = { Text("Nueva escena", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Nombre") }) },
        confirmButton = { Button(onClick = { if (name.isNotBlank()) onCreate(name.trim()) }) { Text("Crear") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsDialog(
    bridge: ObsStudioBridge,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onSwitchUi: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf<ObsDirectSettings?>(null) }

    LaunchedEffect(Unit) { cfg = bridge.getSettings() }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f),
                shape = RoundedCornerShape(18.dp),
                color = ObsColors.Surface,
            ) {
                val s = cfg
                if (s == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = ObsColors.Accent) }
                } else {
                    var platform by remember { mutableStateOf(s.platform) }
                    var server by remember { mutableStateOf(s.server) }
                    var key by remember { mutableStateOf(s.key) }
                    var obscureKey by remember { mutableStateOf(true) }
                    var encoder by remember { mutableStateOf(s.encoder) }
                    var bitrate by remember { mutableStateOf(s.vBitrate.toFloat()) }
                    var fps by remember { mutableStateOf(s.fps) }
                    var resPreset by remember { mutableStateOf("${s.baseW}x${s.baseH}") }
                    var defaultUiMode by remember { mutableStateOf(bridge.getDefaultUiMode()) }
                    var ecoMode by remember { mutableStateOf(bridge.isEcoMode()) }

                    val encoders = listOf(
                        "android_mediacodec_h264" to "MediaCodec H.264 (GPU)",
                        "android_mediacodec_hevc" to "MediaCodec HEVC / H.265 (GPU)",
                        "android_cpu_h264" to "Android CPU H.264 (Software)",
                        "obs_x264" to "x264 (CPU nativo ARM64)",
                    )
                    val resolutions = listOf("1920x1080", "1280x720", "1080x1920", "720x1280")

                    Column(Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(ObsColors.SurfaceElevated)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null, tint = ObsColors.Accent)
                            Spacer(Modifier.width(10.dp))
                            Text("Ajustes de OBS Studio", color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = ObsColors.TextSecondary) }
                        }

                        Column(
                            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Transmisión Principal (RTMP / SRT)", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                kStreamPlatformPresets.forEach { p ->
                                    FilterChip(
                                        selected = platform == p.id,
                                        onClick = {
                                            platform = p.id
                                            server = p.defaultServer
                                        },
                                        label = { Text(p.label, fontSize = 11.5.sp) },
                                    )
                                }
                            }
                            OutlinedTextField(value = server, onValueChange = { server = it }, label = { Text("Servidor RTMP / RTMPS / SRT") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(
                                value = key,
                                onValueChange = { key = it },
                                label = { Text("Clave de transmisión (Stream Key)") },
                                singleLine = true,
                                visualTransformation = if (obscureKey) PasswordVisualTransformation() else VisualTransformation.None,
                                trailingIcon = {
                                    IconButton(onClick = { obscureKey = !obscureKey }) {
                                        Icon(
                                            if (obscureKey) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                            contentDescription = "Mostrar/ocultar clave",
                                            tint = ObsColors.TextSecondary,
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                        Text("Codificador de Video", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        encoders.forEach { (id, label) ->
                            val picked = encoder == id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (picked) ObsColors.Accent.copy(alpha = 0.2f) else ObsColors.SurfaceElevated)
                                    .border(1.dp, if (picked) ObsColors.Accent else Color.Transparent, RoundedCornerShape(10.dp))
                                    .clickable { encoder = id }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = picked, onClick = { encoder = id })
                                Spacer(Modifier.width(6.dp))
                                Text(label, color = ObsColors.TextPrimary, fontSize = 13.5.sp)
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Bitrate de video", color = ObsColors.TextPrimary, fontSize = 13.sp)
                            Text("${bitrate.roundToInt()} kbps", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Slider(value = bitrate.coerceIn(1000f, 15000f), onValueChange = { bitrate = (it / 250f).roundToInt() * 250f }, valueRange = 1000f..15000f)

                        Text("Resolución y FPS", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            resolutions.forEach { r ->
                                FilterChip(selected = resPreset == r, onClick = { resPreset = r }, label = { Text(r, fontSize = 11.5.sp) })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(30, 60).forEach { f ->
                                FilterChip(selected = fps == f, onClick = { fps = f }, label = { Text("$f FPS") })
                            }
                        }

                        HorizontalDivider(color = ObsColors.SurfaceBorder)
                        Text("Temperatura y Recursos", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(
                                selected = resPreset == "1280x720" && fps == 30 && ecoMode,
                                onClick = {
                                    resPreset = "1280x720"
                                    fps = 30
                                    bitrate = 3500f
                                    ecoMode = true
                                },
                                label = { Text("Frío 720p·30", fontSize = 11.5.sp) },
                            )
                            FilterChip(
                                selected = resPreset == "1920x1080" && fps == 30 && ecoMode,
                                onClick = {
                                    resPreset = "1920x1080"
                                    fps = 30
                                    bitrate = 4500f
                                    ecoMode = true
                                },
                                label = { Text("Equilibrado 1080p·30", fontSize = 11.5.sp) },
                            )
                            FilterChip(
                                selected = resPreset == "1920x1080" && fps == 60 && !ecoMode,
                                onClick = {
                                    resPreset = "1920x1080"
                                    fps = 60
                                    bitrate = 6000f
                                    ecoMode = false
                                },
                                label = { Text("Máximo 1080p·60", fontSize = 11.5.sp) },
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(ObsColors.SurfaceElevated)
                                .clickable { ecoMode = !ecoMode }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Modo Frío (Ahorro térmico)", color = ObsColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text("Cámara 720p@30, captura máx 30 FPS, preview y navegador 15 FPS", color = ObsColors.TextSecondary, fontSize = 11.sp)
                            }
                            Switch(checked = ecoMode, onCheckedChange = { ecoMode = it })
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(ObsColors.SurfaceElevated)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Controlador gráfico activo", color = ObsColors.TextSecondary, fontSize = 11.sp)
                                Text(
                                    s.graphicsRenderer.ifBlank { "OpenGL ES / ANGLE" },
                                    color = ObsColors.TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { bridge.openGraphicsDriverSettings() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("Cambiar", fontSize = 11.5.sp)
                            }
                        }

                        HorizontalDivider(color = ObsColors.SurfaceBorder)
                        Text("Interfaz predeterminada al abrir OBS (deslizá o tocá)", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        SlidingUiModeSelector(
                            selectedMode = defaultUiMode,
                            onSelectMode = { defaultUiMode = it },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { onSwitchUi("flutter") },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Ir a Flutter", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { onSwitchUi("qt") },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Ir a Qt", fontSize = 12.sp)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().background(ObsColors.SurfaceElevated).padding(12.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onDismiss) { Text("Cancelar") }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            val parts = resPreset.split("x")
                            val w = parts.getOrNull(0)?.toIntOrNull() ?: s.baseW
                            val h = parts.getOrNull(1)?.toIntOrNull() ?: s.baseH
                            scope.launch {
                                bridge.saveSettings(
                                    s.copy(
                                        platform = platform,
                                        server = server.trim(),
                                        key = key.trim(),
                                        encoder = encoder,
                                        vBitrate = bitrate.roundToInt(),
                                        baseW = w,
                                        baseH = h,
                                        outW = w,
                                        outH = h,
                                        fps = fps,
                                    ),
                                )
                                bridge.setDefaultUiMode(defaultUiMode)
                                bridge.setEcoMode(ecoMode)
                                onSaved()
                            }
                        }) { Text("Guardar") }
                    }
                }
            }
            }
        }
    }
}

private data class UiModeOption(
    val id: String,
    val shortLabel: String,
    val fullTitle: String,
    val subtitle: String,
    val icon: ImageVector,
)

private val kUiModeOptions = listOf(
    UiModeOption("compose", "Compose", "Compose KMP (Nativo)", "Interfaz móvil Kotlin", Icons.Default.Bolt),
    UiModeOption("flutter", "Flutter", "Flutter Studio", "Interfaz móvil Flutter completa", Icons.Default.PhoneAndroid),
    UiModeOption("qt", "Qt", "Qt Escritorio", "Interfaz clásica completa de OBS PC", Icons.Default.DesktopWindows),
)

/**
 * Interactive horizontal sliding pill selector (Compose | Flutter | Qt).
 * Users can either slide/drag the active thumb horizontally across modes OR tap any segment.
 */
@Composable
private fun SlidingUiModeSelector(
    selectedMode: String,
    onSelectMode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedIdx = kUiModeOptions.indexOfFirst { it.id == selectedMode }.coerceAtLeast(0)
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf(selectedIdx.toFloat()) }

    LaunchedEffect(selectedIdx, dragging) {
        if (!dragging) dragFraction = selectedIdx.toFloat()
    }

    val animatedFraction by animateFloatAsState(
        targetValue = if (dragging) dragFraction else selectedIdx.toFloat(),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
    )

    val latestSelectedIdx by rememberUpdatedState(selectedIdx)
    val latestOnSelect by rememberUpdatedState(onSelectMode)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ObsColors.BgCanvas)
            .border(1.dp, ObsColors.SurfaceBorder, RoundedCornerShape(14.dp))
            .padding(4.dp),
    ) {
        val density = LocalDensity.current
        val count = kUiModeOptions.size
        val trackWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val slotWidthDp = maxWidth / count
        val slotWidthPx = trackWidthPx / count
        val activeFraction = if (dragging) dragFraction else animatedFraction

        // Sliding glowing pill indicator
        Box(
            modifier = Modifier
                .offset { IntOffset((activeFraction * slotWidthPx).roundToInt(), 0) }
                .width(slotWidthDp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.horizontalGradient(listOf(ObsColors.Accent, ObsColors.Purple))),
        )

        // Interactive gesture overlay + segment labels
        Row(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(count, slotWidthPx) {
                    detectHorizontalDragGestures(
                        onDragStart = { startOffset ->
                            dragging = true
                            dragFraction = ((startOffset.x / slotWidthPx) - 0.5f).coerceIn(0f, (count - 1).toFloat())
                        },
                        onDragEnd = {
                            val snapped = dragFraction.roundToInt().coerceIn(0, count - 1)
                            dragging = false
                            dragFraction = snapped.toFloat()
                            latestOnSelect(kUiModeOptions[snapped].id)
                        },
                        onDragCancel = {
                            dragging = false
                            dragFraction = latestSelectedIdx.toFloat()
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            dragFraction = (dragFraction + dragAmount / slotWidthPx).coerceIn(0f, (count - 1).toFloat())
                        },
                    )
                },
        ) {
            val highlightedIdx = activeFraction.roundToInt().coerceIn(0, count - 1)
            kUiModeOptions.forEachIndexed { idx, opt ->
                val isHighlighted = idx == highlightedIdx
                val contentColor = if (isHighlighted) Color(0xFF050B16) else ObsColors.TextSecondary
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectMode(opt.id) },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(opt.icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        opt.shortLabel,
                        color = contentColor,
                        fontWeight = if (isHighlighted) FontWeight.ExtraBold else FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Swipeable Bottom Sheet for switching between Compose KMP, Flutter Studio, and Qt Desktop.
 * Supports dragging the sheet down to dismiss, scrolling content, and sliding the 3-way UI pill.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UiSwitcherBottomSheet(
    onDismiss: () -> Unit,
    onSwitchUi: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pickedMode by remember { mutableStateOf("compose") }
    val pickedOption = kUiModeOptions.firstOrNull { it.id == pickedMode } ?: kUiModeOptions.first()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ObsColors.Surface,
        contentColor = ObsColors.TextPrimary,
        dragHandle = { BottomSheetDefaults.DragHandle(color = ObsColors.SurfaceBorder) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.SwapHoriz, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Cambiar interfaz de OBS", color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Deslizá el selector o elegí una interfaz (comparten escenas y ajustes)", color = ObsColors.TextSecondary, fontSize = 11.5.sp)
                }
            }

            // Draggable / sliding 3-way pill selector
            SlidingUiModeSelector(
                selectedMode = pickedMode,
                onSelectMode = { pickedMode = it },
            )

            // Selected mode preview card + confirm switch action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .border(1.dp, ObsColors.Accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(pickedOption.icon, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(pickedOption.fullTitle, color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(pickedOption.subtitle, color = ObsColors.TextSecondary, fontSize = 12.sp)
                }
            }

            if (pickedMode == "compose") {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Text("Seguir en Compose KMP (Actual)", fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = { onSwitchUi(pickedMode) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ObsColors.Accent,
                        contentColor = Color(0xFF050B16),
                    ),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Icon(pickedOption.icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Cambiar ahora a ${pickedOption.fullTitle}", fontWeight = FontWeight.ExtraBold)
                }
            }

            HorizontalDivider(color = ObsColors.SurfaceBorder)
            Text("Acceso directo (1 toque)", color = ObsColors.TextSecondary, fontSize = 11.5.sp)
            ToolRow("Flutter Studio", "Interfaz móvil Flutter", Icons.Default.PhoneAndroid) {
                onSwitchUi("flutter")
            }
            ToolRow("Qt Escritorio", "Interfaz clásica completa de OBS PC", Icons.Default.DesktopWindows) {
                onSwitchUi("qt")
            }
        }
    }
}

@Composable
private fun SafeLiveLockOverlay(
    state: ObsStudioState,
    extraLiveCount: Int,
    bridge: ObsStudioBridge,
    pausePreview: Boolean,
    dimScreen: Boolean,
    onPausePreviewChange: (Boolean) -> Unit,
    onDimScreenChange: (Boolean) -> Unit,
    onUnlock: () -> Unit,
) {
    val latestOnUnlock by rememberUpdatedState(onUnlock)
    var clockText by remember { mutableStateOf(bridge.getCurrentClockText().ifEmpty { "--:--:--" }) }
    var minuteTick by remember { mutableStateOf(0) }
    var holding by remember { mutableStateOf(false) }
    var holdProgress by remember { mutableStateOf(0f) }

    LaunchedEffect(Unit) {
        var secs = 0
        while (true) {
            val t = bridge.getCurrentClockText()
            if (t.isNotEmpty()) clockText = t
            if (secs > 0 && secs % 60 == 0) minuteTick++
            secs++
            delay(1000L)
        }
    }

    LaunchedEffect(holding) {
        if (!holding) {
            holdProgress = 0f
            return@LaunchedEffect
        }
        val steps = 60 // 60 * 20ms = 1200ms (matches Qt SafeLock)
        for (i in 1..steps) {
            delay(20L)
            holdProgress = i / steps.toFloat()
        }
        latestOnUnlock()
    }

    val totalLive = (if (state.streaming) 1 else 0) + extraLiveCount
    val anyLive = totalLive > 0
    val rec = state.recording
    val badgeText = when {
        anyLive && rec -> if (totalLive > 1) "● EN VIVO ×$totalLive  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA"
            else "● EN VIVO  ·  ● GRABANDO  ·  PANTALLA BLOQUEADA"
        anyLive -> if (totalLive > 1) "● EN VIVO ×$totalLive  ·  PANTALLA BLOQUEADA"
            else "● EN VIVO  ·  PANTALLA BLOQUEADA"
        rec -> "● GRABANDO  ·  PANTALLA BLOQUEADA"
        else -> "MODO DIRECTO SEGURO  ·  TOQUES BLOQUEADOS"
    }
    val badgeColor = when {
        anyLive -> ObsColors.LiveRed
        rec -> ObsColors.RecAmber
        else -> ObsColors.Accent
    }

    // Subtle anti-burn-in OLED pixel shift every minute for multi-hour broadcasts
    val driftOffsets = remember {
        listOf(
            0 to 0, 6 to -4, -6 to 4, 4 to 6, -4 to -6, 8 to 2, -8 to -2, 0 to 5,
        )
    }
    val drift = driftOffsets[minuteTick % driftOffsets.size]
    val bgColor = if (dimScreen) Color.Black else Color(0xFF020617)
    val textAlpha = if (dimScreen) 0.78f else 1f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(100f)
            .background(bgColor)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent()
                        ev.changes.forEach { it.consume() }
                    }
                }
            }
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 24.dp, vertical = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .offset(x = drift.first.dp, y = drift.second.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Live / Rec / Lock status badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(badgeColor.copy(alpha = 0.16f))
                    .border(1.dp, badgeColor.copy(alpha = 0.7f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text(
                    text = badgeText,
                    color = badgeColor.copy(alpha = textAlpha),
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }

            // Large readable clock
            Text(
                text = clockText,
                color = Color(0xFFF8FAFC).copy(alpha = textAlpha),
                fontSize = 44.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
            )

            // Active live/rec elapsed timers
            if (state.streaming || state.recording) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.streaming) {
                        StatusPill("EN VIVO ${formatTimer(state.streamSec)}", ObsColors.LiveRed.copy(alpha = textAlpha))
                    }
                    if (state.recording) {
                        StatusPill("REC ${formatTimer(state.recSec)}", ObsColors.RecAmber.copy(alpha = textAlpha))
                    }
                }
            }

            if (state.activeScene.isNotEmpty()) {
                Text(
                    text = "Escena activa: ${state.activeScene}",
                    color = Color(0xFF94A3B8).copy(alpha = textAlpha),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }

            // Device health & stream telemetry
            val healthParts = buildList {
                if (state.appVersion.isNotEmpty()) add(state.appVersion)
                if (state.battery >= 0) {
                    add("Batería: ${state.battery}%${if (state.charging) "+" else ""}")
                }
                if (state.tempC > 0.0) {
                    val t1 = (state.tempC * 10.0).roundToInt() / 10.0
                    add("Temp: $t1 °C")
                }
                if (state.fps > 0.0) {
                    add("${state.fps.roundToInt()} FPS")
                }
                if (state.streaming && state.streamBitrateKbps > 0.0) {
                    add("${state.streamBitrateKbps.roundToInt()} kbps")
                }
            }
            if (healthParts.isNotEmpty()) {
                Text(
                    text = healthParts.joinToString("  ·  "),
                    color = Color(0xFFCBD5E1).copy(alpha = textAlpha),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(4.dp))

            // Power & thermal saving controls for multi-hour events
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0F172A).copy(alpha = if (dimScreen) 0.55f else 0.85f))
                    .border(1.dp, Color(0xFF334155).copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPausePreviewChange(!pausePreview) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = pausePreview,
                        onCheckedChange = onPausePreviewChange,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Pausar vista previa principal",
                            color = Color(0xFFE2E8F0).copy(alpha = textAlpha),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Ahorra GPU, batería y calor (emisión y grabación siguen activas)",
                            color = Color(0xFF94A3B8).copy(alpha = textAlpha),
                            fontSize = 11.sp,
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onDimScreenChange(!dimScreen) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = dimScreen,
                        onCheckedChange = onDimScreenChange,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Atenuar brillo al mínimo (OLED negro)",
                            color = Color(0xFFE2E8F0).copy(alpha = textAlpha),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Ideal para eventos largos en trípode o bolsillo",
                            color = Color(0xFF94A3B8).copy(alpha = textAlpha),
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // Hold-to-unlock 1.2s pill button with live progress fill
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(Color(0xFF1E293B).copy(alpha = 0.9f))
                    .border(
                        width = 1.2.dp,
                        color = if (holding) Color(0xFF60A5FA) else Color(0xFF94A3B8).copy(alpha = 0.5f),
                        shape = RoundedCornerShape(28.dp),
                    )
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            holding = true
                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.changes.none { it.pressed }) break
                                    ev.changes.forEach { it.consume() }
                                }
                            } finally {
                                holding = false
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (holdProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .fillMaxWidth(holdProgress.coerceIn(0f, 1f))
                            .background(Color(0xFF1D4ED8).copy(alpha = 0.85f)),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 18.dp),
                ) {
                    Icon(
                        if (holding) Icons.Default.LockOpen else Icons.Default.Lock,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = textAlpha),
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (holding) "Manteniendo... soltá para cancelar"
                        else "Mantener pulsado 1.2 s para desbloquear",
                        color = Color.White.copy(alpha = textAlpha),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun formatTimer(sec: Int): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    fun p2(v: Int) = if (v < 10) "0$v" else "$v"
    return if (h > 0) "${p2(h)}:${p2(m)}:${p2(s)}" else "${p2(m)}:${p2(s)}"
}
