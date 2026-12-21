package org.ninelym.togai.ui.avatar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.togai.ui.ScreenContext

/**
 * The Avatar destination: the selected character drawn and animated (expressions, blinking, lip
 * sync to its speech), its current mood, and a short spoken conversation with it. A character with
 * an imported Live2D model is shown as that model ([Live2DAvatarView]); the overflow menu imports a
 * model (a .zip or a folder with a .model3.json, picked with the system file picker) and chooses
 * the selected character's model.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AvatarScreen(screen: ScreenContext, viewModel: AvatarViewModel = viewModel(factory = AvatarViewModel.Factory)) {
    val selected by viewModel.selected.collectAsState()
    val avatar by viewModel.avatar.collectAsState()
    val mouth by viewModel.mouthOpen.collectAsState()
    val emotion by viewModel.emotion.collectAsState()
    val lines by viewModel.lines.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val note by viewModel.note.collectAsState()
    val speakAloud by viewModel.speakAloud.collectAsState()
    var picker by remember { mutableStateOf(false) }
    var live2dMenu by remember { mutableStateOf(false) }
    val live2d by viewModel.live2d.collectAsState()
    val importedModels by viewModel.importedModels.collectAsState()
    val importing by viewModel.importing.collectAsState()
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::importZip) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri?.let(viewModel::importFolder) }
    var input by rememberSaveable { mutableStateOf("") }
    val character = viewModel.available.first { it.id == selected }
    val conversation = lines[selected].orEmpty()
    val listState = rememberLazyListState()
    LaunchedEffect(conversation.size) { if (conversation.isNotEmpty()) listState.animateScrollToItem(conversation.lastIndex) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(character.name)
                        Text(character.description, style = MaterialTheme.typography.labelMedium)
                    }
                },
                navigationIcon = { IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") } },
                actions = {
                    Box {
                        IconButton(onClick = { picker = true }) { Icon(Icons.Filled.Face, contentDescription = "Choose character") }
                        DropdownMenu(expanded = picker, onDismissRequest = { picker = false }) {
                            viewModel.available.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text("${option.name} \u2014 ${option.description}") },
                                    leadingIcon = { RadioButton(selected = option.id == selected, onClick = null) },
                                    onClick = { picker = false; viewModel.select(option.id) }
                                )
                            }
                        }
                    }
                    if (viewModel.live2dAvailable) Box {
                        IconButton(onClick = { live2dMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Live2D model") }
                        DropdownMenu(expanded = live2dMenu, onDismissRequest = { live2dMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Import Live2D model (.zip)\u2026") },
                                enabled = !importing,
                                onClick = { live2dMenu = false; zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
                            )
                            DropdownMenuItem(
                                text = { Text("Import Live2D model folder\u2026") },
                                enabled = !importing,
                                onClick = { live2dMenu = false; folderPicker.launch(null) }
                            )
                            HorizontalDivider()
                            val current = when (val status = live2d) {
                                is Live2DStatus.Ready -> status.model.id
                                is Live2DStatus.Loading -> status.model.id
                                is Live2DStatus.Failed -> status.model.id
                                Live2DStatus.None -> null
                            }
                            DropdownMenuItem(
                                text = { Text("Drawn avatar (no Live2D model)") },
                                leadingIcon = { RadioButton(selected = current == null, onClick = null) },
                                onClick = { live2dMenu = false; viewModel.assignLive2D(null) }
                            )
                            importedModels.forEach { model ->
                                DropdownMenuItem(
                                    text = { Text(model.name) },
                                    leadingIcon = { RadioButton(selected = current == model.id, onClick = null) },
                                    trailingIcon = {
                                        TextButton(onClick = { live2dMenu = false; viewModel.deleteLive2D(model.id) }) { Text("Delete") }
                                    },
                                    onClick = { live2dMenu = false; viewModel.assignLive2D(model.id) }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            val avatarModifier = Modifier.fillMaxWidth().height(260.dp)
            when (val status = live2d) {
                Live2DStatus.None -> AvatarFace(
                    characterId = avatar.characterId,
                    expression = avatar.expression,
                    mouthOpen = mouth,
                    modifier = avatarModifier
                )
                is Live2DStatus.Ready -> Live2DAvatarView(
                    avatar = status.avatar,
                    background = MaterialTheme.colorScheme.surface,
                    modifier = avatarModifier,
                    onHitArea = viewModel::live2dTapped,
                    onError = viewModel::live2dRenderingFailed
                )
                is Live2DStatus.Loading -> Box(avatarModifier, contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                is Live2DStatus.Failed -> Box(
                    avatarModifier.background(MaterialTheme.colorScheme.errorContainer).padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Live2D model \"${status.model.name}\" cannot be shown: ${status.message}",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        textAlign = TextAlign.Center
                    )
                }
            }
            if (importing) Text("Importing Live2D model\u2026", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildString {
                        append(avatar.expression.name.lowercase().replaceFirstChar { it.uppercase() })
                        emotion?.let { append(" \u00b7 feels ${it.dominantEmotion} (${"%.0f".format(it.intensity * 100)}%)") }
                    },
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f)
                )
                Text("Speak", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(6.dp))
                Switch(checked = speakAloud, onCheckedChange = viewModel::setSpeakAloud)
            }
            note?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp)) }
            HorizontalDivider(Modifier.padding(top = 8.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (conversation.isEmpty()) item { Text("Say something to ${character.name}.", style = MaterialTheme.typography.bodyMedium) }
                items(conversation) { line ->
                    Text(
                        (if (line.fromUser) "You: " else "${character.name}: ") + line.text,
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Talk to ${character.name}") },
                    maxLines = 3
                )
                if (busy) {
                    CircularProgressIndicator(Modifier.size(32.dp).padding(4.dp))
                } else {
                    IconButton(enabled = input.isNotBlank(), onClick = { viewModel.talk(input); input = "" }) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                    }
                }
                if (mouth > 0f) TextButton(onClick = viewModel::stopSpeaking) { Text("Stop") }
            }
        }
    }
}
