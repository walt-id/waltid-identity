@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.policies2.vc.status.status

import com.sun.net.httpserver.HttpServer
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.AutoStatusPolicyAttribute
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MsoIdentifierListPolicyTest {
    @Test
    fun explicitPolicyEvaluatesBothSupportedMsoRevocationMechanismsOverHttp() = runTest {
        val identifierBody = AtomicReference(byteArrayOf())
        val bitsBody = AtomicReference(byteArrayOf())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            for ((path, content, type) in listOf(
                Triple("/identifiers", identifierBody, "application/identifierlist+cwt"),
                Triple("/bits", bitsBody, "application/statuslist+cwt"),
            )) createContext(path) { exchange ->
                val bytes = content.get()
                exchange.responseHeaders.add("Content-Type", type)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val issuer = MsoStatusTestIssuer.create()
            val identifier = byteArrayOf(1, 2, 3)
            val uri = "http://127.0.0.1:${server.address.port}"
            val reference = Status.IdentifierListInfo(identifier, UniformResourceIdentifier("$uri/identifiers"))
            val credential = issuer.credential(Status(identifierList = reference))
            assertTrue(CredentialSignaturePolicy().verify(credential).isSuccess)
            for (policy in listOf(StatusPolicy(IETFStatusPolicyAttribute(value = 0u)), StatusPolicy(AutoStatusPolicyAttribute()))) {
                identifierBody.set(issuer.identifierList("$uri/identifiers", emptyList()))
                assertTrue(policy.verify(credential).isSuccess)
                identifierBody.set(issuer.identifierList("$uri/identifiers", listOf(identifier)))
                val revoked = policy.verify(credential)
                assertFalse(revoked.isSuccess)
                assertTrue(revoked.exceptionOrNull()?.message.orEmpty().contains("got 1"))
                identifierBody.set(issuer.identifierList("$uri/identifiers", emptyList()))
                val both = issuer.credential(Status(identifierList = reference,
                    statusList = Status.StatusListInfo(0u, UniformResourceIdentifier("$uri/bits"))))
                bitsBody.set(issuer.statusList("$uri/bits", value = 1u))
                assertFalse(policy.verify(both).isSuccess, "A clear identifier list must not bypass a revoked status-list entry")
                bitsBody.set(issuer.statusList("$uri/bits", value = 0u))
                assertTrue(policy.verify(both).isSuccess)
            }
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }
}
