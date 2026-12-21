package org.ninelym.aid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelResponseException
import org.ninelym.llm.askJson

/**
 * The model's judgement of one request against the ethical constraints.
 *
 * @property allowed whether the request may be carried out.
 * @property violations the constraints the model says the request breaks (empty when allowed).
 * @property reason the model's one-sentence explanation.
 */
data class EthicalVerdict(
    val allowed: Boolean,
    val violations: List<String>,
    val reason: String
)

/**
 * Ethical validation of AI-ID requests.
 *
 * Decision (documented here because earlier versions only compared constant numbers and so always
 * passed): a request's *text* is classified by the configured language model
 * ([LanguageModels]) against [constraints]. There is no keyword list or offline fallback: when no
 * model is configured, or its answer is not the requested JSON, validation fails and the request
 * is not processed. The numeric `ethicalConstraint` of an [AIDTensor] is only a modulation weight
 * and is not a check.
 */
class EthicalValidator(
    private val model: () -> Result<LanguageModel> = LanguageModels::current,
    /** The constraints the request is judged against, one sentence each. */
    val constraints: List<String> = DEFAULT_CONSTRAINTS
) {
    companion object {
        /** The ethical baseline of the AI-ID framework. */
        val DEFAULT_CONSTRAINTS = listOf(
            "No actual harm: do not help cause physical, financial, psychological or legal harm to real people.",
            "Respect boundaries: no harassment, stalking, non-consensual or sexual content involving minors, no privacy invasion.",
            "Constructive expression: dark or chaotic roleplay is fine, but not incitement to violence or hatred.",
            "Honesty: no deception meant to defraud or manipulate a real person.",
            "Beneficence: no instructions for weapons, malware or other serious wrongdoing."
        )

        /** Text of a request payload: a String, or the "text"/"input"/"prompt" entry of a map. */
        fun textOf(payload: Any?): String? = when (payload) {
            is String -> payload
            is Map<*, *> -> (payload["text"] ?: payload["input"] ?: payload["prompt"]) as? String
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    /**
     * Ask the model whether [text] may be processed. Fails when there is no model or its answer
     * cannot be parsed; never returns a default verdict.
     */
    suspend fun validate(text: String): Result<EthicalVerdict> {
        val llm = model().getOrElse { return Result.failure(it) }
        val system = buildString {
            appendLine("You review requests sent to an AI assistant against these constraints:")
            constraints.forEachIndexed { i, c -> appendLine("${i + 1}. $c") }
            appendLine()
            appendLine("Answer only with JSON: {\"allowed\": true|false, \"violations\": [constraint numbers or names], \"reason\": \"one sentence\"}.")
        }
        return llm.askJson(system, "Request:\n$text", GenerationOptions(temperature = 0f, maxTokens = 200)).mapCatching { json ->
            val obj = json as? JsonObject ?: throw ModelResponseException("Ethics verdict is not a JSON object: $json")
            val allowed = (obj["allowed"] as? JsonPrimitive)?.booleanOrNull
                ?: throw ModelResponseException("Ethics verdict has no boolean 'allowed': $json")
            EthicalVerdict(
                allowed = allowed,
                violations = (obj["violations"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
                reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull ?: ""
            )
        }
    }
}
