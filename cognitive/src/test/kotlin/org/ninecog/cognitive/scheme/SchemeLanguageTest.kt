package org.ninecog.cognitive.scheme

import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.ProcessingResult
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.LinkType
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The supported Scheme subset creates real hypergraph links and named atoms. */
class SchemeLanguageTest {

    @Test
    fun `relation forms create links of the matching type between concept atoms`() {
        val grammar = SchemeCognitiveGrammar()
        val inherit = grammar.parseProgram("(inherit dog animal)")
        assertEquals(listOf("concept:dog", "concept:animal", "inherit:dog:animal"), inherit.atoms.map { it.id })
        val link = inherit.links.single()
        assertEquals(LinkType.INHERITANCE, link.type)
        assertEquals(listOf("concept:dog", "concept:animal"), link.targets)

        assertEquals(LinkType.SIMILARITY, grammar.parseProgram("(similar cat dog)").links.single().type)
        assertEquals(LinkType.IMPLICATION, grammar.parseProgram("(implies rain wet)").links.single().type)
    }

    @Test
    fun `similarity is symmetric and truth values are parsed`() {
        val grammar = SchemeCognitiveGrammar()
        val a = grammar.parseProgram("(similar dog cat (stv 0.7 0.6))")
        val b = grammar.parseProgram("(similar cat dog (stv 0.7 0.6))")
        assertEquals(a.links, b.links)
        assertEquals(0.7f, a.links.single().strength)
        val relation = a.atoms.single { it.type == AtomType.SIMILARITY }
        assertEquals(0.6f, relation.truthValue.confidence)
    }

    @Test
    fun `define binds names to atoms across calls`() {
        val grammar = SchemeCognitiveGrammar()
        grammar.parseProgram("(define pet (concept dog)) (define fido)")
        assertEquals("concept:dog", grammar.lookup("pet")!!.id)
        assertEquals("concept:fido", grammar.lookup("fido")!!.id)
        val program = grammar.parseProgram("(inherit fido pet)")
        assertEquals(listOf("concept:fido", "concept:dog"), program.links.single().targets)

        // A defined relation can be used as an operand of another relation
        val nested = grammar.parseProgram("(define r (inherit dog animal)) (implies r (concept mammal))")
        val implication = nested.links.single { it.type == LinkType.IMPLICATION }
        assertEquals(listOf("inherit:dog:animal", "concept:mammal"), implication.targets)
    }

    @Test
    fun `text outside the subset is rejected`() {
        val grammar = SchemeCognitiveGrammar()
        listOf("(evaluation a b)", "(inherit a)", "(inherit a b c d)", "(concept a", ")", "(inherit a a)",
            "(inherit a b (stv 2 0.5))", "((concept a))").forEach { text ->
            assertFailsWith<SchemeSyntaxException>(text) { grammar.parseProgram(text) }
        }
        assertFalse(CognitiveGrammarServiceImpl().validateSyntax("(evaluation a b)"))
    }

    @Test
    fun `engine adds the links to its hypergraph and renders relations back`() {
        val engine = CognitiveEngine()
        val result = engine.processSchemeExpression("(inherit dog animal) ; comment\n(similar cat dog)")
        assertTrue(result is ProcessingResult.Success)
        assertEquals(2, engine.getStatistics().totalLinks)
        // Re-processing the same text adds nothing new
        engine.processSchemeExpression("(inherit dog animal)")
        assertEquals(2, engine.getStatistics().totalLinks)

        val grammar = SchemeCognitiveGrammar()
        val atoms = grammar.parseExpression("(inherit dog animal)")
        val text = grammar.atomsToExpression(atoms.filter { it.type == AtomType.INHERITANCE })
        assertEquals("((inherit dog animal))", text)
    }
}
