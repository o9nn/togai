package org.ninelym.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import java.nio.file.Files

/** [PrivacyManager] persists its encrypted stores and reads them back with the same keystore key. */
class PrivacyManagerTest {
    @Test
    fun `stores survive a restart and are encrypted on disk`() {
        val dir = Files.createTempDirectory("pm").toFile()
        val crypto = KeyStoreCrypto(InMemoryJcaKeys())
        val first = PrivacyManager(dir, crypto).apply { initialize() }
        first.storeConversationEntry("my secret question", "an answer", "toga")
        val id = first.exportUserData().conversations.single().id
        dir.listFiles()!!.forEach { assertFalse(String(it.readBytes(), Charsets.ISO_8859_1).contains("secret")) }

        val second = PrivacyManager(dir, crypto).apply { initialize() }
        assertEquals("my secret question", second.getConversationEntry(id)!!.userInput)
        second.deleteConversation(id)
        assertNull(PrivacyManager(dir, crypto).apply { initialize() }.getConversationEntry(id))

        // Another keystore (another device / wiped key) can't read the file
        val stranger = PrivacyManager(dir, KeyStoreCrypto(InMemoryJcaKeys()))
        assertEquals(0L, stranger.apply { initialize() }.getConversationCount())
    }
}
