package id.walt.verifier2.handlers.vpresponse

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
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
import id.walt.verifier2.data.Verification2Session
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.TrustRegistryServiceResolver
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlin.test.assertEquals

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
    fun leafOnlyStatusSignerUsesTheEtsiDecisionForItsOwnCredential() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val uri = "http://127.0.0.1:${server.address.port}/status"
            val caKey = generateKey("issuing-ca")
            val (ca, credential) = x5cSdJwtUnderRoot(caKey, uri)
            val (otherCa, otherCredential) = x5cSdJwtUnderRoot(statusUri = uri)
            val statusKey = generateKey("status-signer")
            val statusLeaf = X509CertificateUtil.createCertificate(caKey, ca, sigAlg) {
                subjectDn = "CN=Status signer"
                subjectPublicKey(statusKey)
                extensionExtendedKeyUsage { addKeyUsage("1.3.6.1.5.5.7.3.45") }
            }
            serveStatus(server, uri, statusKey, statusLeaf)
            server.start()

            val registry = object : TrustRegistryServiceResolver {
                override suspend fun resolveCertificateChain(
                    certificateChainPem: List<String>, expectedEntityType: String?, expectedServiceType: String?,
                ): ETSITrustListPolicy.TrustDecisionResponse {
                    val leaf = X509CertificateUtil.parseCertificatePem(certificateChainPem.single())
                    val issuer = listOf(ca, otherCa).single {
                        X509CertificateUtil.validateCertificateChain(listOf(leaf), it).valid
                    }
                    return ETSITrustListPolicy.TrustDecisionResponse(
                        decision = "TRUSTED",
                        evidence = listOf(ETSITrustListPolicy.TrustEvidenceDto("DIRECT_ISSUING_CA", Base64.encode(issuer.encodedDer.toByteArray()))),
                    )
                }
                override suspend fun resolveByPublicKey(
                    publicKeyJwk: String, expectedEntityType: String?, expectedServiceType: String?,
                ): ETSITrustListPolicy.TrustDecisionResponse = error("Expected a certificate chain")
            }
            val status = StatusPolicy(IETFStatusPolicyAttribute(value = 0u))
            val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                Verification2Session.DefinedVerificationPolicies(
                    vc_policies = VCPolicyList(listOf(status)),
                    specific_vc_policies = mapOf(
                        "pid" to VCPolicyList(listOf(ETSITrustListPolicy())),
                        "unaccepted-source" to VCPolicyList(listOf(ETSITrustListPolicy(requireAuthenticated = true))),
                    ),
                ),
                mapOf(
                    "pid" to listOf(credential, otherCredential),
                    "without-trust" to listOf(credential),
                    "unaccepted-source" to listOf(credential),
                ),
                PolicyExecutionContext(mapOf(PolicyServiceKey.TRUST_REGISTRY_RESOLVER to registry)),
            )
            val issuerResults = results.specificVcPolicies.getValue("pid")
            assertEquals(listOf(true, true), issuerResults.map { it.success }, issuerResults.toString())
            assertFalse(results.specificVcPolicies.getValue("unaccepted-source").single().success)
            val checks = results.vcPolicies
            assertEquals(listOf(true, false, false, false), checks.map { it.success }, checks.toString())
            checks.drop(1).forEach { assertTrue(it.error?.isNotBlank() == true) }
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    private suspend fun serveStatus(
        server: HttpServer, uri: String, statusKey: Key, statusLeaf: X509Certificate, includeExpiry: Boolean = true,
    ) {
        val token = CompactJws.sign(
            payload = buildJsonObject {
                put("sub", uri)
                put("iat", kotlin.time.Clock.System.now().epochSeconds)
                if (includeExpiry) put("exp", kotlin.time.Clock.System.now().epochSeconds + 600)
                putJsonObject("status_list") {
                    put("bits", 1)
                    put("lst", "eJxjAAAAAQAB") // zlib-compressed 0x00
                }
            }.toString().encodeToByteArray(),
            key = statusKey,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("typ", "statuslist+jwt")
                putJsonArray("x5c") { add(Base64.encode(statusLeaf.encodedDer.toByteArray())) }
            },
        ).encodeToByteArray()
        server.createContext(java.net.URI(uri).path) { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/statuslist+jwt")
            exchange.sendResponseHeaders(200, token.size.toLong())
            exchange.responseBody.use { it.write(token) }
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
    private suspend fun x5cSdJwtUnderRoot(
        rootKey: Key? = null,
        statusUri: String? = null,
        vct: String = "https://issuer.example/identity-credential",
        signerKey: Key? = null,
        invalidSignature: Boolean = false,
    ): Pair<X509Certificate, DigitalCredential> {
        val issuerKey = rootKey ?: generateKey("root-key")
        val root = X509CertificateUtil.createSelfSignedCertificate(issuerKey, sigAlg) {
            subjectDn = "CN=Root CA"
            extensionBasicConstraints { cA = true }
        }
        val key = signerKey ?: generateKey("issuer-key")
        val certificate = X509CertificateUtil.createCertificate(issuerKey, root, sigAlg) {
            subjectDn = "CN=Credential issuer"
            subjectPublicKey(key)
            extensionSan { addDnsName("issuer.example") }
        }
        val payload = buildJsonObject {
            put("iss", "https://issuer.example")
            put("vct", vct)
            put("_sd_alg", "sha-256")
            statusUri?.let {
                putJsonObject("status") {
                    putJsonObject("status_list") {
                        put("idx", 0)
                        put("uri", it)
                    }
                }
            }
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
