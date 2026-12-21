package org.ninelym.togai.ui.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.layla.memory.MemoryEntry
import org.ninelym.layla.memory.Ranking
import org.ninelym.togai.ui.ScreenContext
import java.text.DateFormat
import java.util.Date

/** The Memories destination: [MemoriesScreen] backed by [MemoriesViewModel]. */
@Composable
fun MemoriesRoute(screen: ScreenContext, viewModel: MemoriesViewModel = viewModel(factory = MemoriesViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    MemoriesScreen(
        state = state,
        onOpenDrawer = screen.openDrawer,
        onQueryChange = viewModel::onQueryChange,
        onEdit = viewModel::edit,
        onDelete = viewModel::delete,
        onDismissError = viewModel::dismissError
    )
}

/**
 * Lists the user's memories with search (semantic when embeddings are available, keyword
 * otherwise, as the screen states), and lets each be edited or deleted.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoriesScreen(
    state: MemoriesUiState,
    onOpenDrawer: () -> Unit,
    onQueryChange: (String) -> Unit,
    onEdit: (id: String, content: String, tags: List<String>) -> Unit,
    onDelete: (id: String) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier
) {
    var editing by remember { mutableStateOf<MemoryEntry?>(null) }
    var deleting by remember { mutableStateOf<MemoryEntry?>(null) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Memories") },
                navigationIcon = { IconButton(onClick = onOpenDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") } }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = state.query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                placeholder = { Text("Search memories") },
                singleLine = true
            )
            if (state.query.isNotBlank()) {
                val how = when (state.ranking) {
                    Ranking.SEMANTIC -> "Ranked by meaning (embeddings)"
                    Ranking.LEXICAL -> "Ranked by keywords — semantic search unavailable: ${state.fallbackReason}"
                    Ranking.RECENT -> null
                }
                how?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
            state.error?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissError) { Text("Dismiss") }
                }
            }
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.items.isEmpty() -> Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        if (state.query.isBlank()) "No memories yet. Select text in any app and choose “Remember this”, or share text to Togai."
                        else "No memory matches “${state.query}”.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.items, key = { it.entry.id }) { hit ->
                        MemoryCard(hit.entry, score = hit.score.takeIf { state.ranking != Ranking.RECENT },
                            onEdit = { editing = hit.entry }, onDelete = { deleting = hit.entry })
                    }
                }
            }
        }
    }

    editing?.let { entry ->
        EditMemoryDialog(entry, onDismiss = { editing = null }, onSave = { content, tags ->
            onEdit(entry.id, content, tags); editing = null
        })
    }
    deleting?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete memory?") },
            text = { Text(entry.content, maxLines = 4) },
            confirmButton = { TextButton(onClick = { onDelete(entry.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun MemoryCard(entry: MemoryEntry, score: Float?, onEdit: () -> Unit, onDelete: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.content, style = MaterialTheme.typography.bodyMedium, maxLines = 8)
            val details = buildList {
                add(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.createdAt)))
                entry.sourceDisplay?.let { add("from $it") }
                if (entry.updatedAt != entry.createdAt) add("edited")
                if (entry.tags.isNotEmpty()) add(entry.tags.joinToString(" ") { "#$it" })
                if (entry.embeddingModel == null) add("not indexed")
                score?.let { add("score %.2f".format(it)) }
            }.joinToString(" · ")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(details, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, contentDescription = "Edit memory") }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Delete memory") }
            }
        }
    }
}

@Composable
private fun EditMemoryDialog(entry: MemoryEntry, onDismiss: () -> Unit, onSave: (String, List<String>) -> Unit) {
    var content by remember(entry.id) { mutableStateOf(entry.content) }
    var tags by remember(entry.id) { mutableStateOf(entry.tags.joinToString(", ")) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit memory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = content, onValueChange = { content = it }, label = { Text("Text") }, minLines = 3)
                OutlinedTextField(value = tags, onValueChange = { tags = it }, label = { Text("Tags (comma separated)") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = content.isNotBlank(), onClick = {
                onSave(content, tags.split(',').map { it.trim() }.filter { it.isNotEmpty() })
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
