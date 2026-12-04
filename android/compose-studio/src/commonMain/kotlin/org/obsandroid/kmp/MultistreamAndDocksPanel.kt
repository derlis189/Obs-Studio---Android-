// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

data class StreamPlatformPreset(
    val id: String,
    val label: String,
    val defaultServer: String,
    val accent: Color,
)

val kStreamPlatformPresets: List<StreamPlatformPreset> = listOf(
    StreamPlatformPreset("youtube", "YouTube Live", "rtmps://a.rtmp.youtube.com/live2", Color(0xFFFF0000)),
    StreamPlatformPreset("facebook", "Facebook Live", "rtmps://live-api-s.facebook.com:443/rtmp/", Color(0xFF1877F2)),
    StreamPlatformPreset("twitch", "Twitch", "rtmps://live.twitch.tv/app", Color(0xFF9146FF)),
    StreamPlatformPreset("kick", "Kick", "rtmps://fa723fc1b171.global-contribute.live-video.net/app", Color(0xFF53FC18)),
    StreamPlatformPreset("tiktok", "TikTok Live", "rtmps://push-rtmp-l11-us.tiktokv.com/game", Color(0xFFFE2C55)),
    StreamPlatformPreset("custom_rtmp", "RTMP / RTMPS", "rtmp://", Color(0xFF38BDF8)),
    StreamPlatformPreset("srt", "SRT", "srt://", Color(0xFFF59E0B)),
)

fun friendlyPlatformLabel(id: String): String =
    kStreamPlatformPresets.firstOrNull { it.id == id }?.label ?: "RTMP"

private sealed class MultistreamSubView {
    data object ListView : MultistreamSubView()
    data object EditMain : MultistreamSubView()
    data class EditTarget(val existing: ObsMultistreamTarget?) : MultistreamSubView()
    data object EditVertical : MultistreamSubView()
}

/**
 * Flutter-parity "Transmitir / Multistreaming" Go-Live picker + platform manager.
 * Uses a single keyboard-safe Dialog with internal sub-views (no nested AlertDialog clipping
 * or z-order bugs), platform preset chips, full Server + Stream Key fields with visibility toggle,
 * checkboxes to select multiple platforms, individual Play/Stop, and "INICIAR SELECCIONADOS".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultistreamDialog(
    bridge: ObsStudioBridge,
    studioState: ObsStudioState,
    onStateChanged: suspend () -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var cfg by remember { mutableStateOf(ObsDirectSettings()) }
    var ms by remember { mutableStateOf(ObsMultistreamState()) }
    var subView by remember { mutableStateOf<MultistreamSubView>(MultistreamSubView.ListView) }
    var bannerMsg by remember { mutableStateOf<String?>(null) }
    var bannerIsError by remember { mutableStateOf(false) }

    var checkMain by remember { mutableStateOf(false) }
    val checkTargets = remember { mutableStateMapOf<String, Boolean>() }
    var checkVertical by remember { mutableStateOf(false) }

    suspend fun reload(initChecks: Boolean = false) {
        val loadedCfg = bridge.getSettings()
        val loadedMs = bridge.getMultistream()
        cfg = loadedCfg
        ms = loadedMs
        if (initChecks) {
            checkMain = studioState.streaming || loadedCfg.server.isNotEmpty()
            checkVertical = loadedMs.vertical.active
        }
        val activeIds = loadedMs.targets.map { it.id }.toSet()
        checkTargets.keys.toList().forEach { id -> if (id !in activeIds) checkTargets.remove(id) }
        for (t in loadedMs.targets) {
            if (!checkTargets.containsKey(t.id)) {
                checkTargets[t.id] = t.active || t.server.isNotEmpty()
            }
        }
        loading = false
    }

    LaunchedEffect(Unit) { reload(initChecks = true) }

    fun showBanner(msg: String, isError: Boolean = false) {
        bannerMsg = msg
        bannerIsError = isError
    }

    val anyLive = studioState.streaming || ms.targets.any { it.active } || ms.vertical.active

    Dialog(
        onDismissRequest = {
            if (subView != MultistreamSubView.ListView) {
                subView = MultistreamSubView.ListView
                bannerMsg = null
            } else {
                onDismiss()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 260.dp, max = 680.dp),
                shape = RoundedCornerShape(18.dp),
                color = ObsColors.Surface,
            ) {
                when (val view = subView) {
                    MultistreamSubView.ListView -> {
                        Column(Modifier.fillMaxWidth()) {
                            // Header
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(ObsColors.SurfaceElevated)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Default.Sensors, contentDescription = null, tint = ObsColors.LiveRed, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Transmitir / Multistreaming",
                                    color = ObsColors.TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = {
                                        bannerMsg = null
                                        subView = MultistreamSubView.EditTarget(existing = null)
                                    },
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(32.dp),
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text("Destino", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = ObsColors.TextSecondary, modifier = Modifier.size(19.dp))
                                }
                            }

                            if (bannerMsg != null) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(if (bannerIsError) Color(0xFF450A0A) else Color(0xFF064E3B))
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        bannerMsg!!,
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(onClick = { bannerMsg = null }, modifier = Modifier.size(24.dp)) {
                                        Icon(Icons.Default.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
                                    }
                                }
                            }

                            if (loading) {
                                Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = ObsColors.Accent)
                                }
                            } else {
                                Column(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        "Seleccioná una o varias plataformas para transmitir en simultáneo (sincronizado con Flutter y Escritorio):",
                                        color = ObsColors.TextSecondary,
                                        fontSize = 11.5.sp,
                                    )

                                    // 1) PRINCIPAL (service.json)
                                    val mainSubtitle = if (cfg.server.isNotEmpty()) {
                                        val keyTag = if (cfg.key.isNotEmpty()) "Clave ✓" else "Sin clave"
                                        "${cfg.server} · ${cfg.vBitrate} kbps · $keyTag"
                                    } else {
                                        "Sin servidor configurado (toca editar)"
                                    }
                                    DestinationRowCard(
                                        checked = checkMain,
                                        active = studioState.streaming,
                                        reconnecting = false,
                                        title = "Principal · ${friendlyPlatformLabel(cfg.platform)}",
                                        subtitle = mainSubtitle,
                                        badge = "16:9",
                                        busy = busy,
                                        onCheck = { checkMain = it },
                                        onEdit = {
                                            bannerMsg = null
                                            subView = MultistreamSubView.EditMain
                                        },
                                        onToggleSingle = {
                                            scope.launch {
                                                busy = true
                                                bannerMsg = null
                                                val res = if (studioState.streaming) {
                                                    bridge.executeAction("stop_stream")
                                                } else {
                                                    bridge.executeAction(
                                                        "start_stream",
                                                        mapOf(
                                                            "platform" to cfg.platform,
                                                            "server" to cfg.server,
                                                            "key" to cfg.key,
                                                        ),
                                                    )
                                                }
                                                onStateChanged()
                                                reload()
                                                busy = false
                                                if (!res.ok && res.error.isNotEmpty()) {
                                                    showBanner(res.error, isError = true)
                                                }
                                            }
                                        },
                                    )

                                    // 2) EXTRA MULTISTREAM TARGETS (android-multistream.json)
                                    ms.targets.forEach { target ->
                                        val keyTag = if (target.key.isNotEmpty()) "Clave ✓" else "Sin clave"
                                        DestinationRowCard(
                                            checked = checkTargets[target.id] == true,
                                            active = target.active,
                                            reconnecting = target.reconnecting,
                                            title = target.name,
                                            subtitle = "${target.server} · ${target.bitrate} kbps · $keyTag",
                                            badge = if (target.vertical) "9:16" else "16:9",
                                            busy = busy,
                                            onCheck = { checkTargets[target.id] = it },
                                            onEdit = {
                                                bannerMsg = null
                                                subView = MultistreamSubView.EditTarget(existing = target)
                                            },
                                            onToggleSingle = {
                                                scope.launch {
                                                    busy = true
                                                    bannerMsg = null
                                                    val act = if (target.active) "stop_target" else "start_target"
                                                    val res = bridge.multistreamAction(act, mapOf("id" to target.id))
                                                    onStateChanged()
                                                    reload()
                                                    busy = false
                                                    if (!res.ok && res.error.isNotEmpty()) {
                                                        showBanner("${target.name}: ${res.error}", isError = true)
                                                    }
                                                }
                                            },
                                        )
                                    }

                                    // 3) SALIDA VERTICAL 9:16
                                    val vertSubtitle = if (ms.vertical.configured) {
                                        val keyTag = if (ms.vertical.key.isNotEmpty()) "Clave ✓" else "Sin clave"
                                        val resLabel = if (ms.vertical.res == 1) "1080×1920" else "720×1280"
                                        "${ms.vertical.server} · ${ms.vertical.bitrate} kbps · $resLabel · $keyTag"
                                    } else {
                                        "No configurada (toca editar para configurar)"
                                    }
                                    DestinationRowCard(
                                        checked = checkVertical,
                                        active = ms.vertical.active,
                                        reconnecting = ms.vertical.reconnecting,
                                        title = "Salida Vertical (Reels / TikTok / Shorts)",
                                        subtitle = vertSubtitle,
                                        badge = "9:16",
                                        busy = busy,
                                        onCheck = { checkVertical = it },
                                        onEdit = {
                                            bannerMsg = null
                                            subView = MultistreamSubView.EditVertical
                                        },
                                        onToggleSingle = {
                                            scope.launch {
                                                busy = true
                                                bannerMsg = null
                                                val act = if (ms.vertical.active) "stop_vertical" else "start_vertical"
                                                val res = bridge.multistreamAction(act)
                                                onStateChanged()
                                                reload()
                                                busy = false
                                                if (!res.ok && res.error.isNotEmpty()) {
                                                    showBanner("Vertical: ${res.error}", isError = true)
                                                }
                                            }
                                        },
                                    )
                                }

                                HorizontalDivider(color = ObsColors.SurfaceBorder)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(ObsColors.SurfaceElevated)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (anyLive) {
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    bridge.multistreamAction("stop_all")
                                                    onStateChanged()
                                                    reload()
                                                    busy = false
                                                    onToast("Todas las transmisiones detenidas")
                                                    onDismiss()
                                                }
                                            },
                                            enabled = !busy,
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = ObsColors.LiveRed),
                                            border = androidx.compose.foundation.BorderStroke(1.dp, ObsColors.LiveRed),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            modifier = Modifier.weight(1f).height(42.dp),
                                        ) {
                                            Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Detener todo", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                busy = true
                                                bannerMsg = null
                                                val errors = mutableListOf<String>()
                                                var started = 0

                                                if (checkMain && !studioState.streaming) {
                                                    val r = bridge.executeAction(
                                                        "start_stream",
                                                        mapOf(
                                                            "platform" to cfg.platform,
                                                            "server" to cfg.server,
                                                            "key" to cfg.key,
                                                        ),
                                                    )
                                                    if (r.ok) started++ else errors.add("Principal: ${r.error}")
                                                }
                                                for (t in ms.targets) {
                                                    if (checkTargets[t.id] == true && !t.active) {
                                                        val r = bridge.multistreamAction("start_target", mapOf("id" to t.id))
                                                        if (r.ok) started++ else errors.add("${t.name}: ${r.error}")
                                                    }
                                                }
                                                if (checkVertical && !ms.vertical.active) {
                                                    val r = bridge.multistreamAction("start_vertical")
                                                    if (r.ok) started++ else errors.add("Vertical: ${r.error}")
                                                }

                                                onStateChanged()
                                                reload()
                                                busy = false

                                                if (errors.isNotEmpty()) {
                                                    showBanner(errors.joinToString(" · "), isError = true)
                                                } else if (started > 0) {
                                                    onToast("Transmitiendo en $started destino(s)")
                                                    onDismiss()
                                                } else {
                                                    showBanner("Seleccioná al menos un destino inactivo para transmitir.", isError = false)
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = ObsColors.LiveRed,
                                            contentColor = Color.White,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1.8f).height(42.dp),
                                    ) {
                                        if (busy) {
                                            CircularProgressIndicator(strokeWidth = 2.dp, color = Color.White, modifier = Modifier.size(16.dp))
                                        } else {
                                            Icon(Icons.Default.Sensors, contentDescription = null, modifier = Modifier.size(17.dp))
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            if (busy) "Conectando..." else "INICIAR SELECCIONADOS",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    MultistreamSubView.EditMain -> {
                        EditMainStreamForm(
                            initial = cfg,
                            onBack = { subView = MultistreamSubView.ListView },
                            onSave = { updated ->
                                scope.launch {
                                    busy = true
                                    bridge.saveSettings(updated)
                                    reload()
                                    checkMain = updated.server.isNotEmpty()
                                    busy = false
                                    subView = MultistreamSubView.ListView
                                    showBanner("Emisión principal guardada", isError = false)
                                }
                            },
                        )
                    }

                    is MultistreamSubView.EditTarget -> {
                        EditExtraTargetForm(
                            existing = view.existing,
                            onBack = { subView = MultistreamSubView.ListView },
                            onDelete = { id ->
                                scope.launch {
                                    busy = true
                                    bridge.multistreamAction("delete_target", mapOf("id" to id))
                                    reload()
                                    busy = false
                                    subView = MultistreamSubView.ListView
                                    showBanner("Destino eliminado", isError = false)
                                }
                            },
                            onSave = { id, name, server, key, bitrate, vertical ->
                                scope.launch {
                                    busy = true
                                    val params = mutableMapOf<String, Any?>(
                                        "name" to name,
                                        "server" to server,
                                        "key" to key,
                                        "bitrate" to bitrate,
                                        "vertical" to vertical,
                                    )
                                    if (id.isNotEmpty()) params["id"] = id
                                    val r = bridge.multistreamAction("save_target", params)
                                    if (r.ok) {
                                        reload()
                                        // Ensure newly added target is checked ready to go live
                                        ms.targets.lastOrNull()?.let { if (id.isEmpty()) checkTargets[it.id] = true }
                                        busy = false
                                        subView = MultistreamSubView.ListView
                                        showBanner("Destino '$name' guardado", isError = false)
                                    } else {
                                        busy = false
                                        showBanner(r.error.ifEmpty { "No se pudo guardar el destino" }, isError = true)
                                    }
                                }
                            },
                        )
                    }

                    MultistreamSubView.EditVertical -> {
                        EditVerticalStreamForm(
                            initial = ms.vertical,
                            onBack = { subView = MultistreamSubView.ListView },
                            onSave = { server, key, bitrate, res, scene ->
                                scope.launch {
                                    busy = true
                                    val r = bridge.multistreamAction(
                                        "save_vertical",
                                        buildMap {
                                            put("server", server); put("key", key); put("bitrate", bitrate); put("res", res)
                                            if (scene != null) put("scene", scene)
                                        },
                                    )
                                    reload()
                                    busy = false
                                    if (r.ok) {
                                        if (server.isNotEmpty()) checkVertical = true
                                        subView = MultistreamSubView.ListView
                                        showBanner("Salida Vertical 9:16 guardada", isError = false)
                                    } else {
                                        showBanner(r.error.ifEmpty { "No se pudo guardar Vertical 9:16" }, isError = true)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationRowCard(
    checked: Boolean,
    active: Boolean,
    reconnecting: Boolean,
    title: String,
    subtitle: String,
    badge: String,
    busy: Boolean,
    onCheck: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onToggleSingle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ObsColors.SurfaceElevated)
            .border(
                width = if (active) 1.5.dp else 1.dp,
                color = if (active) ObsColors.LiveRed else ObsColors.SurfaceBorder,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable { onCheck(!checked) }
            .padding(start = 4.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheck,
            modifier = Modifier.size(36.dp),
        )
        Column(Modifier.weight(1f).padding(end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    color = ObsColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(5.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(ObsColors.BgCanvas)
                        .border(1.dp, ObsColors.SurfaceBorder, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(badge, color = ObsColors.TextSecondary, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
                }
                if (active) {
                    Spacer(Modifier.width(5.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(ObsColors.LiveRed)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            if (reconnecting) "RECON..." else "EN VIVO",
                            color = Color.White,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                color = ObsColors.TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onEdit, enabled = !busy, modifier = Modifier.size(34.dp)) {
            Icon(Icons.Default.Edit, contentDescription = "Editar", tint = ObsColors.Accent, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onToggleSingle, enabled = !busy, modifier = Modifier.size(34.dp)) {
            Icon(
                if (active) Icons.Default.StopCircle else Icons.Default.PlayArrow,
                contentDescription = if (active) "Detener" else "Iniciar solo este",
                tint = if (active) ObsColors.LiveRed else ObsColors.OkGreen,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditMainStreamForm(
    initial: ObsDirectSettings,
    onBack: () -> Unit,
    onSave: (ObsDirectSettings) -> Unit,
) {
    var platform by remember(initial) { mutableStateOf(initial.platform) }
    var server by remember(initial) { mutableStateOf(initial.server) }
    var key by remember(initial) { mutableStateOf(initial.key) }
    var obscureKey by remember { mutableStateOf(true) }
    var localError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", tint = ObsColors.TextPrimary)
            }
            Text("Emisión principal", color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        }

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Plataforma", color = ObsColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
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
                            localError = null
                        },
                        label = { Text(p.label, fontSize = 11.5.sp) },
                    )
                }
            }

            OutlinedTextField(
                value = server,
                onValueChange = { server = it; localError = null },
                label = { Text("Servidor RTMP / RTMPS / SRT") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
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
            if (localError != null) {
                Text(localError!!, color = ObsColors.LiveRed, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        HorizontalDivider(color = ObsColors.SurfaceBorder)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onBack) { Text("Cancelar") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val cleanServer = server.trim()
                if (cleanServer.isEmpty()) {
                    localError = "Ingresá la URL del servidor RTMP/RTMPS/SRT."
                    return@Button
                }
                onSave(initial.copy(platform = platform, server = cleanServer, key = key.trim()))
            }) {
                Text("Guardar", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditExtraTargetForm(
    existing: ObsMultistreamTarget?,
    onBack: () -> Unit,
    onDelete: (String) -> Unit,
    onSave: (id: String, name: String, server: String, key: String, bitrate: Int, vertical: Boolean) -> Unit,
) {
    var name by remember(existing) { mutableStateOf(existing?.name ?: "YouTube Live") }
    var server by remember(existing) { mutableStateOf(existing?.server ?: "rtmps://a.rtmp.youtube.com/live2") }
    var key by remember(existing) { mutableStateOf(existing?.key ?: "") }
    var bitrate by remember(existing) { mutableStateOf((existing?.bitrate ?: 4000).toFloat().coerceIn(1000f, 12000f)) }
    var vertical by remember(existing) { mutableStateOf(existing?.vertical ?: false) }
    var obscureKey by remember { mutableStateOf(true) }
    var localError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", tint = ObsColors.TextPrimary)
            }
            Text(
                if (existing == null) "Agregar destino Multistream" else "Editar destino",
                color = ObsColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                modifier = Modifier.weight(1f),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Elegí una plataforma (rellena servidor automáticamente):", color = ObsColors.TextSecondary, fontSize = 12.sp)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                kStreamPlatformPresets.filter { it.id != "srt" }.forEach { p ->
                    val picked = server.trim() == p.defaultServer || name.equals(p.label, ignoreCase = true)
                    FilterChip(
                        selected = picked,
                        onClick = {
                            name = p.label
                            server = p.defaultServer
                            localError = null
                        },
                        label = { Text(p.label, fontSize = 11.5.sp) },
                    )
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Nombre (ej. YouTube, Facebook, Twitch, Kick)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = server,
                onValueChange = { server = it; localError = null },
                label = { Text("Servidor RTMP / RTMPS") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Bitrate", color = ObsColors.TextPrimary, fontSize = 12.5.sp)
                Text("${bitrate.roundToInt()} kbps", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
            }
            Slider(
                value = bitrate.coerceIn(1000f, 12000f),
                onValueChange = { bitrate = (it / 250f).roundToInt() * 250f },
                valueRange = 1000f..12000f,
            )

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Formato Vertical 9:16", color = ObsColors.TextPrimary, modifier = Modifier.weight(1f), fontSize = 13.sp)
                Switch(checked = vertical, onCheckedChange = { vertical = it })
            }

            if (localError != null) {
                Text(localError!!, color = ObsColors.LiveRed, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        HorizontalDivider(color = ObsColors.SurfaceBorder)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (existing != null) {
                TextButton(
                    onClick = { onDelete(existing.id) },
                    colors = ButtonDefaults.textButtonColors(contentColor = ObsColors.LiveRed),
                ) {
                    Text("Eliminar", fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("Cancelar") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val cleanServer = server.trim()
                if (cleanServer.isEmpty()) {
                    localError = "Ingresá la URL del servidor RTMP/RTMPS."
                    return@Button
                }
                onSave(
                    existing?.id ?: "",
                    name.trim().ifEmpty { "Destino" },
                    cleanServer,
                    key.trim(),
                    bitrate.roundToInt(),
                    vertical,
                )
            }) {
                Text("Guardar", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditVerticalStreamForm(
    initial: ObsVerticalStreamState,
    onBack: () -> Unit,
    onSave: (server: String, key: String, bitrate: Int, res: Int, scene: String?) -> Unit,
) {
    var server by remember(initial) { mutableStateOf(initial.server) }
    var key by remember(initial) { mutableStateOf(initial.key) }
    var bitrate by remember(initial) { mutableStateOf(initial.bitrate.toFloat().coerceIn(1000f, 10000f)) }
    var res by remember(initial) { mutableStateOf(if (initial.res == 1) 1 else 0) }
    var scene by remember(initial) { mutableStateOf(initial.scene) }
    var chooseScene by remember { mutableStateOf(false) }
    var obscureKey by remember { mutableStateOf(true) }
    var localError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver", tint = ObsColors.TextPrimary)
            }
            Text("Salida Vertical 9:16", color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        }

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Preset rápido:", color = ObsColors.TextSecondary, fontSize = 12.sp)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                kStreamPlatformPresets.filter { it.id != "srt" }.forEach { p ->
                    FilterChip(
                        selected = server.trim() == p.defaultServer,
                        onClick = {
                            server = p.defaultServer
                            localError = null
                        },
                        label = { Text(p.label, fontSize = 11.5.sp) },
                    )
                }
            }

            OutlinedTextField(
                value = server,
                onValueChange = { server = it; localError = null },
                label = { Text("Servidor RTMP / RTMPS") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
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

            Box {
                OutlinedButton(onClick = { chooseScene = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(scene.ifEmpty { "Seguir Programa" }, maxLines = 1)
                }
                DropdownMenu(expanded = chooseScene, onDismissRequest = { chooseScene = false }) {
                    (listOf("") + initial.sceneChoices + initial.scene).distinct().forEach { name ->
                        DropdownMenuItem(text = { Text(name.ifEmpty { "Seguir Programa" }) }, onClick = {
                            scene = name
                            chooseScene = false
                        })
                    }
                }
            }

            Text("Resolución 9:16", color = ObsColors.TextSecondary, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = res == 0, onClick = { res = 0 }, label = { Text("720×1280") })
                FilterChip(selected = res == 1, onClick = { res = 1 }, label = { Text("1080×1920") })
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Bitrate", color = ObsColors.TextPrimary, fontSize = 12.5.sp)
                Text("${bitrate.roundToInt()} kbps", color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
            }
            Slider(
                value = bitrate.coerceIn(1000f, 10000f),
                onValueChange = { bitrate = (it / 250f).roundToInt() * 250f },
                valueRange = 1000f..10000f,
            )

            if (localError != null) {
                Text(localError!!, color = ObsColors.LiveRed, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        HorizontalDivider(color = ObsColors.SurfaceBorder)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onBack) { Text("Cancelar") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val cleanServer = server.trim()
                if (cleanServer.isEmpty()) {
                    localError = "Ingresá la URL del servidor RTMP/RTMPS."
                    return@Button
                }
                onSave(cleanServer, key.trim(), bitrate.roundToInt(), res, scene.takeIf { it != initial.scene })
            }) {
                Text("Guardar", fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * Flutter-style inline Custom Browser Docks panel (GeckoView embedded strictly inside the Studio Dock).
 * Never takes over the full screen: you keep watching & controlling Program/Scenes while interacting with the web dock!
 */
@Composable
fun InlineBrowserDocksContent(
    bridge: ObsStudioBridge,
    suspended: Boolean,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var docks by remember { mutableStateOf<List<ObsBrowserDock>>(emptyList()) }
    var selectedIdx by remember { mutableStateOf(0) }
    val startedIds = remember { mutableStateListOf<Long>() }
    var showEditDialog by remember { mutableStateOf(false) }
    var editingDock by remember { mutableStateOf<ObsBrowserDock?>(null) }
    var slotBounds by remember { mutableStateOf(IntArray(4)) } // x, y, w, h

    LaunchedEffect(Unit) {
        docks = bridge.getBrowserDocks()
    }

    val activeDock = docks.getOrNull(selectedIdx.coerceIn(0, (docks.size - 1).coerceAtLeast(0)))
    val effectiveSuspended = suspended || showEditDialog

    // Sync GeckoView position strictly inside the Compose dock slot
    LaunchedEffect(activeDock?.uuid, activeDock?.url, activeDock?.desktop, effectiveSuspended, slotBounds.contentHashCode()) {
        if (effectiveSuspended || activeDock == null) {
            startedIds.forEach { id -> bridge.setBrowserDockBounds(id, 0, 0, 0, 0, false) }
            return@LaunchedEffect
        }
        val activeId = activeDock.nativeId
        if (!startedIds.contains(activeId)) {
            startedIds.add(activeId)
            bridge.upsertBrowserDock(activeId, activeDock.url, activeDock.desktop)
        }
        startedIds.forEach { id ->
            if (id != activeId) bridge.setBrowserDockBounds(id, 0, 0, 0, 0, false)
        }
        val x = slotBounds[0]
        val y = slotBounds[1]
        val w = slotBounds[2]
        val h = slotBounds[3]
        if (w >= 48 && h >= 48) {
            bridge.setBrowserDockBounds(activeId, x, y, w, h, true)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            startedIds.forEach { id -> bridge.setBrowserDockBounds(id, 0, 0, 0, 0, false) }
        }
    }

    if (showEditDialog) {
        val init = editingDock
        var title by remember { mutableStateOf(init?.title ?: "") }
        var url by remember { mutableStateOf(init?.url ?: "https://") }
        var desktop by remember { mutableStateOf(init?.desktop ?: true) }
        AlertDialog(
            onDismissRequest = { showEditDialog = false; editingDock = null },
            containerColor = ObsColors.Surface,
            title = { Text(if (init == null) "Nuevo panel personalizado" else "Editar panel", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Título (ej. YouTube Studio / Chat)") }, singleLine = true)
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("URL") }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Modo Escritorio (recomendado)", modifier = Modifier.weight(1f), fontSize = 13.sp)
                        Switch(checked = desktop, onCheckedChange = { desktop = it })
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val t = title.trim()
                    var u = url.trim()
                    if (t.isNotEmpty() && u.isNotEmpty()) {
                        if (!u.contains("://")) u = "https://$u"
                        val next = if (init != null) {
                            docks.map { d -> if (d.uuid == init.uuid) d.copy(title = t, url = u, desktop = desktop) else d }
                        } else {
                            docks + ObsBrowserDock(uuid = "dock_${docks.size + 1}_${t.hashCode()}", title = t, url = u, desktop = desktop)
                        }
                        showEditDialog = false
                        editingDock = null
                        scope.launch {
                            bridge.saveBrowserDocks(next)
                            docks = bridge.getBrowserDocks()
                            if (init != null) {
                                bridge.upsertBrowserDock(init.nativeId, u, desktop)
                            } else {
                                selectedIdx = (docks.size - 1).coerceAtLeast(0)
                            }
                            onToast("Panel guardado")
                        }
                    }
                }) { Text("Guardar") }
            },
            dismissButton = {
                Row {
                    if (init != null) {
                        TextButton(onClick = {
                            val next = docks.filterNot { it.uuid == init.uuid }
                            showEditDialog = false
                            editingDock = null
                            scope.launch {
                                bridge.destroyBrowserDock(init.nativeId)
                                startedIds.remove(init.nativeId)
                                bridge.saveBrowserDocks(next)
                                docks = next
                                selectedIdx = 0
                            }
                        }) { Text("Borrar", color = ObsColors.LiveRed) }
                    }
                    TextButton(onClick = { showEditDialog = false; editingDock = null }) { Text("Cancelar") }
                }
            },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Compact Flutter-style dock tab bar + browser nav controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                docks.forEachIndexed { idx, dock ->
                    val sel = idx == selectedIdx
                    FilterChip(
                        selected = sel,
                        onClick = { selectedIdx = idx },
                        label = { Text(dock.title, fontSize = 11.sp, maxLines = 1) },
                    )
                }
                IconButton(
                    onClick = { editingDock = null; showEditDialog = true },
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Añadir panel", tint = ObsColors.Accent, modifier = Modifier.size(18.dp))
                }
            }
            if (activeDock != null) {
                IconButton(onClick = { bridge.navigateBrowserDock(activeDock.nativeId, 0) }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás", tint = ObsColors.TextPrimary, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = { bridge.navigateBrowserDock(activeDock.nativeId, 2) }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Recargar", tint = ObsColors.TextPrimary, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = { editingDock = activeDock; showEditDialog = true }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Editar", tint = ObsColors.Accent, modifier = Modifier.size(16.dp))
                }
            }
        }

        if (activeDock == null) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(18.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Default.Web, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(34.dp))
                    Text(
                        "Agrega paneles de YouTube Studio, Twitch, Kick o StreamElements aquí sin tapar el Programa.",
                        color = ObsColors.TextSecondary,
                        fontSize = 12.5.sp,
                    )
                    Button(onClick = { editingDock = null; showEditDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Añadir Panel Web")
                    }
                }
            }
        } else {
            // Native GeckoView slot — occupies ONLY this docked box!
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color(0xFF0E131F))
                    .onGloballyPositioned { coords ->
                        val pos = coords.positionInWindow()
                        val sz = coords.size
                        val next = intArrayOf(pos.x.roundToInt(), pos.y.roundToInt(), sz.width, sz.height)
                        if (!next.contentEquals(slotBounds)) {
                            slotBounds = next
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("Cargando ${activeDock.title}...", color = ObsColors.TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

/**
 * Corner Logo / Bug (Mosca 1..4) configuration dialog with slot switcher and explicit Show-in-Program toggle.
 */
@Composable
fun BugConfigDialog(
    allSlots: List<ObsBugSlot>,
    initialIndex: Int,
    videoSources: List<ObsVideoSourceRef>,
    bridge: ObsStudioBridge,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val slots = if (allSlots.size >= 4) allSlots else (0..3).map { idx -> allSlots.firstOrNull { it.index == idx } ?: ObsBugSlot(index = idx) }
    var currentIndex by remember { mutableStateOf(initialIndex.coerceIn(0, 3)) }
    val slot = slots[currentIndex]

    var x by remember(currentIndex, slot.x) { mutableStateOf(slot.x.toFloat()) }
    var y by remember(currentIndex, slot.y) { mutableStateOf(slot.y.toFloat()) }
    var w by remember(currentIndex, slot.width) { mutableStateOf(slot.width.toFloat()) }
    var h by remember(currentIndex, slot.height) { mutableStateOf(slot.height.toFloat()) }
    var visible by remember(currentIndex, slot.visible, slot.assigned) { mutableStateOf(if (slot.assigned) slot.visible else true) }
    var filePath by remember(currentIndex, slot.filePath) { mutableStateOf(slot.filePath) }
    var isVideo by remember(currentIndex, slot.isVideo) { mutableStateOf(slot.isVideo) }
    var sourceUuid by remember(currentIndex, slot.uuid) { mutableStateOf(slot.uuid) }
    var sourceName by remember(currentIndex, slot.sourceName) { mutableStateOf(slot.sourceName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsColors.Surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Logotipos en esquina (Moscas)", fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    slots.forEach { s ->
                        FilterChip(
                            selected = s.index == currentIndex,
                            onClick = { currentIndex = s.index },
                            label = {
                                Text(
                                    "M${s.index + 1}" + if (s.visible) " ●" else "",
                                    color = if (s.visible) ObsColors.OkGreen else ObsColors.TextPrimary,
                                    fontSize = 11.5.sp,
                                )
                            },
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (visible) ObsColors.OkGreen.copy(alpha = 0.2f) else ObsColors.SurfaceElevated)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (visible) "Visible en Programa" else "Oculta en Programa",
                        color = if (visible) ObsColors.OkGreen else ObsColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = visible, onCheckedChange = { visible = it })
                }

                Button(
                    onClick = {
                        scope.launch {
                            val picked = bridge.pickBugMedia()
                            if (picked != null) {
                                filePath = picked.path
                                isVideo = picked.isVideo
                                sourceUuid = ""
                                sourceName = ""
                                visible = true
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Elegir imagen o video (PNG/GIF/MP4)", fontSize = 12.5.sp)
                }

                if (filePath.isNotEmpty()) {
                    Text("Archivo: ${filePath.substringAfterLast('/')}", color = ObsColors.OkGreen, fontSize = 11.5.sp)
                } else if (sourceName.isNotEmpty()) {
                    Text("Fuente OBS: $sourceName", color = ObsColors.Accent, fontSize = 11.5.sp)
                }

                if (videoSources.isNotEmpty()) {
                    Text("O elegir fuente existente:", color = ObsColors.TextSecondary, fontSize = 11.5.sp)
                    videoSources.take(6).forEach { vs ->
                        FilterChip(
                            selected = sourceUuid == vs.uuid && filePath.isEmpty(),
                            onClick = {
                                sourceUuid = vs.uuid
                                sourceName = vs.name
                                filePath = ""
                                visible = true
                            },
                            label = { Text(vs.name, fontSize = 11.5.sp) },
                        )
                    }
                }

                Text("Esquinas rápidas", color = ObsColors.TextSecondary, fontSize = 11.5.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = x < 30 && y < 30, onClick = { x = 10f; y = 12f }, label = { Text("Sup Izq", fontSize = 11.sp) })
                    FilterChip(selected = x > 60 && y < 30, onClick = { x = 86f; y = 12f }, label = { Text("Sup Der", fontSize = 11.sp) })
                    FilterChip(selected = x < 30 && y > 60, onClick = { x = 10f; y = 86f }, label = { Text("Inf Izq", fontSize = 11.sp) })
                    FilterChip(selected = x > 60 && y > 60, onClick = { x = 86f; y = 86f }, label = { Text("Inf Der", fontSize = 11.sp) })
                }

                Text("Posición X: ${x.roundToInt()}%  ·  Y: ${y.roundToInt()}%", fontSize = 12.sp)
                Slider(value = x, onValueChange = { x = it }, valueRange = 0f..100f)
                Slider(value = y, onValueChange = { y = it }, valueRange = 0f..100f)

                Text("Tamaño Ancho: ${w.roundToInt()}%  ·  Alto: ${h.roundToInt()}%", fontSize = 12.sp)
                Slider(value = w, onValueChange = { w = it }, valueRange = 4f..100f)
                Slider(value = h, onValueChange = { h = it }, valueRange = 4f..100f)
            }
        },
        confirmButton = {
            Button(onClick = {
                scope.launch {
                    val params = mutableMapOf<String, Any?>(
                        "index" to slot.index,
                        "x" to x.roundToInt(),
                        "y" to y.roundToInt(),
                        "width" to w.roundToInt(),
                        "height" to h.roundToInt(),
                        "visible" to visible,
                    )
                    if (filePath.isNotEmpty()) {
                        params["filePath"] = filePath
                        params["isVideo"] = isVideo
                    } else if (sourceUuid.isNotEmpty() || sourceName.isNotEmpty()) {
                        params["uuid"] = sourceUuid
                        params["sourceName"] = sourceName
                    }
                    val res = bridge.executeAction("configure_bug", params)
                    onSaved(if (res.ok) "Mosca ${slot.index + 1} guardada" else res.error.ifEmpty { "No se pudo aplicar la Mosca" })
                }
            }) { Text("Guardar") }
        },
        dismissButton = {
            Row {
                if (slot.assigned) {
                    TextButton(onClick = {
                        scope.launch {
                            bridge.executeAction("configure_bug", mapOf("index" to slot.index, "clear" to true))
                            onSaved("Mosca ${slot.index + 1} limpiada")
                        }
                    }) { Text("Limpiar", color = ObsColors.LiveRed) }
                }
                TextButton(onClick = onDismiss) { Text("Cancelar") }
            }
        },
    )
}
