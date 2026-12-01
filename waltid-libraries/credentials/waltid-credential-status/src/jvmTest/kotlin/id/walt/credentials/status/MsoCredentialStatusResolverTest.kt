@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.credentials.status

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.bit.BitValueReaderFactory
import id.walt.policies2.vc.policies.status.content.CwtParser
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.expansion.TokenStatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.reader.IETFCwtStatusValueReader
import id.walt.policies2.vc.policies.status.reader.format.CwtFormatMatcher
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.msoStatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.validator.IETFStatusValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.ExperimentalSerializationApi

class MsoCredentialStatusResolverTest {
    @Test
    fun signedMdocUsesItsIssuingCaAndEnforcesTheMsoCwtProfile() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val statusSigner = issuer.statusSigner
        val at = issuer.at
        val uri = "https://status.example/mdoc-list"
val status = Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(uri)))
        val credential = issuer.credential(status)
        // ISO issuerAuth omits the IACA. Status verification must use the configured trust source.
        val withoutCa = issuer.credential(status, includeCa = false)
        val outOfBand = msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(issuer.ca)))
        suspend fun token(bits: Int = 1, exp: Long? = (at + 1.hours).epochSeconds,
            protectedChain: Boolean = true, certificate: X509Certificate = statusSigner, value: UInt = 1u): ByteArray =
            issuer.statusList(uri, value, bits, exp, protectedChain, certificate)
        var body = token()
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                assertEquals("application/statuslist+cwt", request.headers[HttpHeaders.Accept])
                requests++; respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+cwt")
            }) }
        }))
        val policyValidator = IETFStatusValidator(
            CredentialFetcher(client), BitValueReaderFactory(), TokenStatusListExpansionAlgorithm(),
            IETFCwtStatusValueReader(CwtFormatMatcher(), CwtParser()),
            signatureVerifier = StatusListSignatureVerifier(),
        )
        val policyEntry = Json.decodeFromJsonElement<IETFEntry>(requireNotNull(MDocEntryExtractor().extract(credential)))
        val attribute = IETFStatusPolicyAttribute(value = 0u)
        val resolver = CredentialStatusResolver(client, backgroundScope, { at })
        try {
            assertIs<Check.NotChecked>(assertIs<CredentialStatusEntry.Mso>(resolver.discover(credential).entries.single()).check)
            assertEquals(0, requests)
            val entry = assertIs<CredentialStatusEntry.Mso>(resolver.resolve(credential).metadata.entries.single())
            val observed = assertNotNull(entry.lastObservation())
            assertEquals(StatusProtocol.ISO_MSO_STATUS_LIST, entry.protocol)
            assertEquals(StatusMeaning.REVOKED, entry.meaning)
            val deadline = assertNotNull(observed.validUntil)
            assertTrue(deadline <= statusSigner.data.validity.notAfter)
            body = token(value = 0u)
            val clearPolicy = policyValidator.validate(policyEntry, attribute, credential, null)
            assertTrue(clearPolicy.isSuccess, clearPolicy.exceptionOrNull()?.message)
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa, null).isFailure)
            val clearOutOfBand = policyValidator.validate(policyEntry, attribute, withoutCa, outOfBand)
            assertTrue(clearOutOfBand.isSuccess, clearOutOfBand.exceptionOrNull()?.message)
            body = token(value = 1u)
            val revokedPolicy = policyValidator.validate(policyEntry, attribute, credential, null)
            assertTrue(revokedPolicy.isFailure)
            assertTrue(revokedPolicy.exceptionOrNull()?.message.orEmpty().contains("got 1"))
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa, outOfBand)
                .exceptionOrNull()?.message.orEmpty().contains("got 1"))
            for ((candidate, expected) in listOf(
                token(protectedChain = false) to CheckFailure.Reason.INVALID_SIGNATURE,
                token(exp = null) to CheckFailure.Reason.INVALID_VALIDITY,
                token(bits = 2) to CheckFailure.Reason.INVALID_LIST,
            )) {
                body = candidate
                assertTrue(policyValidator.validate(policyEntry, attribute, credential, null).isFailure)
                val failure = resolver.resolve(credential, force = true).metadata.entries.single().failure
                assertEquals(expected, failure)
            }
// A matching CA name is insufficient; the credential and list must share its key.
            val foreign = MsoStatusTestIssuer.create()
            body = foreign.statusList(uri)
            val twoRoots = msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(issuer.ca, foreign.ca)))
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa, twoRoots).isFailure,
                "Trusting both CAs must not authorize a list issued by a different CA")
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa,
                msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(foreign.ca)))).isFailure)
            assertTrue(policyValidator.validate(policyEntry, attribute, credential, null).isFailure)
            assertEquals(CheckFailure.Reason.UNAUTHORIZED_SIGNER,
                resolver.resolve(credential, force = true).metadata.entries.single().failure)
        } finally { resolver.close(); client.close() }
    }

}
