package id.walt.ktorauthnz.tokens.jwks

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Which tokens the key set of a provider verifies, and how often the set is fetched. */
class JwksSignatureVerifierTest {

    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val jwksUrl = "http://localhost/jwks"
    private val requests = AtomicInteger()

    /** What `/jwks` publishes; null answers 503. */
    private var published: JsonObject? = null

    private suspend fun newKey(kid: String): Key = runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(KeyId(kid), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
    )

    private suspend fun Key.publicJwk(kid: String): JsonObject {
        val jwk = Json.parseToJsonElement(
            capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(spec).data.toByteArray().decodeToString()
        ).jsonObject
        return JsonObject(jwk + ("kid" to JsonPrimitive(kid)))
    }

    private fun publish(vararg keys: JsonObject) {
        published = buildJsonObject { putJsonArray("keys") { keys.forEach { add(it) } } }
    }

    private suspend fun Key.sign(kid: String?, payload: String = """{"sub":"alice"}""") = CompactJws.sign(
        payload = payload.encodeToByteArray(),
        key = this,
        algorithm = JwsAlgorithm.ES256,
        protectedHeader = buildJsonObject { kid?.let { put("kid", it) } },
    )

    private fun verifierTest(block: suspend ApplicationTestBuilder.(JwksSignatureVerifier) -> Unit) = testApplication {
        routing {
            get("/jwks") {
                requests.incrementAndGet()
                val keys = published
                if (keys == null) call.respond(HttpStatusCode.ServiceUnavailable, "down")
                else call.respondText(keys.toString(), ContentType.Application.Json)
            }
        }
        val http = createClient { install(ContentNegotiation) { json() } }
        block(JwksSignatureVerifier(http = http))
    }

    @Test
    fun `verifies a token signed by the key its kid names`() = verifierTest { verifier ->
        val key = newKey("k1")
        publish(newKey("other").publicJwk("other"), key.publicJwk("k1"))

        val verified = verifier.verify(key.sign("k1"), jwksUrl, setOf(JwsAlgorithm.ES256))

        assertEquals("""{"sub":"alice"}""", verified.payload.decodeToString())
    }

    @Test
    fun `refuses an algorithm that is not allowed`() = verifierTest { verifier ->
        val key = newKey("k1")
        publish(key.publicJwk("k1"))

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(key.sign("k1"), jwksUrl, setOf(JwsAlgorithm.RS256))
        }
        assertEquals(0, requests.get(), "the key set was fetched for a token of a refused algorithm")
    }

    @Test
    fun `refuses a token that names no key`() = verifierTest { verifier ->
        val key = newKey("k1")
        publish(key.publicJwk("k1"))

        assertFailsWith<IllegalArgumentException> { verifier.verify(key.sign(null), jwksUrl, setOf(JwsAlgorithm.ES256)) }
    }

    @Test
    fun `refuses a key id the set does not hold, fetching the set again at most once`() = verifierTest { verifier ->
        val key = newKey("k1")
        publish(key.publicJwk("k1"))

        repeat(3) {
            assertFailsWith<IllegalArgumentException> {
                verifier.verify(key.sign("unknown"), jwksUrl, setOf(JwsAlgorithm.ES256))
            }
        }
        assertTrue(requests.get() <= 2, "fetched ${requests.get()} times")
    }

    @Test
    fun `refuses a signature of another key with the same id`() = verifierTest { verifier ->
        publish(newKey("k1").publicJwk("k1"))

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(newKey("k1").sign("k1"), jwksUrl, setOf(JwsAlgorithm.ES256))
        }
    }

    @Test
    fun `refuses a set that publishes private key material`() = verifierTest { verifier ->
        val key = newKey("k1")
        publish(JsonObject(key.publicJwk("k1") + ("d" to JsonPrimitive("AAAA"))))

        assertFailsWith<IllegalArgumentException> { verifier.verify(key.sign("k1"), jwksUrl, setOf(JwsAlgorithm.ES256)) }
    }

    @Test
    fun `reports a set that cannot be fetched as unavailable`() = verifierTest { verifier ->
        published = null

        val failure = assertFailsWith<JwksUnavailableException> {
            verifier.verify(newKey("k1").sign("k1"), jwksUrl, setOf(JwsAlgorithm.ES256))
        }
        assertEquals(jwksUrl, failure.jwksUrl)
    }
}
