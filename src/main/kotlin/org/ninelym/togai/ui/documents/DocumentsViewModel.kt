package org.ninelym.togai.ui.documents

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.document.Document
import org.ninelym.layla.document.DocumentAnswer
import org.ninelym.layla.document.DocumentProcessingService
import org.ninelym.layla.document.DocumentSummary
import org.ninelym.togai.TogaiApplication

/**
 * State and actions of the Documents screen, backed by the app's [DocumentProcessingService]:
 * the library, the open document, its model-written summary and the answers to the user's
 * questions (summaries and answers last for the session).
 */
class DocumentsViewModel(private val documents: DocumentProcessingService) : ViewModel() {

    /** The library, newest first. */
    val library: StateFlow<List<Document>> = documents.documents
        .map { list -> list.sortedByDescending { it.createdAt } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _openId = MutableStateFlow<String?>(null)

    /** The open document, or null when the library is shown. */
    val open: StateFlow<Document?> = combine(documents.documents, _openId) { list, id -> list.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _busy = MutableStateFlow<String?>(null)

    /** What is being done right now (shown with a progress indicator), or null. */
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)

    /** The last failure, or null. */
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _summaries = MutableStateFlow<Map<String, DocumentSummary>>(emptyMap())

    /** Summaries made this session, by document id. */
    val summaries: StateFlow<Map<String, DocumentSummary>> = _summaries.asStateFlow()

    private val _answers = MutableStateFlow<Map<String, List<DocumentAnswer>>>(emptyMap())

    /** Questions asked this session and the model's answers, by document id. */
    val answers: StateFlow<Map<String, List<DocumentAnswer>>> = _answers.asStateFlow()

    private fun run(label: String, block: suspend () -> Unit) {
        if (_busy.value != null) return
        _busy.value = label
        _error.value = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: Exception) {
                _error.value = e.message ?: e.javaClass.simpleName
            } finally {
                _busy.value = null
            }
        }
    }

    /** Imports the document the user picked and opens it (extracting its text). */
    fun import(uri: Uri) = run("Reading document\u2026") {
        val document = documents.importDocument(uri).getOrThrow()
        _openId.value = document.id
        documents.extractText(document.id).getOrThrow()
    }

    /** Opens a document, extracting its text if that hasn't been done. */
    fun open(documentId: String) {
        _openId.value = documentId
        documents.openDocument(documentId)
        if (documents.getDocument(documentId)?.extractedText == null) {
            run("Reading document\u2026") { documents.extractText(documentId).getOrThrow() }
        }
    }

    /** Back to the library. */
    fun close() {
        _openId.value = null
        _error.value = null
    }

    /** Re-reads the open document's text. */
    fun extract() {
        val id = _openId.value ?: return
        run("Reading document\u2026") { documents.extractText(id).getOrThrow() }
    }

    /** Has the model summarize the open document. */
    fun summarize() {
        val id = _openId.value ?: return
        run("Summarizing\u2026") {
            val summary = documents.summarizeDocument(id).getOrThrow()
            _summaries.update { it + (id to summary) }
        }
    }

    /** Asks the model [question] about the open document. */
    fun ask(question: String) {
        val id = _openId.value ?: return
        if (question.isBlank()) return
        run("Answering\u2026") {
            val answer = documents.askQuestion(id, question.trim()).getOrThrow()
            _answers.update { it + (id to (it[id].orEmpty() + answer)) }
        }
    }

    /** Deletes a document from the library. */
    fun delete(documentId: String) = run("Deleting\u2026") {
        documents.deleteDocument(documentId).getOrThrow()
        if (_openId.value == documentId) _openId.value = null
    }

    /** Clears the error message. */
    fun dismissError() {
        _error.value = null
    }

    companion object {
        /** Creates the view model from the app's service container. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                DocumentsViewModel(app.layla.documentService)
            }
        }
    }
}
