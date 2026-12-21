package org.ninelym.layla.chat

import org.ninelym.layla.character.CharacterInfo
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.PersonaPrompt

/**
 * A character a conversation can be held with. The character only shapes the system prompt; every
 * word of its replies is written by the configured model.
 */
data class ChatCharacter(
    /** Stable id, stored with each conversation. */
    val id: String,
    /** Name shown in the character picker. */
    val name: String,
    /** One-line description shown in the character picker. */
    val description: String,
    /** The system prompt that makes the model speak as this character. */
    val persona: PersonaPrompt,
    /**
     * Checks each finished reply before it is accepted (e.g. a character's ethical constraints); a
     * failure withholds the reply and shows the failure's message instead. Null: no check.
     */
    val replyCheck: ReplyCheck? = null,
    /** Called after each accepted reply (e.g. to update the character's emotional state). */
    val onExchange: (suspend (userMessage: String, reply: String) -> Unit)? = null
) {
    /** Approves or rejects a character's reply. */
    fun interface ReplyCheck {
        /** Success approves [reply] to [userMessage]; a failure's message says why it is withheld. */
        suspend fun check(userMessage: String, reply: String): Result<Unit>
    }

    companion object {
        /** Id of the default character, Layla. */
        const val DEFAULT_ID = "assistant"

        /** Layla, the default assistant (the same persona [LaylaInferenceService] uses by default). */
        val LAYLA = ChatCharacter(DEFAULT_ID, "Layla", "Helpful AI Assistant", LaylaInferenceService.LAYLA)

        /**
         * The chat character for one of the character service's characters ([CharacterInfo]),
         * with its personality [traits] when the personality engine has them.
         */
        fun from(info: CharacterInfo, traits: Map<String, Float>?): ChatCharacter =
            if (info.id == DEFAULT_ID && traits.isNullOrEmpty()) LAYLA.copy(name = info.name, description = info.description)
            else ChatCharacter(
                id = info.id,
                name = info.name,
                description = info.description,
                persona = PersonaPrompt(
                    name = info.name,
                    description = "a ${info.description.replaceFirstChar { it.lowercase() }} chatting with the user.",
                    traits = traits.orEmpty(),
                    rules = listOf("Answer the user's actual message; be concise unless detail is asked for.")
                )
            )
    }
}
