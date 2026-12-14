package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusListTestServer
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.vical.CertificateInfo
import id.walt.vical.Vical
import id.walt.vical.VicalData
import kotlinx.serialization.ExperimentalSerializationApi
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

import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.TrustRegistryServiceResolver

class Verifier2SessionCredentialPolicyValidationTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val sigAlg = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun configuredIacaAuthorizesMsoListsWithoutAnEmbeddedCa() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val foreign = MsoStatusTestIssuer.create()
        suspend fun vical(source: MsoStatusTestIssuer, docType: String = "org.iso.18013.5.1.mDL") = VicalPolicy(
            vical = Base64.encode(Vical.createAndSign(
                vicalData = VicalData(vicalProvider = "Test", date = source.at, certificateInfos = listOf(
                    CertificateInfo(certificate = source.ca.encodedDer.toByteArray(), serialNumber = byteArrayOf(1),
                        ski = byteArrayOf(2), docType = listOf(docType)),
                )),
                key = source.statusKey, algorithmId = Cose.Algorithm.ES256,
                signerCertificateChain = listOf(CoseCertificate(source.statusSigner.encodedDer.toByteArray())),
            ).toTaggedCbor()),
            enableDocumentTypeValidation = true,
        )
        val trusted = vical(issuer)
        val trustPolicies = listOf(trusted, X509TrustPolicy(listOf(issuer.ca.encodedPem)),
            X509TrustPolicy(listOf(Base64.encode(issuer.ca.encodedDer.toByteArray()))))
        val wrongType = vical(issuer, "org.example.other")
        val unrelated = vical(foreign)
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            for (identifierList in listOf(false, true)) {
                StatusListTestServer(if (identifierList) "application/identifierlist+cwt" else "application/statuslist+cwt").use { server ->
                    val identifier = byteArrayOf(1)
                    fun status(certificate: ByteArray? = null) = if (identifierList)
                        Status(identifierList = Status.IdentifierListInfo(identifier, UniformResourceIdentifier(server.uri), certificate))
                    else Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(server.uri)))
                    suspend fun credential(status: Status, statusListCertificate: ByteArray? = null) = CredentialParser.detectAndParse(
                        requireNotNull(issuer.credential(status, includeCa = false, statusListCertificate = statusListCertificate).signed),
                    ).second
                    val credential = credential(status())
                    val check = StatusPolicy(IETFStatusPolicyAttribute(value = 0u))
                    suspend fun verify(policy: CredentialVerificationPolicy2, data: DigitalCredential = credential) =
                        Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                            policies = Verification2Session.DefinedVerificationPolicies(
                                vc_policies = VCPolicyList(listOf(check)),
                                specific_vc_policies = mapOf("mdl" to VCPolicyList(listOf(policy))),
                            ), validatedCredentials = mapOf("mdl" to listOf(data), "without-vical" to listOf(data)),
                        )
                    val vicalRequests = AtomicInteger()
                    var unavailable = false
                    val vicalServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                        createContext("/vical") { exchange ->
                            val request = vicalRequests.incrementAndGet()
                            val body = Base64.decode(if (request == 1) trusted.vical else unrelated.vical)
                            exchange.responseHeaders.add("Content-Type", "application/cbor")
                            exchange.responseHeaders.add("Cache-Control", "no-store")
                            exchange.sendResponseHeaders(if (unavailable) 503 else 200, body.size.toLong())
                            exchange.responseBody.use { it.write(body) }
                        }
                        start()
                    }
                    try {
                        server.body = if (identifierList) issuer.identifierList(server.uri, emptyList()) else issuer.statusList(server.uri)
                        val remote = trusted.copy(vical = "", vicalUrl = "http://127.0.0.1:${vicalServer.address.port}/vical")
                        val snapshot = verify(remote)
                        assertTrue(snapshot.vcPolicies.single { it.queryId == "mdl" }.success)
                        assertTrue(snapshot.specificVcPolicies.getValue("mdl").single().success)
                        assertEquals(remote, snapshot.specificVcPolicies.getValue("mdl").single().policy)
                        assertEquals(1, vicalRequests.get(), "Trust and status must use the same VICAL snapshot")
                        unavailable = true
                        val failed = verify(remote)
                        assertFalse(failed.vcPolicies.single { it.queryId == "mdl" }.success)
                        assertFalse(failed.specificVcPolicies.getValue("mdl").single().success)
                        assertEquals(2, vicalRequests.get(), "A failed source is also resolved only once per evaluation")
                    } finally { vicalServer.stop(0) }
                    for (policy in trustPolicies) for (revoked in listOf(false, true)) {
                        server.body = if (identifierList) issuer.identifierList(server.uri, if (revoked) listOf(identifier) else emptyList())
                        else issuer.statusList(server.uri, if (revoked) 1u else 0u)
                        val results = verify(policy)
                        val result = results.vcPolicies.single { it.queryId == "mdl" }
                        assertEquals(!revoked, result.success, result.error)
                        if (revoked) assertEquals("Credential did not pass the 'credential-status' policy", result.error)
                        assertTrue(results.specificVcPolicies.getValue("mdl").single().success)
                        assertFalse(results.vcPolicies.single { it.queryId == "without-vical" }.success,
                            "A query-specific trust policy must not authorize other credentials")
                    }
                    server.body = if (identifierList) issuer.identifierList(server.uri, emptyList()) else issuer.statusList(server.uri)
                    for (policy in listOf(wrongType, unrelated, X509TrustPolicy(listOf(foreign.ca.encodedPem))))
                        assertFalse(verify(policy).vcPolicies.single { it.queryId == "mdl" }.success)
                    val explicitTrust = if (identifierList) credential(status(foreign.ca.encodedDer.toByteArray()))
                    else credential(status(), statusListCertificate = foreign.ca.encodedDer.toByteArray())
                    for (policy in trustPolicies) {
                        server.body = if (identifierList) foreign.identifierList(server.uri, emptyList()) else foreign.statusList(server.uri)
                        val accepted = verify(policy, explicitTrust)
                        assertTrue(accepted.vcPolicies.single { it.queryId == "mdl" }.success,
                            "A list signed under the explicit MSO trust point must pass")
                        assertTrue(accepted.specificVcPolicies.getValue("mdl").single().success)
                        server.body = if (identifierList) issuer.identifierList(server.uri, emptyList()) else issuer.statusList(server.uri)
                        assertFalse(verify(policy, explicitTrust).vcPolicies.single { it.queryId == "mdl" }.success,
                            "The configured IACA must not override an explicit MSO trust point")
                    }
                }
            }
        } finally {
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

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
            assertEquals("Credential did not pass the 'vical' policy", inapplicable.vcPolicies.single().error)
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
