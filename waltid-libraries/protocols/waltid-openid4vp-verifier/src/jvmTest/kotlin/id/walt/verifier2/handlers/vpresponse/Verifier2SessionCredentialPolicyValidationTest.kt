package id.walt.verifier2.handlers.vpresponse

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.MdocsExamples
import id.walt.policies2.vc.policies.VicalPolicy
import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.signatures.SdJwtCredentialSignature
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import id.walt.verifier2.data.Verification2Session
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Verifier2SessionCredentialPolicyValidationTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val sigAlg = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)

    @Test
    fun signaturePolicyAloneAcceptsX5cIssuerKey() = runTest {
        val (_, credential) = x5cSdJwtUnderRoot()
        val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
            policies = Verification2Session.DefinedVerificationPolicies(
                vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy())),
            ),
            validatedCredentials = mapOf("pid" to listOf(credential)),
        )

        assertTrue(results.vcPolicies.single().success, results.vcPolicies.toString())
    }

    @Test
    fun signatureWithX509TrustAcceptsAnchoredX5cIssuerKey() = runTest {
        val (root, credential) = x5cSdJwtUnderRoot()
        val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
            policies = Verification2Session.DefinedVerificationPolicies(
                vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy(), X509TrustPolicy(listOf(root.encodedPem)))),
            ),
            validatedCredentials = mapOf("pid" to listOf(credential)),
        )

        assertTrue(results.vcPolicies.all { it.success }, results.vcPolicies.toString())
    }

    @Test
    fun x509TrustWithWrongRootFailsOnTrustNotSignature() = runTest {
        val (_, credential) = x5cSdJwtUnderRoot()
        val (otherRoot, _) = x5cSdJwtUnderRoot()
        val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
            policies = Verification2Session.DefinedVerificationPolicies(
                vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy(), X509TrustPolicy(listOf(otherRoot.encodedPem)))),
            ),
            validatedCredentials = mapOf("pid" to listOf(credential)),
        )

        assertTrue(results.vcPolicies.single { it.policy is CredentialSignaturePolicy }.success)
        assertFalse(results.vcPolicies.single { it.policy is X509TrustPolicy }.success)
    }

    @Test
    fun statusTrafficWaitsForGeneralAndSpecificIssuerSignatures() = runTest {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/list") { exchange ->
                requests.incrementAndGet()
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write("invalid list".encodeToByteArray()) }
            }
            start()
        }
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val uri = "http://127.0.0.1:${server.address.port}/list"
            val status = Json.decodeFromString<CredentialVerificationPolicy2>(
                """{"policy":"credential-status","argument":{"discriminator":"ietf","value":0}}"""
            )
            for (signatureIsSpecific in listOf(false, true)) {
                val (_, credential) = x5cSdJwtUnderRoot(statusUri = uri, invalidSignature = true)
                val signature = CredentialSignaturePolicy()
                val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    policies = Verification2Session.DefinedVerificationPolicies(
                        vc_policies = VCPolicyList(if (signatureIsSpecific) listOf(status) else listOf(status, signature)),
                        specific_vc_policies = if (signatureIsSpecific) mapOf("pid" to VCPolicyList(listOf(signature))) else null,
                    ),
                    validatedCredentials = mapOf("pid" to listOf(credential)),
                )
                assertTrue(results.vcPolicies.single { it.policy === status }.error.orEmpty().contains("skipped"))
                assertEquals(0, requests.get())
            }
            val (_, valid) = x5cSdJwtUnderRoot(statusUri = uri)
            val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                policies = Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(status, CredentialSignaturePolicy()))),
                validatedCredentials = mapOf("pid" to listOf(valid)),
            )
            assertTrue(results.vcPolicies.single { it.policy is CredentialSignaturePolicy }.success)
            assertFalse(results.vcPolicies.single { it.policy === status }.success)
            assertEquals(1, requests.get())
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun vicalApplicabilityPrecedesSharedFetchAndEligiblePoliciesShareOneSnapshot() = runTest {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/vical") { exchange ->
                requests.incrementAndGet()
                exchange.sendResponseHeaders(200, 1)
                exchange.responseBody.use { it.write(byteArrayOf(0)) }
            }
            start()
        }
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val policy = VicalPolicy(vicalUrl = "http://127.0.0.1:${server.address.port}/vical")
            val (_, sdJwt) = x5cSdJwtUnderRoot()
            val inapplicable = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                policies = Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(policy))),
                validatedCredentials = mapOf("pid" to listOf(sdJwt)),
            )
            assertEquals("VICAL policy can currently only be applied to mdocs", inapplicable.vcPolicies.single().error)
            assertEquals(0, requests.get())

            val mdoc = CredentialParser.parseOnly(MdocsExamples.mdocsExampleBase64Url)
            val eligible = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                policies = Verification2Session.DefinedVerificationPolicies(
                    vc_policies = VCPolicyList(listOf(policy)),
                    specific_vc_policies = mapOf("pid" to VCPolicyList(listOf(policy.copy(enableDocumentTypeValidation = true)))),
                ),
                validatedCredentials = mapOf("pid" to listOf(mdoc)),
            )
            assertFalse(eligible.vcPolicies.single().success)
            assertFalse(eligible.specificVcPolicies.getValue("pid").single().success)
            assertEquals(1, requests.get(), "eligible policies must share the fetched snapshot")
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    private suspend fun generateKey(id: String) = runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(
            id = KeyId(id),
            spec = KeySpec.Ec(EcCurve.P256),
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
    )

    /** An SD-JWT VC signed by a leaf certificate in its `x5c`, issued under a fresh root CA (returned first). */
    private suspend fun x5cSdJwtUnderRoot(statusUri: String? = null, invalidSignature: Boolean = false): Pair<X509Certificate, DigitalCredential> {
        val rootKey = generateKey("root-key")
        val root = X509CertificateUtil.createSelfSignedCertificate(rootKey, sigAlg) {
            subjectDn = "CN=Root CA"
        }
        val key = generateKey("issuer-key")
        val certificate = X509CertificateUtil.createCertificate(rootKey, root, sigAlg) {
            subjectDn = "CN=Credential issuer"
            subjectPublicKey(key)
            extensionSan { addDnsName("issuer.example") }
        }
        val payload = buildJsonObject {
            put("iss", "https://issuer.example")
            put("vct", "https://issuer.example/identity-credential")
            put("_sd_alg", "sha-256")
            statusUri?.let { uri -> putJsonObject("status") { putJsonObject("status_list") { put("uri", uri); put("idx", 0) } } }
        }
        val signed = CompactJws.sign(
            payload = Json.encodeToString(payload).encodeToByteArray(),
            key = if (invalidSignature) generateKey("unrelated-key") else key,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("typ", "dc+sd-jwt")
                put("x5c", JsonArray(listOf(JsonPrimitive(Base64.encode(certificate.encodedDer.toByteArray())))))
            },
        )
        return root to SdJwtCredential(
            dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
            credentialData = payload,
            issuer = "https://issuer.example",
            signature = SdJwtCredentialSignature(signed, CompactJws.decodeUnverified(signed).protectedHeader),
            signed = signed,
        )
    }
}
