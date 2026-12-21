package org.ninelym.togai.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.togai.ui.ScreenContext

/** The model settings destination: edit, save, apply and test the model endpoints. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSettingsScreen(
    screen: ScreenContext,
    viewModel: ModelSettingsViewModel = viewModel(factory = ModelSettingsViewModel.Factory)
) {
    val form by viewModel.form.collectAsState()
    val message by viewModel.message.collectAsState()
    val tests by viewModel.tests.collectAsState()
    val onDevice by viewModel.onDevice.collectAsState()
    val onDeviceTest by viewModel.onDeviceTest.collectAsState()
    // .gguf has no registered MIME type: offer every document and check the GGUF header on import
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importModel(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Model settings") },
                navigationIcon = {
                    IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OnDeviceCard(
                state = onDevice,
                test = onDeviceTest,
                onImport = { picker.launch(arrayOf("application/octet-stream", "*/*")) },
                onSelect = { name, ctx -> viewModel.selectOnDevice(name, ctx) },
                onUseEndpoint = { viewModel.useEndpoint() },
                onDelete = { viewModel.deleteModel(it) },
                onTest = { viewModel.testOnDevice(it) }
            )
            EndpointCard(
                title = if (onDevice.active) "Chat endpoint (not used for chat while the on-device model is on)" else "Chat model",
                note = "OpenAI-compatible server (llama.cpp server, Ollama, LM Studio, a remote API). Every reply comes from this model.",
                baseUrl = form.baseUrl, onBaseUrl = { v -> viewModel.edit { it.copy(baseUrl = v) } },
                model = form.model, onModel = { v -> viewModel.edit { it.copy(model = v) } },
                apiKey = form.apiKey, onApiKey = { v -> viewModel.edit { it.copy(apiKey = v) } },
                test = tests[EndpointRole.CHAT],
                testLabel = "Test connection",
                onTest = { viewModel.test(EndpointRole.CHAT) }
            )
            EndpointCard(
                title = "Media endpoint (optional)",
                note = "Server for speech and image models. Leave the URL empty to use the chat server.",
                baseUrl = form.mediaBaseUrl, onBaseUrl = { v -> viewModel.edit { it.copy(mediaBaseUrl = v) } },
                model = form.mediaModel, onModel = { v -> viewModel.edit { it.copy(mediaModel = v) } },
                apiKey = form.mediaApiKey, onApiKey = { v -> viewModel.edit { it.copy(mediaApiKey = v) } },
                test = tests[EndpointRole.MEDIA],
                testLabel = "Test media endpoint",
                onTest = { viewModel.test(EndpointRole.MEDIA) }
            )
            EndpointCard(
                title = "Vision model (optional)",
                note = "Vision-capable model for understanding images. Leave the URL empty to use the chat model.",
                baseUrl = form.visionBaseUrl, onBaseUrl = { v -> viewModel.edit { it.copy(visionBaseUrl = v) } },
                model = form.visionModel, onModel = { v -> viewModel.edit { it.copy(visionModel = v) } },
                apiKey = form.visionApiKey, onApiKey = { v -> viewModel.edit { it.copy(visionApiKey = v) } },
                test = tests[EndpointRole.VISION],
                testLabel = "Test vision endpoint",
                onTest = { viewModel.test(EndpointRole.VISION) }
            )
            Button(onClick = { viewModel.save() }, modifier = Modifier.fillMaxWidth()) { Text("Save and apply") }
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun OnDeviceCard(
    state: OnDeviceState,
    test: OnDeviceTest?,
    onImport: () -> Unit,
    onSelect: (String, Int) -> Unit,
    onUseEndpoint: () -> Unit,
    onDelete: (String) -> Unit,
    onTest: (String) -> Unit
) {
    var contextText by remember(state.contextSize) { mutableStateOf(state.contextSize.toString()) }
    val contextSize = contextText.toIntOrNull()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("On-device model (GGUF)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Runs a GGUF language model on this phone with llama.cpp, without a server. Pick a .gguf file; " +
                    "it is copied into the app's storage.",
                style = MaterialTheme.typography.bodySmall
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = state.active,
                    enabled = state.selected != null && contextSize != null,
                    onCheckedChange = { on -> if (on) state.selected?.let { onSelect(it, contextSize!!) } else onUseEndpoint() }
                )
                Spacer(Modifier.width(12.dp))
                Text(if (state.active) "Chat runs on ${state.selected}" else "Chat uses the endpoint below")
            }
            state.models.forEach { model ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = model.name == state.selected,
                        enabled = contextSize != null,
                        onClick = { onSelect(model.name, contextSize!!) }
                    )
                    Column(Modifier.weight(1f)) {
                        Text(model.name, style = MaterialTheme.typography.bodyMedium)
                        Text(ModelSettingsViewModel.formatBytes(model.sizeBytes), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { onTest(model.name) }, enabled = test != OnDeviceTest.Running) { Text("Test") }
                    TextButton(onClick = { onDelete(model.name) }) { Text("Delete") }
                }
            }
            OutlinedTextField(
                value = contextText, onValueChange = { contextText = it.filter(Char::isDigit) },
                label = { Text("Context size (tokens)") }, singleLine = true,
                isError = contextSize == null || contextSize !in 128..131_072,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth()
            )
            state.importing?.let { (done, total) ->
                if (total > 0) {
                    LinearProgressIndicator(progress = (done.toFloat() / total).coerceIn(0f, 1f), modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Text("Copying ${ModelSettingsViewModel.formatBytes(done)}" +
                    (if (total > 0) " of ${ModelSettingsViewModel.formatBytes(total)}" else ""))
            }
            OutlinedButton(onClick = onImport, enabled = state.importing == null) { Text("Import .gguf file") }
            state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            when (test) {
                OnDeviceTest.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Loading the model and generating\u2026")
                }
                is OnDeviceTest.Done -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    test.description?.let { Text("${test.model}: $it" + if (test.loadMs > 0) ", loaded in ${test.loadMs} ms" else "") }
                    test.reply?.let { Text("Model replied: \u201c$it\u201d") }
                    test.tokensPerSecond?.let { Text(String.format(java.util.Locale.US, "%.1f tokens/s", it)) }
                    test.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                null -> Unit
            }
        }
    }
}

@Composable
private fun EndpointCard(
    title: String,
    note: String,
    baseUrl: String, onBaseUrl: (String) -> Unit,
    model: String, onModel: (String) -> Unit,
    apiKey: String, onApiKey: (String) -> Unit,
    test: ConnectionTest?,
    testLabel: String,
    onTest: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(note, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = baseUrl, onValueChange = onBaseUrl, label = { Text("Base URL") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(value = model, onValueChange = onModel, label = { Text("Model") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = apiKey, onValueChange = onApiKey, label = { Text("API key (optional)") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onTest, enabled = test != ConnectionTest.Running) { Text(testLabel) }
                if (test == ConnectionTest.Running) {
                    Spacer(Modifier.width(12.dp))
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
            when (test) {
                is ConnectionTest.Invalid -> Text(test.message, color = MaterialTheme.colorScheme.error)
                is ConnectionTest.Done -> TestResult(test)
                else -> Unit
            }
        }
    }
}

@Composable
private fun TestResult(test: ConnectionTest.Done) {
    val r = test.result
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (r.reachable) {
            Text("Server answered in ${r.elapsedMs} ms; it lists ${r.servedModels!!.size} model(s)" +
                (r.servedModels.takeIf { it.isNotEmpty() }?.let { ": ${it.joinToString()}" } ?: "."))
        }
        r.reply?.let { Text("Model replied: \u201c$it\u201d") }
        r.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (r.ok) Text("Connection works.", color = MaterialTheme.colorScheme.primary)
    }
}
