@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.policies2.vc

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.cose.toCoseSigner
import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.formats.W3C11
import id.walt.credentials.representations.X5CCertificateString
import id.walt.credentials.representations.X5CList
import id.walt.credentials.signatures.CoseCredentialSignature
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.credentials.signatures.SdJwtCredentialSignature
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.did.dids.DidService
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.VerifiedStatusSignerTrust
import id.walt.policies2.vc.policies.X509TrustPolicy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class X509TrustPolicyTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val sigAlg = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    @Test
    fun trustsSdJwtSignedByLeafUnderConfiguredRoot() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer")

        val result = X509TrustPolicy(listOf(root.certificate.encodedPem))
            .verify(jwtCredential(leaf, sdJwt = true)).getOrThrow().jsonObject

        assertEquals(true, result.getValue("trusted").jsonPrimitive.boolean)
        assertEquals("CN=Credential issuer", result.getValue("signing_certificate").jsonPrimitive.content)
        assertEquals(1, result.getValue("chain_length").jsonPrimitive.int)
        assertEquals("CERTIFICATE_SUBJECT", result.getValue("issuer_binding").jsonPrimitive.content)
        assertNull(result["issuer"])
    }

    @Test
    fun suppliesCaOnlyWhenTokenStatusNeedsItAndJwtOmitsIt() = runTest {
        val root = selfSigned("CN=Status CA")
        val intermediate = issued(root, "CN=Intermediate CA", ca = true)
        val leaf = issued(intermediate, "CN=Credential issuer")
        val policy = X509TrustPolicy(listOf(der(intermediate)))
        val credential = jwtCredential(leaf, sdJwt = true)
        val evidence = mutableListOf<VerifiedStatusSignerTrust>()

        val withoutStatus = policy.verifyWithStatusSignerTrust(
            credential, PolicyExecutionContext.Empty, checkTokenStatus = false, evidence::add,
        ).getOrThrow()
        assertTrue(evidence.isEmpty())
        val withStatus = policy.verifyWithStatusSignerTrust(
            credential, PolicyExecutionContext.Empty, checkTokenStatus = true, evidence::add,
        ).getOrThrow()
        assertEquals(withoutStatus, withStatus)
        assertEquals(intermediate.certificate.encodedPem,
            (evidence.single() as VerifiedStatusSignerTrust.IssuingCa).certificate)

        evidence.clear()
        val explicitChain = jwtCredential(leaf, sdJwt = true, chain = listOf(leaf, intermediate))
        X509TrustPolicy(listOf(der(root))).verifyWithStatusSignerTrust(
            explicitChain, PolicyExecutionContext.Empty, checkTokenStatus = true, evidence::add,
        ).getOrThrow()
        assertTrue(evidence.isEmpty())
    }

    @Test
    fun distinguishesDuplicateEncodingFromAmbiguousIssuingCertificates() = runTest {
        val root = selfSigned("CN=Status CA")
        val reissued = X509CertificateUtil.createSelfSignedCertificate(root.key, sigAlg) {
            subjectDn = root.certificate.data.subjectDn
            val now = Clock.System.now()
            validity = X509Certificate.Validity(notBefore = now - 1.days, notAfter = now + 45.days)
            extensionBasicConstraints { cA = true }
        }
        val leaf = issued(root, "CN=Credential issuer")
        val credential = jwtCredential(leaf, sdJwt = true)
        val context = PolicyExecutionContext.Empty
        val evidence = mutableListOf<VerifiedStatusSignerTrust>()
        X509TrustPolicy(listOf(root.certificate.encodedPem, der(root)))
            .verifyWithStatusSignerTrust(credential, context, true, evidence::add).getOrThrow()
        assertEquals(root.certificate.encodedPem, (evidence.single() as VerifiedStatusSignerTrust.IssuingCa).certificate)

        evidence.clear()
        val denied = X509TrustPolicy(listOf(root.certificate.encodedPem, reissued.encodedPem))
            .verifyWithStatusSignerTrust(credential, context, true, evidence::add)
        assertContains(denied.exceptionOrNull()?.message.orEmpty(), "Refusing to select one")
        assertTrue(evidence.isEmpty())
    }

    @Test
    fun mixedKeyCaRolloverSuppliesTheVerifiedIssuerToStatus() = runTest {
        val ec = selfSigned("CN=Rollover CA")
        val rsaKey = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            id = KeyId("rsa-rollover-ca"),
            spec = KeySpec.Rsa(2048),
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        val rsaAlgorithm = SignatureAlgorithm.RsaPkcs1(DigestAlgorithm.SHA_256)
        val rsa = X509CertificateUtil.createSelfSignedCertificate(rsaKey, rsaAlgorithm) {
            subjectDn = ec.certificate.data.subjectDn
        }
        val ecLeaf = issued(ec, "CN=EC-issued credential signer")
        val rsaLeafKey = generateKey("rsa-issued-credential-leaf")
        val rsaLeaf = Issued(rsaLeafKey, X509CertificateUtil.createCertificate(rsaKey, rsa, rsaAlgorithm) {
            subjectDn = "CN=RSA-issued credential signer"
            subjectPublicKey(rsaLeafKey)
        })
        val policy = X509TrustPolicy(listOf(rsa.encodedPem, ec.certificate.encodedPem))
        for ((leaf, expectedIssuer) in listOf(ecLeaf to ec.certificate, rsaLeaf to rsa)) {
            val evidence = mutableListOf<VerifiedStatusSignerTrust>()
            val credential = jwtCredential(leaf, sdJwt = true)
            val withoutStatus = policy.verify(credential).getOrThrow()
            val withStatus = policy.verifyWithStatusSignerTrust(
                credential, PolicyExecutionContext.Empty, true, evidence::add,
            ).getOrThrow()
            assertEquals(withoutStatus, withStatus)
            assertEquals(expectedIssuer.encodedPem, (evidence.single() as VerifiedStatusSignerTrust.IssuingCa).certificate)
        }
    }

    @Test
    fun trustedAnchorWithoutCaConstraintsDoesNotAuthorizeDelegation() = runTest {
        val anchorKey = generateKey("non-ca-trust-anchor")
        val anchor = Issued(anchorKey, X509CertificateUtil.createSelfSignedCertificate(anchorKey, sigAlg) {
            subjectDn = "CN=Trust anchor"
            extensions.remove(BasicConstraintsExtension.OID)
        })
        assertNull(anchor.certificate.data.extensionBasicConstraints)
        val leaf = issued(anchor, "CN=Credential issuer")
        val evidence = mutableListOf<VerifiedStatusSignerTrust>()
        val result = X509TrustPolicy(listOf(der(anchor))).verifyWithStatusSignerTrust(
            jwtCredential(leaf, sdJwt = true), PolicyExecutionContext.Empty, true, evidence::add,
        ).getOrThrow()

        assertTrue(result.jsonObject.getValue("trusted").jsonPrimitive.boolean)
        assertTrue(evidence.isEmpty())
    }

    @Test
    fun bindsHttpsIssuerToUriSan() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addUri("https://issuer.example/credentials") }

        val result = X509TrustPolicy(listOf(der(root)))
            .verify(jwtCredential(leaf, sdJwt = true, issuer = "https://issuer.example/credentials"))
            .getOrThrow().jsonObject

        assertEquals("https://issuer.example/credentials", result.getValue("issuer").jsonPrimitive.content)
        assertEquals("URI", result.getValue("issuer_binding").jsonPrimitive.content)
    }

    @Test
    fun bindsHttpsIssuerHostToDnsSan() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addDnsName("Issuer.Example") }

        val result = X509TrustPolicy(listOf(der(root)))
            .verify(jwtCredential(leaf, sdJwt = false, issuer = "https://issuer.example/tenants/1"))
            .getOrThrow().jsonObject

        assertEquals("DNS", result.getValue("issuer_binding").jsonPrimitive.content)
    }

    @Test
    fun rejectsIssuerTheSigningCertificateDoesNotName() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") {
            addUri("https://other.example")
            addDnsName("*.example")
        }

        val result = X509TrustPolicy(listOf(der(root)))
            .verify(jwtCredential(leaf, sdJwt = true, issuer = "https://issuer.example"))

        assertContains(result.exceptionOrNull()?.message.orEmpty(), "does not name issuer")
    }

    @Test
    fun rejectsDidIssuer() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addDnsName("issuer.example") }

        // A DID issuer must resolve through its DID document, even when x5c is supplied.
        val result = X509TrustPolicy(listOf(der(root)))
            .verify(jwtCredential(leaf, sdJwt = false, issuer = "did:example:issuer"))

        assertContains(result.exceptionOrNull()?.message.orEmpty(), "Could not resolve issuer key")
    }

    @Test
    fun rejectsHttpIssuer() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addDnsName("issuer.example") }

        val result = X509TrustPolicy(listOf(der(root)))
            .verify(jwtCredential(leaf, sdJwt = true, issuer = "http://issuer.example"))

        assertContains(result.exceptionOrNull()?.message.orEmpty(), "cannot be bound")
    }

    @Test
    fun matchesUriSanExactly() = runTest {
        val root = selfSigned("CN=Root CA")
        val uriOnly = issued(root, "CN=Credential issuer") { addUri("https://issuer.example/credentials") }
        val withDns = issued(root, "CN=Credential issuer") {
            addUri("https://issuer.example/credentials")
            addDnsName("issuer.example")
        }
        val policy = X509TrustPolicy(listOf(der(root)))

        for (issuer in listOf("https://issuer.example/credentials/", "https://issuer.example:443/credentials")) {
            assertTrue(policy.verify(jwtCredential(uriOnly, sdJwt = true, issuer = issuer)).isFailure, issuer)
            val result = policy.verify(jwtCredential(withDns, sdJwt = true, issuer = issuer)).getOrThrow().jsonObject
            assertEquals("DNS", result.getValue("issuer_binding").jsonPrimitive.content, issuer)
        }
    }

    @Test
    fun requiresW3cIssToEqualVcIssuer() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addDnsName("other.example") }
        val policy = X509TrustPolicy(listOf(der(root)))

        val conflicting = assertFailsWith<IllegalArgumentException> {
            jwtCredential(leaf, sdJwt = false, iss = "https://other.example", issuer = "https://victim.example")
        }
        assertContains(conflicting.message.orEmpty(), "Conflicting JWT and credential issuer claims")

        val agreeing = policy.verify(
            jwtCredential(leaf, sdJwt = false, iss = "https://other.example", issuer = "https://other.example")
        )
        assertEquals("DNS", agreeing.getOrThrow().jsonObject.getValue("issuer_binding").jsonPrimitive.content)
    }

    @Test
    fun bindsW3cIssWithoutVcIssuer() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addDnsName("other.example") }
        val policy = X509TrustPolicy(listOf(der(root)))

        assertTrue(policy.verify(jwtCredential(leaf, sdJwt = false, iss = "https://other.example")).isSuccess)
        val result = policy.verify(jwtCredential(leaf, sdJwt = false, iss = "https://victim.example"))
        assertContains(result.exceptionOrNull()?.message.orEmpty(), "does not name issuer 'https://victim.example'")
    }

    @Test
    fun rejectsW3cCredentialWithoutIssuer() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer")

        val result = X509TrustPolicy(listOf(der(root))).verify(jwtCredential(leaf, sdJwt = false))

        assertContains(result.exceptionOrNull()?.message.orEmpty(), "names no issuer")
    }

    @Test
    fun trustsMdocSignedByLeafUnderConfiguredRoot() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Document signer")

        val result = X509TrustPolicy(listOf(der(root))).verify(mdocCredential(leaf)).getOrThrow().jsonObject
        assertEquals("CERTIFICATE_SUBJECT", result.getValue("issuer_binding").jsonPrimitive.content)
    }

    @Test
    fun trustsCoseW3cCredentialOnlyUnderConfiguredRoot() = runTest {
        val root = selfSigned("CN=Root CA")
        val credential = coseW3cCredential(issued(root, "CN=Credential issuer") { addDnsName("issuer.example") })

        assertTrue(X509TrustPolicy(listOf(der(root))).verify(credential).isSuccess)
        assertTrue(X509TrustPolicy(listOf(der(selfSigned("CN=Other CA")))).verify(credential).isFailure)
    }

    @Test
    fun bindsCoseW3cIssuerLikeJwt() = runTest {
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer") { addUri("https://issuer.example") }
        val policy = X509TrustPolicy(listOf(der(root)))

        val bound = policy.verify(coseW3cCredential(leaf)).getOrThrow().jsonObject
        assertEquals("URI", bound.getValue("issuer_binding").jsonPrimitive.content)
        val other = policy.verify(coseW3cCredential(leaf, issuer = "https://victim.example"))
        assertContains(other.exceptionOrNull()?.message.orEmpty(), "does not name issuer")
    }

    @Test
    fun trustsPinnedSigningCertificate() = runTest {
        val root = selfSigned("CN=Unconfigured root")
        val leaf = issued(root, "CN=Credential issuer")
        val policy = X509TrustPolicy(listOf(der(leaf)))

        assertTrue(policy.verify(jwtCredential(leaf, sdJwt = true)).isSuccess)
        assertTrue(policy.verify(jwtCredential(leaf, sdJwt = true, chain = listOf(leaf, root))).isSuccess)
    }

    @Test
    fun rejectsLeafUnderUntrustedRoot() = runTest {
        val trusted = selfSigned("CN=Root CA")
        val leaf = issued(selfSigned("CN=Other CA"), "CN=Credential issuer")

        assertTrue(X509TrustPolicy(listOf(der(trusted))).verify(jwtCredential(leaf, sdJwt = true)).isFailure)
    }

    @Test
    fun rejectsSelfSignedSigningCertificate() = runTest {
        val trusted = selfSigned("CN=Root CA")
        val selfSigned = selfSigned("CN=Credential issuer")

        assertTrue(X509TrustPolicy(listOf(der(trusted))).verify(jwtCredential(selfSigned, sdJwt = true)).isFailure)
    }

    @Test
    fun rejectsExpiredSigningCertificate() = runTest {
        val root = selfSigned("CN=Root CA")
        val now = Clock.System.now()
        val leaf = issued(root, "CN=Credential issuer", X509Certificate.Validity(now - 730.days, now - 365.days))

        assertTrue(X509TrustPolicy(listOf(der(root))).verify(jwtCredential(leaf, sdJwt = true)).isFailure)
    }

    @Test
    fun rejectsRootThatIsOnlyInCredentialChain() = runTest {
        val trusted = selfSigned("CN=Root CA")
        val attackerRoot = selfSigned("CN=Root CA")
        val leaf = issued(attackerRoot, "CN=Credential issuer")

        val credential = jwtCredential(leaf, sdJwt = true, chain = listOf(leaf, attackerRoot))

        assertTrue(X509TrustPolicy(listOf(der(trusted))).verify(credential).isFailure)
    }

    @Test
    fun rejectsSigningKeyThatWasNotTakenFromX5c() = runTest {
        DidService.minimalInit()
        val root = selfSigned("CN=Root CA")
        val leaf = issued(root, "CN=Credential issuer")
        val didKey = generateKey("did-key")
        val did = "did:jwk:" + base64Url.encode(publicJwk(didKey).encodeToByteArray())
        val payload = buildJsonObject { put("iss", did) }
        val signed = CompactJws.sign(
            payload = Json.encodeToString(payload).encodeToByteArray(),
            key = didKey,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("kid", "$did#0")
                put("x5c", JsonArray(listOf(JsonPrimitive(der(leaf)))))
            },
        )
        val credential = W3C11(
            credentialData = payload,
            signature = JwtCredentialSignature(signed, CompactJws.decodeUnverified(signed).protectedHeader),
            signed = signed,
        )

        assertTrue(X509TrustPolicy(listOf(der(root))).verify(credential).isFailure)
    }

    @Test
    fun decodesFromPolicyList() = runTest {
        val root = selfSigned("CN=Root CA")
        val policies = Json.decodeFromString<VCPolicyList>("""[{"policy":"x509-trust","trustRoots":["${der(root)}"]}]""")

        val policy = policies.policies.single() as X509TrustPolicy
        assertEquals(listOf(der(root)), policy.trustRoots)
        assertEquals(policies, Json.decodeFromString<VCPolicyList>(Json.encodeToString(policies)))
    }

    @Test
    fun rejectsMissingOrInvalidTrustRootsAtDecode() {
        assertFails { Json.decodeFromString<VCPolicyList>("""[{"policy":"x509-trust","trustRoots":[]}]""") }
        assertFails { Json.decodeFromString<VCPolicyList>("""[{"policy":"x509-trust","trustRoots":["not a certificate"]}]""") }
        assertFails { Json.decodeFromString<VCPolicyList>("""["x509-trust"]""") }
    }

    @Test
    fun namesUnparsableTrustRoot() = runTest {
        val root = selfSigned("CN=Root CA")

        val failure = assertFailsWith<IllegalArgumentException> { X509TrustPolicy(listOf(der(root), "not a certificate")) }
        assertEquals("x509-trust: 'trustRoots'[1] is not an X.509 certificate in PEM or base64-encoded DER", failure.message)
    }

    private class Issued(val key: Key, val certificate: X509Certificate)

    private fun der(issued: Issued) = Base64.encode(issued.certificate.encodedDer.toByteArray())

    private suspend fun generateKey(id: String) = runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(
            id = KeyId(id),
            spec = KeySpec.Ec(EcCurve.P256),
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
    )

    private suspend fun publicJwk(key: Key) =
        key.capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(key.spec).data.toByteArray().decodeToString()

    private suspend fun selfSigned(dn: String): Issued {
        val key = generateKey(dn)
        return Issued(key, X509CertificateUtil.createSelfSignedCertificate(key, sigAlg) { subjectDn = dn })
    }

    private suspend fun issued(
        issuer: Issued,
        dn: String,
        validity: X509Certificate.Validity? = null,
        ca: Boolean = false,
        san: (SubjectAlternativeNameExtension.Builder.() -> Unit)? = null,
    ): Issued {
        val key = generateKey(dn)
        val certificate = X509CertificateUtil.createCertificate(issuer.key, issuer.certificate, sigAlg) {
            subjectDn = dn
            subjectPublicKey(key)
            validity?.let { this.validity = it }
            if (ca) extensionBasicConstraints { cA = true }
            san?.let { extensionSan(it) }
        }
        return Issued(key, certificate)
    }

    /**
     * [issuer] goes into `iss` for SD-JWT and `vc.issuer` for W3C; [iss] adds a W3C `iss`. W3C
     * credentials go through [CredentialParser], which fills `issuer` from `iss` first.
     */
    private suspend fun jwtCredential(
        signer: Issued,
        sdJwt: Boolean,
        chain: List<Issued> = listOf(signer),
        issuer: String? = null,
        iss: String? = null,
    ): DigitalCredential {
        val payload = buildJsonObject {
            if (sdJwt) {
                issuer?.let { put("iss", it) }
                put("vct", "https://issuer.example/identity-credential")
                put("_sd_alg", "sha-256")
            } else {
                iss?.let { put("iss", it) }
                put("vc", buildJsonObject {
                    put("@context", JsonArray(listOf(JsonPrimitive("https://www.w3.org/2018/credentials/v1"))))
                    put("type", JsonArray(listOf(JsonPrimitive("VerifiableCredential"))))
                    issuer?.let { put("issuer", it) }
                })
            }
        }
        val signed = CompactJws.sign(
            payload = Json.encodeToString(payload).encodeToByteArray(),
            key = signer.key,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("typ", if (sdJwt) "dc+sd-jwt" else "JWT")
                put("x5c", JsonArray(chain.map { JsonPrimitive(der(it)) }))
            },
        )
        val header = CompactJws.decodeUnverified(signed).protectedHeader
        return if (sdJwt) {
            SdJwtCredential(
                dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
                credentialData = payload,
                issuer = issuer,
                signature = SdJwtCredentialSignature(signed, header),
                signed = signed,
            )
        } else {
            CredentialParser.parseOnly(signed)
        }
    }

    private suspend fun coseW3cCredential(signer: Issued, issuer: String = "https://issuer.example"): DigitalCredential {
        val payload = buildJsonObject {
            put("issuer", issuer)
            put("type", JsonArray(listOf(JsonPrimitive("VerifiableCredential"))))
        }
        val coseSign1 = CoseSign1.createAndSign(
            protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
            payload = Json.encodeToString(payload).encodeToByteArray(),
            signer = signer.key.toCoseSigner(Cose.Algorithm.ES256),
        )
        return W3C11(
            credentialData = payload,
            issuer = issuer,
            signature = CoseCredentialSignature(
                signerKey = DirectSerializedKey(JWKKey.importJWK(publicJwk(signer.key)).getOrThrow()),
                x5cList = X5CList(listOf(X5CCertificateString(der(signer)))),
            ),
            signed = base64Url.encode(coseSign1.toTagged()),
        )
    }

    private suspend fun mdocCredential(signer: Issued): MdocsCredential {
        val holderKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.KEY_AGREEMENT),
            )
        )
        val credentialData = buildJsonObject {
            put("org.example", buildJsonObject { put("given_name", "Jane") })
        }
        val issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = signer.key,
            signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(CoseCertificate(signer.certificate.encodedDer.toByteArray())),
            holderKey = (holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
            docType = "org.example.mdoc",
            data = MdocIssuer.MdocUniversalIssuanceData(
                namespaces = mapOf("org.example" to credentialData.getValue("org.example") as JsonObject)
            ),
        )
        val document = Document(docType = "org.example.mdoc", issuerSigned = issuerSigned)
        return MdocsCredential(
            credentialData = credentialData,
            signed = base64Url.encode(coseCompliantCbor.encodeToByteArray(document)),
            docType = document.docType,
        )
    }
}
