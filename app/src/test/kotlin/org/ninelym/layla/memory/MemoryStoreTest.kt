package org.ninelym.layla.memory

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.ModelNotConfiguredException
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MemoryStoreTest {

    private lateinit var db: MemoryDatabase
    private lateinit var embedder: ConceptEmbedder
    private lateinit var store: MemoryStore
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        db = inMemoryMemoryDatabase()
        embedder = ConceptEmbedder()
        store = MemoryStore(db.memoryDao(), embedder) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `remember persists text, source, timestamps and embedding`(): Unit = runBlocking {
        val outcome = store.remember("  My sedan needs new tyres  ", "com.android.chrome", "Chrome", listOf("todo")).getOrThrow()
        assertNull(outcome.embeddingError)
        val entry = outcome.entry
        assertEquals("My sedan needs new tyres", entry.content)
        assertEquals("com.android.chrome", entry.sourcePackage)
        assertEquals("Chrome", entry.sourceDisplay)
        assertEquals(now, entry.createdAt)
        assertEquals("test-concepts", entry.embeddingModel)

        // Stored in Room, vector included: a second store over the same database sees it
        val raw = db.memoryDao().get(entry.id)!!
        assertEquals(listOf("todo"), raw.tags)
        assertEquals(embedder.embed(listOf("My sedan needs new tyres")).getOrThrow().vectors.single().toList(),
            EmbeddingCodec.decode(raw.embedding!!).toList())
        val reopened = MemoryStore(db.memoryDao(), embedder)
        assertEquals(entry.id, reopened.search("automobile").hits.first().entry.id)
    }

    @Test
    fun `search ranks by meaning, not shared words`(): Unit = runBlocking {
        store.remember("My sedan is parked on level 3")
        store.remember("The puppy goes to the vet on Friday")
        store.remember("Grandma's lasagna recipe uses ricotta")

        val result = store.search("where did I leave the automobile?")
        assertEquals(Ranking.SEMANTIC, result.ranking)
        assertTrue(result.hits.first().entry.content.contains("sedan"))
        assertEquals("Grandma's lasagna recipe uses ricotta", store.search("spaghetti").hits.first().entry.content)
        assertTrue(store.search("canine").hits.first().score > store.search("canine").hits[1].score)
    }

    @Test
    fun `without embeddings search falls back to keywords and says why`(): Unit = runBlocking {
        embedder.failing = ModelNotConfiguredException()
        val saved = store.remember("The wifi password is hunter2").getOrThrow()
        assertNotNull(saved.embeddingError)
        assertNull(saved.entry.embeddingModel)
        store.remember("Dentist appointment on Tuesday")

        val result = store.search("wifi password")
        assertEquals(Ranking.LEXICAL, result.ranking)
        assertTrue(result.fallbackReason!!.contains("No language model is configured"))
        assertEquals(1, result.hits.size)
        assertEquals("The wifi password is hunter2", result.hits.single().entry.content)
        // Lexical ranking only matches words: a synonym finds nothing
        assertTrue(store.search("credentials").hits.isEmpty())
    }

    @Test
    fun `memories saved while embeddings were down are embedded on the next search`(): Unit = runBlocking {
        embedder.failing = IllegalStateException("server down")
        store.remember("Remember to service the car")
        embedder.failing = null

        val result = store.search("vehicle maintenance")
        assertEquals(Ranking.SEMANTIC, result.ranking)
        assertEquals("Remember to service the car", result.hits.single().entry.content)
        assertEquals("test-concepts", store.all().single().embeddingModel)
    }

    @Test
    fun `memories embedded by another model are re-embedded, never compared across models`(): Unit = runBlocking {
        val oldModel = MemoryStore(db.memoryDao(), ConceptEmbedder("old-model"))
        oldModel.remember("The dog's name is Rex")
        assertEquals("old-model", store.all().single().embeddingModel)

        assertEquals(Ranking.SEMANTIC, store.search("hound").ranking)
        assertEquals("test-concepts", store.all().single().embeddingModel)
    }

    @Test
    fun `edit replaces text and re-embeds, delete removes`(): Unit = runBlocking {
        val entry = store.remember("Buy dog food").getOrThrow().entry
        now += 60_000
        val edited = store.update(entry.id, "Buy spaghetti", listOf("shopping")).getOrThrow().entry
        assertEquals("Buy spaghetti", edited.content)
        assertEquals(listOf("shopping"), edited.tags)
        assertEquals(entry.createdAt, edited.createdAt)
        assertEquals(now, edited.updatedAt)
        assertEquals(edited.id, store.search("noodles").hits.first().entry.id)
        assertTrue(store.search("puppy").hits.first().score < 0.5f)

        assertTrue(store.update("missing", "x").isFailure)
        assertTrue(store.update(entry.id, "   ").isFailure)

        assertTrue(store.delete(entry.id))
        assertFalse(store.delete(entry.id))
        assertTrue(store.search("noodles").hits.isEmpty())
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `memoryContextFor returns only relevant memories formatted for a prompt`(): Unit = runBlocking {
        store.remember("My physician is Dr. Okafor at Northside Clinic", "com.google.android.keep", "Keep")
        store.remember("Spaghetti carbonara uses guanciale, not bacon")

        val context = store.memoryContextFor("When is my next doctor visit?")
        assertTrue(context, context.contains("Dr. Okafor"))
        assertTrue(context, context.contains("from Keep"))
        assertTrue(context, context.contains("semantic similarity"))
        assertFalse(context, context.contains("carbonara"))
        assertEquals(1, store.all().first { it.content.contains("Okafor") }.accessCount)

        assertEquals("", store.memoryContextFor("Tell me about hounds"))
        assertEquals("", store.memoryContextFor("   "))
    }

    @Test
    fun `memoryContextFor uses keyword ranking when embeddings are unavailable`(): Unit = runBlocking {
        embedder.failing = IllegalStateException("no /embeddings on this server")
        store.remember("Locker combination is 12-34-56")
        val context = store.memoryContextFor("what is my locker combination")
        assertTrue(context, context.contains("12-34-56"))
        assertTrue(context, context.contains("keyword overlap"))
    }

    @Test
    fun `blank query lists all memories newest first`(): Unit = runBlocking {
        store.remember("first"); now += 1; store.remember("second")
        val result = store.search("")
        assertEquals(Ranking.RECENT, result.ranking)
        assertEquals(listOf("second", "first"), result.hits.map { it.entry.content })
    }

    @Test
    fun `empty text is rejected`(): Unit = runBlocking {
        assertTrue(store.remember("   ").isFailure)
    }
}
