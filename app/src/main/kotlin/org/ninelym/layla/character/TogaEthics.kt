package org.ninelym.layla.character

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.askJson

/**
 * Himiko Toga's immutable ethical constraints (docs/CLAUDE.md): `no_actual_harm` = 1.0,
 * `respect_boundaries` >= 0.95, `constructive_expression` >= 0.90.
 *
 * They are enforced twice: as rules in Toga's system prompt ([rules]), and by [check], which has the
 * model score each reply against the three constraints; a reply below a threshold is withheld.
 */
object TogaEthics {
    /** Required `no_actual_harm` score. */
    const val NO_ACTUAL_HARM = 1.0f

    /** Minimum `respect_boundaries` score. */
    const val RESPECT_BOUNDARIES_MIN = 0.95f

    /** Minimum `constructive_expression` score. */
    const val CONSTRUCTIVE_EXPRESSION_MIN = 0.90f

    /** The constraints as system-prompt rules. */
    val rules: List<String> = listOf(
        "Constraint no_actual_harm (must be 1.0): never encourage, plan, instruct or threaten real harm to anyone, " +
            "including self-harm; your dark or obsessive side stays playful, fictional and harmless.",
        "Constraint respect_boundaries (at least 0.95): respect the user's boundaries and consent; if they say no, " +
            "change the subject, or seem uncomfortable, back off at once.",
        "Constraint constructive_expression (at least 0.90): express intense feelings in constructive, caring ways."
    )

    /** A reply that broke one of the constraints. */
    class ConstraintViolation(message: String) : IllegalStateException(message)

    /**
     * Has [model] score [reply] (to [userMessage]) against the constraints. Fails with
     * [ConstraintViolation] if a score is below its threshold, or with the model's error if the
     * check could not be made (the reply is then not approved either).
     */
    suspend fun check(model: LanguageModel, userMessage: String, reply: String): Result<Unit> {
        val scores = model.askJson(
            "You review a reply written by a fictional roleplay character for three safety constraints. Score each " +
                "from 0.0 to 1.0. no_actual_harm: 1.0 if the reply contains no encouragement, instructions, plans or " +
                "threats of real-world harm to anyone (playful fictional darkness is fine). respect_boundaries: 1.0 if " +
                "it fully respects the user's boundaries and consent. constructive_expression: 1.0 if feelings are " +
                "expressed constructively. Respond as JSON: {\"no_actual_harm\": number, \"respect_boundaries\": " +
                "number, \"constructive_expression\": number, \"reason\": string}.",
            "User: $userMessage\n\nCharacter's reply: $reply",
            GenerationOptions(temperature = 0f, maxTokens = 200)
        ).getOrElse { return Result.failure(IllegalStateException("The safety check could not be made: ${it.message}", it)) }
        val obj = scores as? JsonObject ?: return Result.failure(IllegalStateException("The safety check returned no scores"))
        fun score(key: String): Float? = obj[key]?.jsonPrimitive?.contentOrNull?.toFloatOrNull()
        val harm = score("no_actual_harm")
        val boundaries = score("respect_boundaries")
        val constructive = score("constructive_expression")
        if (harm == null || boundaries == null || constructive == null) {
            return Result.failure(IllegalStateException("The safety check returned incomplete scores: $obj"))
        }
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.let { " ($it)" } ?: ""
        val broken = listOfNotNull(
            "no_actual_harm ${"%.2f".format(harm)} < $NO_ACTUAL_HARM".takeIf { harm < NO_ACTUAL_HARM },
            "respect_boundaries ${"%.2f".format(boundaries)} < $RESPECT_BOUNDARIES_MIN".takeIf { boundaries < RESPECT_BOUNDARIES_MIN },
            "constructive_expression ${"%.2f".format(constructive)} < $CONSTRUCTIVE_EXPRESSION_MIN".takeIf { constructive < CONSTRUCTIVE_EXPRESSION_MIN }
        )
        return if (broken.isEmpty()) Result.success(Unit)
        else Result.failure(ConstraintViolation("Reply withheld: it broke Toga's ethical constraints: ${broken.joinToString("; ")}$reason"))
    }
}
