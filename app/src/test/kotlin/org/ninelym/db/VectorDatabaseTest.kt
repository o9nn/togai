package org.ninelym.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VectorDatabaseTest {

    @get:Rule
    val dir = TemporaryFolder()

    @Test
    fun `stores, ranks by cosine similarity and survives a save and reload`(): Unit = runBlocking {
        val db = VectorDatabaseFactory.create(dir.root.path)
        db.saveEmbedding("notes", "a", floatArrayOf(1f, 0f, 0f), mapOf("kind" to "x"))
        db.saveEmbedding("notes", "b", floatArrayOf(0.7f, 0.7f, 0f), mapOf("kind" to "y"))
        db.saveEmbedding("notes", "c", floatArrayOf(0f, 0f, 1f), mapOf("kind" to "x"))

        assertEquals(listOf("a", "b", "c"), db.queryTopNSimilar("notes", floatArrayOf(1f, 0.1f, 0f), 3).map { it.embedding.id })
        assertEquals(listOf("a", "c"), db.queryTopNSimilar("notes", floatArrayOf(1f, 0f, 0f), 3) { it.metadata["kind"] == "x" }.map { it.embedding.id })

        db.saveToDisk("notes")
        val reopened = VectorDatabaseFactory.create(dir.root.path)
        assertTrue(reopened.loadFromDisk("notes"))
        assertEquals(3, reopened.getNamespace("notes").count())
        assertEquals("c", reopened.queryTopNSimilar("notes", floatArrayOf(0f, 0f, 2f), 1).single().embedding.id)

        reopened.deleteByMetadata("notes", "kind", "x")
        assertEquals(listOf("b"), reopened.getNamespace("notes").getAllEmbeddings().map { it.id })
    }
}
