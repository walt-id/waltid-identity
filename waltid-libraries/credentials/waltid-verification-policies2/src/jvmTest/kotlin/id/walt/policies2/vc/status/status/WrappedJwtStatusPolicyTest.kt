package id.walt.policies2.vc.status.status

import com.sun.net.httpserver.HttpServer
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.StatusTestIssuer
import id.walt.credentials.utils.JwtUtils
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WrappedJwtStatusPolicyTest {
    @Test
    fun explicitPolicyReadsTheOuterReferenceWithAValidIssuerSignature() = runTest {
        val body = AtomicReference("")
        val requests = AtomicInteger()
        val responseStatus = AtomicInteger(200)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/list") { exchange ->
                requests.incrementAndGet()
                val bytes = body.get().encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/statuslist+jwt")
                if (responseStatus.get() == 302) exchange.responseHeaders.add("Location", "http://127.0.0.1:${exchange.localAddress.port}/list")
                exchange.sendResponseHeaders(responseStatus.get(), bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val issuer = StatusTestIssuer.create("http://127.0.0.1:${server.address.port}/list")
            val credential = issuer.credential()
            assertTrue(CredentialSignaturePolicy().verify(credential).isSuccess)
            val policy = StatusPolicy(IETFStatusPolicyAttribute(value = 0u))
            for (value in listOf(0u, 1u)) {
                body.set(issuer.list(value))
                val result = policy.verify(credential)
                assertEquals(value == 0u, result.isSuccess, result.exceptionOrNull()?.message)
            }
            val claims = JwtUtils.parseJwt(requireNotNull(credential.signed)).second
            val absent = CredentialParser.detectAndParse(issuer.sign(JsonObject(claims - "status"))).second
            assertTrue(CredentialSignaturePolicy().verify(absent).isSuccess)
            assertTrue(policy.verify(absent).isSuccess, "A genuinely absent reference causes no status lookup")
            assertEquals(2, requests.get())
            responseStatus.set(302)
            assertTrue(policy.verify(credential).isFailure)
            assertEquals(3, requests.get(), "The guarded production client must not follow even a same-URL redirect")
            PrivateNetworkGuardSettings.allowLoopback = false
            assertTrue(policy.verify(credential).isFailure)
            assertEquals(3, requests.get(), "Production configuration must block the loopback lookup")
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }
}
