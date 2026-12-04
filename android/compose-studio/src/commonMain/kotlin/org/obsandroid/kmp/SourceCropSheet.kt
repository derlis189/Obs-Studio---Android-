// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private data class CropWrite(
    val edges: List<Int>, val save: Boolean,
    val completion: CompletableDeferred<Boolean>? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceCropPanel(
    bridge: ObsStudioBridge,
    source: ObsSourceItem,
    scene: String,
    onDismiss: () -> Unit,
) {
    val initial = remember { listOf(source.cropLeft, source.cropRight, source.cropTop, source.cropBottom) }
    var crop by remember { mutableStateOf(initial) }
    var step by remember { mutableStateOf(1) }
    var closing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // One writer; a fast drag replaces pending previews instead of building a JNI queue.
    val writes = remember { Channel<CropWrite>(Channel.CONFLATED) }
    val editable = !source.locked && source.srcW > 0 && source.srcH > 0
    LaunchedEffect(Unit) {
        for (write in writes) {
            val c = write.edges
            val result = bridge.sceneSourceAction("transform_set", mapOf(
                "id" to source.id, "scene" to scene, "save" to write.save,
                "cropLeft" to c[0], "cropRight" to c[1],
                "cropTop" to c[2], "cropBottom" to c[3],
            ))
            error = if (result.ok) "" else "No se pudo aplicar. Comprueba que la fuente siga disponible y desbloqueada."
            write.completion?.complete(result.ok)
        }
    }
    fun push(save: Boolean) { writes.trySend(CropWrite(crop.toList(), save)) }
    fun close() {
        if (closing) return
        if (!editable) { onDismiss(); return }
        closing = true
        scope.launch {
            val done = CompletableDeferred<Boolean>()
            writes.send(CropWrite(crop.toList(), true, done))
            if (done.await()) onDismiss() else {
                closing = false
            }
        }
    }
    val backAction by rememberUpdatedState<() -> Unit>({ close() })
    DisposableEffect(Unit) {
        bridge.setEditorBackHandler { backAction() }
        onDispose { bridge.setEditorBackHandler(null) }
    }
    var edge by remember { mutableStateOf(0) }
    var chooseEdge by remember { mutableStateOf(false) }
    val labels = listOf("Izquierda", "Derecha", "Arriba", "Abajo")
    val dimension = if (edge < 2) source.srcW else source.srcH
    val max = (dimension - crop[edge xor 1] - 1).coerceAtLeast(0)
    val value = crop[edge].coerceIn(0, max)
    fun change(v: Int, save: Boolean) {
        crop = crop.toMutableList().also { it[edge] = v.coerceIn(0, max) }
        push(save)
    }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recortar · ${source.name}", modifier = Modifier.weight(1f), maxLines = 1)
            TextButton(onClick = ::close, enabled = !closing, modifier = Modifier.heightIn(min = 48.dp)) { Text("Listo") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (!editable) Text(if (source.locked) "Desbloquea la fuente para recortarla." else
                "La fuente no entrega video. Actívala desde Fuentes. Para Pantalla, autoriza la captura.", color = ObsColors.TextSecondary)
            if (editable) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                  Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { chooseEdge = true }, enabled = !closing,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Borde: ${labels[edge]}") }
                    DropdownMenu(expanded = chooseEdge, onDismissRequest = { chooseEdge = false }) {
                        labels.forEachIndexed { index, label ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { edge = index; chooseEdge = false })
                        }
                    }
                  }
                  OutlinedButton(onClick = { step = if (step == 1) 10 else 1 }, enabled = !closing,
                      modifier = Modifier.heightIn(min = 48.dp)) { Text("Paso: $step px") }
                }
                Text("${labels[edge]}: ${crop[edge]} px", color = ObsColors.TextPrimary)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { change(value - step, true) }, enabled = !closing && value > 0,
                        modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Remove, "Reducir ${labels[edge]}") }
                    Slider(value = value.toFloat(), valueRange = 0f..max.coerceAtLeast(1).toFloat(),
                        onValueChange = { change(it.roundToInt(), false) }, onValueChangeFinished = { push(true) },
                        enabled = !closing && max > 0, modifier = Modifier.weight(1f))
                    IconButton(onClick = { change(value + step, true) }, enabled = !closing && value < max,
                        modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Add, "Aumentar ${labels[edge]}") }
                }
                Text("${source.srcW - crop[0] - crop[1]} × ${source.srcH - crop[2] - crop[3]} px", color = ObsColors.Accent)
            }
            if (error.isNotEmpty()) {
                Text(error, color = ObsColors.LiveRed)
                TextButton(onClick = onDismiss, enabled = !closing) { Text("Cerrar") }
            }
        }
        if (editable) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { crop = listOf(0, 0, 0, 0); push(true) }, enabled = !closing,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Quitar recorte") }
            TextButton(onClick = { crop = initial; push(true) }, enabled = !closing,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Volver al inicial") }
        }
    }
}
