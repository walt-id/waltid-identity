@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet.presentation

import kotlin.time.Duration.Companion.hours

import kotlin.time.Clock

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.exportPublicJwkObject
import id.walt.crypto2.keys.*
import id.walt.crypto2.migration.v1.V1KeyMigration
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.DidResolver
import id.walt.did.dids.resolver.LocalResolver
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.waltid.openid4vp.wallet.WalletCrypto2KeyAdapter
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.test.*
import id.walt.crypto2.keys.Key as Crypto2Key

class SelfIssuedIdTokenCrypto2Test {
    private fun combinedRequest(vararg types: String, algorithm: String = "ES256") = AuthorizationRequest(
        clientId = "verifier",
        nonce = "nonce",
        responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
        scope = "openid",
        idTokenType = "subject_signed",
        clientMetadata = ClientMetadata(subjectSyntaxTypesSupported = types.toList(), idTokenSignedResponseAlg = algorithm),
    )

    @Test
    fun `default ID token algorithm signs with the default P-256 holder key`() = runTest {
        // The verifier default must be usable by the default mobile holder key, which is P-256 and
        // can only sign ES256. RS256 (the OpenID Connect registration default) would fail here.
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val key = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("default-holder-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val token = SelfIssuedIdTokenBuilder.build(
            authorizationRequest = AuthorizationRequest(
                clientId = "verifier",
                nonce = "nonce",
                clientMetadata = ClientMetadata(
                    subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"),
                    // No idTokenSignedResponseAlg: exercise the shared default.
                ),
            ),
            holderKey = key,
            holderDid = null,
        )

        assertEquals(JwsAlgorithm.ES256, CompactJws.decodeUnverified(token).algorithm)
        assertEquals(
            JwsAlgorithm.ES256,
            JwsAlgorithm.parse(ClientMetadata.DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG),
        )
    }

    @Test
    fun `SPKI-exporting managed key builds JWK thumbprint subject`() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val generated = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("managed-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val publicKey = assertNotNull(generated.capabilities.publicKeyExporter).exportPublicKey()
        val spkiExportingKey = object : Crypto2Key {
            override val id = generated.id
            override val spec = generated.spec
            override val usages = generated.usages
            override val capabilities = generated.capabilities.copy(
                publicKeyExporter = PublicKeyExporter { publicKey.toSpkiDer(generated.spec) }
            )
        }
        val request = combinedRequest("urn:ietf:params:oauth:jwk-thumbprint")
        val reviewed = assertIs<SelfIssuedIdTokenSubject.JwkThumbprint>(
            SelfIssuedIdTokenBuilder.resolveSubject(request, spkiExportingKey, null)
        )
        val token = SelfIssuedIdTokenBuilder.build(request, spkiExportingKey, null)
        val verified = CompactJws.verify(token, generated, JwsAlgorithm.ES256)
        val payload = Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject

        val disclosedKey = Json.parseToJsonElement(reviewed.publicKeyJwk).jsonObject
        val expectedKey = generated.exportPublicJwkObject()
        for (member in listOf("kty", "crv", "x", "y")) {
            assertEquals(expectedKey.getValue(member), disclosedKey.getValue(member))
        }
        assertEquals(disclosedKey, payload["sub_jwk"])
        assertTrue(reviewed.subject.startsWith("urn:ietf:params:oauth:jwk-thumbprint:sha-256:"))
        assertEquals(reviewed.subject, payload.getValue("sub").jsonPrimitive.content)
        assertEquals(payload["sub"], payload["iss"])
        assertFalse(reviewed.toString().contains(reviewed.subject))
        assertFalse(reviewed.toString().contains(reviewed.publicKeyJwk))
    }

    @Test
    fun `local JWK self-issued ID token signs through crypto2`() = runTest {
        val legacyKey = JWKKey.generate(KeyType.Ed25519)
        assertNotNull(WalletCrypto2KeyAdapter.signingKey(legacyKey))
        val token = SelfIssuedIdTokenBuilder.build(
            authorizationRequest = AuthorizationRequest(
                clientId = "verifier",
                nonce = "nonce",
                clientMetadata = ClientMetadata(
                    subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"),
                    idTokenSignedResponseAlg = "Ed25519",
                ),
            ),
            holderKey = legacyKey,
            holderDid = null,
        )
        val decoded = CompactJws.decodeUnverified(token)
        val payload = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject
        val publicJwk = requireNotNull(payload["sub_jwk"]).jsonObject
        val verificationStoredKey = V1KeyMigration().migrate(
            recordId = KeyId("self-issued-verification"),
            serialized = buildJsonObject {
                put("type", "jwk")
                put("jwk", publicJwk)
            },
            usages = setOf(KeyUsage.VERIFY),
        )
        val verificationKey = CryptoRuntime(defaultSoftwareKeyProviders()).restore(verificationStoredKey)
        val verified = CompactJws.verify(token, verificationKey, JwsAlgorithm.ED25519)

        assertEquals("JWT", verified.protectedHeader["typ"]?.jsonPrimitive?.content)
        assertEquals("verifier", payload["aud"]?.jsonPrimitive?.content)
        assertEquals("nonce", payload["nonce"]?.jsonPrimitive?.content)
        assertFalse("d" in publicJwk)
        val encodedPublicJwk = EncodedKey.Jwk(
            BinaryData(Json.encodeToString(publicJwk).encodeToByteArray()),
            privateMaterial = false,
        )
        assertEquals(
            "urn:ietf:params:oauth:jwk-thumbprint:sha-256:${Jwk.sha256Thumbprint(encodedPublicJwk)}",
            payload["sub"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `public local JWK cannot sign self-issued ID token`() = runTest {
        val publicKey = JWKKey.generate(KeyType.Ed25519).getPublicKey()
        assertNull(WalletCrypto2KeyAdapter.signingKey(publicKey))

        assertFails {
            SelfIssuedIdTokenBuilder.build(
                authorizationRequest = AuthorizationRequest(
                    clientId = "verifier",
                    nonce = "nonce",
                    clientMetadata = ClientMetadata(
                        subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"),
                        idTokenSignedResponseAlg = "Ed25519",
                    ),
                ),
                holderKey = publicKey,
                holderDid = null,
            )
        }
    }

    @Test
    fun `DID subject uses full authentication method kid`() = runTest {
        DidService.minimalInit()
        val key = JWKKey.generate(KeyType.Ed25519)
        val did = DidService.registerByKey("key", key).did
        val request = combinedRequest("urn:ietf:params:oauth:jwk-thumbprint", "did:key", algorithm = "Ed25519")
        val reviewed = assertIs<SelfIssuedIdTokenSubject.Did>(
            SelfIssuedIdTokenBuilder.resolveSubject(request, key, did)
        )
        assertEquals(did, reviewed.subject)
        assertEquals("$did#${did.removePrefix("did:key:")}", reviewed.keyId)
        assertFalse(reviewed.toString().contains(did))
        val token = SelfIssuedIdTokenBuilder.build(request, key, did)
        val decoded = CompactJws.decodeUnverified(token)
        val payload = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject
        assertEquals(reviewed.subject, payload.getValue("sub").jsonPrimitive.content)
        assertEquals(payload["sub"], payload["iss"])
        assertNull(payload["sub_jwk"])
        assertEquals(reviewed.keyId, decoded.protectedHeader["kid"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a single unrelated DID authentication method cannot identify the signer`() = runTest {
        DidService.minimalInit()
        val signer = JWKKey.generate(KeyType.Ed25519)
        val unrelatedDid = DidService.registerByKey("key", JWKKey.generate(KeyType.Ed25519)).did
        val request = combinedRequest("did", algorithm = "Ed25519")
        val error = assertFailsWith<IllegalArgumentException> {
            SelfIssuedIdTokenBuilder.build(request, assertNotNull(WalletCrypto2KeyAdapter.signingKey(signer)), unrelatedDid)
        }
        assertContains(error.message.orEmpty(), "authentication method")
    }

    @Test
    fun `review matches the public authentication key and stops a renamed method before signing`() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        suspend fun key(id: String) = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
        )
        val signer = key("local")
        var signed = false
        val observed = object : Crypto2Key by signer {
            override val capabilities = signer.capabilities.copy(signer = Signer { _, _ ->
                signed = true
                error("The changed identity must be rejected before signing")
            })
        }
        val did = "did:reviewtest:holder"
        val publicKey = signer.exportPublicJwkObject()
        val otherKey = key("other").exportPublicJwkObject()
        var method = "#original"
        var resolutions = 0
        val resolver = object : DidResolver by LocalResolver() {
            override suspend fun resolve(did: String): Result<JsonObject> {
                resolutions++
                return Result.success(buildJsonObject {
                    put("id", did)
                    put("assertionMethod", buildJsonArray {
                        add(buildJsonObject { put("id", "#assertion"); put("publicKeyJwk", publicKey) })
                    })
                    put("authentication", buildJsonArray {
                        // The local key alias names a different key in this document.
                        add(buildJsonObject { put("id", "#local"); put("publicKeyJwk", otherKey) })
                        add(buildJsonObject { put("id", method); put("publicKeyJwk", publicKey) })
                    })
                })
            }
        }
        val previous = DidService.registerResolverForMethod("reviewtest", resolver)
        try {
            val ordinary = AuthorizationRequest(responseType = OpenID4VPResponseType.VP_TOKEN)
            assertNull(SelfIssuedIdTokenBuilder.resolveSubject(ordinary, observed, did))
            assertEquals(0, resolutions)
            val request = combinedRequest("did")
            val reviewed = assertIs<SelfIssuedIdTokenSubject.Did>(
                SelfIssuedIdTokenBuilder.resolveSubject(request, observed, did)
            )
            assertEquals("$did#original", reviewed.keyId)
            assertEquals(1, resolutions)
            method = "#changed"
            class ReviewChanged : IllegalStateException()
            val guard = PresentationReviewGuard(checkIdTokenSubject = { actual ->
                assertEquals("$did#changed", assertIs<SelfIssuedIdTokenSubject.Did>(actual).keyId)
                if (actual != reviewed) throw ReviewChanged()
            }) {}
            assertFailsWith<ReviewChanged> {
                withContext(guard) { withRegistrationValidity(Clock.System.now() + 1.hours) { SelfIssuedIdTokenBuilder.build(request, observed, did) } }
            }
            // The method can also disappear or become ambiguous while the holder is deciding.
            method = "#local"
            val missing = PresentationReviewGuard(checkIdTokenSubject = { actual ->
                assertNull(actual)
                throw ReviewChanged()
            }) {}
            assertFailsWith<ReviewChanged> {
                withContext(missing) { withRegistrationValidity(Clock.System.now() + 1.hours) { SelfIssuedIdTokenBuilder.build(request, observed, did) } }
            }
            assertFalse(signed)
            assertEquals(3, resolutions)
        } finally {
            if (previous == null) DidService.resolverMethods.remove("reviewtest")
            else DidService.registerResolverForMethod("reviewtest", previous)
        }
    }

    @Test
    fun `direct post with a redirect cannot produce an ID token`() = runTest {
        val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId("direct-post-redirect"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
        )
        for (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
            val request = combinedRequest("urn:ietf:params:oauth:jwk-thumbprint").copy(
                responseMode = mode,
                responseUri = "https://verifier.example/response",
                redirectUri = "https://verifier.example/redirect",
            )
            val failure = assertFailsWith<IllegalArgumentException> { SelfIssuedIdTokenBuilder.build(request, key, null) }
            assertTrue(failure.message.orEmpty().contains("redirect_uri"))
        }
    }

    @Test
    fun `required ID token algorithm must match holder key`() = runTest {
        val key = JWKKey.generate(KeyType.Ed25519)
        val request = combinedRequest("urn:ietf:params:oauth:jwk-thumbprint")
        assertFailsWith<IllegalArgumentException> {
            SelfIssuedIdTokenBuilder.resolveSubject(request, key, null)
        }
        assertFailsWith<IllegalArgumentException> {
            SelfIssuedIdTokenBuilder.build(request, key, null)
        }
    }

    @Test
    fun `compatible requested ID token algorithm overrides key default`() = runTest {
        val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("self-issued-ps256"),
                spec = KeySpec.Rsa(2048),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val token = SelfIssuedIdTokenBuilder.build(
            authorizationRequest = AuthorizationRequest(
                clientId = "verifier",
                nonce = "nonce",
                clientMetadata = ClientMetadata(
                    subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"),
                    idTokenSignedResponseAlg = "PS256",
                ),
            ),
            holderKey = key,
            holderDid = null,
        )

        assertEquals(JwsAlgorithm.PS256, CompactJws.decodeUnverified(token).algorithm)
    }

    @Test
    fun `JWK subject syntax is used when verifier does not support holder DID method`() = runTest {
        val key = JWKKey.generate(KeyType.Ed25519)
        val token = SelfIssuedIdTokenBuilder.build(
            authorizationRequest = AuthorizationRequest(
                clientId = "verifier",
                nonce = "nonce",
                clientMetadata = ClientMetadata(
                    subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"),
                    idTokenSignedResponseAlg = "Ed25519",
                ),
            ),
            holderKey = key,
            holderDid = "did:key:unsupported-for-this-verifier",
        )
        val decoded = CompactJws.decodeUnverified(token)
        val payload = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject

        assertEquals(true, payload["sub"]?.jsonPrimitive?.content?.startsWith("urn:ietf:params:oauth:jwk-thumbprint:"))
        assertNotNull(payload["sub_jwk"])
        assertEquals(null, decoded.protectedHeader["kid"])
    }

    @Test
    fun `self-issued ID token rejects missing or incompatible subject syntax metadata`() = runTest {
        val key = JWKKey.generate(KeyType.Ed25519)
        assertFails {
            SelfIssuedIdTokenBuilder.build(
                AuthorizationRequest(clientId = "verifier", nonce = "nonce"),
                key,
                null,
            )
        }
        assertFails {
            SelfIssuedIdTokenBuilder.build(
                AuthorizationRequest(
                    clientId = "verifier",
                    nonce = "nonce",
                    clientMetadata = ClientMetadata(subjectSyntaxTypesSupported = listOf("did:web")),
                ),
                key,
                null,
            )
        }
        assertTrue(
            ClientMetadata.fromJson(
                buildJsonObject { put("subject_syntax_types_supported", "did:key") }
            ).isFailure
        )
        assertFails {
            AuthorizationRequest(responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN)
        }
        AuthorizationRequest(
            responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid",
            idTokenType = "subject_signed",
        )
    }
}
