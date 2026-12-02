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
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class GfxSubTab(val label: String) {
    LowerThird("Lower"),
    Bible("Biblia"),
    Timer("Reloj"),
    Scoreboard("Marcador"),
    Titles("Ticker"),
}

/**
 * Full KMP Compose Live Graphics Control Center (Lower Third, Bible, Timer, Scoreboard, Ticker/Titles).
 * Embeddable directly inside the Studio Dock tab or inside a dialog.
 */
@Composable
fun LiveGraphicsDockContent(
    bridge: ObsStudioBridge,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var gfx by remember { mutableStateOf(LiveGraphicsState()) }
    var subTab by remember { mutableStateOf(GfxSubTab.LowerThird) }
    var books by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(Unit) {
        gfx = bridge.getGraphicsState()
        books = bridge.getBibleBooks()
        while (true) {
            delay(1000)
            if (gfx.timer.running || gfx.scoreboard.clockRunning) {
                gfx = bridge.getGraphicsState()
            }
        }
    }

    fun send(action: String, params: Map<String, Any?> = emptyMap()) {
        scope.launch {
            gfx = bridge.executeGraphicsAction(action, params)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Sub-tab pill bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GfxSubTab.entries.forEach { t ->
                val sel = t == subTab
                FilterChip(
                    selected = sel,
                    onClick = {
                        subTab = t
                        scope.launch { gfx = bridge.getGraphicsState() }
                    },
                    label = { Text(t.label, fontSize = 11.5.sp) },
                )
            }
        }
        HorizontalDivider(color = ObsColors.SurfaceBorder)

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (subTab) {
                GfxSubTab.LowerThird -> LowerThirdControls(gfx.lowerThird, ::send, onToast)
                GfxSubTab.Bible -> BibleControls(gfx.bible, books, bridge, ::send)
                GfxSubTab.Timer -> TimerControls(gfx.timer, ::send)
                GfxSubTab.Scoreboard -> ScoreboardControls(gfx.scoreboard, ::send)
                GfxSubTab.Titles -> AdvancedTitlesControls(gfx.advancedTitle, ::send)
            }
        }
    }
}

@Composable
private fun LowerThirdControls(
    lt: LowerThirdState,
    send: (String, Map<String, Any?>) -> Unit,
    onToast: (String) -> Unit,
) {
    var badge by remember(lt.badge) { mutableStateOf(lt.badge) }
    var title by remember(lt.title) { mutableStateOf(lt.title) }
    var subtitle by remember(lt.subtitle) { mutableStateOf(lt.subtitle) }
    val styles = listOf("Moderna", "Tarjeta", "Minimal", "Noticiero", "Centrado")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (lt.visible) ObsColors.OkGreen.copy(alpha = 0.2f) else ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (lt.visible) "Lower Third AL AIRE" else "Lower Third Oculto",
                color = if (lt.visible) ObsColors.OkGreen else ObsColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = lt.visible, onCheckedChange = { send("lt_toggle", emptyMap()) })
        }

        OutlinedTextField(
            value = badge,
            onValueChange = { badge = it },
            label = { Text("Etiqueta (ej. EN VIVO / PASTOR)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text("Título principal") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = subtitle,
            onValueChange = { subtitle = it },
            label = { Text("Subtítulo / Cargo") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            styles.forEachIndexed { idx, name ->
                FilterChip(
                    selected = lt.style == idx,
                    onClick = { send("lt_update", mapOf("style" to idx)) },
                    label = { Text(name, fontSize = 11.sp) },
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    send("lt_update", mapOf("badge" to badge, "title" to title, "subtitle" to subtitle, "visible" to true))
                    onToast("Lower Third actualizado")
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("Aplicar y Mostrar", fontSize = 12.5.sp)
            }
            FilledTonalButton(
                onClick = {
                    send("lt_update", mapOf("badge" to badge, "title" to title, "subtitle" to subtitle))
                    send("lt_save_preset", emptyMap())
                    onToast("Preset guardado")
                },
            ) {
                Icon(Icons.Default.BookmarkAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Guardar", fontSize = 12.sp)
            }
        }

        if (lt.presets.isNotEmpty()) {
            Text("Presets guardados", color = ObsColors.TextSecondary, fontSize = 11.5.sp)
            lt.presets.forEachIndexed { idx, p ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsColors.SurfaceElevated)
                        .clickable { send("lt_apply_preset", mapOf("index" to idx)) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title.ifEmpty { "(Sin título)" }, color = ObsColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        if (p.subtitle.isNotEmpty()) Text(p.subtitle, color = ObsColors.TextSecondary, fontSize = 11.sp)
                    }
                    IconButton(onClick = { send("lt_delete_preset", mapOf("index" to idx)) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Borrar", tint = ObsColors.LiveRed, modifier = Modifier.size(17.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun BibleControls(
    bb: BibleState,
    books: List<String>,
    bridge: ObsStudioBridge,
    send: (String, Map<String, Any?>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<BibleSearchResult>>(emptyList()) }
    var bookMenuOpen by remember { mutableStateOf(false) }
    val styles = listOf("Iglesia Pro", "Elegante", "Claro", "Banner", "Minimal")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // On-Air toggle + current verse preview
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (bb.visible) ObsColors.OkGreen.copy(alpha = 0.2f) else ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    bb.ref.ifEmpty { "Biblia" },
                    color = if (bb.visible) ObsColors.OkGreen else ObsColors.Accent,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp,
                )
                if (bb.text.isNotEmpty()) {
                    Text(bb.text, color = ObsColors.TextPrimary, fontSize = 11.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            Switch(checked = bb.visible, onCheckedChange = { send("bb_toggle", emptyMap()) })
        }

        // Prev / Next verse quick controls
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = { send("bb_step", mapOf("delta" to -1)) },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Default.ChevronLeft, contentDescription = null)
                Text("Anterior", fontSize = 12.sp)
            }
            Button(
                onClick = { send("bb_step", mapOf("delta" to 1)) },
                modifier = Modifier.weight(1f),
            ) {
                Text("Siguiente", fontSize = 12.sp)
                Icon(Icons.Default.ChevronRight, contentDescription = null)
            }
        }

        // Book selector + Chapter/Verse steppers
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1.4f)) {
                val bookName = books.getOrNull(bb.book) ?: "Libro ${bb.book + 1}"
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsColors.SurfaceElevated)
                        .clickable { bookMenuOpen = true }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(bookName, color = ObsColors.TextPrimary, fontSize = 13.sp, maxLines = 1, modifier = Modifier.weight(1f))
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = ObsColors.Accent)
                }
                DropdownMenu(
                    expanded = bookMenuOpen,
                    onDismissRequest = { bookMenuOpen = false },
                    modifier = Modifier.heightIn(max = 320.dp).background(ObsColors.SurfaceElevated),
                ) {
                    books.forEachIndexed { idx, name ->
                        DropdownMenuItem(
                            text = { Text(name, color = ObsColors.TextPrimary, fontSize = 13.sp) },
                            onClick = {
                                bookMenuOpen = false
                                send("bb_set", mapOf("book" to idx, "chapter" to 1, "verse" to 1, "verseEnd" to 1))
                            },
                        )
                    }
                }
            }
            CompactStepper("Cap", bb.chapter, 1, bb.chapters.coerceAtLeast(1)) { c ->
                send("bb_set", mapOf("book" to bb.book, "chapter" to c, "verse" to 1, "verseEnd" to 1))
            }
            CompactStepper("Ver", bb.verse, 1, bb.verses.coerceAtLeast(1)) { v ->
                send("bb_set", mapOf("book" to bb.book, "chapter" to bb.chapter, "verse" to v, "verseEnd" to v))
            }
        }

        // Search bar
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Buscar cita o palabra (ej. Juan 3:16, amor)", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        searchResults = if (query.isBlank()) emptyList() else bridge.searchBible(query.trim())
                    }
                },
            ) {
                Icon(Icons.Default.Search, contentDescription = "Buscar", modifier = Modifier.size(18.dp))
            }
        }

        if (searchResults.isNotEmpty()) {
            searchResults.take(8).forEach { r ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(ObsColors.SurfaceElevated)
                        .clickable {
                            send("bb_set", mapOf("book" to r.book, "chapter" to r.chapter, "verse" to r.verse, "verseEnd" to r.verse, "visible" to true))
                            searchResults = emptyList()
                        }
                        .padding(8.dp),
                ) {
                    Text(r.ref, color = ObsColors.Accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Text(r.text, color = ObsColors.TextPrimary, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        // Style chips
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            styles.forEachIndexed { idx, name ->
                FilterChip(
                    selected = bb.style == idx,
                    onClick = { send("bb_style", mapOf("style" to idx)) },
                    label = { Text(name, fontSize = 11.sp) },
                )
            }
        }
    }
}

@Composable
private fun CompactStepper(label: String, value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(ObsColors.SurfaceElevated)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { if (value > min) onChange(value - 1) }, modifier = Modifier.size(26.dp)) {
            Icon(Icons.Default.Remove, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(15.dp))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = ObsColors.TextSecondary, fontSize = 9.sp)
            Text("$value", color = ObsColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
        }
        IconButton(onClick = { if (value < max) onChange(value + 1) }, modifier = Modifier.size(26.dp)) {
            Icon(Icons.Default.Add, contentDescription = null, tint = ObsColors.Accent, modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
private fun TimerControls(
    tm: TimerState,
    send: (String, Map<String, Any?>) -> Unit,
) {
    var label by remember(tm.label) { mutableStateOf(tm.label) }
    val presets = listOf(180 to "3m", 300 to "5m", 600 to "10m", 900 to "15m", 1800 to "30m")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ObsColors.SurfaceElevated)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(tm.currentText, color = ObsColors.Accent, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    if (tm.mode == "countdown") "Cuenta regresiva" else "Cronómetro",
                    color = ObsColors.TextSecondary,
                    fontSize = 11.5.sp,
                )
            }
            Switch(checked = tm.visible, onCheckedChange = { send("tm_update", mapOf("visible" to it)) })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { send("tm_control", mapOf("op" to "toggle")) },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (tm.running) ObsColors.RecAmber else ObsColors.OkGreen,
                    contentColor = Color(0xFF06100A),
                ),
            ) {
                Icon(if (tm.running) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (tm.running) "Pausar" else "Iniciar", fontWeight = FontWeight.Bold)
            }
            FilledTonalButton(onClick = { send("tm_control", mapOf("op" to "reset")) }) {
                Icon(Icons.Default.RestartAlt, contentDescription = "Reiniciar")
            }
            FilledTonalButton(onClick = { send("tm_control", mapOf("op" to "add_sec", "seconds" to 60)) }) {
                Text("+1m", fontSize = 12.sp)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = tm.mode == "countdown",
                onClick = { send("tm_update", mapOf("mode" to "countdown")) },
                label = { Text("Cuenta atrás", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = tm.mode == "stopwatch",
                onClick = { send("tm_update", mapOf("mode" to "stopwatch")) },
                label = { Text("Cronómetro", fontSize = 11.5.sp) },
            )
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            presets.forEach { (sec, txt) ->
                FilterChip(
                    selected = tm.durationSec == sec,
                    onClick = { send("tm_update", mapOf("durationSec" to sec)) },
                    label = { Text(txt, fontSize = 11.5.sp) },
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text("Etiqueta (ej. Comenzamos en)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(onClick = { send("tm_update", mapOf("label" to label)) }) { Text("OK") }
        }
    }
}

@Composable
private fun ScoreboardControls(
    sb: ScoreboardState,
    send: (String, Map<String, Any?>) -> Unit,
) {
    var homeName by remember(sb.homeName) { mutableStateOf(sb.homeName) }
    var awayName by remember(sb.awayName) { mutableStateOf(sb.awayName) }
    var period by remember(sb.period) { mutableStateOf(sb.period) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${sb.homeName} ${sb.homeScore} - ${sb.awayScore} ${sb.awayName}  (${sb.clockText})",
                color = ObsColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = sb.visible, onCheckedChange = { send("sb_update", mapOf("visible" to it)) })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScoreTeamCard(sb.homeName, sb.homeScore, Modifier.weight(1f)) { d ->
                send("sb_score", mapOf("side" to "home", "delta" to d))
            }
            ScoreTeamCard(sb.awayName, sb.awayScore, Modifier.weight(1f)) { d ->
                send("sb_score", mapOf("side" to "away", "delta" to d))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { send("sb_clock", mapOf("op" to "toggle")) },
                modifier = Modifier.weight(1f),
            ) {
                Text(if (sb.clockRunning) "Pausar Reloj" else "Iniciar Reloj", fontSize = 12.sp)
            }
            FilledTonalButton(onClick = { send("sb_clock", mapOf("op" to "reset")) }) {
                Text("00:00", fontSize = 12.sp)
            }
            FilledTonalButton(onClick = { send("sb_reset", emptyMap()) }) {
                Text("Reset", fontSize = 12.sp)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(value = homeName, onValueChange = { homeName = it }, label = { Text("Local") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = awayName, onValueChange = { awayName = it }, label = { Text("Visita") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = period, onValueChange = { period = it }, label = { Text("Per.") }, singleLine = true, modifier = Modifier.width(72.dp))
        }
        Button(
            onClick = { send("sb_update", mapOf("homeName" to homeName, "awayName" to awayName, "period" to period)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Actualizar nombres / periodo", fontSize = 12.5.sp)
        }
    }
}

@Composable
private fun ScoreTeamCard(name: String, score: Int, modifier: Modifier, onDelta: (Int) -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(ObsColors.SurfaceElevated)
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(name, color = ObsColors.TextSecondary, fontSize = 11.5.sp, maxLines = 1)
        Text("$score", color = ObsColors.Accent, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { onDelta(-1) }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("-1") }
            Button(onClick = { onDelta(1) }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("+1") }
        }
    }
}

@Composable
private fun AdvancedTitlesControls(
    at: AdvancedTitleState,
    send: (String, Map<String, Any?>) -> Unit,
) {
    var title by remember(at.title) { mutableStateOf(at.title) }
    var subtitle by remember(at.subtitle) { mutableStateOf(at.subtitle) }
    var ticker by remember(at.ticker) { mutableStateOf(at.ticker) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (at.onAir) ObsColors.OkGreen.copy(alpha = 0.2f) else ObsColors.SurfaceElevated)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (at.onAir) "Título / Ticker AL AIRE" else "Título / Ticker Oculto",
                color = if (at.onAir) ObsColors.OkGreen else ObsColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = at.onAir, onCheckedChange = { send("at_trigger", mapOf("onAir" to it)) })
        }

        OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Título") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = subtitle, onValueChange = { subtitle = it }, label = { Text("Subtítulo") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = ticker, onValueChange = { ticker = it }, label = { Text("Cinta / Ticker deslizante") }, maxLines = 2, modifier = Modifier.fillMaxWidth())
        Button(
            onClick = {
                send("at_update", mapOf("title" to title, "subtitle" to subtitle, "ticker" to ticker))
                send("at_trigger", mapOf("onAir" to true))
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Aplicar y Lanzar al Aire", fontSize = 12.5.sp)
        }
    }
}
