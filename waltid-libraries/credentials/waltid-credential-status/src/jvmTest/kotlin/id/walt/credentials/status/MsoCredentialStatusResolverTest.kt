@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.credentials.status

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseContentType
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.createAndSign
import id.walt.cose.toCoseKey
import id.walt.cose.toCoseSigner
import id.walt.credentials.formats.MdocsCredential
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.bit.BitValueReaderFactory
import id.walt.policies2.vc.policies.status.content.CwtParser
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.expansion.TokenStatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.reader.IETFCwtStatusValueReader
import id.walt.policies2.vc.policies.status.reader.format.CwtFormatMatcher
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.msoStatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.validator.IETFStatusValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import id.walt.policies2.vc.policies.status.model.IETFStatusContent
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.model.IndexedStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.ExperimentalSerializationApi

class MsoCredentialStatusResolverTest {
    @Test
    fun signedMdocUsesItsIssuingCaAndEnforcesTheMsoCwtProfile() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        suspend fun key(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            id = KeyId(id), spec = KeySpec.Ec(EcCurve.P256), usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        val caKey = key("iaca")
        val ca = X509CertificateUtil.createSelfSignedCertificate(caKey, algorithm) {
            subjectDn = "CN=Test IACA"; extensionBasicConstraints { cA = true }
        }
        val issuerKey = key("document-signer")
        val statusKey = key("status-signer")
        suspend fun issued(subjectKey: Key, name: String) = X509CertificateUtil.createCertificate(caKey, ca, algorithm) {
            subjectDn = "CN=$name"; subjectPublicKey(subjectKey)
        }
        val issuer = issued(issuerKey, "Test document signer")
        val statusSigner = issued(statusKey, "Test status signer")
        fun X509Certificate.cose() = CoseCertificate(encodedDer.toByteArray())
        val holderKey = (issuerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        val uri = "https://status.example/mdoc-list"
        val docType = "org.iso.18013.5.1.mDL"
        val at = Clock.System.now()
        val issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = issuerKey, signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(issuer.cose(), ca.cose()), holderKey = holderKey, docType = docType,
            data = MdocIssuer.MdocUniversalIssuanceData(mapOf("org.iso.18013.5.1" to buildJsonObject { put("family_name", "Example") })),
            validFrom = at, validUntil = at + 1.hours, signedAt = at,
            status = Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(uri))),
        )
        val credential = MdocsCredential(
            credentialData = buildJsonObject {}, docType = docType,
            signed = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
                coseCompliantCbor.encodeToByteArray(Document(docType = docType, issuerSigned = issuerSigned))),
        )
        // ISO issuerAuth omits the IACA. Status verification must use the configured trust source.
        val withoutCa = MdocsCredential(
            credentialData = buildJsonObject {}, docType = docType,
            signed = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
                coseCompliantCbor.encodeToByteArray(Document(docType = docType, issuerSigned = IssuerSigned.fromIssuerSignedLists(
                    namespaces = requireNotNull(issuerSigned.namespaces),
                    issuerAuth = issuerSigned.issuerAuth.copy(unprotected = CoseHeaders(x5chain = listOf(issuer.cose()))),
                )))),
        )
        val outOfBand = msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(ca)))
        suspend fun token(bits: Int = 1, exp: Long? = (at + 1.hours).epochSeconds,
            protectedChain: Boolean = true, certificate: X509Certificate = statusSigner, value: UInt = 1u,
            signer: Key = statusKey, coseAlgorithm: Int = Cose.Algorithm.ES256): ByteArray =
            CoseSign1.createAndSign(
                protectedHeaders = CoseHeaders(algorithm = coseAlgorithm,
                    type = CoseContentType.AsString("application/statuslist+cwt"),
                    x5chain = listOf(certificate.cose()).takeIf { protectedChain }),
                unprotectedHeaders = CoseHeaders(x5chain = listOf(certificate.cose()).takeUnless { protectedChain }),
                payload = coseCompliantCbor.encodeToByteArray(Token(uri, exp, at.epochSeconds,
                    IETFStatusContent(bits, TokenStatusListCodec.encode(listOf(IndexedStatus(0, value)), bits, 16)))),
                signer = signer.toCoseSigner(coseAlgorithm),
            ).toTagged()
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
            val rsa = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                id = KeyId("rsa-status"), spec = KeySpec.Rsa(2048), usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))
            val rsaCertificate = issued(rsa, "RSA status signer")
            val rsaBody = token(certificate = rsaCertificate, value = 0u, signer = rsa, coseAlgorithm = Cose.Algorithm.RS256)
            body = rsaBody
            assertTrue(policyValidator.validate(policyEntry, attribute, credential, outOfBand).isFailure)
            assertEquals(CheckFailure.Reason.UNSUPPORTED_PROOF,
                resolver.resolve(credential, force = true).metadata.entries.single().failure)
            val generic = policyValidator.evaluate(policyEntry, attribute, credential, StatusListSignerAuthorizer { true },
                suppliedContent = StatusListContent.Binary(rsaBody), profile = StatusProtocol.TOKEN_STATUS_LIST)
            assertEquals(0u, generic.getOrThrow().value, "Generic IETF status lists retain RSA support")
            val caCertificate = X509CertificateUtil.createCertificate(caKey, ca, algorithm) {
                subjectDn = "CN=Intermediate"
                subjectPublicKey(statusKey)
                extensionBasicConstraints { cA = true }
            }
            for ((candidate, expected) in listOf(
                token(certificate = caCertificate) to CheckFailure.Reason.UNAUTHORIZED_SIGNER,
                token(protectedChain = false) to CheckFailure.Reason.INVALID_SIGNATURE,
                token(exp = null) to CheckFailure.Reason.INVALID_VALIDITY,
                token(bits = 2) to CheckFailure.Reason.INVALID_LIST,
            )) {
                body = candidate
                assertTrue(policyValidator.validate(policyEntry, attribute, credential, null).isFailure)
                val failure = resolver.resolve(credential, force = true).metadata.entries.single().failure
                assertEquals(expected, failure)
            }
            val foreignCaKey = key("foreign-ca")
            val foreignCa = X509CertificateUtil.createSelfSignedCertificate(foreignCaKey, algorithm) {
                // A matching CA name is insufficient; the credential and list must share its key.
                subjectDn = "CN=Test IACA"; extensionBasicConstraints { cA = true }
            }
            val foreignStatus = X509CertificateUtil.createCertificate(foreignCaKey, foreignCa, algorithm) {
                subjectDn = "CN=Foreign status signer"; subjectPublicKey(statusKey)
            }
            body = token(certificate = foreignStatus)
            val twoRoots = msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(ca, foreignCa)))
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa, twoRoots).isFailure,
                "Trusting both CAs must not authorize a list issued by a different CA")
            assertTrue(policyValidator.validate(policyEntry, attribute, withoutCa,
                msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(foreignCa)))).isFailure)
            assertTrue(policyValidator.validate(policyEntry, attribute, credential, null).isFailure)
            assertEquals(CheckFailure.Reason.UNAUTHORIZED_SIGNER,
                resolver.resolve(credential, force = true).metadata.entries.single().failure)
        } finally { resolver.close(); client.close() }
    }

    @Serializable
    private data class Token(
        @CborLabel(2) val sub: String,
        @CborLabel(4) val exp: Long? = null,
        @CborLabel(6) val iat: Long,
        @CborLabel(65533) val statusList: IETFStatusContent,
    )
}
