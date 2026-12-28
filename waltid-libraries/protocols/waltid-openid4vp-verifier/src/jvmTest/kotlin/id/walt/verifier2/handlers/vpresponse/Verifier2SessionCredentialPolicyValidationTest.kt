@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.verifier2.handlers.vpresponse

import com.sun.net.httpserver.HttpServer
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
import id.walt.cose.*
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.MdocsExamples
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.signatures.SdJwtCredentialSignature
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusListTestServer
import id.walt.credentials.status.StatusTestIssuer
import id.walt.credentials.trust.IssuerTrustMaterial
import id.walt.credentials.trust.verifiedIssuerTrustMaterial
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection.Mechanism
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.TrustRegistryServiceResolver
import id.walt.policies2.vc.policies.VerifiedStatusSignerTrust
import id.walt.policies2.vc.policies.VicalPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.model.IndexedStatus
import id.walt.verifier2.data.Verification2Session
import id.walt.vical.CertificateInfo
import id.walt.vical.Vical
import id.walt.vical.VicalData
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.*
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.*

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
                val (_, credential) = x5cJwtUnderRoot(statusUri = uri, invalidSignature = true)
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
            val (_, valid) = x5cJwtUnderRoot(statusUri = uri)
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
            val (_, sdJwt) = x5cJwtUnderRoot()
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
    fun signaturePolicyAloneAcceptsX5cIssuerKey() = runTest {
        val (_, credential) = x5cJwtUnderRoot()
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
        val (root, credential) = x5cJwtUnderRoot()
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
        val (_, credential) = x5cJwtUnderRoot()
        val (otherRoot, _) = x5cJwtUnderRoot()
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
    fun onlyAuthenticatedDisallowedRevocationIsReportedForTheExactCredentialAndAttempt() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val base = "http://127.0.0.1:${server.address.port}"
            suspend fun signedStatus(path: String, value: UInt): DigitalCredential {
                val key = generateKey(path)
                val uri = "$base/$path"
                val (_, credential) = x5cJwtUnderRoot(statusUri = uri, signerKey = key)
                val chain = credential.verifiedIssuerTrustMaterial() as IssuerTrustMaterial.CertificateChain
                serveStatus(server, uri, key, X509CertificateUtil.parseCertificatePem(chain.pemChain.single()), value = value)
                return credential
            }
            val revoked = signedStatus("revoked", 1u)
            val suspended = signedStatus("suspended", 2u)
            val (_, untrusted) = x5cJwtUnderRoot(statusUri = "$base/revoked")
            val (_, unavailable) = x5cJwtUnderRoot(statusUri = "$base/not-found")
            server.start()

            suspend fun verify(
                credentials: List<DigitalCredential>,
                presentationId: String? = "first",
                status: StatusPolicy = StatusPolicy(),
            ) = Verifier2SessionCredentialPolicyValidation.evaluatePolicies(
                Verification2Session.DefinedVerificationPolicies(
                    vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy())),
                    specific_vc_policies = mapOf("pid" to VCPolicyList(listOf(status))),
                ),
                mapOf("pid" to credentials),
                PolicyExecutionContext.Empty.withVerificationSessionId("session"),
                presentationId,
            )

            val first = verify(listOf(suspended, revoked, untrusted, unavailable))
            for (result in first.results.specificVcPolicies.getValue("pid")) {
                assertFalse(result.success)
                assertEquals("Credential did not pass the 'credential-status' policy", result.error)
                assertEquals(null, result.result)
            }
            assertEquals(
                listOf(AuthenticatedStatusRejection("session", "first", "pid", 1, Mechanism.STATUS_LIST)),
                first.statusRejections,
            )
            val allowed = verify(listOf(revoked), status = StatusPolicy(IETFStatusPolicyAttribute(value = 1u)))
            assertTrue(allowed.results.specificVcPolicies.getValue("pid").single().success)
            assertTrue(allowed.statusRejections.isEmpty())
            val uncorrelated = verify(listOf(revoked), presentationId = null)
            assertFalse(uncorrelated.results.specificVcPolicies.getValue("pid").single().success)
            assertTrue(uncorrelated.statusRejections.isEmpty())

            val second = verify(listOf(revoked), presentationId = "second", status = StatusPolicy(IETFStatusPolicyAttribute(value = 0u)))
            assertFalse(second.results.specificVcPolicies.getValue("pid").single().success)
            assertEquals(AuthenticatedStatusRejection("session", "second", "pid", 0, Mechanism.STATUS_LIST),
                second.statusRejections.single())
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun leafOnlyJwtStatusUsesOnlyItsVerifiedX509IssuingCa() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val base = "http://127.0.0.1:${server.address.port}"
            val caKey = generateKey("x509-status-ca")
            val (ca, credential) = x5cJwtUnderRoot(caKey, "$base/active")
            val otherCaKey = generateKey("other-x509-status-ca", KeySpec.Rsa(2048))
            val (otherCa, otherCredential) = x5cJwtUnderRoot(otherCaKey, "$base/active")
            val (_, withoutEku) = x5cJwtUnderRoot(caKey, "$base/no-eku")
            val (_, w3cCredential) = x5cJwtUnderRoot(caKey, "$base/active", w3c = true)
            val (_, w3cWithoutEku) = x5cJwtUnderRoot(caKey, "$base/no-eku", w3c = true)
            val (_, w3cOtherCa) = x5cJwtUnderRoot(otherCaKey, "$base/active", w3c = true)
            val statusKey = generateKey("x509-status-leaf")
            for ((path, withEku) in listOf("active" to true, "no-eku" to false)) {
                val certificate = X509CertificateUtil.createCertificate(caKey, ca, sigAlg) {
                    subjectDn = "CN=Status signer"
                    subjectPublicKey(statusKey)
                    if (withEku) extensionExtendedKeyUsage { addKeyUsage("1.3.6.1.5.5.7.3.45") }
                }
                serveStatus(server, "$base/$path", statusKey, certificate)
                if (withEku) {
                    serveStatus(server, "$base/revoked", statusKey, certificate, value = 1u)
                    val bitstringUri = "$base/bitstring"
                    val fixture = StatusTestIssuer.create(bitstringUri)
                    val claims = Json.parseToJsonElement(
                        CompactJws.decodeUnverified(fixture.w3cList()).payload.decodeToString(),
                    ).jsonObject
                    val vc = claims.getValue("vc").jsonObject
                    val issuer = JsonPrimitive("https://status.example")
                    val payload = JsonObject(claims + mapOf(
                        "iss" to issuer,
                        "vc" to JsonObject(vc + ("issuer" to issuer)),
                    ))
                    serveSignedStatus(server, bitstringUri, statusKey, certificate, "vc+jwt", payload)
                }
            }
            server.start()

            val trusted = X509TrustPolicy(listOf(ca.encodedPem, otherCa.encodedPem))
            // Both credential issuers are trusted. Only the first issued the status signer's certificate.
            val (_, revoked) = x5cJwtUnderRoot(caKey, "$base/revoked")
            val (_, unauthorized) = x5cJwtUnderRoot(otherCaKey, "$base/revoked")
            val evaluation = Verifier2SessionCredentialPolicyValidation.evaluatePolicies(
                Verification2Session.DefinedVerificationPolicies(
                    vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy(), trusted, StatusPolicy())),
                ),
                mapOf("pid" to listOf(revoked, unauthorized)),
                PolicyExecutionContext.Empty.withVerificationSessionId("session"),
                presentationId = "delegated",
            )
            val checks = evaluation.results.vcPolicies
            assertTrue(checks.filter { it.policy !is StatusPolicy }.all { it.success })
            assertEquals(listOf(false, false), checks.filter { it.policy is StatusPolicy }.map { it.success })
            assertEquals(
                listOf(AuthenticatedStatusRejection("session", "delegated", "pid", 0, Mechanism.STATUS_LIST)),
                evaluation.statusRejections,
            )

            val bitstringUri = "$base/bitstring"
            // Prove the X.509 authorizer would accept this W3C signer if routed to it.
            val x509Authorizer = delegatedStatusSignerAuthorizer(ca.encodedPem)
            val configuredW3cAuthority = PolicyExecutionContext(mapOf(
                PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to StatusListSignerAuthorizer { request ->
                    request.statusListUri == bitstringUri && x509Authorizer.authorize(request)
                },
            ))
            val explicitW3c = StatusPolicy(W3CStatusPolicyAttribute(value = 0u, purpose = "revocation", type = "BitstringStatusList"))
            val explicitIetf = StatusPolicy(IETFStatusPolicyAttribute(value = 0u))
            val automatic = StatusPolicy()
            for (ietfUri in listOf(null, "$base/active")) {
                val (_, w3cStatusCredential) = x5cJwtUnderRoot(caKey, ietfUri, w3c = true, w3cStatusUri = bitstringUri)
                val evidence = mutableListOf<VerifiedStatusSignerTrust>()
                trusted.verifyWithStatusSignerTrust(
                    w3cStatusCredential, PolicyExecutionContext.Empty, true, evidence::add,
                ).getOrThrow()
                assertEquals(1, evidence.size)
                if (ietfUri != null) {
                    explicitIetf.verifyWithStatusSignerTrust(
                        w3cStatusCredential, PolicyExecutionContext.Empty, evidence,
                    ).getOrThrow()
                    assertFalse(automatic.verify(w3cStatusCredential, configuredW3cAuthority).isSuccess)
                }
                for ((mode, policy) in listOf("explicit W3C" to explicitW3c, "automatic" to automatic)) {
                    val denied = policy.verifyWithStatusSignerTrust(
                        w3cStatusCredential, PolicyExecutionContext.Empty, evidence,
                    )
                    assertFalse(denied.isSuccess, "$mode let IETF signer trust authorize W3C (IETF entry: ${ietfUri != null})")
                    policy.verifyWithStatusSignerTrust(w3cStatusCredential, configuredW3cAuthority, evidence).getOrThrow()
                }
            }
            val credentialLeaf = CompactJws.decodeUnverified(requireNotNull(credential.signed))
                .protectedHeader.getValue("x5c").jsonArray.single().jsonPrimitive.content
            val pinned = X509TrustPolicy(listOf(credentialLeaf, ca.encodedPem))
            val wrongCa = X509TrustPolicy(listOf(otherCa.encodedPem))
            val result = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                Verification2Session.DefinedVerificationPolicies(
                    vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy(), StatusPolicy())),
                    specific_vc_policies = mapOf(
                        "pid" to VCPolicyList(listOf(trusted)),
                        "w3c" to VCPolicyList(listOf(trusted)),
                        "pinned" to VCPolicyList(listOf(pinned)),
                        "wrong-ca" to VCPolicyList(listOf(wrongCa)),
                    ),
                ),
                mapOf(
                    "pid" to listOf(credential, otherCredential, withoutEku),
                    "w3c" to listOf(w3cCredential, w3cOtherCa, w3cWithoutEku),
                    "pinned" to listOf(credential),
                    "wrong-ca" to listOf(credential),
                    "without-trust" to listOf(credential),
                ),
            )
            assertTrue(result.vcPolicies.filter { it.policy is CredentialSignaturePolicy }.all { it.success })
            val jwtQueries = listOf("pid", "w3c")
            for (query in jwtQueries) {
                val trustResults = result.specificVcPolicies.getValue(query)
                assertEquals(listOf(true, true, true), trustResults.map { it.success }, query)
            }
            val statuses = result.vcPolicies.filter { it.queryId in jwtQueries && it.policy is StatusPolicy }
            assertEquals(
                jwtQueries.associateWith { listOf(true, false, false) },
                jwtQueries.associateWith { query -> statuses.filter { it.queryId == query }.map { it.success } },
                statuses.toString(),
            )
            assertTrue(result.specificVcPolicies.getValue("pinned").single().success)
            assertFalse(result.specificVcPolicies.getValue("wrong-ca").single().success)
            for (query in listOf("pinned", "wrong-ca", "without-trust")) {
                assertFalse(result.vcPolicies.single { it.queryId == query && it.policy is StatusPolicy }.success, query)
            }
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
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
            val (ca, credential) = x5cJwtUnderRoot(caKey, uri)
            val (otherCa, otherCredential) = x5cJwtUnderRoot(statusUri = uri)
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
            checks.drop(1).forEach { assertEquals("Credential did not pass the 'credential-status' policy", it.error) }
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun sdJwtUsesOnlyItsListedProvidersRevocationService() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val uri = "http://127.0.0.1:${server.address.port}/status"
            val (issuance, pid) = x5cJwtUnderRoot(statusUri = uri)
            val revocationKey = generateKey("revocation-ca")
            val (revocation, _) = x5cJwtUnderRoot(revocationKey)
            val (other, _) = x5cJwtUnderRoot()
            val statusKey = generateKey("status-signer")
            val statusLeaf = X509CertificateUtil.createCertificate(revocationKey, revocation, sigAlg) {
                subjectDn = "CN=Status signer"
                subjectPublicKey(statusKey)
            }
            serveStatus(server, uri, statusKey, statusLeaf)
            val issuerKey = generateKey("pid-issuer")
            val sameKeyUri = "$uri/issuer-key"
            val (sameKeyCa, sameKeyPid) = x5cJwtUnderRoot(statusUri = sameKeyUri, signerKey = issuerKey)
            val issuerChain = sameKeyPid.verifiedIssuerTrustMaterial() as IssuerTrustMaterial.CertificateChain
            serveStatus(server, sameKeyUri, issuerKey, X509CertificateUtil.parseCertificatePem(issuerChain.pemChain.single()))
            val noExpiryUri = "$uri/no-expiry"
            val (noExpiryCa, noExpiryPid) = x5cJwtUnderRoot(statusUri = noExpiryUri)
            serveStatus(server, noExpiryUri, statusKey, statusLeaf, includeExpiry = false)
            server.start()

            suspend fun check(
                source: String, expected: Boolean, credential: DigitalCredential = pid,
                allowStale: Boolean = false, expectedEntity: String? = null, allowHostSigner: Boolean = true,
                statusPolicy: StatusPolicy = StatusPolicy(IETFStatusPolicyAttribute(value = 0u)),
            ) {
                val checks = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(
                        ETSITrustListPolicy(trustLists = listOf(source), allowStaleSource = allowStale, expectedEntityType = expectedEntity),
                        statusPolicy,
                    ))),
                    mapOf("pid" to listOf(credential)),
                    PolicyExecutionContext(mapOf(
                        PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to StatusListSignerAuthorizer { allowHostSigner },
                    )),
                ).vcPolicies
                assertTrue(checks.first().success, checks.first().error)
                assertEquals(expected, checks.last().success, checks.last().error)
            }
            check(pidList(issuance, revocation, other, territory = "FR"), true, allowHostSigner = false, statusPolicy = StatusPolicy())
            // The issuer CA also serves another provider's revocation role.
            check(pidList(issuance, revocation, issuance), true, expectedEntity = "PID_PROVIDER")
            check(pidList(issuance, other, revocation), false)
            check(pidList(issuance, revocation, other, withdrawn = true), false)
            check(pidList(sameKeyCa, revocation, other), false, sameKeyPid)
            check(pidList(noExpiryCa, revocation, other), false, noExpiryPid)
            val (noReferenceCa, noReferencePid) = x5cJwtUnderRoot()
            check(pidList(noReferenceCa, revocation, other), false, noReferencePid, statusPolicy = StatusPolicy())
            check(pidList(issuance, revocation, other, nextUpdate = "2026-02-01T00:00:00Z"), false, allowStale = true)
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun pidMdocUsesTheListedRevocationAnchorAndRequiresACwt() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val uri = "http://127.0.0.1:${server.address.port}/mdoc"
            val issuanceKey = generateKey("issuance-ca")
            val (issuance, _) = x5cJwtUnderRoot(issuanceKey)
            val revocationKey = generateKey("revocation-ca")
            val (revocation, _) = x5cJwtUnderRoot(revocationKey)
            val statusKey = generateKey("status-key")
            val statusLeaf = X509CertificateUtil.createCertificate(revocationKey, revocation, sigAlg) {
                subjectDn = "CN=Status signer"
                subjectPublicKey(statusKey)
            }
            val at = Clock.System.now()
            val claims = CborMap(mapOf(
                CborInteger(2) to CborString(uri), CborInteger(6) to CborInteger(at.epochSeconds),
                CborInteger(4) to CborInteger((at + 1.hours).epochSeconds),
                CborInteger(65533) to CborMap(mapOf(
                    CborString("bits") to CborInteger(1),
                    CborString("lst") to CborByteString(Base64.UrlSafe.decode("eJxjAAAAAQAB")),
                )),
            ))
            val token = CoseSign1.createAndSign(
                protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256,
                    type = CoseContentType.AsString("application/statuslist+cwt"),
                    x5chain = listOf(CoseCertificate(statusLeaf.encodedDer.toByteArray()))),
                payload = coseCompliantCbor.encodeToByteArray(CborElement.serializer(), claims),
                signer = statusKey.toCoseSigner(Cose.Algorithm.ES256),
            ).toTagged()
            val acceptHeaders = java.util.concurrent.ConcurrentLinkedQueue<String>()
            server.createContext("/mdoc") { exchange ->
                acceptHeaders.add(exchange.requestHeaders.getFirst("Accept"))
                exchange.responseHeaders.add("Content-Type", "application/statuslist+cwt")
                exchange.sendResponseHeaders(200, token.size.toLong())
                exchange.responseBody.use { it.write(token) }
            }
            val jwtUri = "$uri/jwt"
            serveStatus(server, jwtUri, statusKey, statusLeaf)
            server.start()

            val docKey = generateKey("document-signer")
            val docLeaf = X509CertificateUtil.createCertificate(issuanceKey, issuance, sigAlg) {
                subjectDn = "CN=Document signer,C=DE"
                subjectPublicKey(docKey)
            }
            val source = pidList(issuance, revocation, issuance)
            suspend fun check(
                credential: MdocsCredential, expected: Boolean, list: String = source, allowHostSigner: Boolean = true,
            ) {
                val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(
                        ETSITrustListPolicy(trustLists = listOf(list), expectedEntityType = "PID_PROVIDER"), StatusPolicy(IETFStatusPolicyAttribute(value = 0u)),
                    ))), mapOf("pid" to listOf(credential)),
                    PolicyExecutionContext(mapOf(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to StatusListSignerAuthorizer { allowHostSigner })),
                ).vcPolicies
                assertTrue(results.first().success, results.first().error)
                assertEquals(expected, results.last().success, results.last().error)
            }
            val credential = mdoc(docKey, docLeaf, uri)
            check(credential, true)
            check(mdoc(docKey, docLeaf, uri, explicitAnchor = revocation), true)
            val reissuedAnchor = X509CertificateUtil.createSelfSignedCertificate(revocationKey, sigAlg) {
                subjectDn = revocation.data.subjectDn
                extensionBasicConstraints { cA = true }
            }
            check(mdoc(docKey, docLeaf, uri, explicitAnchor = reissuedAnchor), false)
            check(credential, false, pidList(issuance, issuance, revocation))
            check(mdoc(docKey, docLeaf, jwtUri), false)
            check(mdoc(docKey, docLeaf, null).copy(credentialData = buildJsonObject {
                putJsonObject("status") { putJsonObject("status_list") { put("idx", 0); put("uri", uri) } }
            }), false)
            // The same provider roles apply with a different country in both the list and the document signer.
            val otherLeaf = X509CertificateUtil.createCertificate(issuanceKey, issuance, sigAlg) {
                subjectDn = "CN=Document signer,C=FR"
                subjectPublicKey(docKey)
            }
            val otherPid = mdoc(docKey, otherLeaf, uri)
            val otherList = pidList(issuance, revocation, issuance, territory = "FR")
            check(otherPid, true, otherList, allowHostSigner = false)
            // A listed issuance CA cannot also authorize status unless listed for that role.
            check(otherPid, false, pidList(issuance, issuance, revocation, territory = "FR"))
            check(mdoc(docKey, otherLeaf, uri, explicitAnchor = issuance), false, otherList, allowHostSigner = true)
            assertTrue(acceptHeaders.isNotEmpty())
            assertTrue(acceptHeaders.all { it == "application/statuslist+cwt" })
        } finally {
            server.stop(0)
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    private suspend fun mdoc(
        key: Key, leaf: X509Certificate, uri: String?, explicitAnchor: X509Certificate? = null,
    ): MdocsCredential {
        val docType = "eu.europa.ec.eudi.pid.1"
        val at = Clock.System.now()
        val issued = MdocIssuer.issueUniversal(
            issuerKey = key, signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(CoseCertificate(leaf.encodedDer.toByteArray())),
            holderKey = (key.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
            docType = docType, data = MdocIssuer.MdocUniversalIssuanceData(mapOf(docType to buildJsonObject { put("family_name", "Example") })),
            validFrom = at, validUntil = at + 1.hours, signedAt = at,
            status = uri?.let { Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(it))) },
        )
        // The published issuance model omits the optional certificate. Sign the full MSO including it.
        val issuerSigned = if (explicitAnchor == null) issued else {
            val mso = issued.issuerAuth.decodeIsoPayload<CborElement>() as CborMap
            val statusList = CborMap(mapOf(CborString("idx") to CborInteger(0), CborString("uri") to CborString(requireNotNull(uri)),
                CborString("certificate") to CborByteString(explicitAnchor.encodedDer.toByteArray())))
            val withAnchor = CborMap(mso + (CborString("status") to CborMap(mapOf(CborString("status_list") to statusList))))
            val bytes = coseCompliantCbor.encodeToByteArray(CborElement.serializer(), withAnchor)
            val signed = CoseSign1.createAndSign(protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
                unprotectedHeaders = issued.issuerAuth.unprotected,
                payload = coseCompliantCbor.encodeToByteArray(CborElement.serializer(), CborByteString(bytes, 24u)),
                signer = key.toCoseSigner(Cose.Algorithm.ES256))
            IssuerSigned.fromIssuerSignedLists(issued.namespaces.orEmpty(), signed)
        }
        val document = Document(docType = docType, issuerSigned = issuerSigned)
        return CredentialParser.handleMdocDocument(Base64.UrlSafe.encode(coseCompliantCbor.encodeToByteArray(document)), document).second
    }

    private fun pidList(
        issuance: X509Certificate, revocation: X509Certificate, other: X509Certificate, withdrawn: Boolean = false,
        nextUpdate: String = "2099-01-01T00:00:00Z", territory: String = "DE",
    ): String {
        fun service(role: String, anchor: X509Certificate, withdrawn: Boolean = false) = """
            {"ServiceInformation":{
              "ServiceName":[{"lang":"en","value":"$role"}],
              "ServiceTypeIdentifier":"http://uri.etsi.org/19602/SvcType/PID/$role",
              ${if (withdrawn) """"ServiceStatus":"urn:example/withdrawn",""" else ""}
              "ServiceDigitalIdentity":{"X509Certificates":[{"val":"${Base64.encode(anchor.encodedDer.toByteArray())}"}]}
            }}
        """
        fun provider(name: String, vararg services: String) = """
            {"TrustedEntityInformation":{
              "TEName":[{"lang":"en","value":"$name"}],
              "TEAddress":{"TEPostalAddress":[{"lang":"en","StreetAddress":"1 Test St","Locality":"Berlin","Country":"$territory"}],
                           "TEElectronicAddress":[{"lang":"en","uriValue":"mailto:test@example.org"}]},
              "TEInformationURI":[{"lang":"en","uriValue":"http://uri.etsi.org/19602/ListOfTrustedEntities/PIDProvider/$territory"}]
            },"TrustedEntityServices":[${services.joinToString(",")}]}
        """
        return """
            {"LoTE":{"ListAndSchemeInformation":{
              "LoTEVersionIdentifier":1,"LoTESequenceNumber":1,"SchemeTerritory":"$territory",
              "LoTEType":"http://uri.etsi.org/19602/LoTEType/EUPIDProvidersList",
              "StatusDeterminationApproach":"http://uri.etsi.org/19602/PIDProvidersList/StatusDetn/EU",
              "SchemeOperatorName":[{"lang":"en","value":"Test operator"}],
              "ListIssueDateTime":"2026-01-01T00:00:00Z","NextUpdate":"$nextUpdate"
            },"TrustedEntitiesList":[
              ${provider("First provider", service("Issuance", issuance), service("Revocation", revocation, withdrawn))},
              ${provider("Second provider", service("Revocation", other))}
            ]}}
        """
    }

    private suspend fun serveStatus(
        server: HttpServer, uri: String, statusKey: Key, statusLeaf: X509Certificate, includeExpiry: Boolean = true,
        value: UInt = 0u,
    ) {
        val bits = if (value > 1u) 2 else 1
        val payload = buildJsonObject {
            put("sub", uri)
            put("iat", Clock.System.now().epochSeconds)
            if (includeExpiry) put("exp", Clock.System.now().epochSeconds + 600)
            putJsonObject("status_list") {
                put("bits", bits)
                put("lst", TokenStatusListCodec.encode(listOf(IndexedStatus(index = 0, value = value)), bits, 16))
            }
        }
        serveSignedStatus(server, uri, statusKey, statusLeaf, "statuslist+jwt", payload)
    }

    private suspend fun serveSignedStatus(
        server: HttpServer, uri: String, statusKey: Key, statusLeaf: X509Certificate, type: String, payload: JsonObject,
    ) {
        val token = CompactJws.sign(
            payload = payload.toString().encodeToByteArray(),
            key = statusKey,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("typ", type)
                putJsonArray("x5c") { add(Base64.encode(statusLeaf.encodedDer.toByteArray())) }
            },
        ).encodeToByteArray()
        server.createContext(java.net.URI(uri).path) { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/$type")
            exchange.sendResponseHeaders(200, token.size.toLong())
            exchange.responseBody.use { it.write(token) }
        }
    }

    private suspend fun generateKey(id: String, spec: KeySpec = KeySpec.Ec(EcCurve.P256)) = runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(
            id = KeyId(id),
            spec = spec,
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
    )

    /** A JWT credential with a leaf-only `x5c` and its issuing CA. */
    private suspend fun x5cJwtUnderRoot(
        rootKey: Key? = null,
        statusUri: String? = null,
        vct: String = "https://issuer.example/identity-credential",
        signerKey: Key? = null,
        invalidSignature: Boolean = false,
        w3c: Boolean = false,
        w3cStatusUri: String? = null,
    ): Pair<X509Certificate, DigitalCredential> {
        val issuerKey = rootKey ?: generateKey("root-key")
        val issuerSignatureAlgorithm = if (issuerKey.spec is KeySpec.Rsa) {
            SignatureAlgorithm.RsaPkcs1(DigestAlgorithm.SHA_256)
        } else {
            sigAlg
        }
        val root = X509CertificateUtil.createSelfSignedCertificate(issuerKey, issuerSignatureAlgorithm) {
            subjectDn = "CN=Root CA"
            extensionBasicConstraints { cA = true }
        }
        val key = signerKey ?: generateKey("issuer-key")
        val certificate = X509CertificateUtil.createCertificate(issuerKey, root, issuerSignatureAlgorithm) {
            subjectDn = "CN=Credential issuer"
            subjectPublicKey(key)
            extensionSan { addDnsName("issuer.example") }
        }
        val payload = buildJsonObject {
            put("iss", "https://issuer.example")
            if (w3c) {
                putJsonObject("vc") {
                    putJsonArray("@context") { add("https://www.w3.org/2018/credentials/v1") }
                    putJsonArray("type") { add("VerifiableCredential") }
                    put("issuer", "https://issuer.example")
                    w3cStatusUri?.let { uri ->
                        putJsonObject("credentialStatus") {
                            put("id", "$uri#0")
                            put("type", "BitstringStatusListEntry")
                            put("statusPurpose", "revocation")
                            put("statusListIndex", "0")
                            put("statusListCredential", uri)
                        }
                    }
                }
            } else {
                put("vct", vct)
                put("_sd_alg", "sha-256")
            }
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
                put("typ", if (w3c) "JWT" else "dc+sd-jwt")
                put("x5c", JsonArray(listOf(JsonPrimitive(Base64.encode(certificate.encodedDer.toByteArray())))))
            },
        )
        if (w3c) return root to CredentialParser.parseOnly(signed)
        return root to SdJwtCredential(
            dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
            credentialData = payload,
            issuer = "https://issuer.example",
            signature = SdJwtCredentialSignature(signed, CompactJws.decodeUnverified(signed).protectedHeader),
            signed = signed,
        )
    }
}
