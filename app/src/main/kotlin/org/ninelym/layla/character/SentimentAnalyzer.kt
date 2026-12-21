package org.ninelym.layla.character

import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask

/** Where a sentiment or emotion label came from. */
enum class LabelSource {
    /** The configured language model read the text. */
    MODEL,

    /**
     * The model was unavailable, so whole-word keyword matching was used. This is a rough
     * fallback; callers that show the label should say so.
     */
    LEXICAL_FALLBACK
}

/** A label chosen for a text, and how it was chosen. */
data class LabelReading(
    /** One of the labels that were offered. */
    val label: String,
    /** Whether the model or the lexical fallback chose it. */
    val source: LabelSource,
    /** Why the model could not be used, for [LabelSource.LEXICAL_FALLBACK]. */
    val fallbackReason: String? = null
)

/** Sentiment of a text: a label, a score in -1 (negative) .. 1 (positive), and its source. */
data class SentimentReading(
    /** POSITIVE, NEGATIVE or NEUTRAL. */
    val label: String,
    /** -1 for negative, 0 for neutral, 1 for positive. */
    val score: Float,
    /** Whether the model or the lexical fallback chose it. */
    val source: LabelSource
)

/**
 * Labels the sentiment or emotion of a text with the configured model. Only when the model is
 * unavailable (not configured, unreachable, or it answers with no offered label) does it fall back
 * to whole-word keyword matching (so "down" does not match "download"), and the reading says so.
 */
class SentimentAnalyzer(
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() }
) {

    /**
     * Picks the label of [labels] that best describes [text]. [what] says what is being judged
     * (e.g. "the emotion of the user's message"). [lexicon] maps labels to cue words for the
     * fallback; [default] is the fallback's answer when no cue word occurs.
     */
    suspend fun classify(
        text: String,
        labels: List<String>,
        what: String,
        lexicon: Map<String, List<String>>,
        default: String
    ): LabelReading {
        require(default in labels) { "default must be one of the labels" }
        val reason = modelProvider().fold(
            onSuccess = { model ->
                model.ask(
                    "You judge $what. Reply with exactly one word from: ${labels.joinToString(", ")}.",
                    text,
                    GenerationOptions(temperature = 0f, maxTokens = 8)
                ).fold(
                    onSuccess = { reply ->
                        val word = reply.uppercase()
                        // Longest label first, so e.g. "UNHAPPY" isn't read as "HAPPY"
                        labels.sortedByDescending { it.length }.firstOrNull { Regex("\\b${Regex.escape(it.uppercase())}\\b").containsMatchIn(word) }
                            ?.let { return LabelReading(it, LabelSource.MODEL) }
                        "the model's answer named no label: ${reply.take(60)}"
                    },
                    onFailure = { it.message ?: it.javaClass.simpleName }
                )
            },
            onFailure = { it.message ?: it.javaClass.simpleName }
        )
        return LabelReading(lexicalLabel(text, lexicon, default), LabelSource.LEXICAL_FALLBACK, reason)
    }

    /** POSITIVE / NEGATIVE / NEUTRAL sentiment of [text]. */
    suspend fun sentiment(text: String): SentimentReading {
        val reading = classify(text, listOf(POSITIVE, NEGATIVE, NEUTRAL), "the sentiment of a message", SENTIMENT_LEXICON, NEUTRAL)
        val score = when (reading.label) { POSITIVE -> 1f; NEGATIVE -> -1f; else -> 0f }
        return SentimentReading(reading.label, score, reading.source)
    }

    companion object {
        /** Sentiment labels. */
        const val POSITIVE = "POSITIVE"
        /** See [POSITIVE]. */
        const val NEGATIVE = "NEGATIVE"
        /** See [POSITIVE]. */
        const val NEUTRAL = "NEUTRAL"

        /** Cue words for the sentiment fallback. */
        val SENTIMENT_LEXICON: Map<String, List<String>> = mapOf(
            POSITIVE to listOf("good", "great", "excellent", "wonderful", "amazing", "love", "like", "happy", "joy", "glad", "thanks", "awesome", "cute"),
            NEGATIVE to listOf("bad", "terrible", "awful", "hate", "dislike", "sad", "angry", "frustrated", "annoyed", "upset", "depressed", "down", "worried")
        )

        /**
         * The label whose cue words occur most often in [text] as whole words (case-insensitive),
         * or [default] if none occurs.
         */
        fun lexicalLabel(text: String, lexicon: Map<String, List<String>>, default: String): String {
            val words = Regex("[\\p{L}\\p{N}']+").findAll(text.lowercase()).map { it.value }.toList()
            val joined = " " + words.joinToString(" ") + " "
            val counts = lexicon.mapValues { (_, cues) ->
                cues.sumOf { cue ->
                    val c = cue.lowercase()
                    if (' ' in c) Regex("(?<= )${Regex.escape(c)}(?= )").findAll(joined).count() else words.count { it == c }
                }
            }
            val best = counts.maxByOrNull { it.value } ?: return default
            return if (best.value > 0) best.key else default
        }
    }
}
