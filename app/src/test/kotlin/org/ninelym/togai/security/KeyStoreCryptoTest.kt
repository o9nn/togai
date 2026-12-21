package org.ninelym.togai.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** AES-GCM sealing logic of [KeyStoreCrypto], with JCA keys standing in for the Android Keystore. */
class KeyStoreCryptoTest {
    private val keys = InMemoryJcaKeys()
    private val crypto = KeyStoreCrypto(keys)

    @Test
    fun `round trip, fresh IV per message, tampering detected`() {
        val a = crypto.encrypt("k", "secret".toByteArray())
        val b = crypto.encrypt("k", "secret".toByteArray())
        assertFalse(a.contentEquals(b))
        assertEquals("secret", String(crypto.decrypt("k", a)))
        a[a.size - 1] = (a[a.size - 1].toInt() xor 1).toByte()
        assertTrue(runCatching { crypto.decrypt("k", a) }.isFailure)
        assertEquals("hello", crypto.decryptString("k", crypto.encryptString("k", "hello")))
    }

    @Test
    fun `another alias or a deleted key cannot decrypt`() {
        val sealed = crypto.encrypt("one", "x".toByteArray())
        assertTrue(runCatching { crypto.decrypt("two", sealed) }.isFailure)
        keys.deleteKey("one")
        assertTrue(runCatching { crypto.decrypt("one", sealed) }.isFailure)
    }

    @Test
    fun `encrypted files are bound to their name and hold no plaintext`() {
        val dir = Files.createTempDirectory("ksc").toFile()
        val file = File(dir, "data.enc")
        crypto.writeEncryptedFile(file, "f", "plain text here".toByteArray())
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("plain text"))
        assertArrayEquals("plain text here".toByteArray(), crypto.readEncryptedFile(file, "f"))
        val moved = File(dir, "other.enc").also { file.copyTo(it) }
        assertTrue(runCatching { crypto.readEncryptedFile(moved, "f") }.isFailure)
        assertNull(crypto.readEncryptedFile(File(dir, "missing"), "f"))
    }

    @Test
    fun `user-authentication ciphers use a key created with that requirement`() {
        val enc = crypto.userAuthEncryptCipher("bio")
        val sealed = crypto.sealWith(enc, "session".toByteArray())
        assertTrue("bio" in keys.userAuthenticationAliases)
        assertEquals("session", String(crypto.openWith(crypto.userAuthDecryptCipher("bio", sealed), sealed)))
    }
}
