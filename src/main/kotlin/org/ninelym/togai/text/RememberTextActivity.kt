package org.ninelym.togai.text

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.ninelym.layla.memory.MemoryEntry
import org.ninelym.layla.text.TextProcessingService
import org.ninelym.togai.R
import org.ninelym.togai.TogaiApplication

/** What [RememberTextActivity] is showing. */
sealed class RememberUiState {
    /** The memory is being stored. */
    object Saving : RememberUiState()

    /** Stored; [embeddingError] is why it isn't semantically indexed yet, or null. */
    data class Saved(val entry: MemoryEntry, val embeddingError: String?) : RememberUiState()

    /** The user undid the save. */
    object Removed : RememberUiState()

    /** Nothing could be stored, because of [message]. */
    data class Failed(val message: String) : RememberUiState()
}

/**
 * "Remember this": receives text from the text selection toolbar (`PROCESS_TEXT`) or the share
 * sheet (`SEND` text/plain), stores it as a memory with the app it came from, and confirms in a
 * small floating window (with Undo). The text in the calling app is never replaced.
 */
class RememberTextActivity : ComponentActivity() {

    private val _state = MutableStateFlow<RememberUiState>(RememberUiState.Saving)

    /** Progress and outcome of the save, as shown on screen. */
    val state: StateFlow<RememberUiState> = _state

    /** The source app resolved from the launching intent, or null when unknown. */
    var source: SourceApp? = null
        private set

    private val service: TextProcessingService
        get() = (application as TogaiApplication).layla.textProcessingService

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED) // nothing replaces the selected text
        source = TextIntents.sourceApp(this)
        val text = TextIntents.selectedText(intent)
        if (text == null) {
            _state.value = RememberUiState.Failed(getString(R.string.text_action_no_text))
        } else if (savedInstanceState != null) {
            // Recreated after the save already ran (e.g. process death): don't save twice
            finish()
            return
        } else {
            lifecycleScope.launch {
                _state.value = service.rememberText(text, source?.packageName, source?.label).fold(
                    onSuccess = { RememberUiState.Saved(it.entry, it.embeddingError) },
                    onFailure = { RememberUiState.Failed(getString(R.string.text_action_failed, it.message ?: it.toString())) }
                )
            }
        }
        setContent {
            TextActionTheme {
                val current by state.collectAsState()
                RememberTextContent(current, onUndo = ::undo, onDone = ::finish)
            }
        }
    }

    private fun undo() {
        val saved = _state.value as? RememberUiState.Saved ?: return
        lifecycleScope.launch {
            (application as TogaiApplication).layla.memoryStore.delete(saved.entry.id)
            _state.value = RememberUiState.Removed
            finish()
        }
    }
}

/** Material theme for the text action windows, following the system dark mode. */
@Composable
fun TextActionTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp, content = content)
    }
}

/** The confirmation window of "Remember this". */
@Composable
fun RememberTextContent(state: RememberUiState, onUndo: () -> Unit, onDone: () -> Unit) {
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.text_action_remember_title), style = MaterialTheme.typography.titleLarge)
        when (state) {
            RememberUiState.Saving -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.text_action_saving))
            }
            is RememberUiState.Saved -> {
                val from = state.entry.sourceDisplay
                Text(if (from != null) stringResource(R.string.text_action_saved_from, from) else stringResource(R.string.text_action_saved))
                Text(state.entry.content, style = MaterialTheme.typography.bodyMedium, maxLines = 6, overflow = TextOverflow.Ellipsis)
                state.embeddingError?.let {
                    Text(stringResource(R.string.text_action_semantic_pending, it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            RememberUiState.Removed -> Text(stringResource(R.string.text_action_removed))
            is RememberUiState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (state is RememberUiState.Saved) TextButton(onClick = onUndo) { Text(stringResource(R.string.text_action_undo)) }
            TextButton(onClick = onDone, enabled = state != RememberUiState.Saving) { Text(stringResource(R.string.text_action_done)) }
        }
    }
}
