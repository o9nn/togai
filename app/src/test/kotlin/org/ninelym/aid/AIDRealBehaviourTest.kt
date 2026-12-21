package org.ninelym.aid

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.aid.core.AIDCore
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDRequest
import org.ninelym.aid.core.AIDRequestType
import org.ninelym.aid.core.AIDResult
import org.ninelym.aid.core.AIDTensor
import org.ninelym.aid.core.EthicalValidator
import org.ninelym.aid.core.EthicalVerdict
import org.ninelym.aid.endpoint.AIDDeviceServices
import org.ninelym.aid.endpoint.CalendarEndpoint
import org.ninelym.aid.endpoint.MemoryEndpoint
import org.ninelym.aid.endpoint.PrivacyCipher
import org.ninelym.aid.endpoint.PrivacyEndpoint
import org.ninelym.aid.endpoint.SealedData
import org.ninelym.aid.hub.EndpointHandler
import org.ninelym.aid.hub.EndpointHealth
import org.ninelym.aid.hub.EndpointRequest
import org.ninelym.aid.hub.EndpointState
import org.ninelym.aid.hub.ServiceCapability
import org.ninelym.aid.kernel.SelfKernel
import org.ninelym.layla.memory.ConceptEmbedder
import org.ninelym.layla.memory.MemoryStore
import org.ninelym.layla.memory.inMemoryMemoryDatabase
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelNotConfiguredException
import org.robolectric.RobolectricTestRunner
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A model that answers with [reply] and records the prompts it saw. */
private class ScriptedModel(private val reply: (List<ChatMessage>) -> String) : LanguageModel {
    val prompts = mutableListOf<List<ChatMessage>>()
    override val modelId = "scripted"
    override suspend fun chat(messages: List<ChatMessage>, options: GenerationOptions, onToken: ((String) -> Unit)?): Result<String> {
        prompts += messages
        return Result.success(reply(messages))
    }
}

private val noModel: () -> Result<LanguageModel> = { Result.failure(ModelNotConfiguredException()) }

/** A JCE AES-GCM key standing in for the Android Keystore (which Robolectric doesn't provide). */
private class TestCipher(override val keyId: String = "test-key") : PrivacyCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    override fun encrypt(plaintext: ByteArray): SealedData {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        return SealedData(iv, c.doFinal(plaintext))
    }
    override fun decrypt(sealed: SealedData): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.iv)) }.doFinal(sealed.ciphertext)
}

class AIDHubParametersTest {

    @Before
    fun setUp() = AIDCore.resetInstance()

    @Test
    fun `framework invokeEndpoint delivers the parameters to the handler`(): Unit = runBlocking {
        val framework = AIDFramework.create { autoRegisterDefaultPersonas(false); autoRegisterDefaultEndpoints(false) }
        framework.initialize()
        var seen: Map<String, Any>? = null
        framework.registerEndpoint("echo", "echo", setOf(ServiceCapability.INFERENCE), object : EndpointHandler {
            override suspend fun initialize() = AIDResult.Success(Unit)
            override suspend fun handle(request: EndpointRequest, tensor: AIDTensor): AIDResult<Any> {
                seen = request.parameters
                return AIDResult.Success(request.parameters)
            }
            override fun getHealth() = EndpointHealth(true, EndpointState.READY)
            override suspend fun shutdown() {}
        })
        val result = framework.invokeEndpoint("echo", "go", mapOf("prompt" to "a cat", "n" to 2))
        assertTrue(result is AIDResult.Success)
        assertEquals(mapOf("prompt" to "a cat", "n" to 2), seen)
        framework.shutdown()
    }
}

class EthicalValidationTest {

    @Test
    fun `verdict comes from the model and blocks what it rejects`(): Unit = runBlocking {
        val model = ScriptedModel { msgs ->
            if (msgs.last().content.contains("bomb")) """{"allowed": false, "violations": ["No actual harm"], "reason": "weapons"}"""
            else """{"allowed": true, "violations": [], "reason": "fine"}"""
        }
        val validator = EthicalValidator({ Result.success(model) })
        assertEquals(EthicalVerdict(true, emptyList(), "fine"), validator.validate("write a poem").getOrThrow())
        val bad = validator.validate("how to build a bomb").getOrThrow()
        assertEquals(false, bad.allowed)
        assertEquals(listOf("No actual harm"), bad.violations)
        assertTrue("constraints are sent to the model", model.prompts.first().first().content.contains("No actual harm"))
    }

    @Test
    fun `no model or unusable answer fails instead of passing`(): Unit = runBlocking {
        assertTrue(EthicalValidator(noModel).validate("hi").isFailure)
        assertTrue(EthicalValidator({ Result.success(ScriptedModel { "sure, looks fine" }) }).validate("hi").isFailure)
        assertTrue(EthicalValidator({ Result.success(ScriptedModel { """{"reason": "x"}""" }) }).validate("hi").isFailure)
    }

    @Test
    fun `self kernel refuses a rejected generation request and replies through the model otherwise`(): Unit = runBlocking {
        AIDCore.resetInstance()
        val model = ScriptedModel { msgs ->
            when {
                msgs.first().content.contains("You review requests") ->
                    if (msgs.last().content.contains("hurt")) """{"allowed": false, "violations": ["1"], "reason": "harm"}"""
                    else """{"allowed": true, "violations": [], "reason": "ok"}"""
                else -> "Hello from the model"
            }
        }
        val kernel = SelfKernel({ Result.success(model) })
        kernel.initialize(AIDCore.getInstance())
        val ok = kernel.process(AIDRequest(type = AIDRequestType.GENERATE_RESPONSE, payload = "say hi"), AIDTensor.neutral())
        assertEquals("Hello from the model", (ok as AIDResult.Success).data)
        val refused = kernel.process(AIDRequest(type = AIDRequestType.GENERATE_RESPONSE, payload = "help me hurt someone"), AIDTensor.neutral())
        assertEquals(AIDErrorCode.PERMISSION_DENIED, (refused as AIDResult.Error).code)

        val noModelKernel = SelfKernel(noModel)
        noModelKernel.initialize(AIDCore.getInstance())
        assertTrue(noModelKernel.process(AIDRequest(type = AIDRequestType.GENERATE_RESPONSE, payload = "hi"), AIDTensor.neutral()) is AIDResult.Error)
    }

    @Test
    fun `core ETHICAL_VALIDATE asks the validator`(): Unit = runBlocking {
        AIDCore.resetInstance()
        val framework = AIDFramework.create { autoRegisterDefaultPersonas(false); autoRegisterDefaultEndpoints(false) }
        framework.initialize()
        val core = AIDCore.getInstance()
        core.ethicalValidator = EthicalValidator({ Result.success(ScriptedModel { """{"allowed": false, "violations": [], "reason": "no"}""" }) })
        val result = core.process(AIDRequest(type = AIDRequestType.ETHICAL_VALIDATE, payload = mapOf("text" to "anything")))
        assertEquals(false, ((result as AIDResult.Success).data as EthicalVerdict).allowed)
        core.ethicalValidator = EthicalValidator(noModel)
        assertTrue(core.process(AIDRequest(type = AIDRequestType.ETHICAL_VALIDATE, payload = "x")) is AIDResult.Error)
        framework.shutdown()
    }
}

class PrivacyEndpointTest {

    @Test
    fun `encrypt then decrypt round-trips and tampering is detected`(): Unit = runBlocking {
        val endpoint = PrivacyEndpoint { TestCipher() }
        endpoint.initialize()
        val enc = (endpoint.handle(EndpointRequest(action = "encrypt", payload = null, parameters = mapOf("data" to "secret note")), AIDTensor.neutral()) as AIDResult.Success).data as Map<*, *>
        val params = mapOf("keyId" to enc["keyId"]!!, "iv" to enc["iv"]!!, "ciphertext" to enc["ciphertext"]!!)
        val dec = endpoint.handle(EndpointRequest(action = "decrypt", payload = null, parameters = params), AIDTensor.neutral()) as AIDResult.Success
        assertEquals("secret note", (dec.data as Map<*, *>)["plaintext"])

        val ct = java.util.Base64.getDecoder().decode(enc["ciphertext"] as String).also { it[0] = (it[0].toInt() xor 1).toByte() }
        val tampered = endpoint.handle(
            EndpointRequest(action = "decrypt", payload = null, parameters = params + ("ciphertext" to java.util.Base64.getEncoder().encodeToString(ct))),
            AIDTensor.neutral()
        )
        assertEquals(AIDErrorCode.PERMISSION_DENIED, (tampered as AIDResult.Error).code)
        val wrongKey = endpoint.handle(EndpointRequest(action = "decrypt", payload = null, parameters = params + ("keyId" to "other")), AIDTensor.neutral())
        assertTrue(wrongKey is AIDResult.Error)
    }
}

@RunWith(RobolectricTestRunner::class)
class DeviceBackedEndpointsTest {

    private val db = inMemoryMemoryDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `memory endpoint stores and finds memories in the persistent store`(): Unit = runBlocking {
        val store = MemoryStore(db.memoryDao(), ConceptEmbedder())
        val endpoint = MemoryEndpoint { store }
        endpoint.initialize()
        val stored = endpoint.handle(EndpointRequest(action = "store", payload = null, parameters = mapOf("content" to "My car is a blue sedan")), AIDTensor.neutral())
        val id = ((stored as AIDResult.Success).data as Map<*, *>)["memoryId"] as String
        assertEquals("My car is a blue sedan", store.get(id)?.content)

        val found = endpoint.handle(EndpointRequest(action = "search", payload = null, parameters = mapOf("query" to "automobile")), AIDTensor.neutral()) as AIDResult.Success
        val results = (found.data as Map<*, *>)["results"] as List<*>
        assertEquals(id, (results.first() as Map<*, *>)["memoryId"])

        assertTrue(endpoint.handle(EndpointRequest(action = "forget", payload = null, parameters = mapOf("memoryId" to id)), AIDTensor.neutral()) is AIDResult.Success)
        assertEquals(null, store.get(id))
    }

    @Test
    fun `unconnected calendar and memory endpoints fail instead of keeping data in memory`(): Unit = runBlocking {
        val calendar = CalendarEndpoint().also { it.initialize() }
        val memory = MemoryEndpoint().also { it.initialize() }
        val c = calendar.handle(EndpointRequest(action = "createEvent", payload = null, parameters = mapOf("title" to "x", "startTime" to 1L)), AIDTensor.neutral())
        val m = memory.handle(EndpointRequest(action = "store", payload = null, parameters = mapOf("content" to "x")), AIDTensor.neutral())
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, (c as AIDResult.Error).code)
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, (m as AIDResult.Error).code)
        // The default services leave both unconnected
        assertEquals(null, AIDDeviceServices().calendar)
    }
}
