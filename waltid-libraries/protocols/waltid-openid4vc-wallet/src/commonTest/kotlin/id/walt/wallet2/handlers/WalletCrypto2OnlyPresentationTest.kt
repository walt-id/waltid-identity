@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey

import id.walt.credentials.formats.W3C11
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.CredentialSetQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.NoMeta
import id.walt.did.dids.DidService
import id.walt.errors.ClientStateConflictException
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.resolveKeyMaterial
import id.walt.wallet2.data.withVerifiedIssuanceHolderKeyBinding
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.DcApiOriginMismatchException
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class WalletCrypto2OnlyPresentationTest {
    private val keys = InMemoryKeyStore()
    private val credentials = InMemoryCredentialStore()
    private val dids = InMemoryDidStore()
    private val wallet = Wallet("wallet", keyStores = listOf(keys), credentialStores = listOf(credentials),
        defaultKeyId = "active", didStore = dids, holderDidPolicy = HolderDidPolicy.OptIn())
    private val url = Url("openid4vp://request")
    private val callback = "https://verifier.example/callback"
    private val registry = TransactionDataTypeRegistry(emptySet())
    private val request = AuthorizationRequest(
        clientId = "redirect_uri:$callback", redirectUri = callback, nonce = "nonce",
        responseMode = OpenID4VPResponseMode.FRAGMENT, responseType = OpenID4VPResponseType.VP_TOKEN,
        dcqlQuery = DcqlQuery(listOf(CredentialQuery(id = "pid", format = CredentialFormat.JWT_VC_JSON, multiple = true, meta = NoMeta))),
    )

    @Test
    fun dcApiRequestErrorsAreOptInAndDoNotRequireCredentials() = runTest {
        val noStores = Wallet("empty")
        val locked = Wallet("locked", keyStores = listOf(object : WalletKeyStore by InMemoryKeyStore() {
            override suspend fun getDefaultKeyMaterial(usages: Set<KeyUsage>) = error("key store locked")
        }))
        val origin = "https://verifier.example"
        val protocol = "openid4vp-v1-unsigned"
        val dc = AuthorizationRequest(
            nonce = "nonce", responseType = OpenID4VPResponseType.VP_TOKEN,
            responseMode = OpenID4VPResponseMode.DC_API, dcqlQuery = request.dcqlQuery,
        )
        val unknown = """{"type":"unknown","credential_ids":["pid"]}""".encodeToByteArray().encodeToBase64Url()
        val missingNonce = dc.copy(nonce = null)
        val badTransaction = dc.copy(transactionData = listOf(unknown))
        val missingEncryptionKeys = dc.copy(responseMode = OpenID4VPResponseMode.DC_API_JWT)
        var registryCalls = 0
        for ((invalid, code) in listOf(missingNonce to "invalid_request", badTransaction to "invalid_transaction_data")) {
            val input = PreviewDcApiPresentationRequest(protocol, Json.encodeToJsonElement(invalid).jsonObject, origin)
            assertFailsWith<IllegalArgumentException> {
                WalletPresentationHandler.previewDcApiPresentation(noStores, input, transactionDataTypeRegistry = { resolved ->
                    registryCalls++
                    assertEquals(badTransaction.transactionData, resolved.transactionData)
                    registry
                })
            }
            val error = assertIs<PreviewDcApiPresentationOutcome.RequestError>(
                WalletPresentationHandler.previewDcApiPresentationOutcome(locked, input, transactionDataTypeRegistry = registry),
            )
            assertEquals(origin, error.origin)
            assertEquals(OpenID4VPResponseMode.DC_API, error.responseMode)
            assertEquals(protocol, error.response.protocol)
            assertEquals(buildJsonObject { put("error", code) }, error.response.data)
        }
        assertEquals(1, registryCalls, "Only the request with a nonce reaches the transaction registry")
        // Existing callers resolve their default key after nonce validation and before these checks.
        for (invalid in listOf(badTransaction, missingEncryptionKeys)) {
            val input = PreviewDcApiPresentationRequest(protocol, Json.encodeToJsonElement(invalid).jsonObject, origin)
            val failure = assertFailsWith<IllegalStateException> {
                WalletPresentationHandler.previewDcApiPresentation(locked, input, transactionDataTypeRegistry = registry)
            }
            assertEquals("key store locked", failure.message)
        }
    }

    @Test
    fun signedDcApiJwtMissingNonceRequiresTrustedVerifierAndExpectedOrigin() = runTest {
        val origin = "https://verifier.example"
        val key = JWKKey.generate(KeyType.Ed25519)
        val payload = buildJsonObject {
            put("client_id", "verifier")
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("response_type", "vp_token")
            put("response_mode", "dc_api.jwt")
            putJsonArray("expected_origins") { add(origin) }
            put("dcql_query", Json.encodeToJsonElement(requireNotNull(request.dcqlQuery)))
        }
        val signed = key.signJws(
            payload.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt")),
        )
        val metadata = ClientMetadata(jwks = ClientMetadata.Jwks(listOf(key.getPublicKey().exportJWKObject())))
        val trust = ClientIdTrustConfiguration(preRegisteredClients = mapOf("verifier" to metadata))
        val input = PreviewDcApiPresentationRequest("openid4vp-v1-signed", buildJsonObject { put("request", signed) }, origin)
        suspend fun preview(data: PreviewDcApiPresentationRequest, config: ClientIdTrustConfiguration) =
            WalletPresentationHandler.previewDcApiPresentationOutcome(
                wallet, data, transactionDataTypeRegistry = registry, clientIdTrustConfiguration = config,
            )

        assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            preview(input, ClientIdTrustConfiguration())
        }
        assertFailsWith<DcApiOriginMismatchException> { preview(input.copy(origin = "https://other.example"), trust) }
        val error = assertIs<PreviewDcApiPresentationOutcome.RequestError>(preview(input, trust))
        assertEquals(OpenID4VPResponseMode.DC_API_JWT, error.responseMode)
        assertEquals(input.protocol, error.response.protocol)
        assertEquals(buildJsonObject { put("error", "invalid_request") }, error.response.data)
    }

    @Test
    fun dcApiNeedsHolderOnlyForUnrestrictedUnsatisfiedRequirements() = runTest {
        val query = requireNotNull(request.dcqlQuery)
        fun input(dcql: DcqlQuery) = PreviewDcApiPresentationRequest(
            "openid4vp-v1-unsigned",
            Json.encodeToJsonElement(AuthorizationRequest(
                nonce = "nonce", responseType = OpenID4VPResponseType.VP_TOKEN,
                responseMode = OpenID4VPResponseMode.DC_API, dcqlQuery = dcql,
            )).jsonObject,
            "https://verifier.example",
        )
        val required = input(query)
        suspend fun preview(data: PreviewDcApiPresentationRequest, target: Wallet = wallet) =
            WalletPresentationHandler.previewDcApiPresentationOutcome(target, data, transactionDataTypeRegistry = registry)

        assertEquals(PreviewDcApiPresentationOutcome.HolderInteractionRequired, preview(required))
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.previewDcApiPresentation(wallet, required, transactionDataTypeRegistry = registry)
        }
        val optional = input(query.copy(credentialSets = listOf(
            CredentialSetQuery(options = listOf(listOf("pid")), required = false),
        )))
        assertFailsWith<IllegalArgumentException> { preview(optional) }
        assertFailsWith<IllegalArgumentException> {
            preview(required, wallet.copy(credentialStores = listOf(credentials, InMemoryCredentialStore())))
        }
        assertFailsWith<IllegalArgumentException> { preview(required.copy(eligibleCredentialIds = setOf("stale"))) }
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.previewDcApiPresentationOutcome(
                wallet, required, transactionDataTypeRegistry = registry, pickerCoversDisclosure = { _, _, _ -> true },
            )
        }
        val broken = object : WalletCredentialStore by InMemoryCredentialStore() {
            override suspend fun listCredentials() = error("storage unavailable")
        }
        assertFailsWith<IllegalStateException> { preview(required, wallet.copy(credentialStores = listOf(broken))) }
    }

    @Test
    fun dcApiChecksFormatSupportForTheUnmatchedRequiredQuery() = runTest { withContext(Dispatchers.Default) {
        add("active", "jwk")
        val present = requireNotNull(request.dcqlQuery).credentials.single()
        suspend fun preview(vararg queries: CredentialQuery): PreviewDcApiPresentationOutcome {
            val dc = AuthorizationRequest(
                nonce = "nonce", responseType = OpenID4VPResponseType.VP_TOKEN,
                responseMode = OpenID4VPResponseMode.DC_API, dcqlQuery = DcqlQuery(queries.toList()),
                clientMetadata = ClientMetadata(vpFormatsSupported = mapOf("jwt_vc_json" to buildJsonObject {})),
            )
            val input = PreviewDcApiPresentationRequest(
                "openid4vp-v1-unsigned", Json.encodeToJsonElement(dc).jsonObject, "https://verifier.example",
            )
            return WalletPresentationHandler.previewDcApiPresentationOutcome(wallet, input, transactionDataTypeRegistry = registry)
        }
        assertIs<PreviewDcApiPresentationOutcome.Ready>(preview(present))
        val missing = present.copy(id = "second", claims = listOf(ClaimsQuery(pathStrings = listOf("missing_claim"))))
        assertEquals(PreviewDcApiPresentationOutcome.HolderInteractionRequired, preview(present, missing))
        val typed = present.copy(id = "typed", meta = JwtVcJsonMeta(listOf(listOf("https://example.org/Degree"))))
        assertFailsWith<IllegalArgumentException> { preview(present, typed) }
        val unsupported = CredentialQuery("second", CredentialFormat.MSO_MDOC, meta = MsoMdocMeta("org.iso.18013.5.1.mDL"))
        assertFailsWith<IllegalArgumentException> { preview(present, unsupported) }
    } }

    @Test
    fun explicitLegacyKeyUsesRegisteredMetadataForCombinedResponse(): TestResult = runTest {
        DidService.minimalInit()
        val legacy = batchTestLegacyKey()
        val registered = DidService.registerByKey("jwk", legacy)
        dids.addDid(WalletDidEntry(registered.did, registered.didDocument.toJsonObject()))
        val data = buildJsonObject { put("credentialSubject", buildJsonObject { put("id", registered.did) }) }
        val signingKey = WalletKeyStoreEntry(legacy.getKeyId(), legacy, null).requireCrypto2SigningKey()
        val signed = CompactJws.sign(data.toString().encodeToByteArray(), signingKey, JwsAlgorithm.ES256)
        credentials.addCredential(StoredCredential("legacy", W3C11(
            credentialData = data, issuer = "https://issuer.example", subject = registered.did,
            signature = JwtCredentialSignature(signed.substringAfterLast('.'), buildJsonObject {}), signed = signed,
        )))
        val wireRequest = request.copy(clientId = "registered-verifier", responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid", idTokenType = "subject_signed", clientMetadata = null)
        val metadata = ClientMetadata(redirectUris = listOf(callback),
            subjectSyntaxTypesSupported = listOf("urn:ietf:params:oauth:jwk-thumbprint"), idTokenSignedResponseAlg = "ES256")
        val built = WalletPresentationHandler.buildVpToken(wallet, BuildVpTokenRequest(
            requestUrl = url, selectedCredentialIds = mapOf("pid" to listOf("legacy")), did = registered.did,
            key = DirectSerializedKey(legacy),
        ), transactionDataTypeRegistry = registry, resolveAuthorizationRequest = {
            ResolvedAuthorizationRequest.Plain(wireRequest, AuthenticatedClientFacts.registered(metadata, wireRequest))
        })
        assertNotNull(built.vpToken)
        val claims = Json.parseToJsonElement(CompactJws.decodeUnverified(assertNotNull(built.idToken)).payload.decodeToString()).jsonObject
        assertEquals("nonce", claims["nonce"]?.jsonPrimitive?.content)
    }

    private suspend fun add(id: String, method: String, bound: Boolean = true): Pair<Key, String> {
        DidService.minimalInit()
        val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Edwards(EdwardsCurve.ED25519), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))
        keys.addCrypto2Key(key)
        val registration = DidService.registerByKey(method, key)
        val did = registration.did
        dids.addDid(WalletDidEntry(did, registration.didDocument.toJsonObject()))
        val data = buildJsonObject { put("credentialSubject", buildJsonObject { put("id", did) }) }
        val jwt = CompactJws.sign(data.toString().encodeToByteArray(), key, JwsAlgorithm.ED25519)
        val stored = StoredCredential(id, W3C11(
            credentialData = data, issuer = "https://issuer.example", subject = did,
            signature = JwtCredentialSignature(jwt.substringAfterLast('.'), buildJsonObject {}), signed = jwt,
        ))
        val material = assertNotNull(wallet.resolveKeyMaterial(id, setOf(KeyUsage.SIGN)))
        credentials.addCredential(if (bound) wallet.withVerifiedIssuanceHolderKeyBinding(stored, material) else stored)
        return key to did
    }

    private suspend fun build(wallet: Wallet, ids: List<String>, did: String?, syntax: List<String>) =
        WalletPresentationHandler.buildVpToken(wallet,
            BuildVpTokenRequest(requestUrl = url, selectedCredentialIds = mapOf("pid" to ids), did = did),
            resolveAuthorizationRequest = {
                ResolvedAuthorizationRequest.Plain(request.copy(
                    responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN, scope = "openid", idTokenType = "subject_signed",
                    clientMetadata = ClientMetadata(subjectSyntaxTypesSupported = syntax, idTokenSignedResponseAlg = JwsAlgorithm.ED25519.identifier),
                ))
            })

    private suspend fun claims(token: String, key: Key) =
        Json.parseToJsonElement(CompactJws.verify(token, key, JwsAlgorithm.ED25519).payload.decodeToString()).jsonObject

    @Test fun oneShotPresentationsResolveTheIdTokenSubjectBeforeUsingCredentials() = runTest {
        val (key, did) = add("active", "jwk")
        val metadata = ClientMetadata(subjectSyntaxTypesSupported = listOf("did:jwk"),
            idTokenSignedResponseAlg = JwsAlgorithm.ED25519.identifier)
        val combined = request.copy(responseType = OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
            scope = "openid", idTokenType = "subject_signed", clientMetadata = metadata)
        // The request parser expects a percent-encoded space between response types.
        val uri = Url(combined.toHttpUrl().toString().replace("vp_token+id_token", "vp_token%20id_token"))
        var used = 0
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.presentCredential(wallet, PresentCredentialRequest(uri), onEvent = {},
                transactionDataTypeRegistry = registry, beforeCredentialsUsed = { used += it })
        }
        assertEquals(0, used)
        val stored = WalletPresentationHandler.presentCredential(wallet, PresentCredentialRequest(uri, did = did),
            transactionDataTypeRegistry = registry)
        val inline = WalletPresentationHandler.presentCredentialIsolated(wallet,
            PresentCredentialIsolatedRequest(uri, listOf(assertNotNull(credentials.getCredential("active"))), did = did),
            transactionDataTypeRegistry = registry)
        for (response in listOf(stored, inline)) {
            val token = parseQueryString(assertNotNull(response.getUrl).substringAfter('#'))["id_token"]
            assertEquals(did, claims(assertNotNull(token), key)["sub"]?.jsonPrimitive?.content)
        }
    }

    @Test fun optedInWalletSignsEachPresentationWithItsOwnDidAndTheIdTokenWithTheActiveKey() = runTest {
        val active = add("active", "jwk")
        val extra = add("extra", "key")
        val automatic = wallet.copy(holderDidPolicy = HolderDidPolicy.OptIn { active.second })
        val result = build(automatic, listOf("active", "extra"), null, listOf("did:jwk"))
        assertEquals(active.second, claims(assertNotNull(result.idToken), active.first)["sub"]?.jsonPrimitive?.content)
        val tokens = Json.parseToJsonElement(result.vpToken).jsonObject.getValue("pid").jsonArray
        assertEquals(2, tokens.size)
        for ((key, did) in listOf(active, extra)) {
            val token = tokens.single {
                CompactJws.decodeUnverified(it.jsonPrimitive.content).protectedHeader.getValue("kid")
                    .jsonPrimitive.content.substringBefore('#') == did
            }
            val vp = claims(token.jsonPrimitive.content, key)
            assertEquals(did, vp["iss"]?.jsonPrimitive?.content)
            assertEquals(request.clientId, vp["aud"]?.jsonPrimitive?.content)
        }

        val keyOnly = wallet.copy(holderDidPolicy = HolderDidPolicy.OptIn { null })
        val presentation = build(keyOnly, listOf("extra"), null, listOf("urn:ietf:params:oauth:jwk-thumbprint"))
        val token = Json.parseToJsonElement(presentation.vpToken).jsonObject.getValue("pid").jsonArray.single()
        assertEquals(extra.second, claims(token.jsonPrimitive.content, extra.first)["iss"]?.jsonPrimitive?.content)

        dids.removeDid(extra.second)
        assertFailsWith<IllegalArgumentException> { build(automatic, listOf("extra"), null, listOf("did:jwk")) }
    }

    @Test fun explicitDidAndThumbprintPreferenceAreIndependentOfTheServerDefault() = runTest {
        val (key, did) = add("active", "key", bound = false)
        val syntax = listOf("did:key", "urn:ietf:params:oauth:jwk-thumbprint")
        val configured = wallet.copy(defaultDidId = did, staticDid = did)
        assertNull(configured.defaultDid())
        assertFailsWith<IllegalArgumentException> { build(configured, listOf("active"), null, syntax) }
        val mobile = build(configured, listOf("active"), did, syntax)
        assertNotNull(claims(assertNotNull(mobile.idToken), key)["sub_jwk"])
        val server = build(wallet.copy(holderDidPolicy = HolderDidPolicy.WalletDefault), listOf("active"), null, syntax)
        assertEquals(did, claims(assertNotNull(server.idToken), key)["sub"]?.jsonPrimitive?.content)

        // A matching subject alone cannot authorize the wrong signing key.
        val (_, other) = add("extra", "key", bound = false)
        val mismatch = assertFailsWith<IllegalArgumentException> { build(wallet, listOf("extra"), other, syntax) }
        assertContains(assertNotNull(mismatch.message), "matching the credential and its signing key")
    }

    @Test fun urlAndDigitalCredentialsRejectMissingPermissionDuringReviewAndAllowCorrection() = runTest {
        // Keep the preview deadline on real time while Node waits for asynchronous signing.
        withContext(Dispatchers.Default) {
            val (key, did) = add("active", "key")
            val choices = listOf(PresentationCredentialSelection("pid", "active"))
            val handle = WalletPresentationHandler.rememberPreviewedAuthorizationRequest(wallet,
                WalletPresentationHandler.PreviewedPresentation.Ready(url,
                    ResolvedAuthorizationRequest.Plain(request, AuthenticatedClientFacts.redirectUriBound(request)), "active"))
            val submit = SubmitPresentationRequest(handle, choices)
            keys.removeKey("active")
            assertFailsWith<ClientStateConflictException> { WalletPresentationHandler.reviewPresentation(wallet, submit) }
            keys.addCrypto2Key(key)
            assertFailsWith<IllegalArgumentException> { WalletPresentationHandler.reviewPresentation(wallet, submit) }
            assertFailsWith<IllegalArgumentException> {
                WalletPresentationHandler.submitPresentation(wallet, submit, transactionDataTypeRegistry = registry)
            }
            val corrected = submit.copy(did = did)
            assertEquals("active", WalletPresentationHandler.reviewPresentation(wallet, corrected).credentials.single().credentialId)
            val redirect = WalletPresentationHandler.submitPresentation(wallet, corrected, transactionDataTypeRegistry = registry)
            assertContains(assertNotNull(redirect.getUrl), "vp_token=")

            val dc = AuthorizationRequest(nonce = "nonce", responseType = OpenID4VPResponseType.VP_TOKEN,
                responseMode = OpenID4VPResponseMode.DC_API, dcqlQuery = request.dcqlQuery)
            val preview = WalletPresentationHandler.previewDcApiPresentation(wallet,
                PreviewDcApiPresentationRequest("openid4vp-v1-unsigned", Json.encodeToJsonElement(dc).jsonObject, "https://verifier.example"),
                transactionDataTypeRegistry = registry)
            val selection = SubmitDcApiPresentationRequest(preview.requestId, choices)
            assertFailsWith<IllegalArgumentException> { WalletPresentationHandler.reviewDcApiPresentation(wallet, selection) }
            assertFailsWith<IllegalArgumentException> {
                WalletPresentationHandler.submitDcApiPresentation(wallet, selection, transactionDataTypeRegistry = registry)
            }
            val approved = selection.copy(did = did)
            assertEquals("active", WalletPresentationHandler.reviewDcApiPresentation(wallet, approved).credentials.single().credentialId)
            val response = WalletPresentationHandler.submitDcApiPresentation(wallet, approved, transactionDataTypeRegistry = registry)
            assertNotNull(response.data["vp_token"])
        }
    }
}
