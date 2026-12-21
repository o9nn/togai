package org.ninelym.togai.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.layla.chat.ChatCharacter
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.chat.MessageState
import org.ninelym.togai.ui.ScreenContext

/** The chat destination: the conversation list, or one conversation when it is open. */
@Composable
fun ChatScreen(screen: ScreenContext, viewModel: ChatViewModel = viewModel(factory = ChatViewModel.Factory)) {
    val openConversation by viewModel.openConversation.collectAsState()
    val openId by viewModel.openConversationId.collectAsState()
    val current = openConversation
    if (openId != null && current != null) {
        BackHandler { viewModel.close() }
        ConversationScreen(viewModel, current)
    } else {
        ConversationListScreen(screen, viewModel)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationListScreen(screen: ScreenContext, viewModel: ChatViewModel) {
    val conversations by viewModel.conversations.collectAsState()
    val generating by viewModel.generating.collectAsState()
    val loaded by viewModel.loaded.collectAsState()
    val loadError by viewModel.loadError.collectAsState()
    var creating by rememberSaveable { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Conversation?>(null) }
    var deleting by remember { mutableStateOf<Conversation?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Chats") },
                navigationIcon = {
                    IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { creating = true },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("New chat") }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            loadError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            }
            when {
                !loaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                conversations.isEmpty() -> Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("No conversations yet. Start one with \u201cNew chat\u201d.", style = MaterialTheme.typography.bodyLarge)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(conversations, key = { it.id }) { conversation ->
                        ConversationRow(
                            conversation = conversation,
                            character = viewModel.characterOf(conversation),
                            isGenerating = conversation.id in generating,
                            onOpen = { viewModel.open(conversation.id) },
                            onRename = { renaming = conversation },
                            onDelete = { deleting = conversation }
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    if (creating) {
        NewConversationDialog(
            characters = viewModel.characters,
            onDismiss = { creating = false },
            onCreate = { title, characterId ->
                creating = false
                viewModel.newConversation(title, characterId)
            }
        )
    }
    renaming?.let { conversation ->
        RenameDialog(conversation.title, onDismiss = { renaming = null }) {
            viewModel.rename(conversation.id, it)
            renaming = null
        }
    }
    deleting?.let { conversation ->
        ConfirmDeleteDialog(conversation.title, onDismiss = { deleting = null }) {
            viewModel.delete(conversation.id)
            deleting = null
        }
    }
}

@Composable
private fun ConversationRow(
    conversation: Conversation,
    character: ChatCharacter,
    isGenerating: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val last = conversation.messages.lastOrNull()
    ListItem(
        modifier = Modifier.clickable(onClick = onOpen),
        headlineContent = { Text(conversation.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val preview = when {
                isGenerating -> "${character.name} is replying\u2026"
                last == null -> "With ${character.name}"
                last.state == MessageState.ERROR -> "Error: ${last.error}"
                else -> last.content
            }
            Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = { Icon(Icons.Filled.Face, contentDescription = character.name) },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Conversation actions") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
                }
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationScreen(viewModel: ChatViewModel, conversation: Conversation) {
    val generating by viewModel.generating.collectAsState()
    val isGenerating = conversation.id in generating
    val character = viewModel.characterOf(conversation)
    var input by rememberSaveable(conversation.id) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var characterMenu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val notificationPermission = rememberNotificationPermissionRequest()

    // Follow the conversation as messages arrive and the reply streams in
    val lastLength = conversation.messages.lastOrNull()?.content?.length ?: 0
    LaunchedEffect(conversation.messages.size, lastLength) {
        if (conversation.messages.isNotEmpty()) listState.scrollToItem(conversation.messages.lastIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(Modifier.clickable { renaming = true }) {
                        Text(conversation.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("with ${character.name}", style = MaterialTheme.typography.labelMedium)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { viewModel.close() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to conversations")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { characterMenu = true }) { Icon(Icons.Filled.Face, contentDescription = "Choose character") }
                        DropdownMenu(expanded = characterMenu, onDismissRequest = { characterMenu = false }) {
                            viewModel.characters.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text("${option.name} \u2014 ${option.description}") },
                                    leadingIcon = { RadioButton(selected = option.id == character.id, onClick = null) },
                                    onClick = {
                                        characterMenu = false
                                        viewModel.setCharacter(conversation.id, option.id)
                                    }
                                )
                            }
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Conversation actions") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = true })
                            DropdownMenuItem(text = { Text("Share as PDF") }, onClick = {
                                menu = false; viewModel.share(conversation.id, org.ninelym.layla.sharing.ExportFormat.PDF)
                            })
                            DropdownMenuItem(text = { Text("Share as text") }, onClick = {
                                menu = false; viewModel.share(conversation.id, org.ninelym.layla.sharing.ExportFormat.TXT)
                            })
                            DropdownMenuItem(
                                text = { Text("Clear messages") },
                                enabled = !isGenerating,
                                onClick = { menu = false; viewModel.clear(conversation.id) }
                            )
                            DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; deleting = true })
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (conversation.messages.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Say something to ${character.name}.", style = MaterialTheme.typography.bodyLarge)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)
                ) {
                    items(conversation.messages, key = { it.id }) { message ->
                        MessageBubble(
                            message = message,
                            speaker = if (message.role == MessageRole.USER) "You" else character.name,
                            onDelete = { viewModel.deleteMessage(conversation.id, message.id) }
                        )
                    }
                }
            }
            HorizontalDivider()
            val notice by viewModel.notice.collectAsState()
            notice?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = viewModel::dismissNotice) { Text("Dismiss") }
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Message ${character.name}") },
                    maxLines = 5
                )
                VoiceInputButton(viewModel) { spoken -> input = if (input.isBlank()) spoken else "$input $spoken" }
                Spacer(Modifier.width(8.dp))
                if (isGenerating) {
                    CircularProgressIndicator(Modifier.size(32.dp).padding(4.dp))
                } else {
                    IconButton(
                        enabled = input.isNotBlank(),
                        onClick = {
                            notificationPermission()
                            if (viewModel.send(input)) input = ""
                        }
                    ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send") }
                }
            }
        }
    }

    if (renaming) {
        RenameDialog(conversation.title, onDismiss = { renaming = false }) {
            viewModel.rename(conversation.id, it)
            renaming = false
        }
    }
    if (deleting) {
        ConfirmDeleteDialog(conversation.title, onDismiss = { deleting = false }) {
            deleting = false
            viewModel.delete(conversation.id)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(message: Message, speaker: String, onDelete: () -> Unit) {
    val mine = message.role == MessageRole.USER
    var menu by remember { mutableStateOf(false) }
    val colors = when {
        message.state == MessageState.ERROR -> CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        )
        mine -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        else -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Card(
            colors = colors,
            modifier = Modifier.widthIn(max = 340.dp).combinedClickable(onClick = {}, onLongClick = { menu = true })
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(speaker, style = MaterialTheme.typography.labelMedium)
                if (message.content.isNotEmpty()) Text(message.content, style = MaterialTheme.typography.bodyLarge)
                when (message.state) {
                    MessageState.GENERATING, MessageState.SENDING -> if (message.content.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Thinking\u2026", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    MessageState.ERROR -> Text(
                        "Error: ${message.error ?: "the model did not reply"}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    MessageState.SENT -> message.inferenceTimeMs?.let {
                        Text("${"%.1f".format(it / 1000.0)} s", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Delete message") }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun NewConversationDialog(
    characters: List<ChatCharacter>,
    onDismiss: () -> Unit,
    onCreate: (title: String, characterId: String) -> Unit
) {
    var title by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(characters.first().id) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New chat") },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.size(12.dp))
                Text("Character", style = MaterialTheme.typography.titleSmall)
                characters.forEach { character ->
                    Row(
                        Modifier.fillMaxWidth().selectable(selected = character.id == selected, onClick = { selected = character.id }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = character.id == selected, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(character.name)
                            Text(character.description, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(title, selected) }) { Text("Start") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var title by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename conversation") },
        text = {
            OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true, label = { Text("Title") })
        },
        confirmButton = { TextButton(enabled = title.isNotBlank(), onClick = { onRename(title) }) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ConfirmDeleteDialog(title: String, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete conversation?") },
        text = { Text("\u201c$title\u201d and all its messages will be deleted.") },
        confirmButton = { TextButton(onClick = onDelete) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Returns an action that asks once for the notification permission (Android 13+), so the
 * notification shown while a reply is generated is visible. Sending works either way.
 */
@Composable
private fun rememberNotificationPermissionRequest(): () -> Unit {
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !asked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/** Microphone button: records while toggled on, then puts the transcription into the message field. */
@Composable
private fun VoiceInputButton(viewModel: ChatViewModel, onText: (String) -> Unit) {
    val context = LocalContext.current
    val recording by viewModel.recording.collectAsState()
    val transcribing by viewModel.transcribing.collectAsState()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.startVoice()
    }
    when {
        transcribing -> CircularProgressIndicator(Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.dp)
        recording != null -> TextButton(onClick = { viewModel.stopVoice(onText) }) { Text("Stop") }
        else -> TextButton(onClick = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) viewModel.startVoice()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        }) { Text("Mic") }
    }
}
