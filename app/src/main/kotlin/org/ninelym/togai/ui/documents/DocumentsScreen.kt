package org.ninelym.togai.ui.documents

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.layla.document.Document
import org.ninelym.layla.document.DocumentProcessingService
import org.ninelym.togai.ui.ScreenContext

/** The Documents destination: the library, or one document with its summary and Q&A. */
@Composable
fun DocumentsScreen(screen: ScreenContext, viewModel: DocumentsViewModel = viewModel(factory = DocumentsViewModel.Factory)) {
    val open by viewModel.open.collectAsState()
    val current = open
    if (current != null) {
        BackHandler { viewModel.close() }
        DocumentScreen(viewModel, current)
    } else {
        LibraryScreen(screen, viewModel)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryScreen(screen: ScreenContext, viewModel: DocumentsViewModel) {
    val library by viewModel.library.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val error by viewModel.error.collectAsState()
    // The system file picker; the document is read through the ContentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.import(it) }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Documents") },
                navigationIcon = { IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") } }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { picker.launch(DocumentProcessingService.SUPPORTED_MIME_TYPES) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Open file") }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            StatusLine(busy, error, viewModel::dismissError)
            if (library.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Open a PDF, text or Word (.docx) file to read, summarize and ask about it.", style = MaterialTheme.typography.bodyLarge)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(library, key = { it.id }) { document ->
                        ListItem(
                            modifier = Modifier.clickable { viewModel.open(document.id) },
                            headlineContent = { Text(document.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(describe(document)) },
                            trailingContent = {
                                IconButton(onClick = { viewModel.delete(document.id) }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
                            }
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

private fun describe(document: Document): String = buildString {
    append(document.mimeType.substringAfterLast('/').substringAfterLast('.').uppercase())
    document.pageCount?.let { append(" \u00b7 $it page${if (it == 1) "" else "s"}") }
    append(" \u00b7 ${document.fileSize / 1024} KB")
    if (document.extractedText == null) append(" \u00b7 not read yet")
    document.category?.let { append(" \u00b7 ${it.primaryCategory}") }
}

@Composable
private fun StatusLine(busy: String?, error: String?, onDismiss: () -> Unit) {
    busy?.let {
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(it)
        }
    }
    error?.let {
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DocumentScreen(viewModel: DocumentsViewModel, document: Document) {
    val busy by viewModel.busy.collectAsState()
    val error by viewModel.error.collectAsState()
    val summaries by viewModel.summaries.collectAsState()
    val answers by viewModel.answers.collectAsState()
    var question by rememberSaveable(document.id) { mutableStateOf("") }
    var showAll by rememberSaveable(document.id) { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(document.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { viewModel.close() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to documents") }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            StatusLine(busy, error, viewModel::dismissError)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(describe(document), style = MaterialTheme.typography.labelLarge)
                    if (document.visionPages.isNotEmpty()) {
                        Text(
                            "Pages ${document.visionPages.joinToString()} had no text layer and were read by the vision model.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { viewModel.summarize() }, enabled = busy == null) { Text("Summarize") }
                        OutlinedButton(onClick = { viewModel.extract() }, enabled = busy == null) { Text("Re-read text") }
                    }
                }
                summaries[document.id]?.let { summary ->
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Summary", style = MaterialTheme.typography.titleSmall)
                                Text(summary.summary)
                                summary.keyPoints.forEach { Text("\u2022 $it", style = MaterialTheme.typography.bodyMedium) }
                                Text("${summary.wordCount} words", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                items(answers[document.id].orEmpty(), key = { it.timestamp }) { answer ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Q: ${answer.question}", style = MaterialTheme.typography.titleSmall)
                            Text(answer.answer)
                        }
                    }
                }
                item {
                    Text("Text", style = MaterialTheme.typography.titleSmall)
                    val text = document.extractedText
                    when {
                        text == null -> Text("Not read yet.", style = MaterialTheme.typography.bodyMedium)
                        text.isBlank() -> Text("The document contains no text.", style = MaterialTheme.typography.bodyMedium)
                        text.length <= PREVIEW || showAll -> Text(text, style = MaterialTheme.typography.bodyMedium)
                        else -> Column {
                            Text(text.take(PREVIEW) + "\u2026", style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { showAll = true }) { Text("Show all ${text.length} characters") }
                        }
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Ask about this document") },
                    maxLines = 3
                )
                IconButton(
                    enabled = question.isNotBlank() && busy == null,
                    onClick = { viewModel.ask(question); question = "" }
                ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Ask") }
            }
        }
    }
}

private const val PREVIEW = 4000
