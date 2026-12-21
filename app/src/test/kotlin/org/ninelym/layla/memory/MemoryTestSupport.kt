package org.ninelym.layla.memory

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test embedder with a fixed "concept" space: words with the same meaning map to the same axis
 * (car/automobile/vehicle, ...), so semantic ranking can be told apart from keyword overlap.
 */
class ConceptEmbedder(private val model: String = "test-concepts") : MemoryEmbedder {
    val calls = AtomicInteger()
    var failing: Throwable? = null

    private val concepts = listOf(
        setOf("car", "cars", "automobile", "vehicle", "sedan"),
        setOf("dog", "dogs", "puppy", "canine", "hound"),
        setOf("pasta", "spaghetti", "noodles", "lasagna"),
        setOf("password", "credentials", "login"),
        setOf("doctor", "physician", "dentist", "appointment")
    )

    override suspend fun embed(texts: List<String>): Result<EmbeddingBatch> {
        calls.incrementAndGet()
        failing?.let { return Result.failure(it) }
        return Result.success(EmbeddingBatch(model, texts.map { vector(it) }))
    }

    private fun vector(text: String): FloatArray {
        val words = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.toList()
        // A small constant component keeps every vector non-zero
        return FloatArray(concepts.size + 1) { i -> if (i == concepts.size) 0.05f else words.count { it in concepts[i] }.toFloat() }
    }
}

/** An in-memory [MemoryDatabase] for Robolectric tests. */
fun inMemoryMemoryDatabase(): MemoryDatabase =
    Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), MemoryDatabase::class.java).build()
