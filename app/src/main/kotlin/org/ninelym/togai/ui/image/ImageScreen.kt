package org.ninelym.togai.ui.image

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import org.ninelym.ai.ImageStyle
import org.ninelym.layla.sd.GenerationRecord
import org.ninelym.togai.ui.ScreenContext
import java.io.File
import kotlin.math.roundToInt

/** The Image destination: prompt and sampler settings, running generations and the generated images. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageScreen(screen: ScreenContext, viewModel: ImageViewModel = viewModel(factory = ImageViewModel.Factory)) {
    val request by viewModel.request.collectAsState()
    val history by viewModel.history.collectAsState()
    val running by viewModel.running.collectAsState()
    val error by viewModel.error.collectAsState()
    val ready by viewModel.ready.collectAsState()
    var styleMenu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Images") },
                navigationIcon = { IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") } }
            )
        }
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                OutlinedTextField(
                    value = request.prompt,
                    onValueChange = { v -> viewModel.update { it.copy(prompt = v) } },
                    label = { Text("Prompt") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2
                )
            }
            item {
                OutlinedTextField(
                    value = request.negativePrompt,
                    onValueChange = { v -> viewModel.update { it.copy(negativePrompt = v) } },
                    label = { Text("Negative prompt (what to avoid)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Text("Steps: ${request.steps}", style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = request.steps.toFloat(),
                    onValueChange = { v -> viewModel.update { it.copy(steps = v.roundToInt()) } },
                    valueRange = 1f..80f
                )
                Text("Guidance scale: ${"%.1f".format(request.guidanceScale)}", style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = request.guidanceScale,
                    onValueChange = { v -> viewModel.update { it.copy(guidanceScale = (v * 2).roundToInt() / 2f) } },
                    valueRange = 1f..20f
                )
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = request.seed,
                        onValueChange = { v -> viewModel.update { it.copy(seed = v.filter { c -> c.isDigit() || c == '-' }) } },
                        label = { Text("Seed (blank = random)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Box {
                        OutlinedButton(onClick = { styleMenu = true }) { Text(request.style.label()) }
                        DropdownMenu(expanded = styleMenu, onDismissRequest = { styleMenu = false }) {
                            ImageStyle.values().forEach { style ->
                                DropdownMenuItem(text = { Text(style.label()) }, onClick = {
                                    styleMenu = false
                                    viewModel.update { it.copy(style = style) }
                                })
                            }
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = { viewModel.generate() },
                    enabled = ready && request.prompt.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Generate") }
            }
            error?.let { message ->
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        TextButton(onClick = viewModel::dismissError) { Text("Dismiss") }
                    }
                }
            }
            items(running, key = { it.id }) { task ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Rendering \u201c${task.prompt}\u201d\u2026", modifier = Modifier.weight(1f))
                        TextButton(onClick = { viewModel.cancel(task.id) }) { Text("Cancel") }
                    }
                }
            }
            if (history.isEmpty() && running.isEmpty()) {
                item { Text("Images you generate appear here. They are rendered by the image model set in Model settings.", style = MaterialTheme.typography.bodyMedium) }
            }
            items(history, key = { it.image.id }) { record -> HistoryCard(record, viewModel) }
        }
    }
}

@Composable
private fun HistoryCard(record: GenerationRecord, viewModel: ImageViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column {
            AsyncImage(
                model = File(record.image.imagePath),
                contentDescription = record.image.prompt,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f)
            )
            Column(Modifier.padding(12.dp)) {
                Text(record.image.prompt, style = MaterialTheme.typography.bodyLarge)
                val p = record.parameters
                Text(
                    buildString {
                        append("${p.steps} steps \u00b7 CFG ${p.guidanceScale} \u00b7 seed ${p.seed ?: "random"} \u00b7 ${record.image.model}")
                        p.negativePrompt?.let { append("\nAvoid: $it") }
                    },
                    style = MaterialTheme.typography.labelSmall
                )
                Row {
                    IconButton(onClick = { viewModel.share(record) }) { Icon(Icons.Filled.Share, contentDescription = "Share") }
                    IconButton(onClick = { viewModel.reuse(record) }) { Icon(Icons.Filled.Refresh, contentDescription = "Use these settings") }
                    IconButton(onClick = { viewModel.delete(record) }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
                }
            }
        }
    }
}

private fun ImageStyle.label(): String = name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
