package org.ninelym.layla.cognition

import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.ProcessingResult
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.LinkType
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.chat.MessageState
import org.ninelym.layla.memory.LexicalRanker
import org.ninelym.layla.memory.MemoryEntry

/**
 * How chat and memories become hypergraph content (used by [CognitionService], under its lock):
 *
 * - a conversation is a CONCEPT atom `conv:<id>` named after its title;
 * - each finished message (state SENT, not blank) is an EVALUATION atom `msg:<id>` named
 *   `<role>: <text>` (the first [NAME_LENGTH] characters), linked `in` (MEMBERSHIP) to its
 *   conversation; an assistant reply is linked `answers` (IMPLICATION) to the user message before it;
 * - a saved memory is a NODE atom `memory:<id>#<text hash>` with high long-term importance (an
 *   edited memory gets a new atom, replacing the old one);
 * - the [MAX_CONCEPTS] most frequent content words of a message or memory are CONCEPT atoms
 *   `concept:<word>`, linked `mentions` (EVALUATION) from it. A concept mentioned again gets
 *   [STIMULUS] more short-term importance, which the ECAN cycle then spreads and decays.
 *
 * Messages that are still being generated or failed are left out until they are finished. Atoms
 * whose message, conversation or memory no longer exists are removed.
 */
class ChatCognitionMapping {

    private val known = HashSet<String>()

    /** Forget what was indexed and take [atomIds] (e.g. after a restore) as the current content. */
    fun reset(atomIds: Collection<String>) {
        known.clear()
        known.addAll(atomIds)
    }

    /** Add new messages of [conversations] and remove atoms of deleted ones. */
    fun syncConversations(engine: CognitiveEngine, conversations: Collection<Conversation>): IngestReport {
        var report = IngestReport()
        val presentMessages = HashSet<String>()
        val presentConversations = HashSet<String>()
        conversations.forEach { conversation ->
            val convId = CONVERSATION + conversation.id
            presentConversations += convId
            val finished = conversation.messages.filter { it.state == MessageState.SENT && it.content.isNotBlank() }
            if (finished.isEmpty()) return@forEach
            if (convId !in known) {
                report += addAtom(engine, convId, AtomType.CONCEPT, "conversation: ${conversation.title}", sti = 0.3f, lti = 0.4f)
            }
            var lastUser: Message? = null
            conversation.messages.forEach { message ->
                val finishedMessage = message.state == MessageState.SENT && message.content.isNotBlank()
                if (finishedMessage) {
                    val id = MESSAGE + message.id
                    presentMessages += id
                    if (id !in known) {
                        report += addAtom(
                            engine, id, AtomType.EVALUATION,
                            "${message.role.name.lowercase()}: ${message.content.trim().take(NAME_LENGTH)}",
                            sti = 0.6f, lti = 0.2f, strength = 1f, confidence = 0.9f
                        )
                        report += link(engine, id, convId, "in", LinkType.MEMBERSHIP)
                        if (message.role == MessageRole.ASSISTANT) {
                            lastUser?.let { user -> report += link(engine, id, MESSAGE + user.id, "answers", LinkType.IMPLICATION) }
                        }
                        report += mentions(engine, id, message.content)
                    }
                }
                if (message.role == MessageRole.USER) lastUser = message.takeIf { finishedMessage }
            }
        }
        report += removeMissing(engine, MESSAGE, presentMessages)
        report += removeMissing(engine, CONVERSATION, presentConversations)
        return report
    }

    /** Add new or edited [memories] and remove atoms of deleted ones. */
    fun syncMemories(engine: CognitiveEngine, memories: List<MemoryEntry>): IngestReport {
        var report = IngestReport()
        val present = HashSet<String>()
        memories.forEach { memory ->
            // The id includes a hash of the text, so an edited memory replaces its old atom and links
            val id = memoryAtomId(memory)
            present += id
            if (id !in known) {
                report += addAtom(engine, id, AtomType.NODE, "memory: ${memory.content.trim().take(NAME_LENGTH)}",
                    sti = 0.5f, lti = 0.8f, strength = 1f, confidence = 0.95f)
                report += mentions(engine, id, memory.content + " " + memory.tags.joinToString(" "))
            }
        }
        report += removeMissing(engine, MEMORY, present)
        return report
    }

    private fun mentions(engine: CognitiveEngine, sourceId: String, text: String): IngestReport {
        var report = IngestReport()
        concepts(text).forEach { word ->
            val conceptId = CONCEPT + word
            report += if (conceptId in known) stimulate(engine, conceptId) else addAtom(engine, conceptId, AtomType.CONCEPT, word, sti = 0.5f, lti = 0.3f)
            report += link(engine, sourceId, conceptId, "mentions", LinkType.EVALUATION)
        }
        return report
    }

    private fun addAtom(
        engine: CognitiveEngine, id: String, type: AtomType, name: String,
        sti: Float, lti: Float, strength: Float = 0.8f, confidence: Float = 0.5f
    ): IngestReport {
        val added = engine.addAtom(id, type, name, strength, confidence, sti, lti) is ProcessingResult.Success
        known += id
        return if (added) IngestReport(addedAtoms = 1) else IngestReport()
    }

    private fun link(engine: CognitiveEngine, source: String, target: String, label: String, type: LinkType): IngestReport =
        if (engine.addLink(source, target, label, type) is ProcessingResult.Success) IngestReport(addedLinks = 1) else IngestReport()

    /**
     * Raise an existing atom's STI by [STIMULUS] (and LTI slightly). The engine has no in-place
     * update, so the atom is replaced under the same id, which keeps its links valid.
     */
    private fun stimulate(engine: CognitiveEngine, id: String): IngestReport {
        val atom: Atom = engine.findAtoms { it.id == id }.firstOrNull() ?: return IngestReport()
        engine.removeAtom(id)
        engine.addAtom(
            id, atom.type, atom.name, atom.truthValue.strength, atom.truthValue.confidence,
            atom.attentionValue.sti + STIMULUS, (atom.attentionValue.lti + LTI_STIMULUS).coerceAtMost(1f)
        )
        return IngestReport(stimulatedAtoms = 1)
    }

    private fun removeMissing(engine: CognitiveEngine, prefix: String, present: Set<String>): IngestReport {
        val gone = known.filter { it.startsWith(prefix) && it !in present }
        var removed = 0
        gone.forEach { id ->
            if (engine.removeAtom(id)) removed++
            known -= id
        }
        return IngestReport(removedAtoms = removed)
    }

    /** Ids and limits. */
    companion object {
        /** Id prefix of conversation atoms. */
        const val CONVERSATION = "conv:"
        /** Id prefix of message atoms. */
        const val MESSAGE = "msg:"
        /** Id prefix of memory atoms. */
        const val MEMORY = "memory:"
        /** Id prefix of concept atoms. */
        const val CONCEPT = "concept:"
        /** Characters of text kept in a message or memory atom's name. */
        const val NAME_LENGTH = 120
        /** Concepts taken from one message or memory. */
        const val MAX_CONCEPTS = 5
        /** STI added to a concept each time it is mentioned again. */
        const val STIMULUS = 0.1f
        private const val LTI_STIMULUS = 0.02f

        /** Function words and chat filler that say nothing about the topic. */
        private val STOP_WORDS = setOf(
            "about", "after", "again", "all", "also", "any", "because", "been", "before", "being", "between", "both",
            "but", "can", "could", "did", "does", "doing", "down", "each", "few", "from", "further", "had", "has",
            "have", "having", "her", "here", "hers", "him", "his", "into", "its", "just", "more", "most", "much",
            "not", "now", "only", "other", "our", "out", "over", "own", "same", "she", "should", "some", "such",
            "than", "then", "there", "their", "them", "these", "they", "those", "through", "too", "under", "until",
            "very", "were", "when", "where", "which", "while", "who", "whom", "why", "will", "would", "your",
            "yours", "get", "got", "like", "one", "two", "three", "let", "make", "may", "might", "must", "need",
            "say", "said", "see", "use", "used", "way", "well", "yes", "yeah", "okay", "please", "thanks", "thank",
            "hello", "sure", "really", "goes", "don", "can't", "don't", "i'm", "it's", "know", "think", "want"
        )

        /** The atom id of [memory] in its current wording. */
        fun memoryAtomId(memory: MemoryEntry): String =
            MEMORY + memory.id + "#" + Integer.toHexString((memory.content + "\u0000" + memory.tags.joinToString("\u0000")).hashCode())

        /** Whether [atomId] is a concept atom. */
        fun isConcept(atomId: String): Boolean = atomId.startsWith(CONCEPT)

        /**
         * The [MAX_CONCEPTS] most frequent content words of [text] (stop words and words shorter
         * than three letters or made of digits only are skipped), ties in order of appearance.
         */
        fun concepts(text: String): List<String> {
            val words = LexicalRanker.tokens(text).filter { it.length >= 3 && !it.all(Char::isDigit) && it !in STOP_WORDS }
            val firstSeen = HashMap<String, Int>()
            words.forEachIndexed { i, w -> firstSeen.putIfAbsent(w, i) }
            return words.groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { firstSeen[it.key] })
                .take(MAX_CONCEPTS)
                .map { it.key }
        }
    }
}
