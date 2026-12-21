package org.ninecog.cognitive.scheme

import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.HyperLink
import org.ninecog.cognitive.hypergraph.LinkType
import org.ninecog.cognitive.hypergraph.TruthValue

/**
 * A small Scheme-like language for writing hypergraph content.
 *
 * Supported subset (everything else is rejected with [SchemeSyntaxException]):
 *
 * - A program is a sequence of expressions. Comments start with `;` and run to the end of the line.
 * - A **symbol** (any token other than parentheses) evaluates to the atom bound to it by `define`,
 *   or else to the concept atom of that name (created on first use). A symbol in operator position
 *   that is not one of the forms below is an error.
 * - `(concept NAME)` evaluates to the CONCEPT atom named NAME, id `concept:NAME`. A concept is
 *   created once; later references reuse it.
 * - `(inherit A B [TV])`, `(similar A B [TV])`, `(implies A B [TV])`: A and B are expressions
 *   (symbols or nested forms). Each creates a relation atom (type INHERITANCE / SIMILARITY /
 *   IMPLICATION, id `inherit:A:B` / `similar:A:B` / `implies:A:B` using the operands' names) and a
 *   [HyperLink] of the matching [LinkType] whose targets are the operands' atom ids, in order. The
 *   relation evaluates to its relation atom, so relations can be nested (e.g. an implication
 *   between two inheritances). `similar` is symmetric: its operands are stored in name order.
 * - The optional TV is `(stv STRENGTH CONFIDENCE)` with both numbers in 0..1; it becomes the
 *   relation atom's truth value and STRENGTH the link strength. Without it the truth value is
 *   [TruthValue.TRUE] and the link strength 1.
 * - `(define NAME EXPR)` evaluates EXPR and binds NAME to its atom for the rest of this grammar
 *   instance's lifetime (bindings persist across calls); it evaluates to that atom.
 *   `(define NAME)` binds NAME to the concept NAME.
 *
 * Numbers, strings, quoting, lambdas, `let` and arithmetic are not part of the language. Ids are
 * deterministic, so evaluating the same text twice yields the same atoms and links.
 */
class SchemeCognitiveGrammar {

    /** Names bound by `define`, kept across calls on this instance. */
    private val environment = linkedMapOf<String, Atom>()

    /**
     * Parse and evaluate [expression]; returns the atoms it creates or references, each once, in
     * first-use order (operands before the relation that uses them). Throws
     * [SchemeSyntaxException] for text outside the supported subset.
     */
    fun parseExpression(expression: String): List<Atom> = parseProgram(expression).atoms

    /**
     * Parse and evaluate [expression]: the atoms (as in [parseExpression]) plus the links the
     * relation forms create. Nothing is added to any hypergraph; the caller adds the result
     * (see [org.ninecog.cognitive.CognitiveEngine.processSchemeExpression]).
     */
    fun parseProgram(expression: String): SchemeProgram {
        val reader = Reader(tokenize(expression))
        val context = EvalContext()
        while (reader.hasNext()) {
            context.eval(reader.readExpression())
        }
        return SchemeProgram(context.atoms.values.toList(), context.links.values.toList())
    }

    /** The atom [name] is bound to by `define`, or null. */
    fun lookup(name: String): Atom? = environment[name]

    /** Names currently bound by `define`, with their atoms. */
    fun bindings(): Map<String, Atom> = environment.toMap()

    /**
     * Render [atoms] as text: concepts as their (bare) name and relation atoms as the relation
     * form that produces them, both of which parse back to the same atoms. PREDICATE and
     * EVALUATION atoms are rendered as `(NAME)` and `(eval NAME)`, and other types as their name;
     * those forms are not part of the language and do not parse back.
     */
    fun atomsToExpression(atoms: List<Atom>): String {
        if (atoms.isEmpty()) return "()"
        return atoms.joinToString(" ", "(", ")") { atom ->
            when (atom.type) {
                AtomType.INHERITANCE -> relationText("inherit", atom.name, "->")
                AtomType.SIMILARITY -> relationText("similar", atom.name, "<->")
                AtomType.IMPLICATION -> relationText("implies", atom.name, "=>")
                AtomType.PREDICATE -> "(${atom.name})"
                AtomType.EVALUATION -> "(eval ${atom.name})"
                else -> atom.name
            }
        }
    }

    /**
     * Evaluate a single form given as an operator and symbol arguments, e.g.
     * `evaluateOperation("inherit", listOf("dog", "animal"))`; returns the resulting atom, or null
     * when the operator is unknown or the arity is wrong. Links are not returned; use
     * [parseProgram] for those.
     */
    fun evaluateOperation(operation: String, args: List<String>): Atom? {
        val form = SExpr.ListExpr(listOf(SExpr.Symbol(operation)) + args.map { SExpr.Symbol(it) })
        return try {
            EvalContext().eval(form)
        } catch (e: SchemeSyntaxException) {
            null
        }
    }

    private fun relationText(op: String, name: String, separator: String): String {
        val parts = name.split(separator, limit = 2)
        return if (parts.size == 2) "($op ${parts[0]} ${parts[1]})" else "($op $name)"
    }

    private fun tokenize(expression: String): List<String> {
        val withoutComments = expression.lineSequence().joinToString("\n") { it.substringBefore(';') }
        return withoutComments
            .replace("(", " ( ")
            .replace(")", " ) ")
            .trim()
            .split("\\s+".toRegex())
            .filter { it.isNotEmpty() }
    }

    /** Parsed expression tree. */
    private sealed class SExpr {
        data class Symbol(val name: String) : SExpr()
        data class ListExpr(val items: List<SExpr>) : SExpr()
    }

    private class Reader(private val tokens: List<String>) {
        private var position = 0

        fun hasNext(): Boolean = position < tokens.size

        fun readExpression(): SExpr {
            if (!hasNext()) throw SchemeSyntaxException("unexpected end of input")
            val token = tokens[position++]
            return when (token) {
                "(" -> {
                    val items = mutableListOf<SExpr>()
                    while (true) {
                        if (!hasNext()) throw SchemeSyntaxException("missing ')'")
                        if (tokens[position] == ")") {
                            position++
                            break
                        }
                        items += readExpression()
                    }
                    SExpr.ListExpr(items)
                }
                ")" -> throw SchemeSyntaxException("unexpected ')'")
                else -> SExpr.Symbol(token)
            }
        }
    }

    /** Evaluation of one program: collects the atoms and links it produces. */
    private inner class EvalContext {
        val atoms = linkedMapOf<String, Atom>()
        val links = linkedMapOf<String, HyperLink>()

        private fun record(atom: Atom): Atom {
            atoms.putIfAbsent(atom.id, atom)
            return atom
        }

        private fun concept(name: String): Atom = record(
            Atom(id = "concept:$name", type = AtomType.CONCEPT, name = name, truthValue = TruthValue.DEFAULT)
        )

        fun eval(expr: SExpr): Atom = when (expr) {
            is SExpr.Symbol -> environment[expr.name]?.let { record(it) } ?: concept(expr.name)
            is SExpr.ListExpr -> evalForm(expr)
        }

        private fun evalForm(form: SExpr.ListExpr): Atom {
            val head = form.items.firstOrNull() as? SExpr.Symbol
                ?: throw SchemeSyntaxException("a form must start with an operator symbol")
            val args = form.items.drop(1)
            return when (head.name.lowercase()) {
                "concept" -> {
                    val name = args.singleOrNull() as? SExpr.Symbol
                        ?: throw SchemeSyntaxException("(concept NAME) takes one symbol")
                    concept(name.name)
                }
                "inherit" -> relation(args, "inherit", AtomType.INHERITANCE, LinkType.INHERITANCE, "->", symmetric = false)
                "similar" -> relation(args, "similar", AtomType.SIMILARITY, LinkType.SIMILARITY, "<->", symmetric = true)
                "implies" -> relation(args, "implies", AtomType.IMPLICATION, LinkType.IMPLICATION, "=>", symmetric = false)
                "define" -> {
                    val name = args.firstOrNull() as? SExpr.Symbol
                        ?: throw SchemeSyntaxException("(define NAME [EXPR]) needs a symbol name")
                    if (args.size > 2) throw SchemeSyntaxException("(define NAME [EXPR]) takes at most two arguments")
                    val value = if (args.size == 2) eval(args[1]) else concept(name.name)
                    environment[name.name] = value
                    value
                }
                else -> throw SchemeSyntaxException("unknown form '${head.name}'")
            }
        }

        private fun relation(
            args: List<SExpr>,
            op: String,
            atomType: AtomType,
            linkType: LinkType,
            separator: String,
            symmetric: Boolean
        ): Atom {
            if (args.size !in 2..3) throw SchemeSyntaxException("($op A B [(stv S C)]) takes two operands")
            val truth = if (args.size == 3) parseStv(args[2]) else TruthValue.TRUE
            var first = eval(args[0])
            var second = eval(args[1])
            if (first.id == second.id) throw SchemeSyntaxException("($op ...) needs two distinct operands")
            if (symmetric && second.name < first.name) {
                val swap = first
                first = second
                second = swap
            }
            val relationAtom = record(
                Atom(
                    id = "$op:${first.name}:${second.name}",
                    type = atomType,
                    name = "${first.name}$separator${second.name}",
                    truthValue = truth
                )
            )
            val link = HyperLink(
                id = "link:$op:${first.id}:${second.id}",
                type = linkType,
                targets = listOf(first.id, second.id),
                strength = truth.strength
            )
            links.putIfAbsent(link.id, link)
            return relationAtom
        }

        private fun parseStv(expr: SExpr): TruthValue {
            val items = (expr as? SExpr.ListExpr)?.items
            val head = (items?.firstOrNull() as? SExpr.Symbol)?.name
            if (items == null || head != "stv" || items.size != 3) {
                throw SchemeSyntaxException("truth value must be (stv STRENGTH CONFIDENCE)")
            }
            val numbers = items.drop(1).map {
                (it as? SExpr.Symbol)?.name?.toFloatOrNull()
                    ?: throw SchemeSyntaxException("stv values must be numbers")
            }
            val tv = TruthValue(numbers[0], numbers[1])
            if (!tv.isValid()) throw SchemeSyntaxException("stv values must be within 0..1")
            return tv
        }
    }
}

/** Result of [SchemeCognitiveGrammar.parseProgram]: atoms created or referenced, and links created. */
data class SchemeProgram(
    val atoms: List<Atom>,
    val links: List<HyperLink>
)

/** Text outside the language [SchemeCognitiveGrammar] supports (unknown form, bad arity, unbalanced parentheses). */
class SchemeSyntaxException(message: String) : IllegalArgumentException(message)

/**
 * Microservice interface for cognitive grammar operations
 */
interface CognitiveGrammarService {
    /** Parses the Scheme [expression] into hypergraph atoms. */
    fun parseToAtoms(expression: String): List<Atom>
    /** Renders [atoms] back into Scheme text. */
    fun atomsToScheme(atoms: List<Atom>): String
    /** Reduces [expression] to a single atom, or null; [CognitiveGrammarServiceImpl] returns the first parsed atom. */
    fun evaluateExpression(expression: String): Atom?
    /** Checks [expression]; [CognitiveGrammarServiceImpl] returns true when it parses and every atom has valid truth and attention values. */
    fun validateSyntax(expression: String): Boolean
}

/**
 * ML Primitive representation for bidirectional translation
 * 
 * Represents machine learning model primitives (embeddings, activations, etc.)
 * that can be translated to/from AtomSpace hypergraph patterns
 */
data class MLPrimitive(
    val id: String,
    val type: MLPrimitiveType,
    val embedding: FloatArray,
    val metadata: Map<String, Any> = emptyMap()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as MLPrimitive
        return id == other.id && type == other.type && embedding.contentEquals(other.embedding)
    }
    
    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + embedding.contentHashCode()
        return result
    }
}

/**
 * Types of ML primitives that can be encoded in hypergraph
 */
enum class MLPrimitiveType {
    EMBEDDING,      // Dense vector embeddings
    ACTIVATION,     // Neural network activations
    ATTENTION,      // Attention weights
    HIDDEN_STATE,   // RNN/LSTM hidden states
    FEATURE_MAP,    // CNN feature maps
    TOKEN,          // Tokenized text/data
    LOGIT           // Model output logits
}

/**
 * Bidirectional translation service between ML primitives and AtomSpace
 */
class MLAtomSpaceTranslator {
    
    /**
     * Translate ML primitive to AtomSpace hypergraph atoms
     */
    fun mlToAtomSpace(primitive: MLPrimitive): List<Atom> {
        val atoms = mutableListOf<Atom>()
        
        // Create concept atom for the primitive
        val conceptAtom = Atom(
            id = primitive.id,
            type = AtomType.CONCEPT,
            name = "${primitive.type.name}_${primitive.id}",
            truthValue = TruthValue.DEFAULT,
            attentionValue = computeAttentionFromEmbedding(primitive.embedding)
        )
        atoms.add(conceptAtom)
        
        // Create evaluation atoms for embedding dimensions
        val dimensionAtoms = primitive.embedding.take(5).mapIndexed { index, value ->
            Atom(
                id = "${primitive.id}_dim_$index",
                type = AtomType.EVALUATION,
                name = "dimension_$index",
                truthValue = TruthValue(value.coerceIn(0f, 1f), 1.0f)
            )
        }
        atoms.addAll(dimensionAtoms)
        
        // Create link atoms for relationships
        if (primitive.metadata.containsKey("parent")) {
            val inheritAtom = Atom(
                id = "${primitive.id}_inherit",
                type = AtomType.INHERITANCE,
                name = "${primitive.id}->parent",
                truthValue = TruthValue.TRUE
            )
            atoms.add(inheritAtom)
        }
        
        return atoms
    }
    
    /**
     * Translate AtomSpace atoms back to ML primitive
     */
    fun atomSpaceToML(atoms: List<Atom>): MLPrimitive? {
        if (atoms.isEmpty()) return null
        
        val primaryAtom = atoms.firstOrNull { it.type == AtomType.CONCEPT } ?: return null
        
        // Extract embedding from evaluation atoms
        val embedding = atoms
            .filter { it.type == AtomType.EVALUATION }
            .sortedBy { it.name }
            .map { it.truthValue.strength }
            .toFloatArray()
        
        // Determine ML primitive type from atom name
        val type = MLPrimitiveType.values().firstOrNull { 
            primaryAtom.name.startsWith(it.name)
        } ?: MLPrimitiveType.EMBEDDING
        
        // Extract metadata from atom properties
        val metadata = mutableMapOf<String, Any>()
        if (atoms.any { it.type == AtomType.INHERITANCE }) {
            metadata["hasInheritance"] = true
        }
        
        return MLPrimitive(
            id = primaryAtom.id,
            type = type,
            embedding = embedding,
            metadata = metadata
        )
    }
    
    /**
     * Compute attention value from embedding statistics
     */
    private fun computeAttentionFromEmbedding(embedding: FloatArray): org.ninecog.cognitive.hypergraph.AttentionValue {
        val magnitude = kotlin.math.sqrt(embedding.map { it * it }.sum())
        val mean = embedding.average().toFloat()
        
        return org.ninecog.cognitive.hypergraph.AttentionValue(
            sti = magnitude.coerceIn(0f, 1f),
            lti = mean.coerceIn(0f, 1f)
        )
    }
    
    /**
     * Batch translation for efficiency
     */
    fun mlBatchToAtomSpace(primitives: List<MLPrimitive>): List<Atom> {
        return primitives.flatMap { mlToAtomSpace(it) }
    }
    
    /**
     * Batch translation from atoms to ML primitives
     */
    fun atomSpaceBatchToML(atomGroups: List<List<Atom>>): List<MLPrimitive> {
        return atomGroups.mapNotNull { atomSpaceToML(it) }
    }
}

/**
 * Enhanced cognitive grammar service implementation
 */
class CognitiveGrammarServiceImpl(
    private val grammar: SchemeCognitiveGrammar = SchemeCognitiveGrammar(),
    private val translator: MLAtomSpaceTranslator = MLAtomSpaceTranslator()
) : CognitiveGrammarService {
    
    override fun parseToAtoms(expression: String): List<Atom> {
        return grammar.parseExpression(expression)
    }
    
    override fun atomsToScheme(atoms: List<Atom>): String {
        return grammar.atomsToExpression(atoms)
    }
    
    override fun evaluateExpression(expression: String): Atom? {
        val atoms = parseToAtoms(expression)
        return atoms.firstOrNull()
    }
    
    override fun validateSyntax(expression: String): Boolean {
        return try {
            val atoms = parseToAtoms(expression)
            atoms.all { it.truthValue.isValid() && it.attentionValue.isValid() }
        } catch (e: Exception) {
            false
        }
    }
    
    /**
     * Translate ML primitive to Scheme expression through atoms
     */
    fun mlToScheme(primitive: MLPrimitive): String {
        val atoms = translator.mlToAtomSpace(primitive)
        return atomsToScheme(atoms)
    }
    
    /**
     * Parse Scheme expression and convert to ML primitive
     */
    fun schemeToML(expression: String): MLPrimitive? {
        val atoms = parseToAtoms(expression)
        return translator.atomSpaceToML(atoms)
    }
}