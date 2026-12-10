// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
private fun StudioEditorDialog(title: String, busy: Boolean = false, onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = MaterialTheme.shapes.large, color = ObsColors.Surface, contentColor = ObsColors.TextPrimary,
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(.95f)) {
            Column(Modifier.heightIn(max = 500.dp).imePadding().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Listo") }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), content = content)
            }
        }
    }
}

@Composable
fun SceneCollectionsDialog(bridge: ObsStudioBridge, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf("") }
    var collections by remember { mutableStateOf(emptyList<ObsSceneCollection>()) }
    var templates by remember { mutableStateOf(emptyList<ObsSceneTemplate>()) }
    var template by remember { mutableStateOf<ObsSceneTemplate?>(null) }
    var showTemplates by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var renaming by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    suspend fun reload() {
        val data = bridge.getCollections()
        current = data.current
        collections = data.collections
        templates = data.templates
    }
    LaunchedEffect(Unit) {
        try { reload() } catch (_: Throwable) { error = "No se pudieron leer las colecciones." }
    }
    fun run(action: String, params: Map<String, Any?>) {
        if (busy) return
        busy = true; error = ""
        scope.launch {
            try {
                val result = bridge.sceneSourceAction(action, params)
                if (result.ok) {
                    reload()
                    name = ""
                    renaming = null
                    template = null
                }
                else error = result.error.ifEmpty { "No se pudo completar la operación." }
            } catch (_: Throwable) { error = "No se pudo completar la operación." }
            finally { busy = false }
        }
    }
    StudioEditorDialog("Colecciones de escenas", busy, onDismiss) {
        collections.forEach { collection ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = current == collection.id,
                    onClick = { run("switch_collection", mapOf("name" to collection.id)) }, enabled = !busy)
                Text(collection.name, modifier = Modifier.weight(1f))
                IconButton(onClick = { renaming = collection.id; name = collection.name }, enabled = !busy) {
                    Icon(Icons.Default.Edit, contentDescription = "Renombrar ${collection.name}")
                }
            }
        }
        if (renaming == null && templates.isNotEmpty()) {
            Box {
                OutlinedButton(
                    onClick = { showTemplates = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(template?.let { "Plantilla: " + it.name } ?: "Elegir plantilla") }
                DropdownMenu(expanded = showTemplates, onDismissRequest = { showTemplates = false }) {
                    DropdownMenuItem(
                        text = { Text("Colección vacía") },
                        onClick = {
                            if (name == template?.name) name = ""
                            template = null
                            showTemplates = false
                        },
                    )
                    templates.forEach { item ->
                        DropdownMenuItem(
                            text = { Column(Modifier.widthIn(max = 250.dp)) {
                                Text(item.name)
                                Text(item.description, style = MaterialTheme.typography.bodySmall,
                                    color = ObsColors.TextSecondary)
                            } },
                            onClick = {
                                if (name.isBlank() || name == template?.name) name = item.name
                                template = item
                                showTemplates = false
                            },
                        )
                    }
                }
            }
        }
        OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !busy,
            label = { Text(if (renaming == null) "Nueva colección" else "Nuevo nombre") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && name.trim().isNotEmpty(), onClick = {
                if (renaming == null) run("create_collection",
                    mapOf("name" to name.trim(), "template" to (template?.id ?: "")))
                else run("rename_collection", mapOf("oldName" to renaming, "name" to name.trim()))
            }) { Text(if (renaming == null) "Crear" else "Guardar nombre") }
            if (renaming != null) TextButton(onClick = { renaming = null; name = "" }, enabled = !busy) { Text("Cancelar edición") }
        }
        if (error.isNotEmpty()) Text(error, color = ObsColors.LiveRed)
    }
}

@Composable
fun AdvancedAudioDialog(bridge: ObsStudioBridge, channel: ObsAudioChannel, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var balance by remember { mutableStateOf(channel.balance.coerceIn(0f, 1f)) }
    var sync by remember { mutableStateOf(channel.syncOffsetMs.coerceIn(-950, 5000)) }
    var tracks by remember { mutableStateOf(channel.audioMixers and 63) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    StudioEditorDialog("Audio · ${channel.name}", busy, onDismiss) {
        Text("Balance: ${if (balance == .5f) "Centro" else if (balance < .5f) "Izquierda" else "Derecha"}")
        Slider(value = balance, onValueChange = { balance = it }, enabled = !busy)
        TextButton(onClick = { balance = .5f }, enabled = !busy) { Text("Centrar balance") }
        Text("Sincronía: $sync ms")
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { sync = (sync - 10).coerceAtLeast(-950) }, enabled = !busy) { Text("−") }
            Slider(value = sync.toFloat(), valueRange = -950f..5000f,
                onValueChange = { sync = it.roundToInt() }, enabled = !busy, modifier = Modifier.weight(1f))
            IconButton(onClick = { sync = (sync + 10).coerceAtMost(5000) }, enabled = !busy) { Text("+") }
        }
        Text("Pistas de salida")
        (0..5).chunked(3).forEach { group ->
          Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            group.forEach { index ->
                FilterChip(selected = tracks and (1 shl index) != 0,
                    onClick = { tracks = tracks xor (1 shl index) }, enabled = !busy,
                    label = { Text("${index + 1}") }, modifier = Modifier.heightIn(min = 48.dp))
            }
          }
        }
        if (tracks == 0) Text("Esta fuente no tiene pistas de salida seleccionadas.")
        Button(enabled = !busy, onClick = {
            busy = true; error = ""
            scope.launch {
                val result = bridge.executeAction("set_audio_advanced", mapOf("source" to channel.name,
                    "balance" to balance.toDouble(), "syncOffsetMs" to sync, "audioMixers" to tracks))
                busy = false
                if (result.ok) onDismiss() else error = result.error.ifEmpty { "No se pudieron guardar los ajustes." }
            }
        }) { Text("Aplicar") }
        if (error.isNotEmpty()) Text(error, color = ObsColors.LiveRed)
    }
}

@Composable
fun VtuberControlsDialog(bridge: ObsStudioBridge, onDismiss: () -> Unit) {
    var expressions by remember { mutableStateOf(setOf<String>()) }
    StudioEditorDialog("Control VTuber", onDismiss = onDismiss) {
        Text("Requiere una fuente VTuber activa. Las expresiones disponibles dependen del modelo.")
        Text("Gestos")
        listOf("wave" to "Saludar", "happy" to "Feliz", "peace" to "Victoria", "clap" to "Aplaudir",
            "think" to "Pensar", "dance" to "Bailar").chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (id, label) -> OutlinedButton(onClick = { bridge.triggerVtuberGesture(id) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(label) } }
            }
        }
        Text("Expresiones")
        listOf("happy" to "Brillos", "star" to "Estrellas", "gloom" to "Gloom", "cry" to "Lágrimas", "coat" to "Capa").forEach { (id, label) ->
            FilterChip(selected = id in expressions, onClick = {
                val active = id !in expressions
                expressions = if (active) expressions + id else expressions - id
                bridge.setVtuberExpression(id, active)
            }, label = { Text(label) })
        }
        Text("Encuadre")
        listOf("full" to "Completo", "bust" to "Busto", "closeup" to "Primer plano").forEach { (id, label) ->
            OutlinedButton(onClick = { bridge.setVtuberFraming(id) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
        }
        TextButton(onClick = {
            expressions.forEach { bridge.setVtuberExpression(it, false) }
            expressions = emptySet(); bridge.triggerVtuberGesture("reset")
        }) { Text("Neutral") }
    }
}
