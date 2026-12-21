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
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.togai.ui.ScreenContext

/**
 * The Avatar destination: the selected character drawn and animated (expressions, blinking, lip
 * sync to its speech), its current mood, and a short spoken conversation with it.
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
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            AvatarFace(
                characterId = avatar.characterId,
                expression = avatar.expression,
                mouthOpen = mouth,
                modifier = Modifier.fillMaxWidth().height(260.dp)
            )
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
