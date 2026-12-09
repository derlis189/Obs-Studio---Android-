// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Dynamic KMP Compose inspector for any OBS source or filter (obs_properties_t).
 */
@Composable
fun PropertyInspectorDialog(
    bridge: ObsStudioBridge,
    sourceName: String,
    filterName: String = "",
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var properties by remember { mutableStateOf<List<ObsProperty>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(sourceName, filterName) {
        loading = true
        properties = bridge.getProperties(sourceName, filterName)
        loading = false
    }

    fun applySingle(propName: String, value: Any?) {
        scope.launch {
            val updated = bridge.updateProperties(sourceName, mapOf(propName to value), filterName)
            if (updated != null) properties = updated
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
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
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(18.dp),
                color = ObsColors.Surface,
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(ObsColors.SurfaceElevated)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (filterName.isEmpty()) Icons.Default.Tune else Icons.Default.AutoFixHigh,
                            contentDescription = null,
                            tint = ObsColors.Accent,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (filterName.isEmpty()) sourceName else filterName,
                                color = ObsColors.TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                maxLines = 1,
                            )
                            Text(
                                text = if (filterName.isEmpty()) "Propiedades de fuente" else "Filtro en $sourceName",
                                color = ObsColors.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = ObsColors.TextSecondary)
                        }
                    }

                    if (loading) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = ObsColors.Accent)
                        }
                    } else if (properties.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text("Esta fuente no expone propiedades editables.", color = ObsColors.TextSecondary)
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(properties, key = { it.name }) { prop ->
                                PropertyRow(
                                    prop = prop,
                                    bridge = bridge,
                                    onUpdate = { v -> applySingle(prop.name, v) },
                                    onButtonClick = {
                                        scope.launch {
                                            val updated = bridge.clickPropertyButton(sourceName, prop.name, filterName)
                                            if (updated != null) properties = updated
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PropertyRow(
    prop: ObsProperty,
    bridge: ObsStudioBridge,
    onUpdate: (Any?) -> Unit,
    onButtonClick: () -> Unit,
) {
    when (prop.type) {
        "bool" -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .clickable(enabled = prop.enabled) { onUpdate(!prop.boolValue) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = prop.label,
                    color = ObsColors.TextPrimary,
                    fontSize = 13.5.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = prop.boolValue,
                    enabled = prop.enabled,
                    onCheckedChange = { onUpdate(it) },
                )
            }
        }

        "int" -> {
            var localVal by remember(prop.name, prop.intValue) { mutableStateOf(prop.intValue.toFloat()) }
            val minF = prop.min.toFloat()
            val maxF = if (prop.max > prop.min) prop.max.toFloat() else minF + 100f
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .padding(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(prop.label, color = ObsColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(
                        text = "${localVal.roundToInt()}${prop.suffix}",
                        color = ObsColors.Accent,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                }
                Slider(
                    value = localVal.coerceIn(minF, maxF),
                    onValueChange = { localVal = it },
                    onValueChangeFinished = { onUpdate(localVal.roundToInt().toLong()) },
                    valueRange = minF..maxF,
                    enabled = prop.enabled,
                )
            }
        }

        "float" -> {
            var localVal by remember(prop.name, prop.doubleValue) { mutableStateOf(prop.doubleValue.toFloat()) }
            val minF = prop.min.toFloat()
            val maxF = if (prop.max > prop.min) prop.max.toFloat() else minF + 1f
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .padding(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(prop.label, color = ObsColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    val formatted = ((localVal * 100f).roundToInt() / 100f).toString()
                    Text(
                        text = "$formatted${prop.suffix}",
                        color = ObsColors.Accent,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                }
                Slider(
                    value = localVal.coerceIn(minF, maxF),
                    onValueChange = { localVal = it },
                    onValueChangeFinished = { onUpdate(localVal.toDouble()) },
                    valueRange = minF..maxF,
                    enabled = prop.enabled,
                )
            }
        }

        "list" -> {
            var expanded by remember { mutableStateOf(false) }
            val currentLabel = prop.options.firstOrNull { opt ->
                when (prop.format) {
                    "int" -> opt.intValue == prop.intValue
                    "float" -> opt.doubleValue == prop.doubleValue
                    "bool" -> opt.boolValue == prop.boolValue
                    else -> opt.stringValue == prop.stringValue
                }
            }?.label ?: prop.stringValue.ifEmpty { "Seleccionar..." }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .padding(12.dp),
            ) {
                Text(prop.label, color = ObsColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ObsColors.BgCanvas)
                            .border(1.dp, ObsColors.SurfaceBorder, RoundedCornerShape(10.dp))
                            .clickable(enabled = prop.enabled) { expanded = true }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = currentLabel,
                            color = ObsColors.TextPrimary,
                            fontSize = 13.5.sp,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = ObsColors.Accent)
                    }
                    DropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.background(ObsColors.SurfaceElevated),
                    ) {
                        prop.options.forEach { opt ->
                            DropdownMenuItem(
                                text = { Text(opt.label, color = ObsColors.TextPrimary, fontSize = 13.sp) },
                                onClick = {
                                    expanded = false
                                    val v: Any? = when (prop.format) {
                                        "int" -> opt.intValue ?: 0L
                                        "float" -> opt.doubleValue ?: 0.0
                                        "bool" -> opt.boolValue ?: false
                                        else -> opt.stringValue ?: ""
                                    }
                                    onUpdate(v)
                                },
                            )
                        }
                    }
                }
            }
        }

        "path" -> {
            val scope = rememberCoroutineScope()
            var draft by remember(prop.name, prop.stringValue) { mutableStateOf(prop.stringValue) }
            var picking by remember { mutableStateOf(false) }

            val vtuberExtensions = mapOf(
                "plugin_path" to listOf("so"),
                "live2d_file" to listOf("zip"),
                "vrm_file" to listOf("vrm", "glb"),
                "vrma_file" to listOf("vrma", "glb"),
                "inochi_file" to listOf("inp", "inx"),
                "veadomini_file" to listOf("veadomini", "zip"),
                "png_idle" to listOf("png", "webp", "gif"),
                "png_talk" to listOf("png", "webp", "gif"),
                "png_blink" to listOf("png", "webp", "gif"),
                "png_blink_talk" to listOf("png", "webp", "gif"),
            )
            val extensions = vtuberExtensions[prop.name].orEmpty()
            val lbl = prop.label.lowercase()
            val nm = prop.name.lowercase()
            val mimeTypes = when {
                extensions.isNotEmpty() -> emptyList()
                lbl.contains("lut") || lbl.contains(".cube") || nm.contains("lut") -> emptyList()
                lbl.contains("video") || lbl.contains("mp4") || nm == "local_file" -> listOf("video/*")
                lbl.contains("imagen") || lbl.contains("image") || lbl.contains("foto") ||
                    lbl.contains("logo") || nm == "file" || nm.contains("image") || nm.contains("mask") ->
                    listOf("image/*")
                nm == "input" || lbl.contains("multimedia") || lbl.contains("media") ->
                    listOf("video/*", "audio/*", "image/*")
                else -> emptyList()
            }
            val currentBasename = draft.substringAfterLast('/').substringAfterLast('\\')

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(prop.label, color = ObsColors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Button(
                        onClick = {
                            if (picking) return@Button
                            scope.launch {
                                picking = true
                                val pickedPath = bridge.pickFile(mimeTypes = mimeTypes, extensions = extensions)
                                picking = false
                                if (!pickedPath.isNullOrEmpty()) {
                                    draft = pickedPath
                                    onUpdate(pickedPath)
                                }
                            }
                        },
                        enabled = prop.enabled && !picking,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ObsColors.Accent,
                            contentColor = androidx.compose.ui.graphics.Color(0xFF050B16),
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        if (picking) {
                            CircularProgressIndicator(strokeWidth = 2.dp, color = androidx.compose.ui.graphics.Color(0xFF050B16), modifier = Modifier.size(14.dp))
                        } else {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (picking) "Cargando..." else "Elegir archivo", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                if (currentBasename.isNotEmpty()) {
                    Text(
                        text = "Archivo actual: $currentBasename",
                        color = ObsColors.OkGreen,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        enabled = prop.enabled,
                        placeholder = { Text("Tocá 'Elegir archivo' o pegá una ruta", fontSize = 12.sp) },
                    )
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = { onUpdate(draft.trim()) },
                        enabled = prop.enabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("OK", fontSize = 12.5.sp)
                    }
                }
            }
        }

        "text" -> {
            var draft by remember(prop.name, prop.stringValue) { mutableStateOf(prop.stringValue) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsColors.SurfaceElevated)
                    .padding(12.dp),
            ) {
                Text(prop.label, color = ObsColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        singleLine = !prop.multiline,
                        maxLines = if (prop.multiline) 4 else 1,
                        enabled = prop.enabled,
                        visualTransformation = if (prop.password) PasswordVisualTransformation() else VisualTransformation.None,
                    )
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = { onUpdate(draft) },
                        enabled = prop.enabled,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("OK", fontSize = 12.5.sp)
                    }
                }
            }
        }

        "button" -> {
            FilledTonalButton(
                onClick = onButtonClick,
                enabled = prop.enabled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Default.TouchApp, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(prop.label, fontSize = 13.5.sp)
            }
        }

        "info" -> {
            Text(
                text = prop.label,
                color = ObsColors.TextSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(ObsColors.BgCanvas.copy(alpha = 0.6f))
                    .padding(10.dp),
            )
        }
    }
}

/**
 * Per-source Filters Manager dialog with cleanly separated Video and Audio filter tabs.
 */
@Composable
fun SourceFiltersDialog(
    bridge: ObsStudioBridge,
    sourceName: String,
    filterCatalog: List<ObsTypeEntry>,
    defaultAudioTab: Boolean = false,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var filters by remember { mutableStateOf<List<ObsFilterItem>>(emptyList()) }
    var editingFilter by remember { mutableStateOf<String?>(null) }
    var showAddPicker by remember { mutableStateOf(false) }
    var canPaste by remember { mutableStateOf(false) }
    var feedback by remember(sourceName) { mutableStateOf<String?>(null) }
    var audioTab by remember(defaultAudioTab) { mutableStateOf(defaultAudioTab) }

    suspend fun reload() {
        filters = bridge.getFilters(sourceName)
    }

    fun filterCommand(action: String, filterName: String = "") {
        scope.launch {
            val result = bridge.filterAction(
                action, mapOf("source" to sourceName, "filter" to filterName),
            )
            feedback = when {
                !result.ok -> result.error.ifEmpty { "No se pudo aplicar el cambio" }
                action == "copy_filter" -> "Filtro copiado"
                else -> null
            }
            if (result.ok && action == "copy_filter") canPaste = true
            if (result.ok && action != "copy_filter") reload()
        }
    }

    LaunchedEffect(sourceName) {
        reload()
        canPaste = bridge.filterAction("filter_clipboard_status").ok
    }

    val videoFilters = remember(filters) { filters.filter { it.video || !it.audio } }
    val audioFilters = remember(filters) { filters.filter { it.audio && !it.video } }
    val visibleFilters = if (audioTab) audioFilters else videoFilters

    val videoCatalog = remember(filterCatalog) { filterCatalog.filter { it.video || !it.audio } }
    val audioCatalog = remember(filterCatalog) { filterCatalog.filter { it.audio && !it.video } }
    val activeCatalog = if (audioTab) audioCatalog else videoCatalog

    if (editingFilter != null) {
        PropertyInspectorDialog(
            bridge = bridge,
            sourceName = sourceName,
            filterName = editingFilter!!,
            onDismiss = { editingFilter = null },
        )
    }

    if (showAddPicker) {
        AlertDialog(
            onDismissRequest = { showAddPicker = false },
            containerColor = ObsColors.Surface,
            title = {
                Text(
                    if (audioTab) "Añadir filtro de Audio a $sourceName" else "Añadir filtro de Video a $sourceName",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(activeCatalog, key = { it.id }) { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    showAddPicker = false
                                    scope.launch {
                                        bridge.filterAction(
                                            "add_filter",
                                            mapOf("source" to sourceName, "typeId" to entry.id),
                                        )
                                        reload()
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (audioTab) Icons.Default.GraphicEq else Icons.Default.AutoFixHigh,
                                contentDescription = null,
                                tint = if (audioTab) ObsColors.OkGreen else ObsColors.Accent,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(entry.name, color = ObsColors.TextPrimary, fontSize = 13.5.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAddPicker = false }) { Text("Cancelar") }
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f).fillMaxHeight(0.80f),
            shape = RoundedCornerShape(18.dp),
            color = ObsColors.Surface,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ObsColors.SurfaceElevated)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (audioTab) Icons.Default.GraphicEq else Icons.Default.AutoFixHigh,
                        contentDescription = null,
                        tint = if (audioTab) ObsColors.OkGreen else ObsColors.Accent,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Filtros: $sourceName",
                        color = ObsColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    IconButton(enabled = canPaste, onClick = { filterCommand("paste_filter") }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = "Pegar filtro")
                    }
                    FilledTonalButton(onClick = { showAddPicker = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Añadir", fontSize = 12.sp)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = ObsColors.TextSecondary)
                    }
                }

                // Video vs Audio filter tabs
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !audioTab,
                        onClick = { audioTab = false },
                        leadingIcon = { Icon(Icons.Default.Videocam, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("Filtros de Video (${videoFilters.size})", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = audioTab,
                        onClick = { audioTab = true },
                        leadingIcon = { Icon(Icons.Default.GraphicEq, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("Filtros de Audio (${audioFilters.size})", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f),
                    )
                }

                feedback?.let {
                    Text(it, color = ObsColors.TextSecondary, modifier = Modifier.padding(horizontal = 12.dp))
                }
                if (visibleFilters.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                        Text(
                            if (audioTab) "Sin filtros de audio en esta fuente. Pulsa Añadir para agregar Compresor, Puerta anti-ruido, Ganancia, etc."
                            else "Sin filtros de video en esta fuente. Pulsa Añadir para agregar Bordes, Máscara, Color, Fondo, etc.",
                            color = ObsColors.TextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(visibleFilters, key = { it.name }) { flt ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(ObsColors.SurfaceElevated)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Switch(
                                    checked = flt.enabled,
                                    onCheckedChange = { en ->
                                        scope.launch {
                                            bridge.filterAction(
                                                "toggle_filter",
                                                mapOf("source" to sourceName, "filter" to flt.name, "enabled" to en),
                                            )
                                            reload()
                                        }
                                    },
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    flt.name,
                                    color = ObsColors.TextPrimary,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { editingFilter = flt.name }) {
                                    Icon(Icons.Default.Tune, contentDescription = "Ajustar", tint = ObsColors.Accent)
                                }
                                Box {
                                    var expanded by remember { mutableStateOf(false) }
                                    IconButton(onClick = { expanded = true }) {
                                        Icon(Icons.Default.MoreVert, contentDescription = "Acciones del filtro")
                                    }
                                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                        listOf(
                                            "move_filter_up" to "Subir",
                                            "move_filter_down" to "Bajar",
                                            "copy_filter" to "Copiar",
                                            "duplicate_filter" to "Duplicar",
                                            "reset_filter" to "Restablecer valores",
                                            "remove_filter" to "Eliminar",
                                        ).forEach { (action, label) ->
                                            DropdownMenuItem(
                                                text = { Text(label) },
                                                onClick = {
                                                    expanded = false
                                                    filterCommand(action, flt.name)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
