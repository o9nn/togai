package org.ninelym.togai.text

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.text.TextProcessingService
import org.ninelym.togai.R
import org.ninelym.togai.TogaiApplication

/** State of the "Chat with text" window. */
data class ChatWithTextUiState(
    /** The selected/shared text, or null when the intent carried none. */
    val text: String?,
    /** The app the text came from, or null. */
    val source: SourceApp?,
    /** The question being typed. */
    val question: String = "",
    /** The model's answer so far (grows while streaming). */
    val answer: String = "",
    /** True while the model is answering. */
    val asking: Boolean = false,
    /** Why the last question failed, or null. */
    val error: String? = null,
    /** Confirmation (or failure) of the last "Remember" action, or null. */
    val saveMessage: String? = null
)

/**
 * "Chat with text": receives text from the text selection toolbar (`PROCESS_TEXT`) or the share
 * sheet (`SEND` text/plain), asks the configured model about it (an explanation first, then any
 * question the user types) and shows the streamed answer. The text or the answer can be saved as
 * memories. Without a configured, reachable model the window shows the model error; there is no
 * canned answer.
 */
class ChatWithTextActivity : ComponentActivity() {

    private val _state = MutableStateFlow(ChatWithTextUiState(text = null, source = null))

    /** What the window shows. */
    val state: StateFlow<ChatWithTextUiState> = _state

    private var askJob: Job? = null

    private val service: TextProcessingService
        get() = (application as TogaiApplication).layla.textProcessingService

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED) // nothing replaces the selected text
        val text = TextIntents.selectedText(intent)
        _state.value = ChatWithTextUiState(
            text = text,
            source = TextIntents.sourceApp(this),
            error = if (text == null) getString(R.string.text_action_no_text) else null
        )
        if (text != null) ask(null)
        setContent {
            TextActionTheme {
                val current by state.collectAsState()
                ChatWithTextContent(
                    state = current,
                    onQuestionChange = { q -> _state.update { it.copy(question = q) } },
                    onAsk = { ask(_state.value.question) },
                    onRememberText = { remember(answer = false) },
                    onRememberAnswer = { remember(answer = true) },
                    onClose = ::finish
                )
            }
        }
    }

    /** Ask the model [question] about the text (null: the default explanation request). */
    fun ask(question: String?) {
        val current = _state.value
        val text = current.text ?: return
        askJob?.cancel()
        _state.update { it.copy(answer = "", asking = true, error = null) }
        askJob = lifecycleScope.launch {
            val result = service.askAboutText(text, question, current.source?.display) { token ->
                _state.update { it.copy(answer = it.answer + token) }
            }
            _state.update { s ->
                result.fold(
                    onSuccess = { s.copy(answer = it, asking = false) },
                    onFailure = { s.copy(asking = false, error = getString(R.string.text_action_ask_failed, it.message ?: it.toString())) }
                )
            }
        }
    }

    /** Save the selected text ([answer] false) or the model's answer ([answer] true) as a memory. */
    fun remember(answer: Boolean) {
        val s = _state.value
        val content = (if (answer) s.answer else s.text)?.takeIf { it.isNotBlank() } ?: return
        lifecycleScope.launch {
            val label = s.source?.display
            val result = if (answer) {
                service.rememberText(content, sourcePackage = packageName,
                    sourceLabel = "Layla" + (label?.let { " (about text from $it)" } ?: ""), tags = listOf("answer"))
            } else {
                service.rememberText(content, s.source?.packageName, s.source?.label)
            }
            val message = result.fold(
                onSuccess = { outcome ->
                    getString(R.string.text_action_saved) +
                        (outcome.embeddingError?.let { " " + getString(R.string.text_action_semantic_pending, it) } ?: "")
                },
                onFailure = { getString(R.string.text_action_failed, it.message ?: it.toString()) }
            )
            _state.update { it.copy(saveMessage = message) }
        }
    }
}

/** The "Chat with text" window. */
@Composable
fun ChatWithTextContent(
    state: ChatWithTextUiState,
    onQuestionChange: (String) -> Unit,
    onAsk: () -> Unit,
    onRememberText: () -> Unit,
    onRememberAnswer: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        Modifier.padding(24.dp).heightIn(max = 640.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.text_action_chat_title), style = MaterialTheme.typography.titleLarge)
        state.source?.let {
            Text(stringResource(R.string.text_action_from, it.display), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.text?.let {
            Text("“$it”", style = MaterialTheme.typography.bodyMedium, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
        if (state.asking && state.answer.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.text_action_asking))
            }
        }
        if (state.answer.isNotEmpty()) SelectionContainer { Text(state.answer, style = MaterialTheme.typography.bodyLarge) }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.text != null) {
            OutlinedTextField(
                value = state.question,
                onValueChange = onQuestionChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.text_action_question_hint)) }
            )
            Button(onClick = onAsk, enabled = !state.asking) { Text(stringResource(R.string.text_action_ask)) }
        }
        state.saveMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (state.text != null) TextButton(onClick = onRememberText) { Text(stringResource(R.string.text_action_remember_text)) }
            if (state.answer.isNotEmpty() && !state.asking) {
                TextButton(onClick = onRememberAnswer) { Text(stringResource(R.string.text_action_remember_answer)) }
            }
            TextButton(onClick = onClose) { Text(stringResource(R.string.text_action_close)) }
        }
    }
}
