package org.ninelym.layla.taskmgr

import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask

/**
 * A kind of background task the user can create from the Tasks screen: a [DurableTaskRegistry]
 * handler [type] plus what the screen needs to describe it.
 */
data class AppTaskKind(
    /** Handler type registered with [DurableTaskRegistry]. */
    val type: String,
    /** Name shown to the user. */
    val label: String,
    /** What the task does. */
    val description: String,
    /** Whether the task needs a prompt ([AppTaskKinds.PARAM_PROMPT]). */
    val needsPrompt: Boolean = false
)

/**
 * The background tasks the app offers, and their handlers. [register] installs the handlers with
 * [DurableTaskRegistry] (done by the service container at startup, so WorkManager finds them in a
 * fresh process too); [run] runs the same handler in-process for "run now" tasks.
 */
class AppTaskKinds(
    /** Posts the result notification of a task; returns the notification id. */
    private val notify: suspend (title: String, body: String) -> Result<String>,
    /** Saves the cognitive engine's state. */
    private val saveEngine: suspend () -> Result<Unit>,
    /** Embeds memories that have no embedding yet; returns how many were embedded. */
    private val embedMemories: suspend () -> Result<Int>,
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() }
) {
    /** The task kinds, in the order the screen lists them. */
    val kinds: List<AppTaskKind> = listOf(
        AppTaskKind(
            ASK_MODEL, "Ask the model",
            "Sends your prompt to the configured model and shows the answer as a notification.",
            needsPrompt = true
        ),
        AppTaskKind(
            EMBED_MEMORIES, "Index memories",
            "Computes embeddings for saved memories that don't have one yet (e.g. saved while offline), for semantic search."
        ),
        AppTaskKind(
            SAVE_ENGINE, "Save cognitive engine",
            "Writes the cognitive engine's state to storage."
        )
    )

    /** Register every handler with [DurableTaskRegistry]. */
    fun register() {
        kinds.forEach { kind -> DurableTaskRegistry.register(kind.type) { params -> run(kind.type, params) } }
    }

    /** Run the handler of [type] with [params]; an unknown type or a failure gives an unsuccessful result. */
    suspend fun run(type: String, params: Map<String, String>): TaskResult = when (type) {
        ASK_MODEL -> {
            val prompt = params[PARAM_PROMPT]?.takeIf { it.isNotBlank() }
            if (prompt == null) TaskResult(false, "No prompt given")
            else {
                val answer = modelProvider().getOrThrow().ask(
                    "You are Layla, answering a request the user scheduled as a background task. Be concise.",
                    prompt
                ).getOrThrow()
                notify("Task: ${prompt.take(40)}", answer).getOrThrow()
                TaskResult(true, answer)
            }
        }
        EMBED_MEMORIES -> {
            val count = embedMemories().getOrThrow()
            TaskResult(true, "Indexed $count memor${if (count == 1) "y" else "ies"}")
        }
        SAVE_ENGINE -> {
            saveEngine().getOrThrow()
            TaskResult(true, "Cognitive engine saved")
        }
        else -> TaskResult(false, "Unknown task type '$type'")
    }

    /** Handler types and parameter names. */
    companion object {
        /** Ask the model a prompt and notify the answer. */
        const val ASK_MODEL = "app.ask-model"
        /** Embed memories without an embedding. */
        const val EMBED_MEMORIES = "app.embed-memories"
        /** Save the cognitive engine. */
        const val SAVE_ENGINE = "app.save-engine"
        /** Parameter: the prompt of [ASK_MODEL]. */
        const val PARAM_PROMPT = "prompt"
    }
}
