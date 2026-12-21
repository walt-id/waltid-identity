@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.DidService
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.Signer
import id.walt.wallet2.history.HistoryEntry
import id.walt.wallet2.history.HistoryNotification
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.HistoryReason
import id.walt.wallet2.history.WalletHistoryStore
import id.walt.wallet2.history.RecordingHistory
import id.walt.wallet2.history.details
import id.walt.wallet2.history.summary
import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.errors.ClientRequestException
import id.walt.errors.ClientStateConflictException
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.walt.wallet2.consent.PaymentConsentFixture
import id.walt.credentials.CredentialParser
import id.walt.crypto2.keys.toPublicJwk
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.certificate.x509.profile.IsoIaCaRootX509CertificateProfile.profileIaCaRootCertificate
import id.waltid.openid4vci.wallet.metadata.ResolvedCredentialIssuerMetadata
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.dcql.models.CredentialFormat as DcqlFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.credentials.examples.SdJwtExamples
import id.walt.credentials.formats.MdocsCredential
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.proofs.ProofType
import id.walt.openid4vci.requests.notification.NotificationEvent
import id.walt.wallet2.data.HolderKeyBindingOrigin
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.resolveKeyMaterial
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.authorization.RetryablePushedAuthorizationRequestException
import id.waltid.openid4vci.wallet.attestation.ClientAttestationHeaders
import id.waltid.openid4vci.wallet.attestation.WalletAttestationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import id.walt.certificate.x509.X509Certificate
import kotlin.time.Duration.Companion.days
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@OptIn(WalletIssuanceIntegrationApi::class)
class WalletIssuanceSessionServiceTest {
    @Test
    fun releasedPollCannotReplaceASuccessorReceipt() = runTest {
        for (response in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Accepted, HttpStatusCode.BadRequest)) {
            for (inFlight in listOf(true, false)) checkReleasedPoll(response, inFlight)
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.checkReleasedPoll(response: HttpStatusCode, inFlight: Boolean) {
        val keys = InMemoryKeyStore()
        keys.addCrypto2Key(crypto2SigningKey("holder"))
        val saved = RecordingCredentialStore()
        val wallet = Wallet("receipt", keyStores = listOf(keys), credentialStores = listOf(saved))
        val credential = signedTestCredential(JWKKey.generate(KeyType.secp256r1))
        val records = RecordingSessionStore()
        var pause = false
        val pending = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val store = object : AtomicWalletIssuanceSessionStore by records {
            private suspend fun pauseResult(record: WalletIssuanceSessionRecord) {
                if (pause && record.kind == WalletIssuanceSessionRecordKind.RESULT && ("PENDING" in record.payload || "FAILED" in record.payload)) {
                    pause = false
                    pending.complete(Unit)
                    proceed.await()
                }
            }

            override suspend fun put(record: WalletIssuanceSessionRecord) {
                pauseResult(record)
                records.put(record)
            }

            override suspend fun compareAndSet(
                expected: WalletIssuanceSessionRecord,
                replacement: WalletIssuanceSessionRecord?,
            ): Boolean {
                replacement?.let { pauseResult(it) }
                return records.compareAndSet(expected, replacement)
            }
        }
        val dispatched = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var polls = 0
        var now = Clock.System.now()
        val transport = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken(type = "DPoP"))
                CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                DEFERRED_ENDPOINT -> {
                    polls++
                    when {
                        polls > 1 -> {
                            dispatched.complete(Unit)
                            answer.await()
                            jsonResponse(issuedCredentialBody(credential))
                        }
                        response == HttpStatusCode.BadRequest -> jsonResponse("""{"error":"invalid_proof"}""", response)
                        response == HttpStatusCode.Unauthorized -> respond("""{"error":"use_dpop_nonce"}""", HttpStatusCode.Unauthorized, headersOf("DPoP-Nonce", "fresh-nonce"))
                        else -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                    }
                }
                else -> error("Unexpected request")
            }
        }
        fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
            runtimeState = WalletIssuanceSessionState(wallet.id, store, retainResults = true))
        val service = open()
        val id = service.start(preAuthorizedRequest().copy(keyId = "holder")).id
        val delivery = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(id)).credentials.single().id
        now += 1.seconds
        pause = true
        val original = async { open().resumeDeferred(delivery) }
        pending.await()
        if (response == HttpStatusCode.Accepted) now += 1.seconds
        val successor = async { open().resumeDeferred(delivery) }
        dispatched.await()
        suspend fun receipt() = open().recentResults(id).single { it.deliveryId == delivery }
        if (!inFlight) {
            answer.complete(Unit)
            successor.await()
        }
        val before = receipt()
        assertEquals(if (inFlight) IssuanceReceiptStatus.UNCONFIRMED else IssuanceReceiptStatus.STORED, before.status)
        proceed.complete(Unit)
        val stale = assertIs<WalletIssuanceOutcome.Failed>(original.await())
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, stale.error.code)
        assertTrue(stale.deferredCredentials.isEmpty())
        assertEquals(before, receipt())
        answer.complete(Unit)
        val winner = assertIs<WalletIssuanceOutcome.Stored>(successor.await())
        assertEquals(winner.credentialIds, receipt().storedCredentialIds)
        assertTrue(receipt().pendingDeliveryIds.isEmpty())
        assertTrue(open().listIssuanceContinuations().isEmpty())
        assertEquals(2, polls)
        assertEquals(1, saved.credentials.size)
        transport.close()
    }

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun `store read failure logs the operation without session or backend details`() = runTest {
        val store = object : AtomicWalletIssuanceSessionStore by RecordingSessionStore() {
            override suspend fun get(id: String): WalletIssuanceSessionRecord? = error("private backend detail")
        }
        val service = WalletIssuanceSessionService(Wallet("wallet"), sessionStore = store)
        val output = captureTrace("id.walt.wallet2.handlers.WalletIssuanceSessionService") {
            val failure = assertIs<WalletIssuanceOutcome.Failed>(service.cancel("private-session-id"))
            assertEquals(WalletIssuanceErrorCode.STORAGE, failure.error.code)
        }
        assertContains(output, "Could not load issuance session for cancellation")
        assertFalse("private-session-id" in output)
        assertFalse("private backend detail" in output)
    }

    @Test
    fun receiptProfileBindsTheProtocolIssuerFormatSignatureAndStoredProvenance() = runTest {
        val fixture = PaymentConsentFixture.create()
        try {
            val jwk = requireNotNull(fixture.issuerKey.capabilities.publicKeyExporter).exportPublicKey()
                .toPublicJwk(fixture.issuerKey.spec).data.toByteArray().decodeToString()
            val profile = CredentialReceiptTrust(listOf(CredentialReceiptAuthority.SdJwtVc(ISSUER, jwk)))
            val issued = requireNotNull(fixture.credential().signedWithDisclosures)
            val wallet = Wallet("receipt-test").attachReceiptTrust(profile)
            suspend fun prepare(origin: String?) = wallet.prepareIssuedCredentials(listOf(issued), emptyList(), null, null,
                proofRequired = false, credentialIssuer = origin).single()
            assertTrue(profile.permitsRegistration(prepare(ISSUER)))
            assertFailsWith<IssuerNotTrustedException> { prepare("https://other.example") }
            assertFalse(profile.permitsRegistration(prepare(ISSUER).copy(metadata = null)))
            assertFalse(CredentialReceiptTrust(listOf(CredentialReceiptAuthority.Mdoc(ISSUER, jwk))).permitsRegistration(prepare(ISSUER)))
            val independent = PaymentConsentFixture.create()
            try {
                val other = requireNotNull(independent.credential().signedWithDisclosures)
                val nextKey = requireNotNull(independent.issuerKey.capabilities.publicKeyExporter).exportPublicKey()
                    .toPublicJwk(independent.issuerKey.spec).data.toByteArray().decodeToString()
                val next = CredentialReceiptAuthority.SdJwtVc(ISSUER, nextKey)
                val overlap = CredentialReceiptTrust(listOf(next, CredentialReceiptAuthority.SdJwtVc(ISSUER, jwk)))
                val original = prepare(ISSUER)
                assertTrue(overlap.permitsRegistration(original))
                overlap.verify(ISSUER, independent.credential())
                assertFalse(CredentialReceiptTrust(listOf(next)).permitsRegistration(original))
                val expired = fixture.credential(buildJsonObject { put("exp", 1) })
                assertFailsWith<IssuerNotTrustedException> { overlap.verify(ISSUER, expired) }
                val delegate = "https://authority.example"
                val delegated = fixture.credential(buildJsonObject { put("iss", delegate) })
                assertFailsWith<IssuerNotTrustedException> { overlap.verify(ISSUER, delegated) }
                CredentialReceiptTrust(listOf(CredentialReceiptAuthority.SdJwtVc(ISSUER, jwk, delegate))).verify(ISSUER, delegated)
                // An issuer pin permits other types from the same signer. The host narrows types at offer review.
                overlap.verify(ISSUER, fixture.credential(buildJsonObject { put("vct", "https://issuer.example/other") }))
                assertFailsWith<IssuerNotTrustedException> {
                    wallet.prepareIssuedCredentials(listOf(issued, other), emptyList(), null, null, false, credentialIssuer = ISSUER)
                }
            } finally { independent.close() }
        } finally { fixture.close() }
    }

    @Test
    fun receiptProfileChecksTheMdocSignerChainMsoAndIssuerSignedItems() = runTest {
        val holder = crypto2SigningKey("receipt-holder")
        val issuer = crypto2SigningKey("receipt-issuer")
        val jwk = (requireNotNull(issuer.capabilities.publicKeyExporter).exportPublicKey() as EncodedKey.Jwk).data.toByteArray().decodeToString()
        val profile = CredentialReceiptTrust(listOf(CredentialReceiptAuthority.Mdoc(ISSUER, jwk)))
        val raw = mdocCredential(holder, issuer, profiled = true)
        val credential = CredentialParser.detectAndParse(raw).second
        profile.verify(ISSUER, credential)
        assertFailsWith<IssuerNotTrustedException> { profile.verify("https://other.example", credential) }
        val historical = mdocCredential(holder, issuer, profiled = true, expired = true)
        val expired = StoredCredential("held-mdoc", CredentialParser.detectAndParse(historical).second)
        assertTrue(profile.authenticatesOrigin(ISSUER, expired))
        assertFailsWith<IssuerNotTrustedException> { profile.authenticateForStorage(ISSUER, expired) }
        val other = mdocCredential(holder, crypto2SigningKey("unconfigured-issuer"), profiled = true)
        assertFailsWith<IssuerNotTrustedException> { profile.verify(ISSUER, CredentialParser.detectAndParse(other).second) }
    }

    @Test
    fun discoveryAndDualOffersBindTheUsableGrantBeforeAcceptance() = runTest {
        val template = authRequest()
        val base = requireNotNull(template.offerJson)
        val both = json.parseToJsonElement(
            """{"authorization_code":{},"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code","tx_code":{}}}"""
        )
        for (browser in listOf(true, false)) {
            val service = service { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = browser))
                    else -> error("Offer discovery and wrong-grant calls must not exchange credentials")
                }
            }
            val dual = service.start(template.copy(offerJson = JsonObject(base + ("grants" to both))))
            if (browser) {
                assertEquals(WalletIssuanceGrant.AUTHORIZATION_CODE, dual.offer.grant)
                assertNull(dual.offer.transactionCode)
                assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(dual.id, "1234"))
                assertTrue(service.beginAuthorization(dual.id).state.isNotBlank())
                val unregistered = service.startBatch(WalletIssuanceOfferRequest(offerJson = JsonObject(base + ("grants" to both))))
                val callback = "wallet.example:/callback"
                val authorization = service.beginAuthorization(
                    unregistered.id, ClientConfiguration("wallet.example", listOf(callback)), { null }, {},
                )
                assertEquals(callback, authorization.redirectUri)
                assertEquals(callback, Url(authorization.url).parameters["redirect_uri"])
            } else {
                assertEquals(WalletIssuanceGrant.PRE_AUTHORIZED_CODE, dual.offer.grant)
                assertNotNull(dual.offer.transactionCode)
                assertFailsWith<ClientStateConflictException> { service.beginAuthorization(dual.id) }
                assertNotNull(service.reviewOffer(dual.id))
            }
            for (offer in listOf(JsonObject(base - "grants"), JsonObject(base + ("grants" to JsonObject(emptyMap()))))) {
                if (browser) assertEquals(WalletIssuanceGrant.AUTHORIZATION_CODE, service.start(template.copy(offerJson = offer)).offer.grant)
                else assertFailsWith<IllegalArgumentException> { service.start(template.copy(offerJson = offer)) }
            }
        }
    }

    @Test
    fun directReceiveExplainsWhenTheOfferNeedsBrowserAuthorization() = runTest {
        client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata())
                else -> error("Only discovery is expected")
            }
        }.use { http ->
            val failure = assertFailsWith<ClientRequestException> {
                WalletIssuanceHandler.receiveCredentials(
                    Wallet("wallet", staticKey = JWKKey.generate(KeyType.secp256r1)),
                    ReceiveCredentialRequest(offerJson = authRequest().offerJson),
                    httpClient = http,
                )
            }
            assertEquals("This offer requires browser authorization", failure.message)
        }
    }

    @Test
    fun retainedAndStatelessOffersReviewTheirSelectedServerAndTransactionCode() = runTest {
        val browser = "https://browser.example"
        val preAuthorized = "https://pre-authorized.example"
        val offer = JsonObject(requireNotNull(authRequest().offerJson) + ("grants" to json.parseToJsonElement(
            """{"authorization_code":{"authorization_server":"$browser"},"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"offered","authorization_server":"$preAuthorized","tx_code":{"length":6}}}"""
        )))
        for (servers in listOf(listOf(browser, preAuthorized), listOf(preAuthorized, browser))) {
            val http = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false).replace(
                        "\"credential_endpoint\":", "\"authorization_servers\":[${servers.joinToString { "\"$it\"" }}],\"credential_endpoint\":"
                    ))
                    "$browser/.well-known/oauth-authorization-server" ->
                        jsonResponse(authorizationServerMetadata().replace(ISSUER, browser))
                    "$preAuthorized/.well-known/oauth-authorization-server" ->
                        jsonResponse(authorizationServerMetadata(authorizationCode = false).replace(ISSUER, preAuthorized))
                    else -> error("Review only requires discovery")
                }
            }
            val wallet = Wallet("review", staticKey = JWKKey.generate(KeyType.secp256r1))
            val sessions = WalletIssuanceSessionService(wallet = wallet, httpClient = http)
            val retained = sessions.start(authRequest().copy(offerJson = offer))
            assertEquals(WalletIssuanceGrant.AUTHORIZATION_CODE, retained.offer.grant)
            assertNull(retained.offer.transactionCode)
            assertEquals(browser.removePrefix("https://"), Url(sessions.beginAuthorization(retained.id).url).host)
            val summary = WalletIssuanceHandler.resolveOfferDetailed(ResolveOfferRequest(offerJson = offer), http)
            assertEquals("pre-authorized_code", summary.summary.grantType)
            assertEquals("offered", summary.summary.preAuthorizedCode)
            assertEquals(preAuthorized.removePrefix("https://"), summary.summary.tokenEndpoint?.host)
            assertEquals(6, summary.transactionCode?.length)
            assertTrue(summary.summary.txCodeRequired)
            http.close()
        }
    }

    @Test
    fun anUnhintedBrowserOfferCanUseTheNextDeclaredServer() = runTest {
        val next = "https://next.example"
        val sessions = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false).replace(
                    "\"credential_endpoint\":", "\"authorization_servers\":[\"$ISSUER\",\"$next\"],\"credential_endpoint\":"
                ))
                AS_METADATA, "$ISSUER/.well-known/openid-configuration" -> jsonResponse("{}")
                "$next/.well-known/oauth-authorization-server" -> jsonResponse(authorizationServerMetadata().replace(ISSUER, next))
                else -> error("Unexpected metadata URL")
            }
        }
        val offer = sessions.start(authRequest())
        assertEquals(Url(next).host, Url(sessions.beginAuthorization(offer.id).url).host)
    }

    @Test
    fun browserPreflightSkipsIncompatibleCandidatesButNeverIgnoresTheOfferHint() = runTest {
        val next = "https://next.example"
        val first = authorizationServerMetadata()
        for (incompatible in listOf(
            first.replace("\"token_endpoint\"", "\"code_challenge_methods_supported\":[\"plain\"],\"token_endpoint\""),
            first.replace("\"authorization_details_types_supported\":[\"openid_credential\"],", ""),
        )) {
            var nextRequests = 0
            val sessions = service { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(false).replace(
                        "\"credential_endpoint\":", "\"authorization_servers\":[\"$ISSUER\",\"$next\"],\"credential_endpoint\":"
                    ))
                    AS_METADATA -> jsonResponse(incompatible)
                    "$next/.well-known/oauth-authorization-server" -> {
                        nextRequests++
                        jsonResponse(first.replace(ISSUER, next))
                    }
                    else -> error("Preflight should only perform discovery")
                }
            }
            val session = sessions.start(authRequest())
            assertEquals(Url(next).host, Url(sessions.beginAuthorization(session.id).url).host)
            val hinted = authRequest().copy(offerJson = JsonObject(requireNotNull(authRequest().offerJson) +
                ("grants" to json.parseToJsonElement("""{"authorization_code":{"authorization_server":"$ISSUER"}}"""))))
            assertFailsWith<ClientRequestException> { sessions.start(hinted) }
            assertEquals(1, nextRequests)
        }
    }

    @Test
    fun aPartialOfferRequiresAnExpressibleSelectionBeforeAnyKeyPreparation() = runTest {
        val sessions = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(false, configurationIds = listOf("first", "second"))
                    .replace("\"first\":{", "\"first\":{\"scope\":\"first-scope\","))
                AS_METADATA -> jsonResponse(authorizationServerMetadata().replace(
                    "\"authorization_details_types_supported\":[\"openid_credential\"],", ""))
                else -> error("No PAR or token request expected")
            }
        }
        val offer = authRequest().copy(offerJson = JsonObject(requireNotNull(authRequest().offerJson) +
            ("credential_configuration_ids" to json.parseToJsonElement("""["first","second"]"""))))
        val id = sessions.start(offer).id
        assertFailsWith<IllegalArgumentException> {
            sessions.beginAuthorization(id,
                reviewedSelections = listOf(ReviewedCredentialSelection.NewKeys("second", null, 1)),
                prepareCredentials = { _, _ -> error("Must not generate keys") },
                onCredentialsAccepted = { error("Must not accept holders") })
        }
        val legacy = sessions.start(offer).id
        assertFailsWith<IllegalArgumentException> {
            sessions.beginAuthorization(legacy, prepareCredentials = { _, _ -> listOf(WalletCredentialSelection("second")) },
                onCredentialsAccepted = { error("Legacy callbacks must be checked before acceptance") })
        }
        val valid = sessions.beginAuthorization(sessions.start(offer).id, listOf(WalletCredentialSelection("first")))
        assertEquals("first-scope", Url(valid.url).parameters["scope"])
    }

    @Test
    fun aSoleOfferedGrantCannotOverrideAnExplicitlyConflictingCapability() = runTest {
        val sessions = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = true))
                else -> error("Only discovery is expected")
            }
        }
        assertFailsWith<IllegalArgumentException> { sessions.start(preAuthorizedRequest()) }
    }

    @Test
    fun reviewedPreAuthorizedIdentificationMatchesAcceptanceAndReopen() = runTest {
        for (anonymous in listOf(false, true)) {
            val sessions = service { request -> when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, anonymousPreAuthorized = anonymous))
                else -> error("Review and missing input checks require discovery only")
            } }
            val review = sessions.startOffer(WalletIssuanceOfferRequest(offerJson = preAuthorizedRequest().offerJson))
            val expected = if (anonymous) emptySet() else review.session.offer.credentials.map { it.configurationId }.toSet()
            assertEquals(ISSUER, review.authorizationServer)
            assertEquals(expected, review.clientIdRequiredFor)
            if (!anonymous) {
                val failure = assertIs<WalletIssuanceOutcome.Failed>(sessions.continuePreAuthorized(review.session.id))
                assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
                assertTrue(failure.error.canRetryOffer)
            }
            assertEquals(expected, sessions.reviewOffer(review.session.id)?.clientIdRequiredFor)
        }
    }

    @Test
    fun malformedManualAttestationIsRejectedBeforeDiscoveryOrSessionPersistence() = runTest {
        val records = RecordingSessionStore()
        val provider = StaticAttestationProvider()
        val service = service(ClientAttestationAssembler(provider), records) {
            error("Malformed manual attestation must be rejected before HTTP requests")
        }
        for (batch in listOf(false, true)) {
            val request = preAuthorizedRequest().copy(tokenRequestHeaders = mapOf(
                ClientAttestationHeaders.HEADER_ATTESTATION to "manual-wia",
            ))
            assertFailsWith<IllegalArgumentException> {
                if (batch) service.startBatch(request) else service.start(request)
            }
        }
        assertEquals(0, provider.calls)
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun manualTokenRejectionPreservesFailedSessionOutcomeWithoutProviderFallback() = runTest {
        val records = RecordingSessionStore()
        val provider = StaticAttestationProvider()
        var tokenCalls = 0
        val service = service(ClientAttestationAssembler(provider), records) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    assertEquals("manual-wia", request.headers[ClientAttestationHeaders.HEADER_ATTESTATION])
                    assertEquals("manual-pop", request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP])
                    jsonResponse("""{"error":"invalid_client"}""", HttpStatusCode.Unauthorized)
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val request = preAuthorizedRequest().copy(tokenRequestHeaders = manualAttestationHeaders())
        val outcome = service.continuePreAuthorized(service.start(request).id)
        assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code)
        assertEquals(1, tokenCalls)
        assertEquals(0, provider.calls)
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun browserAuthorizationPreservesProtectedKeyFailure() = runTest {
        val key = crypto2SigningKey("attestation")
        val keys = InMemoryKeyStore().also {
            it.addCrypto2Key(object : Crypto2Key by key {
                override val capabilities = key.capabilities.copy(signer = Signer { _, _ ->
                    throw KeyUseAuthorizationException(KeyUseAuthorizationFailure.ProtectedKeyUnavailable, "Key unavailable")
                })
            })
        }
        val service = WalletIssuanceSessionService(
            wallet = Wallet("test", keyStores = listOf(keys), holderDidPolicy = HolderDidPolicy.OptIn()),
            attestationAssembler = ClientAttestationAssembler(StaticAttestationProvider()),
            httpClient = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                    CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"par-challenge"}""")
                    else -> error("The unavailable key must prevent the pushed authorization request")
                }
            },
        )
        val session = service.start(authRequest().copy(keyId = key.id.value))

        val failure = assertFailsWith<KeyUseAuthorizationException> { service.beginAuthorization(session.id) }
        assertEquals(KeyUseAuthorizationFailure.ProtectedKeyUnavailable, failure.failure)
        assertEquals(WalletIssuanceReviewState.ACCEPTED, service.reviewState(session.id))
    }

    @Test
    fun manualTokenHeadersDoNotReplaceParAuthentication() = runTest {
        val provider = StaticAttestationProvider()
        var parCalls = 0
        var tokenCalls = 0
        val service = service(ClientAttestationAssembler(provider)) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"par-challenge"}""")
                PAR_ENDPOINT -> {
                    parCalls++
                    assertNotEquals("manual-wia", request.headers[ClientAttestationHeaders.HEADER_ATTESTATION])
                    assertNotEquals("manual-pop", request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP])
                    assertEquals("par-challenge", jwtPart(
                        requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]), 1,
                    )["challenge"]?.jsonPrimitive?.content)
                    jsonResponse("""{"request_uri":"urn:example:request","expires_in":60}""", HttpStatusCode.Created)
                }
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    assertEquals(listOf("manual-wia"), request.headers.getAll(ClientAttestationHeaders.HEADER_ATTESTATION))
                    assertEquals(listOf("manual-pop"), request.headers.getAll(ClientAttestationHeaders.HEADER_ATTESTATION_POP))
                    jsonResponse("""{"error":"invalid_client"}""", HttpStatusCode.Unauthorized)
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val session = service.start(authRequest().copy(tokenRequestHeaders = manualAttestationHeaders()))
        val authorization = service.beginAuthorization(session.id)
        val outcome = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "code")),
        )
        assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code)
        assertEquals(1, parCalls)
        assertEquals(1, tokenCalls)
        assertEquals(1, provider.calls, "Only PAR may obtain automatic WIA")
    }

    @Test
    fun manualTokenHeadersCannotAuthenticateParWithoutItsOwnProvider() = runTest {
        var parCalls = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                PAR_ENDPOINT -> {
                    parCalls++
                    assertNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION])
                    assertNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP])
                    jsonResponse("""{"error":"invalid_client"}""", HttpStatusCode.Unauthorized)
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val session = service.start(authRequest().copy(tokenRequestHeaders = manualAttestationHeaders()))
        assertFailsWith<Exception> { service.beginAuthorization(session.id) }
        assertEquals(1, parCalls)
    }

    private fun manualAttestationHeaders() = mapOf(
        ClientAttestationHeaders.HEADER_ATTESTATION to "manual-wia",
        ClientAttestationHeaders.HEADER_ATTESTATION_POP to "manual-pop",
    )

    @Test
    fun unrecognizedOfferParametersCannotOverrideMetadataDiscovery() = runTest {
        val requestedUrls = mutableListOf<String>()
        val service = service { request ->
            requestedUrls += request.url.toString()
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val offerJson = preAuthorizedRequest().offerJson!!.toMutableMap().apply {
            put(
                "credential_issuer_metadata",
                Json.parseToJsonElement(
                    """
                    {
                      "credential_issuer": "$ISSUER",
                      "credential_endpoint": "https://attacker.example/credential",
                      "authorization_servers": ["https://attacker.example"],
                      "credential_configurations_supported": {
                        "attacker-credential": {"format": "jwt_vc_json"}
                      }
                    }
                    """.trimIndent(),
                ),
            )
            put(
                "authorization_server_metadata",
                Json.parseToJsonElement(
                    """
                    {
                      "issuer": "https://attacker.example",
                      "authorization_endpoint": "https://attacker.example/authorize",
                      "token_endpoint": "https://attacker.example/token",
                      "authorization_details_types_supported":["openid_credential"],"response_types_supported": ["code"]
                    }
                    """.trimIndent(),
                ),
            )
        }.let(::JsonObject)

        val session = service.start(preAuthorizedRequest().copy(offerJson = offerJson))

        assertEquals("test-credential", session.offer.credentials.single().configurationId)
        assertEquals(listOf(ISSUER_METADATA, AS_METADATA), requestedUrls)
    }

    @Test
    fun clientAttestationChallengesAreFetchedReusedAndAdvancedFromResponses() = runTest {
        val challengeRequests = mutableListOf<String>()
        var parPopChallenge: String? = null
        var tokenPopChallenge: String? = null
        val sessionStore = RecordingSessionStore()
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                    CHALLENGE_ENDPOINT -> {
                        assertEquals("POST", request.method.value)
                        assertEquals(ContentType.Application.Json.toString(), request.headers[HttpHeaders.Accept])
                        challengeRequests += request.url.toString()
                        jsonResponse("""{"attestation_challenge":"challenge-1"}""")
                    }
                    PAR_ENDPOINT -> {
                        parPopChallenge = jwtPart(
                            requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]),
                            1,
                        )["challenge"]?.jsonPrimitive?.content
                        respond(
                            content = """{"request_uri":"urn:example:request","expires_in":60}""",
                        status = HttpStatusCode.Created,
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                            CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-2"),
                            ),
                        )
                    }
                    TOKEN_ENDPOINT -> {
                        tokenPopChallenge = jwtPart(
                            requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]),
                            1,
                        )["challenge"]?.jsonPrimitive?.content
                        respond(
                            content = grantedToken(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                            CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-3"),
                            ),
                        )
                    }
                    CREDENTIAL_ENDPOINT -> jsonResponse(
                        """{"transaction_id":"transaction-1","interval":5}""",
                        HttpStatusCode.Accepted,
                    )
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(StaticAttestationProvider()),
            sessionStore = sessionStore,
        )

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)

        assertEquals(listOf(CHALLENGE_ENDPOINT), challengeRequests)
        assertEquals("challenge-1", parPopChallenge)
        assertTrue(sessionStore.records.values.single { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION }.payload.contains("challenge-2"))

        val outcome = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "auth-code")),
        )

        assertIs<WalletIssuanceOutcome.Deferred>(outcome)
        assertEquals("challenge-2", tokenPopChallenge)
    }


    @Test
    fun challengeEndpointDpopNonceIsUsedByTheFirstTokenProof() = runTest {
        var tokenCalls = 0
        val service = service(attestationAssembler = ClientAttestationAssembler(StaticAttestationProvider())) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(JsonObject(Json.parseToJsonElement(attestedAuthorizationServerMetadata()).jsonObject +
                    ("dpop_signing_alg_values_supported" to Json.parseToJsonElement("[\"ES256\"]"))).toString())
                CHALLENGE_ENDPOINT -> respond("""{"attestation_challenge":"attestation-only"}""", HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType to listOf("application/json"), "DPoP-Nonce" to listOf("dpop-only")))
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    assertEquals("dpop-only", jwtPart(requireNotNull(request.headers["DPoP"]), 1)["nonce"]?.jsonPrimitive?.content)
                    assertEquals("attestation-only", jwtPart(requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]), 1)["challenge"]?.jsonPrimitive?.content)
                    jsonResponse(grantedToken(type = "DPoP"))
                }
                CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(service.start(preAuthorizedRequest()).id))
        assertEquals(1, tokenCalls)
    }

    @Test
    fun parRecoveryAndFreshnessSurviveReopeningBeforeTokenExchange() = runTest {
        val records = RecordingSessionStore()
        val wallet = Wallet("restored-challenge", staticKey = JWKKey.generate(KeyType.secp256r1))
        val parBodies = mutableListOf<String>()
        val pops = mutableListOf<JsonObject>()
        var tokens = 0
        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata().replace(
                    "\"challenge_endpoint\":\"$CHALLENGE_ENDPOINT\",", ""))
                PAR_ENDPOINT -> {
                    parBodies += request.bodyText()
                    pops += jwtPart(requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]), 1)
                    if (parBodies.size == 1) respond("""{"error":"use_attestation_challenge"}""",
                        HttpStatusCode.BadRequest, headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            CLIENT_ATTESTATION_CHALLENGE to listOf("retry-challenge")))
                    else respond("""{"request_uri":"urn:example:request","expires_in":60}""",
                        HttpStatusCode.Created, headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            CLIENT_ATTESTATION_CHALLENGE to listOf("persisted-challenge"),
                            "DPoP-Nonce" to listOf("independent-nonce")))
                }
                TOKEN_ENDPOINT -> {
                    tokens++
                    val claims = jwtPart(requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]), 1)
                    assertEquals("persisted-challenge", claims["challenge"]?.jsonPrimitive?.content)
                    jsonResponse(grantedToken())
                }
                CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                else -> error("Unexpected request: ${request.url}")
            }
        }
        fun reopen() = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = http,
            attestationAssembler = ClientAttestationAssembler(StaticAttestationProvider()))
        val initial = reopen()
        val session = initial.start(authRequest())
        val authorization = initial.beginAuthorization(session.id)
        assertEquals(2, parBodies.size)
        assertEquals(1, parBodies.distinct().size)
        assertNull(pops[0]["challenge"])
        assertEquals("retry-challenge", pops[1]["challenge"]?.jsonPrimitive?.content)
        assertNotEquals(pops[0]["jti"], pops[1]["jti"])
        val persisted = records.records.values.single { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION }.payload
        assertTrue(persisted.contains("persisted-challenge"))
        assertTrue(persisted.contains("independent-nonce"))
        val resumed = reopen().continueAuthorization(WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "code")))
        assertIs<WalletIssuanceOutcome.Deferred>(resumed)
        assertEquals(1, tokens)
        http.close()
    }

    @Test
    fun tokenAttestationChallengeErrorRetriesWithFreshPop() = runTest {
        var tokenCalls = 0
        val tokenPopChallenges = mutableListOf<String?>()
        val provider = StaticAttestationProvider()
        val events = mutableListOf<WalletSessionEvent>()
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                    CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"challenge-1"}""")
                    TOKEN_ENDPOINT -> {
                        tokenCalls += 1
                        tokenPopChallenges += jwtPart(
                            requireNotNull(request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]),
                            1,
                        )["challenge"]?.jsonPrimitive?.content
                        if (tokenCalls == 1) {
                            respond(
                                content = """{"error":"use_attestation_challenge"}""",
                                status = HttpStatusCode.BadRequest,
                                headers = headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                    CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-2"),
                                ),
                            )
                        } else {
                            jsonResponse(grantedToken())
                        }
                    }
                    CREDENTIAL_ENDPOINT -> jsonResponse(
                        """{"transaction_id":"transaction-1","interval":5}""",
                        HttpStatusCode.Accepted,
                    )
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(provider),
            onEvent = { events += it },
        )

        val outcome = service.continuePreAuthorized(service.start(preAuthorizedRequest()).id)

        assertIs<WalletIssuanceOutcome.Deferred>(outcome)
        assertEquals(listOf<String?>("challenge-1", "challenge-2"), tokenPopChallenges)
        assertEquals(1, provider.calls)
        assertEquals(1, events.count { it == WalletSessionEvent.issuance_attestation_obtained })
    }

    @Test
    fun tokenRedirectReusesAttestationAndRegeneratesOnlyPop() = runTest {
        val provider = StaticAttestationProvider()
        val attestationJwts = mutableListOf<String>()
        val popJwts = mutableListOf<String>()
        val events = mutableListOf<WalletSessionEvent>()
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                    CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"challenge-1"}""")
                    TOKEN_ENDPOINT, REDIRECTED_TOKEN_ENDPOINT -> {
                        attestationJwts += requireNotNull(
                            request.headers[ClientAttestationHeaders.HEADER_ATTESTATION]
                        )
                        popJwts += requireNotNull(
                            request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]
                        )
                        if (request.url.toString() == TOKEN_ENDPOINT) {
                            respond(
                                content = "",
                                status = HttpStatusCode.TemporaryRedirect,
                                headers = headersOf(HttpHeaders.Location, REDIRECTED_TOKEN_ENDPOINT),
                            )
                        } else {
                            jsonResponse(grantedToken())
                        }
                    }
                    CREDENTIAL_ENDPOINT -> jsonResponse(
                        """{"transaction_id":"transaction-1","interval":5}""",
                        HttpStatusCode.Accepted,
                    )
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(provider),
            onEvent = { events += it },
        )

        val outcome = service.continuePreAuthorized(service.start(preAuthorizedRequest()).id)

        assertIs<WalletIssuanceOutcome.Deferred>(outcome)
        assertEquals(2, attestationJwts.size)
        assertEquals(1, attestationJwts.distinct().size)
        assertEquals(2, popJwts.distinct().size)
        assertEquals(1, provider.calls)
        assertEquals(1, events.count { it == WalletSessionEvent.issuance_attestation_obtained })
    }

    @Test
    fun rejectsUnsupportedAdvertisedClientAttestationAlgorithmsBeforeSendingPar() = runTest {
        var parCalls = 0
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(
                        attestedAuthorizationServerMetadata().replace(
                            "\"client_attestation_pop_signing_alg_values_supported\":[\"ES256\"]",
                            "\"client_attestation_pop_signing_alg_values_supported\":[\"RS256\"]",
                        )
                    )
                    PAR_ENDPOINT -> {
                        parCalls++
                        respondError(HttpStatusCode.InternalServerError)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(StaticAttestationProvider()),
        )

        val session = service.start(authRequest())
        assertFailsWith<IllegalArgumentException> { service.beginAuthorization(session.id) }
        assertEquals(0, parCalls)
    }

    @Test
    fun doesNotValidateAttestationAlgorithmsWhenClientAttestationIsNotConfigured() = runTest {
        var parCalls = 0
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(
                        attestedAuthorizationServerMetadata().replace(
                            "\"client_attestation_pop_signing_alg_values_supported\":[\"ES256\"]",
                            "\"client_attestation_pop_signing_alg_values_supported\":[\"RS256\"]",
                        )
                    )
                    PAR_ENDPOINT -> {
                        parCalls += 1
                        assertEquals(null, request.headers[ClientAttestationHeaders.HEADER_ATTESTATION])
                        assertEquals(null, request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP])
                        jsonResponse(
                            """{"request_uri":"urn:example:request","expires_in":60}""",
                            HttpStatusCode.Created,
                        )
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
        )

        service.beginAuthorization(service.start(authRequest()).id)

        assertEquals(1, parCalls)
    }

    @Test
    fun rejectsWalletAttestationWhenItsActualAlgorithmIsNotAdvertised() = runTest {
        var parCalls = 0
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                    CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"challenge-1"}""")
                    PAR_ENDPOINT -> {
                        parCalls += 1
                        respondError(HttpStatusCode.InternalServerError)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(
                StaticAttestationProvider("eyJhbGciOiJSUzI1NiJ9.e30.c2ln"),
            ),
        )

        val session = service.start(authRequest())
        assertFailsWith<IllegalArgumentException> { service.beginAuthorization(session.id) }
        assertEquals(0, parCalls)
    }

    @Test
    fun acceptsWalletAttestationWhenItsActualAlgorithmIsAdvertised() = runTest {
        var parCalls = 0
        val service = service(
            handler = { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(
                        attestedAuthorizationServerMetadata().replace(
                            "\"client_attestation_signing_alg_values_supported\":[\"ES256\"]",
                            "\"client_attestation_signing_alg_values_supported\":[\"RS256\"]",
                        )
                    )
                    CHALLENGE_ENDPOINT -> jsonResponse("""{"attestation_challenge":"challenge-1"}""")
                    PAR_ENDPOINT -> {
                        parCalls += 1
                        jsonResponse(
                            """{"request_uri":"urn:example:request","expires_in":60}""",
                            HttpStatusCode.Created,
                        )
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            attestationAssembler = ClientAttestationAssembler(
                StaticAttestationProvider("eyJhbGciOiJSUzI1NiJ9.e30.c2ln"),
            ),
        )

        service.beginAuthorization(service.start(authRequest()).id)

        assertEquals(1, parCalls)
    }

    @Test
    fun doesNotFetchAttestationChallengeWhenClientAttestationIsNotConfigured() = runTest {
        var challengeCalls = 0
        val service = service(handler = { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(attestedAuthorizationServerMetadata())
                CHALLENGE_ENDPOINT -> {
                    challengeCalls++
                    jsonResponse("""{"attestation_challenge":"must-not-be-requested"}""")
                }
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        })

        val outcome = service.continuePreAuthorized(service.start(preAuthorizedRequest()).id)

        assertIs<WalletIssuanceOutcome.Deferred>(outcome)
        assertEquals(0, challengeCalls)
    }

    @Test
    fun authorizationCallbackIsBoundToSessionStateAndRedirect() = runTest {
        var tokenCalls = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata())
                TOKEN_ENDPOINT -> {
                    tokenCalls += 1
                    jsonResponse(grantedToken())
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val first = service.start(authRequest())
        val second = service.start(authRequest())
        val firstAuthorization = service.beginAuthorization(first.id)
        service.beginAuthorization(second.id)
        val crossBound = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(
                sessionId = second.id,
                callbackUri = callback(firstAuthorization, code = "cross-bound"),
            )
        )
        assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, assertIs<WalletIssuanceOutcome.Failed>(crossBound).error.code)
        assertEquals(0, tokenCalls)

        val wrongRedirect = service.start(authRequest())
        val wrongRedirectAuthorization = service.beginAuthorization(wrongRedirect.id)
        val wrongRedirectResult = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(
                sessionId = wrongRedirect.id,
                callbackUri = "other.wallet:/callback?code=code&state=${wrongRedirectAuthorization.state}",
            )
        )
        assertEquals(
            WalletIssuanceErrorCode.INVALID_CALLBACK,
            assertIs<WalletIssuanceOutcome.Failed>(wrongRedirectResult).error.code,
        )
        assertEquals(0, tokenCalls)

        val accepted = service.start(authRequest())
        val acceptedAuthorization = service.beginAuthorization(accepted.id)
        val result = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(accepted.id, callback(acceptedAuthorization, "accepted-code"))
        )
        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(result)
        assertEquals("test-credential", deferred.credentials.single().credentialConfigurationId)
        assertEquals(1, tokenCalls)

        val replay = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(accepted.id, callback(acceptedAuthorization, "replayed-code"))
        )
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, assertIs<WalletIssuanceOutcome.Failed>(replay).error.code)
        assertEquals(1, tokenCalls)
    }

    @Test
    fun authorizationDenialAndExplicitCancellationReturnTypedCancellation() = runTest {
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata())
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val denied = service.start(authRequest())
        assertIs<IssuanceOfferState.AwaitingConsent>(service.offerState(denied.id))
        val deniedAuthorization = service.beginAuthorization(denied.id)
        assertEquals(IssuanceOfferState.InProgress, service.offerState(denied.id))
        assertIs<WalletIssuanceOutcome.Cancelled>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(
                    denied.id,
                    "${deniedAuthorization.redirectUri}?error=access_denied&state=${deniedAuthorization.state}&iss=$ISSUER",
                )
            )
        )
        assertEquals(IssuanceOfferState.Ended, service.offerState(denied.id))
        val cancelled = service.start(authRequest())
        assertIs<WalletIssuanceOutcome.Cancelled>(service.cancel(cancelled.id))
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(service.cancel(cancelled.id)).error.code,
        )
    }

    @Test
    fun onlyACorrelatedAuthorizationErrorMayConsumeTheBrowserSession() = runTest {
        var exchanges = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(responseIssuer = true))
                TOKEN_ENDPOINT -> { exchanges++; respondError(HttpStatusCode.BadRequest) }
                else -> error("Unexpected endpoint")
            }
        }
        val id = service.start(authRequest()).id
        val launch = service.beginAuthorization(id)
        suspend fun returned(query: String) = assertIs<WalletIssuanceOutcome.Failed>(
            service.continueAuthorization(WalletIssuanceAuthorizationCallback(id, "${launch.redirectUri}?$query"))
        ).error.code

        // Main's failed PAR references prove no wallet state. A direct rejection can carry it.
        val issuer = "iss=https%3A%2F%2Fissuer.example"
        val error = "error=invalid_request&state=${launch.state}"
        for (invalid in listOf("error=invalid_request_uri&$issuer", error, "$error&iss=other", "$error&$issuer&$issuer")) {
            assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, returned(invalid))
        }
        assertEquals(WalletIssuanceErrorCode.AUTHORIZATION_FAILED, returned("$error&$issuer"))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, returned("$error&$issuer"))
        assertEquals(0, exchanges)
    }

    @Test
    fun onlyPositiveDedicatedRegistrationSurvivesReopeningWithoutIssuerIdentification() = runTest {
        val records = RecordingSessionStore()
        val key = JWKKey.generate(KeyType.secp256r1)
        var support: Boolean? = null
        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata().replace("\"response_types_supported\"",
                    support?.let { "\"authorization_response_iss_parameter_supported\":$it,\"response_types_supported\"" }
                        ?: "\"response_types_supported\""))
                else -> error("Denial must never exchange a code")
            }
        }
        fun open() = WalletIssuanceSessionService(Wallet("registered", staticKey = key), sessionStore = records, httpClient = http)
        for (batch in listOf(false, true)) {
            val service = open()
            val id = if (batch) service.startBatch(authRequest()).id else service.start(authRequest()).id
            val auth = service.beginAuthorization(id)
            val record = records.records.values.single { it.sessionId == id }
            // Simulate both 1.3.1 default encodings. Neither proves a dedicated redirect.
            if (batch) records.put(record.copy(payload = record.payload.replace("\"request\":{", "\"request\":{\"sharedRedirect\":false,")))
            val denied = "${auth.redirectUri}?error=access_denied&state=${auth.state}"
            for (invalid in listOf(denied, "$denied&iss=wrong", "$denied&iss=$ISSUER&iss=$ISSUER", callback(auth, "code", null))) {
                val outcome = open().continueAuthorization(WalletIssuanceAuthorizationCallback(id, invalid))
                assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code)
            }
            assertIs<WalletIssuanceOutcome.Cancelled>(open().continueAuthorization(WalletIssuanceAuthorizationCallback(id, "$denied&iss=$ISSUER")))
        }
        support = false
        val service = open()
        val shared = service.start(authRequest())
        assertFailsWith<IllegalArgumentException> { service.beginAuthorization(shared.id) }
        val registration = ClientConfiguration("wallet", listOf("wallet.example:/callback"))
        for (advertised in listOf(false, true)) {
            support = advertised
            val id = service.startBatch(authRequest().offerRequest()).id
            val auth = service.beginAuthorization(id, registration, null, {}, dedicatedAuthorizationServer = ISSUER)
            val denied = "wallet.example:/callback?error=access_denied&state=${auth.state}"
            val wrong = open().continueAuthorization(WalletIssuanceAuthorizationCallback(id, "$denied&iss=other"))
            assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, assertIs<WalletIssuanceOutcome.Failed>(wrong).error.code)
            if (advertised) {
                val missing = open().continueAuthorization(WalletIssuanceAuthorizationCallback(id, denied))
                assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, assertIs<WalletIssuanceOutcome.Failed>(missing).error.code)
            }
            val valid = if (advertised) "$denied&iss=$ISSUER" else denied
            assertIs<WalletIssuanceOutcome.Cancelled>(open().continueAuthorization(WalletIssuanceAuthorizationCallback(id, valid)))
        }
        http.close()
    }

    @Test
    fun authorizationCallbackHonorsAuthorizationServerIssuerMetadata() = runTest {
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(responseIssuer = true))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val missing = service.start(authRequest())
        val missingAuthorization = service.beginAuthorization(missing.id)
        assertEquals(
            WalletIssuanceErrorCode.INVALID_CALLBACK,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.continueAuthorization(
                    WalletIssuanceAuthorizationCallback(missing.id, callback(missingAuthorization, "missing-iss", issuer = null))
                )
            ).error.code,
        )

        val mismatched = service.start(authRequest())
        val mismatchedAuthorization = service.beginAuthorization(mismatched.id)
        assertEquals(
            WalletIssuanceErrorCode.INVALID_CALLBACK,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.continueAuthorization(
                    WalletIssuanceAuthorizationCallback(
                        mismatched.id,
                        callback(mismatchedAuthorization, "wrong-iss", issuer = "https://other.example"),
                    )
                )
            ).error.code,
        )

        val accepted = service.start(authRequest())
        val acceptedAuthorization = service.beginAuthorization(accepted.id)
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(
                    accepted.id,
                    callback(acceptedAuthorization, "accepted"),
                )
            )
        )
    }

    @Test
    fun strictProofPathUsesNonceEndpointSelectedKeyAndDpop() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        var nonceCalls = 0
        var credentialCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true, authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    assertNotNull(request.headers["DPoP"])
                    jsonResponse(
                        grantedToken("access-token", type = "DPoP") { put("c_nonce", "legacy-token-nonce") }
                    )
                }
                NONCE_ENDPOINT -> {
                    nonceCalls += 1
                    assertEquals(null, request.headers[HttpHeaders.Authorization])
                    assertEquals(null, request.headers["DPoP"])
                    jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                }
                CREDENTIAL_ENDPOINT -> {
                    credentialCalls += 1
                    val proof = request.proofJwt()
                    val proofHeader = jwtPart(proof, 0)
                    val proofPayload = jwtPart(proof, 1)
                    assertEquals("endpoint-nonce", proofPayload["nonce"]?.jsonPrimitive?.content)
                    assertEquals(ISSUER, proofPayload["aud"]?.jsonPrimitive?.content)
                    assertEquals("wallet-client", proofPayload["iss"]?.jsonPrimitive?.content)
                    assertEquals(
                        Json.parseToJsonElement(key.getPublicKey().exportJWK()).jsonObject,
                        proofHeader["jwk"],
                    )
                    val dpop = assertNotNull(request.headers["DPoP"])
                    val dpopPayload = jwtPart(dpop, 1)
                    assertNotNull(dpopPayload["ath"])
                    if (credentialCalls == 1) {
                        respond(
                            content = "{}",
                            status = HttpStatusCode.Unauthorized,
                            headers = headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                HttpHeaders.WWWAuthenticate to listOf("DPoP error=\"use_dpop_nonce\""),
                                "DPoP-Nonce" to listOf("resource-nonce"),
                            ),
                        )
                    } else {
                        assertEquals("resource-nonce", dpopPayload["nonce"]?.jsonPrimitive?.content)
                        jsonResponse(
                            """{"transaction_id":"transaction-1","interval":7}""",
                            HttpStatusCode.Accepted,
                        )
                    }
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)
        val session = service.start(preAuthorizedRequest())
        val result = service.continuePreAuthorized(session.id)

        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(result)
        assertEquals(7, deferred.credentials.single().intervalSeconds)
        assertEquals(1, nonceCalls)
        assertEquals(2, credentialCalls)
        assertIs<WalletIssuanceOutcome.Cancelled>(service.cancel(deferred.sessionId))
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.resumeDeferred(deferred.credentials.single().id)
            ).error.code,
        )
    }

    @Test
    fun proofRequiredWithoutNonceEndpointOmitsNonceAndIgnoresTokenNonce() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        var credentialCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, nonceEndpoint = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(
                    grantedToken("must-not-be-a-proof-nonce") { put("c_nonce", "legacy-token-nonce") }
                )
                CREDENTIAL_ENDPOINT -> {
                    credentialCalls += 1
                    val proof = request.proofJwt()
                    val proofPayload = jwtPart(proof, 1)
                    assertEquals(null, proofPayload["nonce"])
                    assertEquals(ISSUER, proofPayload["aud"]?.jsonPrimitive?.content)
                    assertEquals("wallet-client", proofPayload["iss"]?.jsonPrimitive?.content)
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
        assertEquals(1, credentialCalls)
    }

    @Test
    fun anonymousPreAuthorizedProofOmitsIssClaim() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        var credentialCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, nonceEndpoint = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, anonymousPreAuthorized = true))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken("access-token"))
                CREDENTIAL_ENDPOINT -> {
                    credentialCalls += 1
                    val proof = request.proofJwt()
                    val proofPayload = jwtPart(proof, 1)
                    assertEquals(null, proofPayload["iss"])
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
        assertEquals(1, credentialCalls)
    }

    @Test
    fun authorizationCodeProofWritesClientIdAsIss() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        var credentialCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, nonceEndpoint = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata())
                TOKEN_ENDPOINT -> jsonResponse(grantedToken("access-token"))
                CREDENTIAL_ENDPOINT -> {
                    credentialCalls += 1
                    val proof = request.proofJwt()
                    val proofPayload = jwtPart(proof, 1)
                    assertEquals("wallet-client", proofPayload["iss"]?.jsonPrimitive?.content)
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)
        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "authorization-code")),
            )
        )
        assertEquals(1, credentialCalls)
    }

    @Test
    fun authorizationSessionSurvivesServiceRecreation() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata())
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val wallet = Wallet("durable", staticKey = key)
        val startedBy = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        val session = startedBy.start(authRequest())
        val authorization = startedBy.beginAuthorization(session.id)
        assertTrue("codeVerifier" !in Json.encodeToString(session))

        val resumedBy = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        val outcome = resumedBy.continueAuthorization(
            WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "after-recreation"))
        )

        assertIs<WalletIssuanceOutcome.Deferred>(outcome)
        assertTrue(records.records.values.any {
            it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL && it.sessionId == session.id
        })
        assertTrue(records.records.values.none {
            it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION && it.sessionId == session.id
        })
    }

    @Test
    fun independentGrantContinuationsCannotExchangeTwiceOrReleaseTheWinningClaim() = runTest {
        for (authorizationCode in listOf(false, true)) {
            val key = JWKKey.generate(KeyType.secp256r1)
            val records = RecordingSessionStore()
            val firstClaimStarted = CompletableDeferred<Unit>()
            val releaseFirstClaim = CompletableDeferred<Unit>()
            var blockFirstClaim = false
            val store = object : AtomicWalletIssuanceSessionStore by records {
                override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord,
                    replacement: WalletIssuanceSessionRecord?): Boolean {
                    if (blockFirstClaim && replacement?.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                        "\"state\":\"PROCESSING\"" in replacement.payload) {
                        blockFirstClaim = false
                        firstClaimStarted.complete(Unit)
                        releaseFirstClaim.await()
                    }
                    return records.compareAndSet(expected, replacement)
                }
            }
            val tokenStarted = CompletableDeferred<Unit>()
            val releaseToken = CompletableDeferred<Unit>()
            var tokenCalls = 0
            var credentialCalls = 0
            val client = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = authorizationCode))
                    TOKEN_ENDPOINT -> {
                        tokenCalls++
                        tokenStarted.complete(Unit)
                        releaseToken.await()
                        jsonResponse(grantedToken())
                    }
                    CREDENTIAL_ENDPOINT -> {
                        credentialCalls++
                        jsonResponse("""{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            }
            val wallet = Wallet("grant-race", staticKey = key)
            fun runtime() = WalletIssuanceSessionService(wallet, sessionStore = store, httpClient = client)
            val stale = runtime()
            val session = stale.start(if (authorizationCode) authRequest() else preAuthorizedRequest())
            val authorization = if (authorizationCode) stale.beginAuthorization(session.id) else null
            suspend fun WalletIssuanceSessionService.proceed() = if (authorization != null)
                continueAuthorization(WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "code")))
                else continuePreAuthorized(session.id)

            blockFirstClaim = true
            val losingCall = async { stale.proceed() }
            firstClaimStarted.await()
            val winningCall = async { runtime().proceed() }
            tokenStarted.await()
            val claimed = records.records.values.single()
            releaseFirstClaim.complete(Unit)
            assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
                assertIs<WalletIssuanceOutcome.Failed>(losingCall.await()).error.code)
            assertEquals(claimed, records.records.values.single())
            val observer = runtime()
            assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
                assertIs<WalletIssuanceOutcome.Failed>(observer.proceed()).error.code)
            assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
                assertIs<WalletIssuanceOutcome.Failed>(observer.cancel(session.id)).error.code)
            assertFailsWith<IllegalStateException> { observer.clearSessions() }
            assertEquals(claimed, records.records.values.single())
            releaseToken.complete(Unit)
            assertIs<WalletIssuanceOutcome.Deferred>(winningCall.await())
            assertEquals(setOf("state"), Json.parseToJsonElement(claimed.payload).jsonObject.keys)
            assertEquals(WalletIssuanceErrorCode.INVALID_SESSION,
                assertIs<WalletIssuanceOutcome.Failed>(stale.proceed()).error.code)
            assertEquals(1, tokenCalls)
            assertEquals(1, credentialCalls)
            assertEquals(WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL, records.records.values.single().kind)
        }
    }

    @Test
    fun independentAuthorizationStartsCannotCreateTwoBrowserRequests() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        val parStarted = CompletableDeferred<Unit>()
        val releasePar = CompletableDeferred<Unit>()
        var parCalls = 0
        var tokenCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(buildJsonObject {
                    Json.parseToJsonElement(authorizationServerMetadata()).jsonObject.forEach { (key, value) -> put(key, value) }
                    put("pushed_authorization_request_endpoint", PAR_ENDPOINT)
                    put("require_pushed_authorization_requests", true)
                }.toString())
                PAR_ENDPOINT -> {
                    parCalls++
                    parStarted.complete(Unit)
                    releasePar.await()
                    jsonResponse("""{"request_uri":"urn:example:par:1","expires_in":60}""", HttpStatusCode.Created)
                }
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    jsonResponse(grantedToken())
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val wallet = Wallet("authorization-start-race", staticKey = key)
        val original = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        val session = original.start(authRequest())
        val restored = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        val winningCall = async { restored.beginAuthorization(session.id) }
        parStarted.await()
        val claimed = records.records.values.single()
        assertFailsWith<Exception> { original.beginAuthorization(session.id) }
        assertEquals(claimed, records.records.values.single())
        assertFailsWith<IllegalStateException> { original.clearSessions() }
        releasePar.complete(Unit)
        val authorization = winningCall.await()
        assertIs<WalletIssuanceOutcome.Deferred>(original.continueAuthorization(
            WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "code"))))
        assertEquals(1, parCalls)
        assertEquals(1, tokenCalls)
    }

    @Test
    fun cancellationWhilePersistingTransitionInvalidatesSession() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = BlockingTransitionSessionStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            wallet = Wallet("transition-cancellation", staticKey = key),
            sessionStore = records,
            httpClient = client,
        )
        val session = service.start(preAuthorizedRequest())

        val continuation = async { service.continuePreAuthorized(session.id) }
        records.processingWriteStarted.await()
        continuation.cancel()

        assertFailsWith<CancellationException> { continuation.await() }
        assertTrue(records.records.isEmpty())
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id)).error.code,
        )
    }

    @Test
    fun offerDiscoveryPreservesTheFirstSubstantiveServerFailureOrReportsUnsupportedGrants() = runTest {
        val servers = listOf("https://missing.example", "https://offline.example", "https://readable.example")
        val advertised = Json.parseToJsonElement(issuerMetadata(proofRequired = false)).jsonObject +
            ("authorization_servers" to buildJsonArray { servers.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        var allReadable = false
        val contacts = mutableListOf<String>()
        val resolver = service { request ->
            if (request.url.toString() == ISSUER_METADATA) return@service jsonResponse(JsonObject(advertised).toString())
            val server = "https://${request.url.host}"
            contacts += server
            when {
                !allReadable && server == servers[0] -> jsonResponse("private refusal", HttpStatusCode.NotFound)
                !allReadable && server == servers[1] -> throw IOException("private transport diagnostic")
                else -> jsonResponse(authorizationServerMetadata().replace(ISSUER, server))
            }
        }
        val unavailable = assertFailsWith<id.waltid.openid4vci.wallet.DiscoveryException.Network> { resolver.start(preAuthorizedRequest()) }
        assertFalse(unavailable.message.orEmpty().contains("private"))
        assertEquals(listOf(servers[0], servers[0], servers[1], servers[1], servers[2]), contacts)

        allReadable = true
        contacts.clear()
        val unsupported = assertFailsWith<ClientRequestException> { resolver.start(preAuthorizedRequest()) }
        assertEquals(400, unsupported.status)
        assertEquals(servers, contacts)
    }

    @Test
    fun interruptedTokenSigningRestoresTheOfferUntilTheFirstTokenPost() = runTest {
        for (browser in listOf(false, true)) {
            val holder = crypto2SigningKey("token-signer")
            val signerEntered = CompletableDeferred<Unit>()
            var awaitPrompt = true
            var signingFailure: Exception? = null
            val protectedKey = object : Crypto2Key by holder {
                override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                    if (awaitPrompt) {
                        signerEntered.complete(Unit)
                        awaitCancellation()
                    }
                    signingFailure?.let { throw it }
                    requireNotNull(holder.capabilities.signer).sign(data, algorithm)
                })
            }
            val keys = InMemoryKeyStore().apply { addCrypto2Key(protectedKey) }
            val records = RecordingSessionStore()
            var tokens = 0
            var requests = 0
            val http = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true, authorizationCode = browser))
                    TOKEN_ENDPOINT -> { tokens++; jsonResponse(grantedToken(type = "DPoP")) }
                    CREDENTIAL_ENDPOINT -> { requests++; jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted) }
                    else -> error("Unexpected request to ${request.url}")
                }
            }
            fun open() = WalletIssuanceSessionService(
                wallet = Wallet("token-signing", keyStores = listOf(keys)),
                runtimeState = WalletIssuanceSessionState("token-signing", records, retainResults = true), httpClient = http,
            )
            val first = open()
            val offer = if (browser) authRequest() else preAuthorizedRequest()
            val selected = offer.copy(keyId = holder.id.value)
            val id = if (browser) first.startBatch(selected.offerRequest()).id else first.start(selected).id
            val registration = ClientConfiguration("eudiw-abca", listOf("walt-wallet-create://authorize"))
            var previousLaunch: WalletIssuanceAuthorization? = null
            var previousReturn: WalletIssuanceAuthorizationCallback? = null
            suspend fun approve(service: WalletIssuanceSessionService): WalletIssuanceOutcome {
                if (!browser) return service.continuePreAuthorized(id)
                val authorization = service.beginAuthorization(id, registration, null, {})
                assertEquals("walt-wallet-create://authorize", authorization.redirectUri)
                previousLaunch?.let { prior ->
                    assertNotEquals(prior.state, authorization.state)
                    assertNotEquals(prior.pkce.codeChallenge, authorization.pkce.codeChallenge)
                }
                previousLaunch = authorization
                previousReturn?.let { stale ->
                    val rejected = assertIs<WalletIssuanceOutcome.Failed>(service.continueAuthorization(stale))
                    assertEquals(WalletIssuanceErrorCode.INVALID_CALLBACK, rejected.error.code)
                }
                val reply = WalletIssuanceAuthorizationCallback(id, callback(authorization, "code"))
                previousReturn = reply
                return service.continueAuthorization(reply)
            }
            val approving = async { approve(first) }
            signerEntered.await()
            assertTrue(open().recentResults(id).isEmpty(), "A local prompt must not record a token POST")
            assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
                assertIs<WalletIssuanceOutcome.Failed>(open().cancel(id)).error.code)
            approving.cancelAndJoin()
            assertTrue(approving.isCancelled)
            assertNotNull(open().reviewOffer(id))
            awaitPrompt = false
            signingFailure = KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Dismissed")
            val retryable = assertIs<WalletIssuanceOutcome.Failed>(approve(open()))
            assertEquals(WalletIssuanceErrorCode.CRYPTO, retryable.error.code)
            assertEquals(IssuanceRetry.OFFER, retryable.retry)
            assertTrue(open().recentResults(id).isEmpty())
            assertEquals(0, tokens)
            assertEquals(0, requests)
            if (browser) assertFailsWith<IllegalStateException> {
                open().beginAuthorization(id, ClientConfiguration("eudiw-abca", listOf("openid://")), null, {})
            }
            signingFailure = null
            assertIs<WalletIssuanceOutcome.Deferred>(approve(open()))
            assertEquals(1, tokens)
            assertEquals(1, requests)
        }
    }

    @Test
    fun dismissalCannotReviveAnExpiredOfferOrReplayAfterANonceChallenge() = runTest {
        for (challenge in listOf(false, true)) {
            var current = Clock.System.now()
            var posts = 0
            val holder = crypto2SigningKey("token-boundary")
            val key = object : Crypto2Key by holder {
                override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                    if (!challenge || posts > 0) {
                        if (!challenge) current += 2.seconds
                        throw KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Dismissed")
                    }
                    requireNotNull(holder.capabilities.signer).sign(data, algorithm)
                })
            }
            val keys = InMemoryKeyStore().apply { addCrypto2Key(key) }
            val records = RecordingSessionStore()
            val http = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true, authorizationCode = false))
                    TOKEN_ENDPOINT -> {
                        posts++
                        respond("""{"error":"use_dpop_nonce"}""", HttpStatusCode.BadRequest, headersOf(
                            HttpHeaders.ContentType to listOf("application/json"), "DPoP-Nonce" to listOf("fresh"),
                        ))
                    }
                    else -> error("Unexpected request")
                }
            }
            fun open() = WalletIssuanceSessionService(
                wallet = Wallet("token-boundary", keyStores = listOf(keys)),
                runtimeState = WalletIssuanceSessionState("token-boundary", records, retainResults = true),
                httpClient = http, now = { current }, sessionPolicy = WalletIssuanceSessionPolicy(reviewTtl = 1.seconds),
            )
            val service = open()
            val id = service.start(preAuthorizedRequest().copy(keyId = holder.id.value)).id
            val failed = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(id))
            assertNull(failed.retry)
            assertEquals(if (challenge) WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN else WalletIssuanceErrorCode.CRYPTO,
                failed.error.code)
            assertNull(open().reviewOffer(id))
            assertEquals(if (challenge) 1 else 0, posts)
            assertEquals(challenge, open().recentResults(id).isNotEmpty())
        }
    }

    @Test
    fun processingSessionReportsUncertaintyWithoutReleasingItsClaimAfterRecreation() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val wallet = Wallet("interrupted-transition", staticKey = key)
        val session = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
            .start(preAuthorizedRequest())
        val active = records.records.values.single()
        val processingPayload = active.payload.replace("\"state\":\"AWAITING_ACCEPTANCE\"", "\"state\":\"PROCESSING\"")
        assertTrue(processingPayload != active.payload)
        records.records[active.id] = active.copy(payload = processingPayload)

        val restored = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        val uncertain = assertFailsWith<IssuanceOutcomeUncertainException> { restored.reviewOffer(session.id) }
        assertEquals(409, uncertain.status)
        assertEquals(IssuanceOfferState.InProgress, restored.offerState(session.id))
        val outcome = restored.continuePreAuthorized(session.id)

        assertEquals(
            WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
            assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code,
        )
        assertEquals(processingPayload, records.records.values.single().payload)
        assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
            assertIs<WalletIssuanceOutcome.Failed>(restored.cancel(session.id)).error.code)
        assertFailsWith<IllegalStateException> { restored.clearSessions() }
        assertEquals(processingPayload, records.records.values.single().payload)
    }

    @Test
    fun closingWalletWhileAnOfferResolvesCannotPublishALateSession() = runTest {
        val metadataStarted = CompletableDeferred<Unit>()
        val releaseMetadata = CompletableDeferred<Unit>()
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        var metadataCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> {
                    metadataCalls++
                    metadataStarted.complete(Unit)
                    releaseMetadata.await()
                    jsonResponse(issuerMetadata(proofRequired = false))
                }
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> error("No token or credential request is permitted")
            }
        }
        val wallet = Wallet("closed-wallet", staticKey = key)
        val runtime = WalletIssuanceSessionState(wallet.id, records)
        val original = WalletIssuanceSessionService(wallet, runtimeState = runtime, httpClient = client)
        val pending = async { runCatching { original.start(preAuthorizedRequest()) } }
        metadataStarted.await()
        original.closeSessions()
        releaseMetadata.complete(Unit)
        assertIs<IllegalStateException>(pending.await().exceptionOrNull())
        val other = WalletIssuanceSessionService(wallet, runtimeState = runtime, httpClient = client)
        assertFailsWith<IllegalStateException> { other.start(preAuthorizedRequest()) }
        other.clearSessions()
        assertFailsWith<IllegalStateException> { original.start(preAuthorizedRequest()) }
        assertEquals(1, metadataCalls)
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun clearSessionsRemovesActiveAndDeferredContinuations() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        var authorizationServerMetadataCalls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    authorizationServerMetadata(authorizationCode = authorizationServerMetadataCalls++ == 0)
                )
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            wallet = Wallet("clear-sessions", staticKey = key),
            sessionStore = records,
            httpClient = client,
        )
        val authorization = service.start(authRequest())
        val authorizationRequest = service.beginAuthorization(authorization.id)
        val preAuthorized = service.start(preAuthorizedRequest())
        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(
            service.continuePreAuthorized(preAuthorized.id)
        )
        assertEquals(
            setOf(
                WalletIssuanceSessionRecordKind.ACTIVE_SESSION,
                WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL,
            ),
            records.records.values.map { it.kind }.toSet(),
        )

        service.clearSessions()

        assertTrue(records.records.isEmpty())
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.continueAuthorization(
                    WalletIssuanceAuthorizationCallback(
                        authorization.id,
                        callback(authorizationRequest, "after-clear"),
                    )
                )
            ).error.code,
        )
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.resumeDeferred(deferred.credentials.single().id)
            ).error.code,
        )
    }

    @Test
    fun deferredMdocCanBeResumedStoredAndBound() = runTest {
        val holderKey = crypto2SigningKey("deferred-holder")
        val keyStore = InMemoryKeyStore().apply { addCrypto2Key(holderKey) }
        val signer = crypto2SigningKey("registered-document-signer")
        val publicKey = requireNotNull(signer.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(signer.spec)
        val profile = CredentialReceiptTrust(listOf(CredentialReceiptAuthority.Mdoc(ISSUER, publicKey.data.toByteArray().decodeToString())))
        val credential = mdocCredential(holderKey, signer, profiled = true)
        val credentialStore = FailingThenRecordingCredentialStore()
        val records = RecordingSessionStore()
        var deferredRequests = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false).replace("\"format\":\"jwt_vc_json\"", "\"format\":\"mso_mdoc\",\"doctype\":\"$MDOC_DOCTYPE\""))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":1}""",
                    HttpStatusCode.Accepted,
                )
                DEFERRED_ENDPOINT -> {
                    deferredRequests++
                    if (deferredRequests == 1) {
                        jsonResponse("""{"error":"issuance_pending","interval":1}""", HttpStatusCode.BadRequest)
                    } else {
                        jsonResponse("""{"credentials":[{"credential":${Json.encodeToString(credential)}}]}""")
                    }
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        var current = Clock.System.now()
        fun open(trust: CredentialReceiptTrust?) = WalletIssuanceSessionService(
            Wallet(
                "deferred",
                keyStores = listOf(keyStore),
                credentialStores = listOf(credentialStore),
            ).attachReceiptTrust(trust),
            sessionStore = records,
            httpClient = client,
            now = { current },
        )

        // The host may provision the actual issuer key after starting with a deny-all policy.
        val service = open(CredentialReceiptTrust(emptyList()))
        val session = service.start(preAuthorizedRequest().copy(keyId = holderKey.id.value))
        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
        val continuation = deferred.credentials.single().id
        current += 1.seconds
        assertIs<WalletIssuanceOutcome.Deferred>(service.resumeDeferred(continuation))
        current += 1.seconds
        val save = assertIs<WalletIssuanceOutcome.Failed>(open(profile).resumeDeferred(continuation))
        assertEquals(WalletIssuanceErrorCode.STORAGE, save.error.code)
        val retained = save.deferredCredentials.single().id
        val paused = assertIs<WalletIssuanceOutcome.Failed>(open(null).resumeDeferred(retained))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, paused.error.code)
        assertTrue(credentialStore.credentials.isEmpty())
        val stored = assertIs<WalletIssuanceOutcome.Stored>(open(profile).resumeDeferred(retained))

        assertEquals(stored.credentialIds, credentialStore.credentials.map { it.id })
        assertEquals(
            HolderKeyBindingOrigin.ISSUANCE,
            credentialStore.credentials.single().holderKeyBinding?.origin,
        )
        assertTrue(profile.permitsRegistration(credentialStore.credentials.single()))
        assertEquals(2, deferredRequests)
        val consumed = assertIs<WalletIssuanceOutcome.Failed>(service.resumeDeferred(continuation))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, consumed.error.code)
        assertEquals(2, deferredRequests, "A consumed continuation must not replay the credential request")
    }

    @Test
    fun issuedMdocMustMatchTheRequestedDocumentType() = runTest {
        val holderKey = crypto2SigningKey("mdoc-doctype")
        val keyStore = InMemoryKeyStore().apply { addCrypto2Key(holderKey) }
        val wallet = Wallet("mdoc-doctype", keyStores = listOf(keyStore), credentialStores = listOf(InMemoryCredentialStore()))
        val material = requireNotNull(wallet.resolveKeyMaterial(holderKey.id.value, setOf(KeyUsage.SIGN)))
        val credential = mdocCredential(holderKey)
        val binding = listOf(ResolvedCredentialHolderBinding(material, null))
        val stored = wallet.prepareIssuedCredentials(
            rawCredentials = listOf(credential),
            bindings = binding,
            label = null,
            metadata = null,
            proofRequired = false,
            expectedConfiguration = CredentialConfiguration(format = CredentialFormat.MSO_MDOC, doctype = MDOC_DOCTYPE),
        )
        assertEquals(MDOC_DOCTYPE, (stored.single().credential as MdocsCredential).docType)

        val wrongType = assertFailsWith<IllegalArgumentException> {
            wallet.prepareIssuedCredentials(
                rawCredentials = listOf(credential),
                bindings = binding,
                label = null,
                metadata = null,
                proofRequired = false,
                expectedConfiguration = CredentialConfiguration(format = CredentialFormat.MSO_MDOC, doctype = "org.example.other"),
            )
        }
        assertContains(wrongType.message ?: "", "document type")

        val wrongFormat = assertFailsWith<IllegalArgumentException> {
            wallet.prepareIssuedCredentials(
                rawCredentials = listOf(credential),
                bindings = binding,
                label = null,
                metadata = null,
                proofRequired = false,
                expectedConfiguration = CredentialConfiguration(format = CredentialFormat.JWT_VC_JSON_LD),
            )
        }
        assertContains(wrongFormat.message ?: "", "format does not match")
    }

    @Test
    fun localizedIssuancePreviewAndDeferredLabelStayConsistentAfterServiceRecreation() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = key.signJws(
            """{"iss":"https://issuer.example","sub":"did:key:holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"did:key:holder"}}}"""
                .encodeToByteArray()
        )
        val records = RecordingSessionStore()
        val credentialStore = RecordingCredentialStore()
        val localizedMetadata = issuerMetadata(proofRequired = false)
            .replace(
                "\"credential_endpoint\":\"$CREDENTIAL_ENDPOINT\",",
                "\"display\":[{\"name\":\"English Issuer\",\"locale\":\"en\"},{\"name\":\"Deutscher Aussteller\",\"locale\":\"de\",\"logo\":{\"uri\":\"https://issuer.example/de.png\",\"alt_text\":\"Aussteller-Logo\"}}],\"credential_endpoint\":\"$CREDENTIAL_ENDPOINT\",",
            )
            .replace(
                "\"credential_definition\":{\"type\":[\"VerifiableCredential\",\"TestCredential\"]}",
                "\"credential_metadata\":{\"display\":[{\"name\":\"English Credential\",\"locale\":\"en\",\"description\":\"English description\"},{\"name\":\"Deutscher Nachweis\",\"locale\":\"de\",\"description\":\"Deutsche Beschreibung\",\"logo\":{\"uri\":\"https://issuer.example/credential-de.png\",\"alt_text\":\"Nachweis-Logo\"}}]},\"credential_definition\":{\"type\":[\"VerifiableCredential\",\"TestCredential\"]}",
            )
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> {
                    assertEquals("de-AT", request.headers[HttpHeaders.AcceptLanguage])
                    jsonResponse(localizedMetadata)
                }
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":1}""",
                    HttpStatusCode.Accepted,
                )
                DEFERRED_ENDPOINT -> jsonResponse(
                    """{"credentials":[{"credential":${Json.encodeToString(credential)}}]}""",
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val history = RecordingHistory(listOf("de-AT"))
        val wallet = Wallet("localized", staticKey = key, credentialStores = listOf(credentialStore), history = history)
        var current = Clock.System.now()
        val startedBy = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client, now = { current })

        val session = startedBy.start(preAuthorizedRequest(), preferredLocales = listOf("de-AT"))
        assertEquals("Deutscher Aussteller", session.offer.issuer.name)
        assertEquals("https://issuer.example/de.png", session.offer.issuer.logoUri)
        assertEquals("Deutscher Nachweis", session.offer.credentials.single().name)
        assertEquals("Deutsche Beschreibung", session.offer.credentials.single().descriptionText)
        assertEquals("Nachweis-Logo", session.offer.credentials.single().logoAltText)
        assertFalse(records.records.values.single().payload.contains("preferredLocales"))

        val resumedBy = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client, now = { current })
        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(resumedBy.continuePreAuthorized(session.id))
        current += 1.seconds
        assertIs<WalletIssuanceOutcome.Stored>(resumedBy.resumeDeferred(deferred.credentials.single().id))

        assertEquals("Deutscher Nachweis", credentialStore.credentials.single().label)
        val event = history.events.values.single()
        val entry = assertNotNull(history.get(event.id))
        assertEquals("Deutscher Aussteller", entry.summary().name)
        assertEquals("Deutscher Nachweis", entry.details().sections.single().rows.single().label)
        assertFalse("Deutsch" in event.portable().toString())
    }

    @Test
    fun mdocPreviewSelectsLocalizedNameLogoAltTextAndDescription() = runTest {
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> {
                    assertEquals("de-AT", request.headers[HttpHeaders.AcceptLanguage])
                    jsonResponse(
                        """
                        {
                          "credential_issuer":"$ISSUER",
                          "credential_endpoint":"$CREDENTIAL_ENDPOINT",
                          "credential_configurations_supported":{
                            "mdl":{
                              "format":"mso_mdoc",
                              "doctype":"org.iso.18013.5.1.mDL",
                              "credential_metadata":{"display":[
                                {"name":"Mobile Driving Licence","locale":"en","description":"English description","logo":{"uri":"https://issuer.example/mdl-en.png","alt_text":"English licence logo"}},
                                {"name":"Mobiler Fuehrerschein","locale":"de","description":"Deutsche Beschreibung","logo":{"uri":"https://issuer.example/mdl-de.png","alt_text":"Fuehrerschein-Logo"}}
                              ]}
                            }
                          }
                        }
                        """.trimIndent(),
                    )
                }
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("localized-mdoc", staticKey = JWKKey.generate(KeyType.secp256r1)),
            httpClient = client,
        )

        val preview = service.start(preAuthorizedRequest(configurationIds = listOf("mdl")), listOf("de-AT"))
        val credential = preview.offer.credentials.single()

        assertEquals("mso_mdoc", credential.format)
        assertEquals("org.iso.18013.5.1.mDL", credential.doctype)
        assertEquals("Mobiler Fuehrerschein", credential.name)
        assertEquals("Deutsche Beschreibung", credential.descriptionText)
        assertEquals("https://issuer.example/mdl-de.png", credential.logoUri)
        assertEquals("Fuehrerschein-Logo", credential.logoAltText)
    }

    @Test
    fun cancellationWhilePublishingResolvedEventDoesNotStrandSession() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val records = RecordingSessionStore()
        val eventStarted = CompletableDeferred<Unit>()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            wallet = Wallet("event-cancellation", staticKey = key),
            onEvent = {
                eventStarted.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            },
            sessionStore = records,
            httpClient = client,
        )

        val start = async { service.start(preAuthorizedRequest()) }
        eventStarted.await()
        start.cancel()

        assertFailsWith<CancellationException> { start.await() }
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun coroutineCancellationIsNotConvertedIntoAProtocolFailure() = runTest {
        val tokenStarted = CompletableDeferred<Unit>()
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    tokenStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val session = service.start(preAuthorizedRequest())
        val continuation = async { service.continuePreAuthorized(session.id) }
        tokenStarted.await()
        continuation.cancel()

        assertFailsWith<CancellationException> { continuation.await() }
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id)).error.code,
        )
    }

    @Test
    fun proofChoosesAnAdvertisedBindingUsingTheWalletPreference() = runTest {
        val sdJwt = """"format":"dc+sd-jwt","vct":"identity""""
        val mdoc = """"format":"mso_mdoc","doctype":"$MDOC_DOCTYPE""""
        val mobile = HolderDidPolicy.OptIn()
        checkProofBinding(HolderDidPolicy.WalletDefault, sdJwt, listOf("jwk", "did:jwk"), expectDid = true)
        checkProofBinding(mobile, sdJwt, listOf("did:jwk", "jwk"), expectDid = false)
        checkProofBinding(mobile, mdoc, listOf("cose_key", "did:jwk"), expectDid = false)
        checkProofBinding(mobile, sdJwt, listOf("did:jwk"), expectDid = true)
    }

    @Test
    fun reviewSeparatesUnsupportedAlgorithmsFromAnIncompatibleSelectedKey() = runTest {
        val key = crypto2SigningKey("holder")
        val keys = InMemoryKeyStore().apply { addCrypto2Key(key) }
        val wallet = Wallet("test", keyStores = listOf(keys), credentialStores = listOf(InMemoryCredentialStore()),
            holderDidPolicy = HolderDidPolicy.OptIn())
        var algorithms = listOf("unknown")
        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(true, proofAlgorithms = algorithms, bindingMethods = listOf("jwk"),
                    formatFields = """"format":"dc+sd-jwt","vct":"identity""""))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> error("Unexpected dispatch")
            }
        }
        val service = WalletIssuanceSessionService(wallet, httpClient = http)
        suspend fun checkOffer(requirement: IssuanceBindingRequirement, failure: IssuanceBindingFailure) {
            val session = service.start(preAuthorizedRequest().copy(keyId = key.id.value))
            val review = assertNotNull(service.reviewOffer(session.id))
            assertEquals(requirement, review.bindingRequirement(session.offer.credentials.single()))
            val result = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
            assertEquals(failure, result.error.bindingFailure)
        }
        checkOffer(IssuanceBindingRequirement.Unsupported,
            IssuanceBindingFailure(IssuanceBindingFailureReason.UNSUPPORTED_BINDING, 0))
        algorithms = listOf("unknown", "ES384")
        checkOffer(IssuanceBindingRequirement.DirectKey,
            IssuanceBindingFailure(IssuanceBindingFailureReason.INCOMPATIBLE_HOLDER, 0, 0))
    }

    private suspend fun checkProofBinding(policy: HolderDidPolicy, formatFields: String, methods: List<String>, expectDid: Boolean) {
        val key = JWKKey.generate(KeyType.secp256r1)
        val holderDid = "did:jwk:holder"
        val holderDidKeyId = "$holderDid#0"
        val didStore = InMemoryDidStore().also { store ->
            store.addDid(
                WalletDidEntry(
                    did = holderDid,
                    document = didDocument(holderDid, holderDidKeyId, key),
                )
            )
        }
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, bindingMethods = methods, formatFields = formatFields))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    val proofHeader = jwtPart(request.proofJwt(), 0)
                    if (expectDid) {
                        assertEquals(holderDidKeyId, proofHeader["kid"]?.jsonPrimitive?.content)
                        assertEquals(null, proofHeader["jwk"])
                    } else {
                        assertEquals(null, proofHeader["kid"])
                        assertEquals(Json.parseToJsonElement(key.getPublicKey().exportJWK()), proofHeader["jwk"])
                    }
                    jsonResponse("""{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val records = RecordingSessionStore()
        fun service() = WalletIssuanceSessionService(
            wallet = Wallet("test", staticKey = key, didStore = didStore, holderDidPolicy = policy),
            sessionStore = records, httpClient = client,
        )

        val session = service().start(preAuthorizedRequest().copy(did = holderDid))
        val review = assertNotNull(service().reviewOffer(session.id))
        val binding = review.bindingRequirement(review.session.offer.credentials.single())
        if (policy is HolderDidPolicy.OptIn && expectDid) {
            assertEquals(setOf("jwk"), assertIs<IssuanceBindingRequirement.Did>(binding).methods)
        } else assertEquals(IssuanceBindingRequirement.DirectKey, binding)
        assertIs<WalletIssuanceOutcome.Deferred>(service().continuePreAuthorized(session.id))
    }

    @Test
    fun optInW3cIssuanceUsesTheSameDidAndKeyForPresentation() = runTest {
        DidService.minimalInit()
        val key = crypto2SigningKey("w3c-holder")
        val registered = Crypto2DidService.registerByKey("key", key)
        val did = registered.did
        val wrongKey = crypto2SigningKey("other-holder")
        val wrong = Crypto2DidService.registerByKey("key", wrongKey)
        val keys = InMemoryKeyStore().apply { addCrypto2Key(key) }
        val dids = InMemoryDidStore().apply {
            for (entry in listOf(registered, wrong)) addDid(WalletDidEntry(entry.did, entry.didDocument.toJsonObject()))
        }
        val wallet = Wallet("test", keyStores = listOf(keys), credentialStores = listOf(InMemoryCredentialStore()),
            didStore = dids, holderDidPolicy = HolderDidPolicy.OptIn())
        val issued = signedTestCredential(JWKKey.generate(KeyType.secp256r1), did)
        var bindingMethods = listOf("jwk", "did:key")
        var tokenCalls = 0
        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, bindingMethods = bindingMethods))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    jsonResponse(grantedToken())
                }
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"test-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    val proof = request.proofJwt()
                    assertEquals(did, jwtPart(proof, 0).getValue("kid").jsonPrimitive.content.substringBefore('#'))
                    assertNull(jwtPart(proof, 0)["jwk"])
                    CompactJws.verify(proof, key, JwsAlgorithm.ES256)
                    jsonResponse(issuedCredentialBody(issued))
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(wallet, httpClient = http)
        val request = preAuthorizedRequest().copy(keyId = key.id.value)
        val session = service.start(request)
        fun choices(holderDid: String?) = listOf(WalletCredentialSelection("test-credential",
            holderBindings = listOf(CredentialHolderBinding(key.id.value, holderDid))))
        val review = assertNotNull(service.reviewOffer(session.id))
        val credential = review.session.offer.credentials.single()
        assertEquals(IssuanceBindingRequirement.Did(setOf("key")), review.bindingRequirement(credential))
        for (invalidDid in listOf(null, wrong.did)) {
            val result = assertIs<WalletIssuanceOutcome.Failed>(
                service.continuePreAuthorized(session.id, credentials = choices(invalidDid)))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, result.error.code)
            val reason = if (invalidDid == null) IssuanceBindingFailureReason.MISSING_DID
                else IssuanceBindingFailureReason.INCOMPATIBLE_HOLDER
            val expected = IssuanceBindingFailure(reason, 0, 0)
            assertEquals(expected, result.error.bindingFailure)
            assertEquals(expected, result.error.copy(message = "localized").bindingFailure)
            assertContains(result.error.message, "W3C JWT credentials require")
            assertEquals(WalletIssuanceReviewState.EDITABLE, service.reviewState(session.id))
        }
        bindingMethods = listOf("jwk")
        val directOnly = service.start(request)
        assertEquals(IssuanceBindingRequirement.Unsupported,
            assertNotNull(service.reviewOffer(directOnly.id)).bindingRequirement(credential))
        val failure = assertIs<WalletIssuanceOutcome.Failed>(
            service.continuePreAuthorized(directOnly.id, credentials = choices(did)))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
        assertEquals(IssuanceBindingFailure(IssuanceBindingFailureReason.UNSUPPORTED_BINDING, 0), failure.error.bindingFailure)
        assertEquals(0, tokenCalls)

        val stored = assertIs<WalletIssuanceOutcome.Stored>(service.continuePreAuthorized(session.id, credentials = choices(did)))
        assertEquals(1, tokenCalls)
        val redirect = "https://verifier.example/callback"
        val presentation = WalletPresentationHandler.buildVpToken(
            wallet,
            BuildVpTokenRequest(Url("openid4vp://request"), selectedCredentialIds = mapOf("vc" to stored.credentialIds), did = did),
            resolveAuthorizationRequest = {
                ResolvedAuthorizationRequest.Plain(AuthorizationRequest(
                    clientId = "redirect_uri:$redirect", redirectUri = redirect, nonce = "nonce",
                    responseMode = OpenID4VPResponseMode.FRAGMENT, responseType = OpenID4VPResponseType.VP_TOKEN,
                    dcqlQuery = DcqlQuery(listOf(CredentialQuery("vc", DcqlFormat.JWT_VC_JSON, meta = NoMeta))),
                ))
            },
        )
        val vp = Json.parseToJsonElement(presentation.vpToken).jsonObject.getValue("vc").jsonArray.single().jsonPrimitive.content
        CompactJws.verify(vp, key, JwsAlgorithm.ES256)
        assertEquals(did, jwtPart(vp, 1).getValue("iss").jsonPrimitive.content)
    }

    @Test
    fun proofNeverUsesHolderDidBoundToAnotherKey() = runTest {
        val selectedKey = JWKKey.generate(KeyType.secp256r1)
        val otherKey = JWKKey.generate(KeyType.secp256r1)
        val holderDid = "did:jwk:other-holder"
        val didStore = InMemoryDidStore().also { store ->
            store.addDid(
                WalletDidEntry(
                    did = holderDid,
                    document = didDocument(holderDid, "$holderDid#0", otherKey),
                )
            )
        }
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, bindingMethods = listOf("jwk", "did:jwk")))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    val proofHeader = jwtPart(request.proofJwt(), 0)
                    assertEquals(null, proofHeader["kid"])
                    assertEquals(
                        Json.parseToJsonElement(selectedKey.getPublicKey().exportJWK()).jsonObject,
                        proofHeader["jwk"],
                    )
                    jsonResponse("""{"transaction_id":"transaction-1","interval":5}""", HttpStatusCode.Accepted)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            wallet = Wallet("test", staticKey = selectedKey, didStore = didStore),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest().copy(did = holderDid))
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
    }

    @Test
    fun immediateCredentialIsParsedStoredAndReturned() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = key.signJws(
            """{"iss":"https://issuer.example","sub":"did:key:holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"did:key:holder","given_name":"Ada"}}}"""
                .encodeToByteArray()
        )
        val store = RecordingCredentialStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    buildJsonObject {
                        put(
                            "credentials",
                            Json.parseToJsonElement("""[{"credential":${Json.encodeToString(credential)}}]"""),
                        )
                    }.toString()
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = key, credentialStores = listOf(store)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        val result = assertIs<WalletIssuanceOutcome.Stored>(service.continuePreAuthorized(session.id))

        assertEquals(1, result.credentialIds.size)
        assertEquals(result.credentialIds, store.credentials.map { it.id })
    }

    @Test
    fun failedAcceptanceNotificationDoesNotUndoTheWalletSave() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(key)
        val notifications = mutableListOf<String>()
        val store = RecordingCredentialStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadataWithNotification())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(issuedCredentialBody(credential))
                NOTIFICATION_ENDPOINT -> {
                    notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                        .getValue("event").jsonPrimitive.content
                    respondError(HttpStatusCode.ServiceUnavailable)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = key, credentialStores = listOf(store)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        val result = assertIs<WalletIssuanceOutcome.Stored>(service.continuePreAuthorized(session.id))
        assertEquals(store.credentials.single().id, result.credentialIds.single())
        assertEquals(listOf("credential_accepted"), notifications)
    }

    @Test
    fun partialBatchDistinguishesAnUnwrittenCardFromALostLocalAcknowledgement() = runTest {
        for (fault in listOf("before-write", "lost-ack", "result")) {
            val committed = fault == "lost-ack"
            var posts = 0
            var events = 0
            val key = JWKKey.generate(KeyType.secp256r1)
            val credential = signedTestCredential(key)
            val notifications = mutableListOf<String>()
            val store = object : WalletCredentialStore {
                val credentials = mutableListOf<StoredCredential>()
                override suspend fun getCredential(id: String): StoredCredential? = credentials.find { it.id == id }
                override suspend fun listCredentials(): Flow<StoredCredential> = flowOf(*credentials.toTypedArray())
                override suspend fun addCredential(entry: StoredCredential) {
                    if (credentials.isNotEmpty() && fault != "result") {
                        if (committed) credentials += entry
                        error("second write failed")
                    }
                    credentials += entry
                }
                override suspend fun removeCredential(id: String): Boolean = credentials.removeAll { it.id == id }
            }
            val client = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadataWithNotification())
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                    CREDENTIAL_ENDPOINT -> jsonResponse(
                        buildJsonObject {
                            posts++
                            put("notification_id", "notification-id")
                            put("credentials", buildJsonArray {
                                add(buildJsonObject { put("credential", credential) })
                                add(buildJsonObject { put("credential", credential) })
                            })
                        }.toString()
                    )
                    NOTIFICATION_ENDPOINT -> {
                        notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                            .getValue("event").jsonPrimitive.content
                        respond(content = "", status = HttpStatusCode.NoContent)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            }
            val records = RecordingSessionStore()
            var failResult = fault == "result"
            val sessions = object : AtomicWalletIssuanceSessionStore by records {
                override suspend fun put(record: WalletIssuanceSessionRecord) {
                    if (failResult && record.kind == WalletIssuanceSessionRecordKind.RESULT && store.credentials.size == 1) {
                        failResult = false
                        throw IOException("Result unavailable")
                    }
                    records.put(record)
                }
            }
            val wallet = Wallet("test", staticKey = key, credentialStores = listOf(store))
            fun open() = WalletIssuanceSessionService(wallet, httpClient = client,
                runtimeState = WalletIssuanceSessionState(wallet.id, sessions, retainResults = true),
                onEvent = { if (it == WalletSessionEvent.issuance_credential_stored) events++ })
            val service = open()

            val session = service.start(preAuthorizedRequest())
            val failure = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
            assertEquals(WalletIssuanceErrorCode.STORAGE, failure.error.code)
            val saved = store.credentials.first().id
            assertEquals(listOf(saved), failure.storedCredentialIds)
            assertEquals("test-credential", failure.storedTargets.getValue(saved).credentialConfigurationId)
            val result = open().recentResults(session.id).single()
            assertEquals(IssuanceReceiptStatus.UNCONFIRMED, result.status)
            assertEquals(IssuanceReceiptStage.STORAGE, result.stage)
            assertEquals(if (committed) 2 else 1, store.credentials.size)
            assertEquals(store.credentials.map { it.id }, result.storedCredentialIds)
            if (fault == "result") {
                assertEquals(0, events)
                val resumed = assertIs<WalletIssuanceOutcome.Stored>(open().resumeDeferred(failure.deferredCredentials.single().id))
                assertEquals(store.credentials.map { it.id }, resumed.credentialIds)
                assertEquals(2, resumed.credentialIds.distinct().size)
                assertEquals(1, events)
                assertEquals(1, posts)
            } else if (committed) {
                assertTrue(notifications.isEmpty())
                // The same ID in an app store is insufficient if the card behind it changed.
                val saved = store.credentials.last()
                val other = signedTestCredential(key, "did:key:other")
                store.credentials[1] = saved.copy(credential = id.walt.credentials.CredentialParser.detectAndParse(other).second)
                assertFailsWith<IllegalStateException> { open().recentResults(session.id) }
                store.credentials[1] = saved.copy(label = "Renamed")
                val resumed = assertIs<WalletIssuanceOutcome.Stored>(open().resumeDeferred(result.pendingDeliveryIds.single()))
                assertEquals(result.storedCredentialIds, resumed.credentialIds)
                assertEquals(resumed.credentialIds.toSet(), resumed.storedTargets.keys)
                assertEquals(result.storedCredentialIds, open().recentResults(session.id).single { it.deliveryId == null }.storedCredentialIds)
                assertEquals(listOf("credential_accepted"), notifications)
            } else {
                assertEquals(listOf("credential_failure"), notifications)
            }
            client.close()
        }
    }

    @Test
    fun interruptedGrantAndSeparateDeliveryKeepTheirOwnCommitsAfterDiscard() = runTest {
        val entry = twoCardOffer(Delivery.Interrupted) { outcome, open, history ->
            val failure = assertIs<WalletIssuanceOutcome.Failed>(outcome)
            val later = failure.deferredCredentials.single { it.credentialConfigurationId == "later" }.id
            val immediate = failure.deferredCredentials.single { it.credentialConfigurationId == "immediate" }.id
            assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(later))
            val (grantCard, laterCard) = credentials
            suspend fun checkOwners() {
                val results = open().recentResults(failure.sessionId).associateBy { it.deliveryId }
                assertEquals(listOf(grantCard.id), results.getValue(null).storedCredentialIds)
                assertEquals(listOf(laterCard.id), results.getValue(later).storedCredentialIds)
            }
            open().discardDeferred(immediate)
            assertEquals(listOf(later), history.events.values.single().links.pendingIds)
            checkOwners()
            open().discardDeferred(later)
            checkOwners()
        }
        assertEquals(HistoryOutcome.Completed, entry.facts?.outcome)
        assertEquals(2, entry.facts?.issuance?.copiesSaved)
    }

    @Test
    fun discardingOrDenyingOneCardLeavesAnIncompleteReceiptInEitherOrder() = runTest {
        suspend fun partial(delivery: Delivery, reverse: Boolean = false) {
            val entry = twoCardOffer(delivery) { outcome, open, _ ->
                val pending = assertIs<WalletIssuanceOutcome.Deferred>(outcome).credentials
                for (card in if (reverse) pending.reversed() else pending) {
                    when {
                        card.credentialConfigurationId != "later" -> assertIs<WalletIssuanceOutcome.Stored>(open().resumeDeferred(card.id))
                        delivery == Delivery.Denied -> {
                            val failure = assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(card.id))
                            assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, failure.error.code)
                        }
                        else -> repeat(2) { open().discardDeferred(card.id) }
                    }
                }
            }
            assertEquals(1, entry.facts?.issuance?.copiesSaved)
            if (delivery == Delivery.Denied) {
                assertEquals(HistoryOutcome.Failed, entry.facts?.outcome)
                assertEquals(HistoryReason.ProtocolFailure, entry.facts?.reason)
            } else assertEquals("Partially received", entry.details().outcome)
            assertEquals("NotCompleted", entry.result)
        }
        partial(Delivery.Immediate)
        for (delivery in listOf(Delivery.Deferred, Delivery.Denied)) {
            partial(delivery)
            partial(delivery, reverse = true)
        }
    }

    @Test
    fun overlappingDeliveriesKeepBothSavedCards() = runTest {
        val entry = twoCardOffer(Delivery.Deferred) { outcome, open, _ ->
            val (a, b) = assertIs<WalletIssuanceOutcome.Deferred>(outcome).credentials
            val service = open()
            val first = async { service.resumeDeferred(a.id) }
            val second = assertIs<WalletIssuanceOutcome.Stored>(service.resumeDeferred(b.id))
            val saved = assertIs<WalletIssuanceOutcome.Stored>(first.await())
            assertNotEquals(second.credentialIds.single(), saved.credentialIds.single())
        }
        assertEquals(2, entry.facts?.issuance?.copiesSaved)
        assertEquals(HistoryOutcome.Completed, entry.facts?.outcome)
    }

    private enum class Delivery { Immediate, Deferred, Interrupted, Denied }

    private suspend fun twoCardOffer(
        delivery: Delivery,
        settle: suspend RecordingCredentialStore.(WalletIssuanceOutcome, () -> WalletIssuanceSessionService, RecordingHistory) -> Unit,
    ): HistoryEntry {
        val key = JWKKey.generate(KeyType.secp256r1)
        val issued = issuedCredentialBody(signedTestCredential(key))
        val saved = RecordingCredentialStore()
        val store = object : WalletCredentialStore by saved {
            override suspend fun addCredential(entry: StoredCredential) {
                saved.addCredential(entry)
                if (delivery == Delivery.Interrupted) throw IOException("Commit acknowledgement lost")
            }
        }
        val history = RecordingHistory()
        val wallet = Wallet("receipt", staticKey = key, credentialStores = listOf(store), history = object : WalletHistoryStore by history {
            // Let a competing delivery proceed between a separate read and write.
            override suspend fun get(id: String) = history.get(id).also { yield() }
        })
        val records = RecordingSessionStore()
        var now = Clock.System.now()
        val targets = listOf("later", "immediate")
        val transport = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false, configurationIds = targets))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken(configurations = targets))
                CREDENTIAL_ENDPOINT -> {
                    val body = request.bodyText()
                    val target = targets.single { it in body }
                    if (target == "later" || delivery == Delivery.Deferred || delivery == Delivery.Denied)
                        jsonResponse("""{"transaction_id":"$target","interval":1}""", HttpStatusCode.Accepted)
                    else jsonResponse(issued)
                }
                DEFERRED_ENDPOINT -> if (delivery == Delivery.Denied && "later" in request.bodyText()) {
                    jsonResponse("""{"error":"credential_request_denied"}""", HttpStatusCode.BadRequest)
                } else jsonResponse(issued)
                else -> error("Unexpected request")
            }
        }
        fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
            runtimeState = WalletIssuanceSessionState(wallet.id, records, retainResults = true))
        transport.use {
            val service = open()
            val id = service.start(preAuthorizedRequest(targets)).id
            val outcome = service.continuePreAuthorized(id)
            now += 1.seconds
            saved.settle(outcome, ::open, history)
            assertTrue(open().listIssuanceContinuations().isEmpty())
            val entry = assertNotNull(history.get(history.events.keys.single()))
            assertTrue(entry.links.pendingIds.isEmpty())
            assertEquals(saved.credentials.map { it.id }.toSet(), entry.links.credentialIds.toSet())
            assertTrue(saved.credentials.all(entry.links::matches))
            return entry
        }
    }

    @Test
    fun deferredResumeKeepsNotificationAfterErasure() = runTest {
        checkDeferredNotification(HttpStatusCode.NoContent, HistoryNotification.Delivered)
        checkDeferredNotification(HttpStatusCode.ServiceUnavailable, HistoryNotification.Unconfirmed)
    }

    private suspend fun checkDeferredNotification(status: HttpStatusCode, expected: HistoryNotification) {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(key)
        val notifications = mutableListOf<String>()
        val store = RecordingCredentialStore()
        val history = RecordingHistory()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadataWithNotification())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":1}""",
                    HttpStatusCode.Accepted,
                )
                DEFERRED_ENDPOINT -> jsonResponse(issuedCredentialBody(credential))
                NOTIFICATION_ENDPOINT -> {
                    notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                        .getValue("event").jsonPrimitive.content
                    respond(content = "", status = status)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        var current = Clock.System.now()
        client.use {
            val wallet = Wallet("test", staticKey = key, credentialStores = listOf(store), history = history)
            val service = WalletIssuanceSessionService(wallet, httpClient = client, now = { current })
            val session = service.start(preAuthorizedRequest())
            val deferred = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
            val original = history.events.keys.single()
            assertTrue(history.purge(original))
            current += 1.seconds
            assertIs<WalletIssuanceOutcome.Stored>(service.resumeDeferred(deferred.credentials.single().id))
            assertEquals(listOf("credential_accepted"), notifications)
            val event = history.events.values.single()
            assertNotEquals(original, event.id)
            assertTrue(event.links.matches(store.credentials.single()))
            assertEquals(expected, event.facts.notification)
            assertEquals(expected.name, event.portable().getValue("walletHistory").jsonObject["notification"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun reopeningWithoutRequiredReceiptTrustCannotRedeemOrCollect() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(holder)
        val records = RecordingSessionStore()
        val store = RecordingCredentialStore()
        val calls = mutableListOf<String>()
        var now = Clock.System.now()
        val transport = client { request ->
            when (val url = request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken()).also { calls += url }
                CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                DEFERRED_ENDPOINT -> jsonResponse(issuedCredentialBody(credential)).also { calls += url }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        fun open(policy: CredentialReceiptTrust?) = WalletIssuanceSessionService(
            Wallet("receipt-restart", staticKey = holder, credentialStores = listOf(store)).attachReceiptTrust(policy),
            sessionStore = records, httpClient = transport, now = { now },
        )
        try {
            val strict = CredentialReceiptTrust(emptyList())
            val session = open(strict).start(preAuthorizedRequest())
            val paused = assertIs<WalletIssuanceOutcome.Failed>(open(null).continuePreAuthorized(session.id))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, paused.error.code)
            assertTrue(calls.isEmpty())

            val deferred = assertIs<WalletIssuanceOutcome.Deferred>(open(strict).continuePreAuthorized(session.id))
            val id = deferred.credentials.single().id
            now += 1.seconds
            val missing = assertIs<WalletIssuanceOutcome.Failed>(open(null).resumeDeferred(id))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, missing.error.code)
            assertEquals(id, missing.deferredCredentials.single().id)
            assertEquals(listOf(TOKEN_ENDPOINT), calls)
            assertTrue(store.credentials.isEmpty())

            val denied = assertIs<WalletIssuanceOutcome.Failed>(open(strict).resumeDeferred(id))
            assertEquals(WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED, denied.error.code)
            assertEquals(listOf(TOKEN_ENDPOINT, DEFERRED_ENDPOINT), calls)
            assertTrue(store.credentials.isEmpty())

            // Two visually identical offers may have different owners and different receipt requirements.
            val first = open(null).start(preAuthorizedRequest())
            val second = open(null).start(preAuthorizedRequest())
            suspend fun defer(session: WalletIssuanceSession) =
                assertIs<WalletIssuanceOutcome.Deferred>(open(null).continuePreAuthorized(session.id)).credentials.single().id
            val protected = defer(first)
            val ordinary = defer(second)
            assertIs<WalletIssuanceOutcome.Deferred>(open(strict).resumeDeferred(protected))
            val listed = open(strict).listIssuanceContinuations().associateBy { it.id }
            assertEquals(WalletIssuanceContinuation.Retention(first.id, true), listed.getValue(protected).retention)
            assertEquals(WalletIssuanceContinuation.Retention(second.id, true), listed.getValue(ordinary).retention)
            now += 1.seconds
            val locked = assertIs<WalletIssuanceOutcome.Failed>(open(null).resumeDeferred(protected))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, locked.error.code)
            assertEquals(first.id, locked.sessionId)
            assertEquals(1, calls.count { it == DEFERRED_ENDPOINT })
            assertEquals(second.id, assertIs<WalletIssuanceOutcome.Stored>(open(null).resumeDeferred(ordinary)).sessionId)
            assertEquals(WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED,
                assertIs<WalletIssuanceOutcome.Failed>(open(strict).resumeDeferred(protected)).error.code)
            assertEquals(1, store.credentials.size)
        } finally {
            transport.close()
        }
    }

    @Test
    fun trustDenialStopsImmediateDeferredAndPendingLocalWrites() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(holder)
        for (linked in listOf(false, true)) for (stage in listOf("immediate", "deferred", "local-save")) {
            val records = RecordingSessionStore()
            val partial = linked && stage == "local-save"
            val store = FailingThenRecordingCredentialStore(failOn = if (partial) 2 else 1)
            val wallet = Wallet("receipt-$stage", staticKey = holder, credentialStores = listOf(store))
            val strict = CredentialReceiptTrust(emptyList())
            val rejected = signedTestCredential(holder, "did:key:second")
            val response = if (linked) buildJsonObject {
                put("credentials", JsonArray(listOf(credential, rejected).map { buildJsonObject { put("credential", it) } }))
            }.toString() else issuedCredentialBody(credential)
            var reject = stage != "local-save"
            var attempts = 0
            if (linked) wallet.attachIssuanceDelivery {
                object : Wallet.IssuanceDelivery {
                    override fun outstandingTargets(granted: Set<CredentialIssuanceTarget>) = granted
                    override suspend fun validate(entries: List<StoredCredential>) {
                        if (reject && entries.any { it.credential.signed == rejected })
                            throw IssuerNotTrustedException("Unexpected signer")
                    }
                    override suspend fun committedIds(deliveryId: String) = emptySet<String>()
                    override suspend fun store(deliveryId: String, entry: StoredCredential, completes: CredentialIssuanceTarget?) {
                        attempts++
                        store.addCredential(entry)
                    }
                }
            } else if (reject) wallet.attachReceiptTrust(strict)
            var credentialRequests = 0
            var now = Clock.System.now()
            val transport = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                    CREDENTIAL_ENDPOINT -> {
                        credentialRequests++
                        if (stage == "deferred") jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                        else jsonResponse(response)
                    }
                    DEFERRED_ENDPOINT -> jsonResponse(response)
                    else -> respondError(HttpStatusCode.NotFound)
                }
            }
            try {
                fun open() = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = transport, now = { now })
                val service = open()
                val result = service.continuePreAuthorized(service.start(preAuthorizedRequest()).id)
                val denied = when (stage) {
                    "immediate" -> result
                    "deferred" -> {
                        now += 1.seconds
                        open().resumeDeferred(assertIs<WalletIssuanceOutcome.Deferred>(result).credentials.single().id)
                    }
                    else -> {
                        val failed = assertIs<WalletIssuanceOutcome.Failed>(result)
                        assertEquals(WalletIssuanceErrorCode.STORAGE, failed.error.code)
                        if (linked) reject = true else wallet.attachReceiptTrust(strict)
                        open().resumeDeferred(failed.deferredCredentials.single().id)
                    }
                }
                val failure = assertIs<WalletIssuanceOutcome.Failed>(denied)
                assertEquals(WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED, failure.error.code, stage)
                assertEquals(if (partial) 1 else 0, store.credentials.size)
                assertEquals(store.credentials.map { it.id }, failure.storedCredentialIds)
                assertTrue(open().listIssuanceContinuations().isEmpty())
                assertEquals(1, credentialRequests)
                assertEquals(if (partial) 2 else 0, attempts)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun immediateStorageRetryPostsCredentialAccepted() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(key)
        val notifications = mutableListOf<String>()
        val store = FailingThenRecordingCredentialStore()
        val records = RecordingSessionStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadataWithNotification())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(issuedCredentialBody(credential))
                NOTIFICATION_ENDPOINT -> {
                    notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                        .getValue("event").jsonPrimitive.content
                    respond(content = "", status = HttpStatusCode.NoContent)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val wallet = Wallet("test", staticKey = key, credentialStores = listOf(store))
        val startedBy = WalletIssuanceSessionService(
            wallet,
            sessionStore = records,
            httpClient = client,
        )

        val session = startedBy.start(preAuthorizedRequest())
        val failed = assertIs<WalletIssuanceOutcome.Failed>(startedBy.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.STORAGE, failed.error.code)
        assertEquals(listOf("credential_failure"), notifications)

        val restored = WalletIssuanceSessionService(wallet, sessionStore = records, httpClient = client)
        assertIs<WalletIssuanceOutcome.Failed>(restored.cancelOffer(session.id))
        assertIs<WalletIssuanceOutcome.Stored>(
            restored.resumeDeferred(failed.deferredCredentials.single().id),
        )
        assertEquals(listOf("credential_failure", "credential_accepted"), notifications)
    }

    @Test
    fun deferredStorageRetryAfterRestartRespectsTheDpopSendersPolicy() = runTest {
        checkDeferredNotifications(canSign = true)
        checkDeferredNotifications(canSign = false)
    }

    private suspend fun checkDeferredNotifications(canSign: Boolean) {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(key)
        val notifications = mutableListOf<String>()
        val notificationAuthorizations = mutableListOf<String?>()
        val notificationProofs = mutableListOf<String?>()
        val store = FailingThenRecordingCredentialStore()
        val records = RecordingSessionStore()
        var polls = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadataWithNotification())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true, authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    assertNotNull(request.headers["DPoP"])
                    jsonResponse(grantedToken("access-token", type = "DPoP"))
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":1}""",
                    HttpStatusCode.Accepted,
                )
                DEFERRED_ENDPOINT -> {
                    polls++
                    jsonResponse(issuedCredentialBody(credential))
                }
                NOTIFICATION_ENDPOINT -> {
                    notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                        .getValue("event").jsonPrimitive.content
                    notificationAuthorizations += request.headers[HttpHeaders.Authorization]
                    notificationProofs += request.headers["DPoP"]
                    respond(content = "", status = HttpStatusCode.NoContent)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        var current = Clock.System.now()
        val wallet = Wallet("test", staticKey = key, credentialStores = listOf(store))
        val checkedKeys = mutableListOf<String>()
        fun open() = WalletIssuanceSessionService(
            wallet,
            sessionStore = records,
            httpClient = client,
            now = { current },
            clientAttestation = { null },
            runtimeState = null,
            canSignNotification = { checkedKeys += it; canSign },
        )

        val startedBy = open()
        val session = startedBy.start(preAuthorizedRequest())
        val deferred = assertIs<WalletIssuanceOutcome.Deferred>(startedBy.continuePreAuthorized(session.id))
        current += 1.seconds
        val failed = assertIs<WalletIssuanceOutcome.Failed>(
            startedBy.resumeDeferred(deferred.credentials.single().id),
        )
        assertEquals(WalletIssuanceErrorCode.STORAGE, failed.error.code)
        assertEquals(if (canSign) listOf("credential_failure") else emptyList(), notifications)

        val restored = open()
        assertIs<WalletIssuanceOutcome.Stored>(
            restored.resumeDeferred(failed.deferredCredentials.single().id),
        )
        assertEquals(1, polls)
        assertEquals(1, store.credentials.size)
        assertEquals(2, checkedKeys.size)
        assertEquals(1, checkedKeys.distinct().size)
        val expected = if (canSign) listOf("credential_failure", "credential_accepted") else emptyList()
        assertEquals(expected, notifications)
        assertEquals(expected.size, notificationProofs.size)
        assertTrue(notificationAuthorizations.all { it?.startsWith("DPoP ") == true })
        assertTrue(notificationProofs.all { !it.isNullOrBlank() })
    }

    @Test
    fun notificationDeadlineStopsPendingWorkAndPreservesCallerCancellation() = runTest {
        val transport = client { error("No request should leave the wallet") }
        var attempts = 0
        suspend fun deliver(checkPolicy: suspend () -> Boolean) = deliverCredentialNotification(
            transport, NOTIFICATION_ENDPOINT, "id", "access", "DPoP", NotificationEvent.CREDENTIAL_ACCEPTED,
            dpopProofFactory = { _, _ -> attempts++; "proof" },
            canSign = checkPolicy,
        )
        // Our own timeout is best effort. A shorter enclosing timeout still belongs to the caller.
        deliver { awaitCancellation() }
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(1.seconds) { deliver { awaitCancellation() } }
        }
        assertEquals(0, attempts)
    }

    @Test
    fun issuancePreviewAndStoredMetadataExposeCredentialCardDisplay() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val credential = key.signJws(
            """{"iss":"https://issuer.example","sub":"did:key:holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"did:key:holder","given_name":"Ada"}}}"""
                .encodeToByteArray()
        )
        val store = RecordingCredentialStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadataWithCredentialDisplay())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    buildJsonObject {
                        put(
                            "credentials",
                            Json.parseToJsonElement("""[{"credential":${Json.encodeToString(credential)}}]"""),
                        )
                    }.toString()
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = key, credentialStores = listOf(store)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        val preview = session.offer.credentials.single()
        assertEquals("Personal ID", preview.name)
        assertEquals("#12107c", preview.backgroundColor)
        assertEquals("https://issuer.example/pid-bg.png", preview.backgroundImageUri)
        assertEquals("#FFFFFF", preview.textColor)
        assertEquals("https://issuer.example/pid.png", preview.logoUri)

        val result = assertIs<WalletIssuanceOutcome.Stored>(service.continuePreAuthorized(session.id))
        val stored = store.credentials.single { it.id == result.credentialIds.single() }
        val credentialDisplay = stored.metadata!!
            .getValue("credentialDisplay")
            .jsonArray
            .single()
            .jsonObject
        assertEquals("Personal ID", credentialDisplay.getValue("name").jsonPrimitive.content)
        assertEquals("#12107c", credentialDisplay.getValue("background_color").jsonPrimitive.content)
        assertEquals(
            "https://issuer.example/pid-bg.png",
            credentialDisplay.getValue("background_image").jsonObject.getValue("uri").jsonPrimitive.content,
        )
    }

    @Test
    fun separateRequestsStoreW3cJwtSdJwtVcAndMdocWithoutAppParsing() = runTest {
        val issuerKey = JWKKey.generate(KeyType.secp256r1)
        val holderKey = crypto2SigningKey("batch-holder")
        val keyStore = InMemoryKeyStore().apply { addCrypto2Key(holderKey) }
        val w3cJwt = issuerKey.signJws(
            """{"iss":"https://issuer.example","sub":"did:key:holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"did:key:holder"}}}"""
                .encodeToByteArray()
        )
        val issuedCredentials = listOf(
            w3cJwt,
            batchTestCredential(WalletKeyStoreEntry(holderKey.id.value, null, holderKey)),
            mdocCredential(holderKey),
        )
        val configurationIds = listOf("w3c", "sdjwt", "mdoc")
        val configurations = listOf(
            """{"format":"jwt_vc_json","credential_definition":{"type":["VerifiableCredential","TestCredential"]}}""",
            """{"format":"dc+sd-jwt","vct":"identity"}""",
            """{"format":"mso_mdoc","doctype":"org.iso.18013.5.1.mDL"}""",
        )
        var credentialRequests = 0
        val store = RecordingCredentialStore()
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(buildJsonObject {
                    put("credential_issuer", ISSUER)
                    put("credential_endpoint", CREDENTIAL_ENDPOINT)
                    put("credential_configurations_supported", JsonObject(configurationIds.zip(configurations.map { Json.parseToJsonElement(it) }).toMap()))
                }.toString())
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken(configurations = configurationIds))
                CREDENTIAL_ENDPOINT -> {
                    val config = Json.parseToJsonElement(request.bodyText()).jsonObject.getValue("credential_identifier").jsonPrimitive.content.removeSuffix("-dataset")
                    credentialRequests++
                    jsonResponse(buildJsonObject {
                        put("credentials", buildJsonArray {
                            add(buildJsonObject { put("credential", issuedCredentials[configurationIds.indexOf(config)]) })
                        })
                    }.toString())
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", keyStores = listOf(keyStore), credentialStores = listOf(store)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest(configurationIds).copy(keyId = holderKey.id.value))
        val result = assertIs<WalletIssuanceOutcome.Stored>(service.continuePreAuthorized(session.id))

        assertEquals(3, credentialRequests)
        assertEquals(3, result.credentialIds.size)
        assertEquals(3, store.credentials.size)
        assertEquals(setOf("jwt_vc_json", "dc+sd-jwt", "mso_mdoc"), store.credentials.map { it.credential.format }.toSet())
        assertEquals(
            HolderKeyBindingOrigin.ISSUANCE,
            store.credentials.single { it.credential.format == "mso_mdoc" }.holderKeyBinding?.origin,
        )
    }

    @Test
    fun advertisedDpopUsesTheTokenResponseToSelectResourceProtection() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true, authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    assertNotNull(request.headers["DPoP"])
                    jsonResponse(grantedToken("access-token"))
                }
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    assertEquals("Bearer access-token", request.headers[HttpHeaders.Authorization])
                    assertEquals(null, request.headers["DPoP"])
                    assertNotNull(Json.parseToJsonElement(request.bodyText()).jsonObject["proofs"])
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
    }

    @Test
    fun requiredKeyAttestationStopsSessionBeforeCredentialRequestWithoutProvider() = runTest {
        var credentialRequests = 0
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(
                    issuerMetadata(proofRequired = true).replace(
                        "\"proof_signing_alg_values_supported\":[\"ES256\"]",
                        "\"proof_signing_alg_values_supported\":[\"ES256\"],\"key_attestations_required\":{}",
                    )
                )
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken("access-token"))
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    credentialRequests++
                    respondError(HttpStatusCode.BadRequest)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.secp256r1)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(0, credentialRequests)
    }

    @Test
    fun dpopIsAppliedToPreAuthorizedGrantWithoutGrantAdvertisement() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    authorizationServerMetadata(
                        dpop = true,
                        authorizationCode = false,
                        advertiseSelectedGrant = false,
                    )
                )
                TOKEN_ENDPOINT -> {
                    assertNotNull(request.headers["DPoP"])
                    jsonResponse(grantedToken("access-token"))
                }
                CREDENTIAL_ENDPOINT -> {
                    assertEquals("Bearer access-token", request.headers[HttpHeaders.Authorization])
                    assertEquals(null, request.headers["DPoP"])
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
    }

    @Test
    fun ed25519PreAuthorizedGrantNegotiatesEdDsaForDpop() = runTest {
        var tokenDpop: String? = null
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    authorizationServerMetadata(
                        dpop = true,
                        authorizationCode = false,
                        dpopAlgorithms = listOf("EdDSA"),
                    )
                )
                TOKEN_ENDPOINT -> {
                    tokenDpop = request.headers["DPoP"]
                    jsonResponse(grantedToken("access-token", type = "DPoP"))
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":7}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.Ed25519)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
        assertEquals("EdDSA", jwtPart(assertNotNull(tokenDpop), 0)["alg"]?.jsonPrimitive?.content)
    }

    @Test
    fun advertisedDpopAddsAuthorizationDpopJkt() = runTest {
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true))
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.secp256r1)),
            httpClient = client,
        )

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        assertNotNull(Url(authorization.url).parameters["dpop_jkt"])
    }

    @Test
    fun ed25519AuthorizationNegotiatesEdDsaForDpop() = runTest {
        var tokenDpop: String? = null
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    authorizationServerMetadata(dpop = true, dpopAlgorithms = listOf("EdDSA")),
                )
                TOKEN_ENDPOINT -> {
                    tokenDpop = request.headers["DPoP"]
                    jsonResponse(grantedToken("access-token"))
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":7}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.Ed25519)),
            httpClient = client,
        )

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        assertNotNull(Url(authorization.url).parameters["dpop_jkt"])
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "authorization-code")),
            )
        )
        assertEquals("EdDSA", jwtPart(assertNotNull(tokenDpop), 0)["alg"]?.jsonPrimitive?.content)
    }

    @Test
    fun ed25519CredentialProofNegotiatesEdDsa() = runTest {
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(
                    issuerMetadata(proofRequired = true, proofAlgorithms = listOf("EdDSA")),
                )
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken("access-token"))
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"endpoint-nonce"}""")
                CREDENTIAL_ENDPOINT -> {
                    val proof = request.proofJwt()
                    assertEquals("EdDSA", jwtPart(proof, 0)["alg"]?.jsonPrimitive?.content)
                    jsonResponse("""{"transaction_id":"transaction-1","interval":7}""", HttpStatusCode.Accepted)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.Ed25519)),
            httpClient = client,
        )

        val session = service.start(preAuthorizedRequest())
        assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(session.id))
    }

    @Test
    fun authorizationDpopJktMatchesTokenProofKey() = runTest {
        var tokenDpop: String? = null
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(dpop = true))
                TOKEN_ENDPOINT -> {
                    tokenDpop = request.headers["DPoP"]
                    jsonResponse(grantedToken("access-token"))
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":7}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.secp256r1)),
            httpClient = client,
        )

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        val authorizationJkt = assertNotNull(Url(authorization.url).parameters["dpop_jkt"])
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "authorization-code")),
            )
        )
        val proofJwk = assertNotNull(jwtPart(assertNotNull(tokenDpop), 0)["jwk"])
        val proofJkt = JWKKey.importJWK(proofJwk.toString()).getOrThrow().getPublicKey().getThumbprint()
        assertEquals(authorizationJkt, proofJkt)
    }

    @Test
    fun dpopIsAppliedToAuthorizationCodeWithoutGrantAdvertisement() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val client = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    """{"issuer":"$ISSUER","authorization_endpoint":"$AUTHORIZATION_ENDPOINT","token_endpoint":"$TOKEN_ENDPOINT","authorization_details_types_supported":["openid_credential"],"response_types_supported":["code"],"dpop_signing_alg_values_supported":["ES256"]}"""
                )
                TOKEN_ENDPOINT -> {
                    assertNotNull(request.headers["DPoP"])
                    jsonResponse(grantedToken("access-token"))
                }
                CREDENTIAL_ENDPOINT -> {
                    assertEquals("Bearer access-token", request.headers[HttpHeaders.Authorization])
                    assertEquals(null, request.headers["DPoP"])
                    jsonResponse(
                        """{"transaction_id":"transaction-1","interval":7}""",
                        HttpStatusCode.Accepted,
                    )
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val service = WalletIssuanceSessionService(Wallet("test", staticKey = key), httpClient = client)

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continueAuthorization(
                WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "authorization-code"))
            )
        )
    }

    @Test
    fun unsupportedDpopKeyIsRejectedBeforePushedAuthorizationRequest() = runTest {
        var parCalls = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    """{"issuer":"$ISSUER","authorization_endpoint":"$AUTHORIZATION_ENDPOINT","token_endpoint":"$TOKEN_ENDPOINT","pushed_authorization_request_endpoint":"$PAR_ENDPOINT","authorization_details_types_supported":["openid_credential"],"response_types_supported":["code"],"dpop_signing_alg_values_supported":["RS256"]}"""
                )
                PAR_ENDPOINT -> {
                    parCalls += 1
                    jsonResponse("""{"request_uri":"urn:example:par:1","expires_in":60}""", HttpStatusCode.Created)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val session = service.start(authRequest())
        assertFailsWith<IllegalArgumentException> { service.beginAuthorization(session.id) }
        assertEquals(0, parCalls)
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(
                service.continueAuthorization(
                    WalletIssuanceAuthorizationCallback(session.id, "${REDIRECT_URI}?code=unused&state=unused")
                )
            ).error.code,
        )
    }

    @Test
    fun unsupportedDpopKeyInPreAuthorizedGrantFailsAsCryptoBeforeTokenRequest() = runTest {
        var tokenCalls = 0
        val service = WalletIssuanceSessionService(
            Wallet("test", staticKey = JWKKey.generate(KeyType.Ed25519)),
            httpClient = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(
                        authorizationServerMetadata(
                            dpop = true,
                            authorizationCode = false,
                            dpopAlgorithms = listOf("RS256"),
                        )
                    )
                    TOKEN_ENDPOINT -> {
                        tokenCalls += 1
                        jsonResponse(grantedToken(type = "DPoP"))
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
        )

        val result = service.continuePreAuthorized(service.start(preAuthorizedRequest()).id)

        assertEquals(WalletIssuanceErrorCode.CRYPTO, assertIs<WalletIssuanceOutcome.Failed>(result).error.code)
        assertEquals(0, tokenCalls)
    }

    @Test
    fun offerRetryRequiresAnExplicitDecisionAndSurvivesErrorCopies() {
        val legacy = Json.decodeFromString<WalletIssuanceError>("""{"code":"ISSUER_RESPONSE","message":"Rejected"}""")
        assertFalse(legacy.canRetryOffer)

        val retryable = legacy.copy(canRetryOffer = true)
        assertTrue(retryable.copy(message = "Correct the code").canRetryOffer)
        assertEquals(retryable, Json.decodeFromString<WalletIssuanceError>(Json.encodeToString(retryable)))
    }

    @Test
    fun missingDeliveryCannotSupplyAnOfferSessionId() = runTest {
        val service = service { error("Unknown delivery must not contact an issuer") }
        val failure = assertIs<WalletIssuanceOutcome.Failed>(service.resumeDeferred("unknown-delivery"))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, failure.error.code)
        assertTrue(failure.sessionId.isEmpty(), "A delivery ID must never be returned as an offer ID")
    }

    @Test
    fun recentResultsDistinguishLostRepliesFromRejectionAndNeverReplay() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        for (endpoint in listOf(TOKEN_ENDPOINT, CREDENTIAL_ENDPOINT)) {
            val rejection = if (endpoint == TOKEN_ENDPOINT) "invalid_grant" else "credential_request_denied"
            val replies = listOf(
                null to "", HttpStatusCode.ServiceUnavailable to rejection, HttpStatusCode.BadRequest to rejection, HttpStatusCode.BadGateway to rejection,
                HttpStatusCode.BadGateway to "use_dpop_nonce",
                HttpStatusCode.InternalServerError to "server_error",
                if (endpoint == CREDENTIAL_ENDPOINT) HttpStatusCode.BadGateway to "invalid_nonce"
                else HttpStatusCode.Unauthorized to "invalid_client",
            )
            for ((status, code) in replies) {
                val uncertain = status == null || status.value >= 500
                val wallet = Wallet("receipt", staticKey = holder)
                val records = RecordingSessionStore()
                var calls = 0
                val transport = client(retry = true) { request ->
                    when (request.url.toString()) {
                        ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = code == "invalid_nonce"))
                        AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                        NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"proof-nonce"}""")
                        endpoint -> {
                            calls++
                            if (status == null) throw IOException("reply lost")
                            if (status == HttpStatusCode.Unauthorized) return@client respond(
                                """{"error":"invalid_client"}""", status, headersOf(
                                    HttpHeaders.WWWAuthenticate to listOf("DPoP error=\"invalid_client\", error_description=\"use_dpop_nonce\""),
                                    "DPoP-Nonce" to listOf("challenge"),
                                ),
                            )
                            respond("""{"error":"$code"}""", status, headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                "DPoP-Nonce" to listOf("challenge"),
                            ))
                        }
                        TOKEN_ENDPOINT -> jsonResponse(grantedToken("private-token", type = "DPoP"))
                        else -> error("Unexpected request")
                    }
                }
                fun open() = WalletIssuanceSessionService(wallet, httpClient = transport,
                    runtimeState = WalletIssuanceSessionState(wallet.id, records, retainResults = true))
                val service = open()
                val id = service.start(preAuthorizedRequest()).id
                val failure = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(id))
                assertEquals(if (uncertain) WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN else WalletIssuanceErrorCode.ISSUER_RESPONSE,
                    failure.error.code, endpoint)
                val reopened = open()
                val result = reopened.recentResults(id).single()
                assertEquals(if (uncertain) IssuanceReceiptStatus.UNCONFIRMED else IssuanceReceiptStatus.FAILED, result.status)
                assertEquals(if (endpoint == TOKEN_ENDPOINT) IssuanceReceiptStage.TOKEN else IssuanceReceiptStage.CREDENTIAL, result.stage)
                assertTrue(result.storedCredentialIds.isEmpty())
                assertTrue(reopened.recentResults("another").isEmpty())
                assertIs<WalletIssuanceOutcome.Failed>(reopened.continuePreAuthorized(id))
                assertEquals(1, calls, "$endpoint $status $code")
                assertEquals(result, reopened.recentResults(id).single())
                transport.close()
            }
        }
    }

    @Test
    fun deferredPollRequiresAnExplicitRejectionBeforeReleasingItsClaim() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        for ((status, error) in listOf(
            null to "lost", HttpStatusCode.ServiceUnavailable to "invalid_transaction_id", HttpStatusCode.BadGateway to "invalid_transaction_id",
            HttpStatusCode.BadGateway to "use_dpop_nonce", HttpStatusCode.Unauthorized to "invalid_transaction_id",
            HttpStatusCode.Unauthorized to "invalid_token",
        )) {
            val rejected = error == "invalid_token"
            val wallet = Wallet("receipt", staticKey = holder)
            val records = RecordingSessionStore()
            var now = Clock.System.now()
            var polls = 0
            val transport = client(retry = true) { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken(type = "DPoP"))
                    CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                    DEFERRED_ENDPOINT -> {
                        polls++
                        assertNotNull(request.headers["DPoP"])
                        when {
                            status == null -> throw IOException("reply lost")
                            error == "invalid_transaction_id" -> jsonResponse("""{"error":"$error"}""", status)
                            else -> respond("", status, headersOf(
                                HttpHeaders.WWWAuthenticate to listOf("Basic realm=\"login\", DPoP error=\"$error\", error_description=\"use_dpop_nonce\""),
                                "DPoP-Nonce" to listOf("challenge"),
                            ))
                        }
                    }
                    else -> error("Unexpected request")
                }
            }
            fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
                runtimeState = WalletIssuanceSessionState(wallet.id, records, retainResults = true))
            val service = open()
            val id = service.start(preAuthorizedRequest()).id
            val delivery = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(id)).credentials.single().id
            now += 1.seconds
            val failure = assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery))
            val receipt = open().recentResults(id).single { it.deliveryId == delivery }
            if (rejected) {
                assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, failure.error.code)
                assertEquals(IssuanceReceiptStatus.FAILED, receipt.status)
                assertTrue(open().listIssuanceContinuations().isEmpty())
            } else {
                assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN, failure.error.code)
                assertEquals(IssuanceReceiptStatus.UNCONFIRMED, receipt.status)
                assertEquals(WalletIssuanceContinuationStatus.REMOTE_OUTCOME_UNCERTAIN, open().listIssuanceContinuations().single().status)
                val marker = records.list().single { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL }
                for (privateField in listOf("accessToken", "transactionId", "issuerMetadata", "bindings", ISSUER)) {
                    assertFalse(privateField in marker.payload, privateField)
                }
            }
            assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery))
            assertEquals(1, polls)
            transport.close()
        }
    }

    @Test
    fun terminalDenialCannotBeRepolledEvenIfRetirementOrReceiptFails() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        for (fault in listOf("none", "retirement", "receipt", "cancellation")) {
            val wallet = Wallet("receipt", staticKey = holder)
            val records = RecordingSessionStore()
            var now = Clock.System.now()
            var polls = 0
            val store = object : AtomicWalletIssuanceSessionStore by records {
                override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                    if (polls > 0 && replacement == null && fault == "retirement") throw IOException("retirement")
                    return records.compareAndSet(expected, replacement)
                }
                override suspend fun put(record: WalletIssuanceSessionRecord) {
                    if (polls > 0 && record.kind == WalletIssuanceSessionRecordKind.RESULT) {
                        if (fault == "receipt") throw IOException("receipt")
                        if (fault == "cancellation") throw CancellationException("cancelled")
                    }
                    records.put(record)
                }
            }
            val transport = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken(type = "DPoP"))
                    CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                    DEFERRED_ENDPOINT -> {
                        polls++
                        jsonResponse("""{"error":"invalid_transaction_id"}""", HttpStatusCode.BadRequest)
                    }
                    else -> error("Unexpected request")
                }
            }
            fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
                runtimeState = WalletIssuanceSessionState(wallet.id, store, retainResults = true))
            val service = open()
            val id = service.start(preAuthorizedRequest()).id
            val delivery = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(id)).credentials.single().id
            now += 1.seconds
            if (fault == "cancellation") {
                assertFailsWith<CancellationException> { open().resumeDeferred(delivery) }
            } else {
                val failure = assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery))
                assertEquals(if (fault == "none") WalletIssuanceErrorCode.ISSUER_RESPONSE else WalletIssuanceErrorCode.STORAGE, failure.error.code)
                assertTrue(failure.deferredCredentials.isEmpty())
            }
            if (fault == "none") {
                val receipt = open().recentResults(id).single { it.deliveryId == delivery }
                assertEquals(IssuanceReceiptStatus.FAILED, receipt.status)
                assertTrue(receipt.pendingDeliveryIds.isEmpty())
            }
            repeat(2) {
                val reopened = open()
                assertTrue(reopened.listIssuanceContinuations().none { it.status == WalletIssuanceContinuationStatus.AWAITING_ISSUER })
                assertIs<WalletIssuanceOutcome.Failed>(reopened.resumeDeferred(delivery))
            }
            assertEquals(1, polls)
            transport.close()
        }
    }

    @Test
    fun aDismissedPollProofOrFailedCheckpointBeforeDispatchAllowsDeliberateRetry() = runTest {
        val holder = crypto2SigningKey("holder")
        var dismiss = false
        val keys = InMemoryKeyStore()
        keys.addCrypto2Key(object : Crypto2Key by holder {
            override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                if (dismiss) throw KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Dismissed")
                requireNotNull(holder.capabilities.signer).sign(data, algorithm)
            })
        })
        val saved = RecordingCredentialStore()
        val credential = signedTestCredential(JWKKey.generate(KeyType.secp256r1))
        val wallet = Wallet("receipt", keyStores = listOf(keys), credentialStores = listOf(saved))
        val records = RecordingSessionStore()
        var failCheckpoint = false
        val store = object : AtomicWalletIssuanceSessionStore by records {
            override suspend fun put(record: WalletIssuanceSessionRecord) {
                if (failCheckpoint && record.kind == WalletIssuanceSessionRecordKind.RESULT) throw IOException("Unavailable")
                records.put(record)
            }
        }
        var polls = 0
        val proofs = mutableListOf<JsonObject>()
        var now = Clock.System.now()
        val transport = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                TOKEN_ENDPOINT -> jsonResponse(grantedToken(type = "DPoP"))
                CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                DEFERRED_ENDPOINT -> {
                    polls++
                    proofs += jwtPart(assertNotNull(request.headers["DPoP"]), 1)
                    if (polls == 1) {
                        dismiss = true
                        respond("""{"error":"use_dpop_nonce"}""", HttpStatusCode.Unauthorized,
                            headersOf("DPoP-Nonce", "fresh-nonce"))
                    } else {
                        assertEquals("fresh-nonce", proofs.last()["nonce"]?.jsonPrimitive?.content)
                        if (polls == 2) jsonResponse("""{"transaction_id":"pending","interval":2}""", HttpStatusCode.Accepted)
                        else jsonResponse(issuedCredentialBody(credential))
                    }
                }
                else -> error("Unexpected request")
            }
        }
        fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
            runtimeState = WalletIssuanceSessionState(wallet.id, store, retainResults = true))
        val service = open()
        val id = service.start(preAuthorizedRequest().copy(keyId = "holder")).id
        val delivery = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(id)).credentials.single().id
        now += 1.seconds
        suspend fun assertRetryable(expected: WalletIssuanceErrorCode) {
            assertEquals(expected, assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery)).error.code)
            assertEquals(0, polls)
            assertEquals(WalletIssuanceContinuationStatus.AWAITING_ISSUER, open().listIssuanceContinuations().single().status)
            assertTrue(open().recentResults(id).none { it.deliveryId == delivery })
        }
        dismiss = true
        assertRetryable(WalletIssuanceErrorCode.CRYPTO)
        dismiss = false
        failCheckpoint = true
        assertRetryable(WalletIssuanceErrorCode.STORAGE)
        failCheckpoint = false
        val dismissed = assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery))
        assertEquals(WalletIssuanceErrorCode.CRYPTO, dismissed.error.code)
        assertEquals(1, polls)
        assertEquals(IssuanceReceiptStatus.PENDING, open().recentResults(id).single { it.deliveryId == delivery }.status)
        assertEquals(delivery, open().listIssuanceContinuations().single().id)
        dismiss = false
        val pending = assertIs<WalletIssuanceOutcome.Deferred>(open().resumeDeferred(delivery))
        assertEquals(2L, pending.credentials.single().intervalSeconds)
        assertEquals(2, polls)
        now += 2.seconds
        val stored = assertIs<WalletIssuanceOutcome.Stored>(open().resumeDeferred(delivery))
        assertEquals(listOf(saved.credentials.single().id), stored.credentialIds)
        assertTrue(open().listIssuanceContinuations().isEmpty())
        assertIs<WalletIssuanceOutcome.Failed>(open().resumeDeferred(delivery))
        assertEquals(3, polls)
        assertEquals(3, proofs.map { it["jti"] }.distinct().size)
        assertEquals(1, saved.credentials.size)
        transport.close()
    }

    private enum class PollInterruption { NonceWrite, SecondClaim, CancelBeforeDispatch, RejectAgain, LostReply }

    @Test
    fun challengedPollCanOnlyResumeFromAnAcknowledgedRejection() = runTest {
        val holder = crypto2SigningKey("holder")
        val keys = InMemoryKeyStore().apply { addCrypto2Key(holder) }
        val wallet = Wallet("poll", keyStores = listOf(keys), credentialStores = listOf(RecordingCredentialStore()))
        for (fault in PollInterruption.entries) {
            var polls = 0
            var injected = false
            val records = RecordingSessionStore()
            val store = object : AtomicWalletIssuanceSessionStore by records {
                override suspend fun compareAndSet(
                    expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?,
                ): Boolean {
                    if (polls == 1 && expected.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL) {
                        if (fault == PollInterruption.NonceWrite && "challenge-value" in replacement!!.payload) {
                            throw IOException("Nonce checkpoint unavailable")
                        }
                        if (fault == PollInterruption.SecondClaim && !injected && "challenge-value" in expected.payload) {
                            injected = true
                            throw IOException("Claim unavailable")
                        }
                    }
                    return records.compareAndSet(expected, replacement)
                }

                override suspend fun put(record: WalletIssuanceSessionRecord) {
                    if (polls == 1 && fault == PollInterruption.CancelBeforeDispatch &&
                        record.kind == WalletIssuanceSessionRecordKind.RESULT && "UNCONFIRMED" in record.payload) {
                        throw CancellationException("Second dispatch interrupted")
                    }
                    records.put(record)
                }
            }
            var now = Clock.System.now()
            val transport = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false, dpop = true))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken(type = "DPoP"))
                    CREDENTIAL_ENDPOINT -> jsonResponse("""{"transaction_id":"pending","interval":1}""", HttpStatusCode.Accepted)
                    DEFERRED_ENDPOINT -> {
                        polls++
                        if (polls > 1) {
                            val payload = jwtPart(assertNotNull(request.headers["DPoP"]), 1)
                            assertEquals("challenge-value", payload["nonce"]?.jsonPrimitive?.content)
                            if (fault == PollInterruption.LostReply) throw IOException("Lost after dispatch")
                        }
                        respond("""{"error":"use_dpop_nonce"}""", HttpStatusCode.Unauthorized,
                            headersOf("DPoP-Nonce", if (polls == 1) "challenge-value" else "another"))
                    }
                    else -> error("Unexpected request")
                }
            }
            transport.use {
                fun open() = WalletIssuanceSessionService(wallet, httpClient = transport, now = { now },
                    runtimeState = WalletIssuanceSessionState(wallet.id, store, retainResults = true))
                val service = open()
                val offer = service.start(preAuthorizedRequest().copy(keyId = "holder")).id
                val id = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(offer)).credentials.single().id
                now += 1.seconds
                if (fault == PollInterruption.CancelBeforeDispatch) {
                    assertFailsWith<CancellationException> { service.resumeDeferred(id) }
                } else {
                    val failed = assertIs<WalletIssuanceOutcome.Failed>(service.resumeDeferred(id))
                    val expected = when (fault) {
                        PollInterruption.RejectAgain -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                        PollInterruption.LostReply -> WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN
                        else -> WalletIssuanceErrorCode.STORAGE
                    }
                    assertEquals(expected, failed.error.code, fault.name)
                }
                val replayBlocked = fault == PollInterruption.NonceWrite || fault == PollInterruption.LostReply
                val reopened = open()
                val delivery = reopened.listIssuanceContinuations().single()
                assertEquals(id, delivery.id)
                if (replayBlocked) {
                    assertEquals(WalletIssuanceContinuationStatus.REMOTE_OUTCOME_UNCERTAIN, delivery.status)
                    assertIs<WalletIssuanceOutcome.Failed>(reopened.resumeDeferred(id))
                } else {
                    assertEquals(WalletIssuanceContinuationStatus.AWAITING_ISSUER, delivery.status)
                }
                if (fault == PollInterruption.NonceWrite) {
                    assertEquals(false, service.listIssuanceContinuations().single().retention?.persisted)
                }
                assertEquals(if (fault == PollInterruption.LostReply || fault == PollInterruption.RejectAgain) 2 else 1, polls, fault.name)
            }
        }
    }

    @Test
    fun interruptedLocalCommitAndLaterCollectionKeepSeparateMinimalResultsUntilExpiry() = runTest {
        val holder = JWKKey.generate(KeyType.secp256r1)
        val credential = signedTestCredential(holder)
        for (deferred in listOf(false, true)) {
            val records = RecordingSessionStore()
            val store = RecordingCredentialStore()
            val wallet = Wallet("receipt", staticKey = holder, credentialStores = listOf(store))
            var now = Clock.System.now()
            var requests = 0
            val transport = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken("private-token"))
                    CREDENTIAL_ENDPOINT -> {
                        requests++
                        if (deferred) jsonResponse("""{"transaction_id":"private-transaction","interval":1}""", HttpStatusCode.Accepted)
                        else jsonResponse(issuedCredentialBody(credential))
                    }
                    DEFERRED_ENDPOINT -> { requests++; jsonResponse(issuedCredentialBody(credential)) }
                    else -> error("Unexpected request")
                }
            }
            val committed = CompletableDeferred<Unit>()
            fun open(interrupt: Boolean = false) = WalletIssuanceSessionService(wallet, httpClient = transport,
                now = { now }, runtimeState = WalletIssuanceSessionState(wallet.id, records, retainResults = true),
                onEvent = { event ->
                    if (interrupt && event == WalletSessionEvent.issuance_credential_stored) {
                        committed.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                })
            val service = open(interrupt = !deferred)
            val id = service.start(preAuthorizedRequest()).id
            val result = if (deferred) {
                val pending = assertIs<WalletIssuanceOutcome.Deferred>(service.continuePreAuthorized(id))
                val delivery = pending.credentials.single().id
                assertEquals(listOf(delivery), open().recentResults(id).single().pendingDeliveryIds)
                now += 1.seconds
                assertIs<WalletIssuanceOutcome.Stored>(open().resumeDeferred(delivery))
                open().recentResults(id).single { it.deliveryId == delivery }.also {
                    assertEquals(IssuanceReceiptStatus.STORED, it.status)
                    assertTrue(it.pendingDeliveryIds.isEmpty())
                }
            } else {
                val call = async { service.continuePreAuthorized(id) }
                committed.await()
                call.cancel()
                assertFailsWith<CancellationException> { call.await() }
                open().recentResults(id).single().also {
                    assertEquals(IssuanceReceiptStatus.UNCONFIRMED, it.status)
                    assertEquals(open().listIssuanceContinuations().single().id, it.pendingDeliveryIds.single())
                }
            }
            assertEquals(IssuanceReceiptStage.STORAGE, result.stage)
            assertEquals(listOf(store.credentials.single().id), result.storedCredentialIds)
            val payloads = records.list().filter { it.kind == WalletIssuanceSessionRecordKind.RESULT }
            assertTrue(payloads.all { "private-" !in it.payload && credential !in it.payload })
            now += 86399.seconds
            assertEquals(result, open().recentResults(id).single())
            now += 1.seconds
            assertTrue(open().recentResults(id).isEmpty())
            assertTrue(records.list().none { it.kind == WalletIssuanceSessionRecordKind.RESULT })
            assertEquals(if (deferred) 2 else 1, requests)
            transport.close()
        }
    }

    @Test
    fun lostTokenResponseAndRejectedSingleUseGrantEndOfferAcceptance() = runTest {
        for (expectedCode in listOf(WalletIssuanceErrorCode.NETWORK, WalletIssuanceErrorCode.ISSUER_RESPONSE)) {
            var tokenCalls = 0
            val service = service { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    TOKEN_ENDPOINT -> {
                        tokenCalls++
                        if (expectedCode == WalletIssuanceErrorCode.NETWORK) throw IOException("Token response lost")
                        jsonResponse("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest)
                    }
                    else -> error("Unexpected request to ${request.url}")
                }
            }
            val session = service.start(preAuthorizedRequest())
            val first = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
            assertEquals(expectedCode, first.error.code)
            assertFalse(first.error.canRetryOffer)

            val second = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
            assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, second.error.code)
            assertFalse(second.error.canRetryOffer)
            assertEquals(1, tokenCalls)
        }
    }

    @Test
    fun lostTokenResponseStillClosesTheOfferIfTheProcessingRecordCannotBeDeleted() = runTest {
        val records = RecordingSessionStore()
        val store = object : AtomicWalletIssuanceSessionStore by records {
            override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                if (expected.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION && replacement == null) {
                    throw IOException("The store cannot delete the processing record")
                }
                return records.compareAndSet(expected, replacement)
            }
        }
        var tokenCalls = 0
        val service = service(sessionStore = store) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    tokenCalls++
                    throw IOException("Token response lost")
                }
                else -> error("Unexpected request to ${request.url}")
            }
        }
        val session = service.start(preAuthorizedRequest())
        val lost = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.NETWORK, lost.error.code)
        assertFalse(lost.error.canRetryOffer)

        val pending = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN, pending.error.code)
        assertFalse(pending.error.canRetryOffer)
        assertEquals(1, tokenCalls)
    }

    @Test
    fun storageFailurePermitsAnotherAcceptOnlyBeforeTheOfferIsClaimed() = runTest {
        val records = RecordingSessionStore()
        var failRead = false
        val store = object : AtomicWalletIssuanceSessionStore by records {
            override suspend fun get(id: String): WalletIssuanceSessionRecord? {
                if (failRead) throw IOException("Store unavailable")
                return records.get(id)
            }

            override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                if (replacement != null && Json.parseToJsonElement(replacement.payload).jsonObject["state"]?.jsonPrimitive?.content == "AWAITING_ACCEPTANCE") {
                    throw IOException("Could not restore the offer")
                }
                return records.compareAndSet(expected, replacement)
            }
        }
        val service = service(sessionStore = store) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                else -> error("Unexpected request to ${request.url}")
            }
        }
        val session = service.start(preAuthorizedRequest())
        failRead = true
        val unread = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.STORAGE, unread.error.code)
        assertTrue(unread.error.canRetryOffer)

        failRead = false
        val unrestored = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(
            session.id, transactionCode = null,
            prepareCredentials = { _, _ -> throw IllegalArgumentException("Invalid selection") },
            onCredentialsAccepted = {},
        ))
        assertEquals(WalletIssuanceErrorCode.STORAGE, unrestored.error.code)
        assertFalse(unrestored.error.canRetryOffer)
        val next = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, next.error.code)
    }

    @Test
    fun rejectedTransactionCodeDoesNotConsumeTheSession() = runTest {
        var tokenCalls = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                TOKEN_ENDPOINT -> {
                    tokenCalls += 1
                    if (request.bodyText().contains("tx_code=wrong")) {
                        jsonResponse("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest)
                    } else {
                        assertTrue(request.bodyText().contains("tx_code=correct"))
                        jsonResponse(grantedToken())
                    }
                }
                CREDENTIAL_ENDPOINT -> jsonResponse(
                    """{"transaction_id":"transaction-1","interval":5}""",
                    HttpStatusCode.Accepted,
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val request = WalletIssuanceSessionRequest(
            offerJson = buildJsonObject {
                put("credential_issuer", ISSUER)
                put("credential_configuration_ids", Json.parseToJsonElement("""["test-credential"]"""))
                put(
                    "grants",
                    Json.parseToJsonElement(
                        """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"pre-code","tx_code":{"input_mode":"text","length":7}}}"""
                    ),
                )
            },
            clientId = "wallet-client",
            redirectUri = Url(REDIRECT_URI),
        )

        val session = service.start(request)
        val missing = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(session.id))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, missing.error.code)
        assertTrue(missing.error.canRetryOffer)
        assertEquals(0, tokenCalls)
        val rejected = assertIs<WalletIssuanceOutcome.Failed>(
            service.continuePreAuthorized(session.id, "wrong")
        )
        assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, rejected.error.code)
        assertTrue(rejected.error.canRetryOffer)
        assertIs<WalletIssuanceOutcome.Deferred>(
            service.continuePreAuthorized(session.id, "correct")
        )
        assertEquals(2, tokenCalls)
    }

    @Test
    fun advertisedParIsUsedForAuthorizationRequest() = runTest {
        var parCalls = 0
        val service = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    """
                    {
                      "issuer":"$ISSUER",
                      "authorization_endpoint":"$AUTHORIZATION_ENDPOINT",
                      "token_endpoint":"$TOKEN_ENDPOINT",
                      "pushed_authorization_request_endpoint":"$PAR_ENDPOINT",
                      "require_pushed_authorization_requests":true,
                      "authorization_details_types_supported":["openid_credential"],"response_types_supported":["code"],
                      "grant_types_supported":["authorization_code"],
                      "dpop_signing_alg_values_supported":["ES256"]
                    }
                    """.trimIndent()
                )
                PAR_ENDPOINT -> {
                    parCalls += 1
                    assertTrue(request.bodyText().contains("code_challenge="))
                    assertTrue(request.bodyText().contains("dpop_jkt="))
                    jsonResponse("""{"request_uri":"urn:example:par:1","expires_in":60}""", HttpStatusCode.Created)
                }
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val session = service.start(authRequest())
        assertEquals(0, parCalls)
        val authorization = service.beginAuthorization(session.id)

        assertEquals(1, parCalls)
        assertTrue(authorization.pushedAuthorizationRequestUsed)
        assertEquals("urn:example:par:1", Url(authorization.url).parameters["request_uri"])
        assertNotNull(authorization.requestUriExpiresAtEpochMilliseconds)
    }

    @Test
    fun defaultPolicyPreservesRetryBehavior() = runTest {
        val responses = ArrayDeque(
            listOf(
                HttpStatusCode.TooManyRequests,
                HttpStatusCode.Created,
                HttpStatusCode.ServiceUnavailable,
                HttpStatusCode.Created,
            )
        )
        var parCalls = 0

        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA ->
                    jsonResponse(issuerMetadata(proofRequired = true, bindingMethods = listOf("did:jwk")))

                AS_METADATA ->
                    jsonResponse(
                        """
                        {
                          "issuer":"$ISSUER",
                          "authorization_endpoint":"$AUTHORIZATION_ENDPOINT",
                          "token_endpoint":"$TOKEN_ENDPOINT",
                          "pushed_authorization_request_endpoint":"$PAR_ENDPOINT",
                          "authorization_details_types_supported":["openid_credential"],"response_types_supported":["code"]
                        }
                        """.trimIndent()
                    )

                PAR_ENDPOINT -> {
                    parCalls += 1
                    when (val status = responses.removeFirst()) {
                        HttpStatusCode.Created ->
                            jsonResponse(
                                """{"request_uri":"urn:example:par:retry","expires_in":60}""",
                                status,
                            )

                        else ->
                            jsonResponse("""{"error":"temporarily_unavailable"}""", status)
                    }
                }

                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        val key = JWKKey.generate(KeyType.secp256r1)
        val did = "did:jwk:holder"
        val verificationMethod = "$did#0"
        val dids = InMemoryDidStore().also { it.addDid(WalletDidEntry(did, didDocument(did, verificationMethod, key))) }
        val records = RecordingSessionStore()
        fun open() = WalletIssuanceSessionService(
            wallet = Wallet("test", staticKey = key, didStore = dids),
            sessionStore = records,
            httpClient = http,
        )
        val service = open()
        val session = service.start(authRequest())
        assertFailsWith<RetryablePushedAuthorizationRequestException> { service.beginAuthorization(session.id) }
        assertEquals(WalletIssuanceReviewState.EDITABLE, service.reviewState(session.id))

        var restored: List<CredentialHolderBinding>? = null
        val authorization = open().beginAuthorization(session.id, { _, previous ->
            restored = previous?.single()?.holderBindings
            previous
        }, onCredentialsAccepted = {})

        assertEquals(listOf(CredentialHolderBinding(key.getKeyId(), verificationMethod)), restored)
        assertTrue(authorization.pushedAuthorizationRequestUsed)
        assertEquals(2, parCalls)

        // An incompatible replacement remains terminal under the default policy.
        val next = service.start(authRequest())
        assertFailsWith<RetryablePushedAuthorizationRequestException> { service.beginAuthorization(next.id) }
        val invalid = WalletCredentialSelection("test-credential", holderBindings = listOf(CredentialHolderBinding(did = "did:key:wrong-method")))
        assertFailsWith<IllegalArgumentException> { open().beginAuthorization(next.id, listOf(invalid)) }
        assertFailsWith<IllegalStateException> { open().beginAuthorization(next.id) }
        assertEquals(3, parCalls)

        val preAuthorized = service.start(preAuthorizedRequest())
        val outcome = assertIs<WalletIssuanceOutcome.Failed>(
            service.continuePreAuthorized(preAuthorized.id, credentials = listOf(invalid))
        )
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, outcome.error.code)
        assertEquals("The issuance continuation input is incomplete or invalid.", outcome.error.message)
    }

    @Test
    fun parRequiresCreatedResponseAndPositiveExpiry() = runTest {
        var parBody = """{"request_uri":"urn:example:par:invalid-status","expires_in":60}"""
        var parStatus = HttpStatusCode.OK
        val service = service(holderDidPolicy = HolderDidPolicy.OptIn()) { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                AS_METADATA -> jsonResponse(
                    """{"issuer":"$ISSUER","authorization_endpoint":"$AUTHORIZATION_ENDPOINT","token_endpoint":"$TOKEN_ENDPOINT","pushed_authorization_request_endpoint":"$PAR_ENDPOINT","authorization_details_types_supported":["openid_credential"],"response_types_supported":["code"]}"""
                )
                PAR_ENDPOINT -> jsonResponse(parBody, parStatus)
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        val session = service.start(authRequest())
        assertFailsWith<Exception> { service.beginAuthorization(session.id) }
        assertEquals(WalletIssuanceReviewState.UNAVAILABLE, service.reviewState(session.id))
        assertFailsWith<IllegalStateException> { service.beginAuthorization(session.id) }

        parBody = """{"request_uri":"urn:example:par:invalid-expiry","expires_in":0}"""
        parStatus = HttpStatusCode.Created
        val second = service.start(authRequest())
        assertFailsWith<Exception> { service.beginAuthorization(second.id) }
        assertFailsWith<IllegalStateException> { service.beginAuthorization(second.id) }

        parBody = """{"request_uri":"""
        val third = service.start(authRequest())
        assertFailsWith<Exception> { service.beginAuthorization(third.id) }
        assertFailsWith<IllegalStateException> { service.beginAuthorization(third.id) }
    }

    @Test
    fun authorizationPersistenceFailureAfterCallbackTransitionRollsBackSession() = runTest {
        val records = FailingAuthorizationStateStore()
        val service = WalletIssuanceSessionService(
            wallet = Wallet("authorization-rollback", staticKey = JWKKey.generate(KeyType.secp256r1)),
            sessionStore = records,
            httpClient = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata())
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
        )

        val session = service.start(authRequest())
        assertFailsWith<AuthorizationStatePersistenceFailure> {
            service.beginAuthorization(session.id)
        }

        assertTrue(records.records.values.single().payload.contains("\"state\":\"AWAITING_ACCEPTANCE\""))
        assertNotNull(service.beginAuthorization(session.id))
    }

    @Test
    fun expiredReviewSessionIsRemovedBeforeAcceptance() = runTest {
        var current = Clock.System.now()
        val records = RecordingSessionStore()
        val service = WalletIssuanceSessionService(
            wallet = Wallet("expiry", staticKey = JWKKey.generate(KeyType.secp256r1)),
            sessionStore = records,
            httpClient = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            sessionPolicy = WalletIssuanceSessionPolicy(reviewTtl = 1.seconds, authorizationCallbackTtl = 1.seconds),
            now = { current },
        )
        val session = service.start(preAuthorizedRequest())
        current += 2.seconds

        val outcome = service.continuePreAuthorized(session.id)
        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code,
        )
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun expiredAuthorizationCallbackIsRejectedBeforeTokenExchange() = runTest {
        var current = Clock.System.now()
        var tokenCalls = 0
        val records = RecordingSessionStore()
        val service = WalletIssuanceSessionService(
            wallet = Wallet("callback-expiry", staticKey = JWKKey.generate(KeyType.secp256r1)),
            sessionStore = records,
            httpClient = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = false))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata())
                    TOKEN_ENDPOINT -> {
                        tokenCalls += 1
                        jsonResponse(grantedToken())
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            },
            sessionPolicy = WalletIssuanceSessionPolicy(
                reviewTtl = 1.seconds,
                authorizationCallbackTtl = 1.seconds,
            ),
            now = { current },
        )

        val session = service.start(authRequest())
        val authorization = service.beginAuthorization(session.id)
        current += 2.seconds

        val outcome = service.continueAuthorization(
            WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "expired-code")),
        )

        assertEquals(
            WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code,
        )
        assertEquals(0, tokenCalls)
        assertTrue(records.records.isEmpty())
    }

    @Test
    fun rejectsMismatchedIssuerMetadata() = runTest {
        val mismatched = service { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(
                    issuerMetadata(proofRequired = false).replace(
                        "\"credential_issuer\":\"$ISSUER\"",
                        "\"credential_issuer\":\"https://other-issuer.example\"",
                    )
                )
                else -> respondError(HttpStatusCode.NotFound)
            }
        }
        assertFailsWith<IllegalArgumentException> { mismatched.start(preAuthorizedRequest()) }
    }

    private suspend fun service(
        attestationAssembler: ClientAttestationAssembler? = null,
        sessionStore: WalletIssuanceSessionStore? = null,
        holderDidPolicy: HolderDidPolicy = HolderDidPolicy.WalletDefault,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): WalletIssuanceSessionService {
        val key = JWKKey.generate(KeyType.secp256r1)
        return WalletIssuanceSessionService(
            wallet = Wallet("test", staticKey = key, holderDidPolicy = holderDidPolicy),
            attestationAssembler = attestationAssembler,
            onEvent = onEvent,
            sessionStore = sessionStore,
            httpClient = client(handler = handler),
        )
    }

    private fun client(
        retry: Boolean = false,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ) = HttpClient(MockEngine) {
        engine { addHandler(handler) }
        if (retry) {
            expectSuccess = true
            install(io.ktor.client.plugins.HttpRequestRetry) { retryOnExceptionOrServerErrors(maxRetries = 2) }
            install(io.ktor.client.plugins.HttpRedirect) { checkHttpMethod = false }
        }
        install(ContentNegotiation) { json(json) }
    }

    private fun MockRequestHandleScope.jsonResponse(
        content: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) = respond(
        content = content,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    @Test fun reopeningAnOlderSigningRecordCannotInventAnUnidentifiedCredential() = runTest {
        val attempt = dismissSigning()
        val record = attempt.records.records.values.single { it.sessionId == attempt.id }
        val session = json.decodeFromString<PersistedActiveSession>(record.payload)
        val proof = requireNotNull(session.pendingProof)
        // Before grant validation these sessions could contain a bare token and an unqualified target.
        val legacy = PendingIssuanceProof(proof.token.copy(authorization_details = null), proof.anonymous,
            proof.expiresAt, proof.target.copy(credentialIdentifier = null), proof.storedIds, proof.deferredIds)
        attempt.records.put(record.copy(payload = json.encodeToString(session.copy(pendingProof = legacy))))
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(1, attempt.exchanges)
        assertEquals(1, attempt.prompts)
        assertEquals(0, attempt.requests)
    }

    @Test fun reopenedScopeGrantCannotSignADatasetExcludedByTheReturnedScope() = runTest {
        val attempt = dismissSigning()
        val record = attempt.records.records.values.single { it.sessionId == attempt.id }
        val session = json.decodeFromString<PersistedActiveSession>(record.payload)
        val proof = requireNotNull(session.pendingProof)
        val saved = session.restoreOffer(json)
        val issuer = saved.issuerMetadata.metadata
        val scoped = issuer.copy(credentialConfigurationsSupported = issuer.credentialConfigurationsSupported.mapValues {
            it.value.copy(scope = it.key)
        })
        // A pre-upgrade checkpoint can still list a dataset after its scope was removed.
        val legacy = session.copy(
            issuerMetadata = json.encodeToString<ResolvedCredentialIssuerMetadata>(ResolvedCredentialIssuerMetadata.Unsigned(scoped)),
            authorizationServerMetadata = json.encodeToString(saved.authorizationServerMetadata.copy(authorizationDetailsTypesSupported = null)),
            pendingProof = PendingIssuanceProof(proof.token.copy(scope = "openid"), proof.anonymous,
                proof.expiresAt, proof.target, proof.storedIds, proof.deferredIds),
        )
        attempt.records.put(record.copy(payload = json.encodeToString(legacy)))
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(1, attempt.exchanges)
        assertEquals(1, attempt.prompts)
        assertEquals(0, attempt.requests)
    }

    @Test fun resumedSigningKeepsTheAcceptedDidAfterAutomaticSelectionIsDisabled() = runTest {
        val attempt = dismissSigning(automaticDid = true)
        assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(1, attempt.requests)
    }

    @Test fun approvingSigningResumesOnlyTheRemainingAcceptedTarget() = runTest {
        val keys = InMemoryKeyStore()
        val attempt = dismissSigning(targets = listOf("first", "second"), keys = keys, firstHolderKeyId = "completed", retainResults = true)
        val stopped = attempt.open().recentResults(attempt.id).single()
        assertEquals(IssuanceReceiptStage.CREDENTIAL, stopped.stage)
        assertEquals(IssuanceReceiptStatus.PENDING, stopped.status)
        assertTrue(keys.removeKey("completed"))
        val original = attempt.failure.storedCredentialIds.single()
        assertTrue(attempt.failure.signingApprovalRequired)
        assertFalse(attempt.failure.error.canRetryOffer)
        val replay = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().continuePreAuthorized(attempt.id))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, replay.error.code)
        assertEquals(1, attempt.requests)
        val remaining = requireNotNull(attempt.open().pendingSigning(attempt.id)).remaining.single()
        assertEquals("second", remaining.target.credentialConfigurationId)
        assertEquals(1, remaining.copies)
        val receipt = assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(original, receipt.credentialIds.first())
        assertEquals("first", attempt.failure.storedTargets.getValue(original).credentialConfigurationId)
        assertEquals(listOf("first", "second"), receipt.credentialIds.map { receipt.storedTargets.getValue(it).credentialConfigurationId })
        assertEquals(2, receipt.credentialIds.distinct().size)
        assertEquals(receipt.credentialIds, attempt.credentials.credentials.map { it.id })
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(2, attempt.requests)
    }

    @Test fun aReadFailureBeforeClaimingApprovalLeavesSigningAvailableBySessionId() = runTest {
        val attempt = dismissSigning()
        val recordsBeforeRetry = attempt.records.records.toMap()
        // A reopened service reads the record and then confirms it still owns the same snapshot.
        for (readsBeforeFailure in 0..1) {
            attempt.records.readsBeforeFailure = readsBeforeFailure
            val blocked = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
            assertEquals(WalletIssuanceErrorCode.STORAGE, blocked.error.code)
            assertTrue(blocked.signingApprovalRequired)
            assertFalse(blocked.error.canRetryOffer)
            assertNull(blocked.failure)
            assertEquals(recordsBeforeRetry, attempt.records.records)
            assertEquals(0, attempt.requests)
        }
        val stored = assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(stored.credentialIds.single(), attempt.credentials.credentials.single().id)
        assertEquals(1, attempt.requests)
    }

    @Test fun onlyOneWalletCanApproveSigningAfterBrowserAuthorization() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attempt = dismissSigning(browser = true) { started.complete(Unit); release.await() }
        val wallet = attempt.open()
        val owner = async { wallet.retrySigning(attempt.id) }
        started.await()
        try {
            assertTrue(attempt.records.records.values.none { "retained" in it.payload })
            attempt.advance(601)
            val duplicate = assertIs<WalletIssuanceOutcome.Failed>(wallet.retrySigning(attempt.id))
            assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, duplicate.error.code)
            val competing = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
            assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN, competing.error.code)
        } finally {
            release.complete(Unit)
        }
        assertIs<WalletIssuanceOutcome.Stored>(owner.await())
        assertEquals(1, attempt.requests)
    }

    @Test fun losingTheCredentialResponseAfterApprovalDoesNotReplayTheRequest() = runTest {
        val attempt = dismissSigning { throw IOException("Credential response lost") }
        val failed = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(CredentialIssuanceStage.REQUEST, failed.failure?.stage)
        assertFalse(failed.signingApprovalRequired)
        assertFalse(failed.error.canRetryOffer)
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(1, attempt.requests)
        assertEquals(1, attempt.exchanges)
        assertTrue(attempt.credentials.credentials.isEmpty())
    }

    @Test fun decliningTwiceOrAfterTheReviewDeadlinePreservesEarlierDeferredDelivery() = runTest {
        for (late in listOf(false, true)) {
            val attempt = dismissSigning(listOf("first", "second"), first = FirstResponse.Defer)
            val handle = attempt.failure.deferredCredentials.single().id
            if (late) attempt.advance(601)
            repeat(2) { assertIs<WalletIssuanceOutcome.Cancelled>(attempt.open().declineSigning(attempt.id)) }
            assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
            assertEquals(listOf(handle), attempt.open().listDeferredCredentials().map { it.id })
            assertEquals(1, attempt.requests)
        }
    }

    @Test fun exchangingTheTokenJustBeforeTheDeadlineDoesNotExtendSigning() = runTest {
        for (browser in listOf(false, true)) {
            val attempt = dismissSigning(browser = browser, secondsBeforeExchange = 599)
            assertNotNull(attempt.open().pendingSigning(attempt.id))
            attempt.advance(1)
            assertNull(attempt.open().pendingSigning(attempt.id))
            val expired = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
            assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, expired.error.code)
            assertFalse(expired.signingApprovalRequired)
            assertEquals(1, attempt.exchanges)
            assertEquals(0, attempt.requests)
        }
    }

    @Test fun issuerTokenExpiryEndsSigningEvenWhileTheReviewWouldStillBeValid() = runTest {
        val attempt = dismissSigning(tokenSeconds = 30)
        attempt.advance(31)
        val failure = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION, failure.error.code)
        assertEquals(0, attempt.requests)
    }

    @Test fun staleOfferCancellationCannotRemoveSigningOrItsEarlierDelivery() = runTest {
        val attempt = dismissSigning(listOf("first", "second"), first = FirstResponse.Defer)
        val id = attempt.failure.deferredCredentials.single().id
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().cancelOffer(attempt.id))
        assertNotNull(attempt.open().pendingSigning(attempt.id))
        assertEquals(listOf(id), attempt.open().listIssuanceContinuations().map { it.id })

        repeat(2) { attempt.open().discardDeferred(id) }
        assertTrue(attempt.open().listIssuanceContinuations().isEmpty())
        val remaining = assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(1, remaining.credentialIds.size)
        assertEquals(0, attempt.polls)
    }

    @Test fun aDeliveryCollectedWhileAwaitingApprovalIsAbsentFromTheRetryReceipt() = runTest {
        val attempt = dismissSigning(listOf("first", "second"), first = FirstResponse.Defer, retainResults = true)
        attempt.advance(11)
        val id = attempt.failure.deferredCredentials.single().id
        val delivered = assertIs<WalletIssuanceOutcome.Stored>(
            attempt.open().resumeDeferred(id, beforeCredentialsStored = {
                assertFailsWith<IllegalStateException> { attempt.open().discardDeferred(id) }
            }))
        val approved = assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(attempt.credentials.credentials.map { it.id }, delivered.credentialIds + approved.credentialIds)
        val results = attempt.open().recentResults(attempt.id)
        val grant = results.single { it.deliveryId == null }
        assertEquals(approved.credentialIds, grant.storedCredentialIds)
        assertTrue(grant.pendingDeliveryIds.isEmpty())
        assertEquals(delivered.credentialIds, results.single { it.deliveryId == id }.storedCredentialIds)
        assertEquals(2, attempt.requests)
        assertEquals(1, attempt.polls)
    }

    @Test fun aDeferredReceiptReadFailureDoesNotDiscardDismissedSigning() = runTest {
        val attempt = dismissSigning(listOf("first", "second"), first = FirstResponse.Defer, dismissals = 2, retainResults = true)
        val handle = attempt.failure.deferredCredentials.single().id
        attempt.records.failNextReadOf = attempt.records.records.values.single {
            it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL
        }.id

        val dismissed = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertNull(attempt.records.failNextReadOf)
        assertEquals(WalletIssuanceErrorCode.CRYPTO, dismissed.error.code)
        assertTrue(dismissed.signingApprovalRequired)
        assertFalse(dismissed.error.canRetryOffer)
        assertEquals("second", dismissed.failure?.target?.credentialConfigurationId)
        assertEquals(listOf(handle), dismissed.deferredCredentials.map { it.id })
        assertEquals(listOf(handle), attempt.open().recentResults(attempt.id).single().pendingDeliveryIds)
        assertEquals(1, attempt.requests)

        val receipt = assertIs<WalletIssuanceOutcome.Deferred>(attempt.open().retrySigning(attempt.id))
        assertEquals(listOf(handle), receipt.credentials.map { it.id })
        assertEquals(listOf(handle), attempt.open().recentResults(attempt.id).single().pendingDeliveryIds)
        assertEquals(attempt.credentials.credentials.single().id, receipt.storedCredentialIds.single())
        assertEquals(2, attempt.requests)
    }

    @Test fun anUnreadableEarlierDeliveryIsReportedAfterTheRemainingCredentialIsStored() = runTest {
        val attempt = dismissSigning(listOf("first", "second"), first = FirstResponse.Defer)
        val handle = attempt.failure.deferredCredentials.single().id
        attempt.records.failNextReadOf = attempt.records.records.values.single {
            it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL
        }.id

        val receipt = assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        assertEquals(WalletIssuanceErrorCode.STORAGE, receipt.error.code)
        assertFalse(receipt.signingApprovalRequired)
        assertFalse(receipt.error.canRetryOffer)
        assertEquals(attempt.credentials.credentials.single().id, receipt.storedCredentialIds.single())
        assertEquals(WalletIssuanceContinuation(handle), receipt.deferredCredentials.single())
        assertEquals(listOf(handle), attempt.open().listIssuanceContinuations().map { it.id })
        assertIs<WalletIssuanceOutcome.Failed>(attempt.open().retrySigning(attempt.id))
        attempt.advance(11)
        val collected = assertIs<WalletIssuanceOutcome.Stored>(attempt.open().resumeDeferred(handle))
        assertEquals(receipt.storedCredentialIds + collected.credentialIds, attempt.credentials.credentials.map { it.id })
        assertEquals(1, attempt.exchanges)
        assertEquals(2, attempt.requests)
        assertEquals(1, attempt.polls)
    }

    @Test fun aRejectedNonceEndsTheAttemptBeforeRefreshAndCannotLoop() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        for (offline in listOf(true, false)) {
            val wallet = Wallet("nonce", staticKey = key)
            val records = RecordingSessionStore()
            val proofs = mutableListOf<String>()
            var nonces = 0
            val http = client { request ->
                when (request.url.toString()) {
                    ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true))
                    AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = false))
                    TOKEN_ENDPOINT -> jsonResponse(grantedToken())
                    NONCE_ENDPOINT -> {
                        if (++nonces == 2 && offline) throw IOException("offline")
                        jsonResponse("""{"c_nonce":"nonce-$nonces"}""")
                    }
                    CREDENTIAL_ENDPOINT -> {
                        proofs += request.proofJwt()
                        jsonResponse("""{"error":"invalid_nonce"}""", HttpStatusCode.BadRequest)
                    }
                    else -> error("Unexpected request")
                }
            }
            fun open() = WalletIssuanceSessionService(wallet, httpClient = http,
                runtimeState = WalletIssuanceSessionState(wallet.id, records, retainResults = true))
            val service = open()
            val id = service.start(preAuthorizedRequest()).id
            val failed = assertIs<WalletIssuanceOutcome.Failed>(service.continuePreAuthorized(id))
            assertEquals(if (offline) WalletIssuanceErrorCode.NETWORK else WalletIssuanceErrorCode.ISSUER_RESPONSE, failed.error.code)
            assertEquals(IssuanceReceiptStatus.FAILED, open().recentResults(id).single().status)
            assertEquals(2, nonces)
            assertEquals(if (offline) 1 else 2, proofs.size)
            assertEquals(proofs.size, proofs.distinct().size)
            http.close()
        }
    }

    @Test fun aDismissedFreshProofAfterAnExplicitNonceRejectionCanBeApproved() = runTest {
        val attempt = dismissSigning(first = FirstResponse.RejectNonce)
        assertEquals(2, attempt.nonces)
        assertEquals(1, attempt.requests)
        assertIs<WalletIssuanceOutcome.Stored>(attempt.open().retrySigning(attempt.id))
        assertEquals(2, attempt.requests)
    }

    @Test fun aMissingHolderKeyOnlyAffectsItsOwnSigningSession() = runTest {
        val keys = InMemoryKeyStore()
        val records = RecordingSessionStore()
        val removed = dismissSigning(keys = keys, records = records, keyId = "removed")
        val valid = dismissSigning(keys = keys, records = records, keyId = "valid")
        assertTrue(keys.removeKey("removed"))
        val unavailable = assertIs<WalletIssuanceOutcome.Failed>(valid.open().retrySigning(removed.id))
        assertEquals(WalletIssuanceErrorCode.CRYPTO, unavailable.error.code)
        assertFalse(unavailable.signingApprovalRequired)
        assertIs<WalletIssuanceOutcome.Cancelled>(valid.open().declineSigning(removed.id))
        assertIs<WalletIssuanceOutcome.Stored>(valid.open().retrySigning(valid.id))
        assertEquals(1, valid.requests)
    }

    private enum class FirstResponse { Store, Defer, RejectNonce }

    private class SigningAttempt(val records: RecordingSessionStore) {
        val credentials = RecordingCredentialStore()
        var now = Clock.System.now()
        var exchanges = 0
        var prompts = 0
        var requests = 0
        var polls = 0
        var nonces = 0
        lateinit var open: () -> WalletIssuanceSessionService
        lateinit var failure: WalletIssuanceOutcome.Failed
        val id get() = failure.sessionId
        fun advance(seconds: Long) { now += seconds.seconds }
    }

    private suspend fun dismissSigning(
        targets: List<String> = listOf("test-credential"),
        first: FirstResponse = FirstResponse.Store,
        browser: Boolean = false,
        tokenSeconds: Int = 1200,
        secondsBeforeExchange: Long = 0,
        keys: InMemoryKeyStore = InMemoryKeyStore(),
        records: RecordingSessionStore = RecordingSessionStore(),
        keyId: String = "holder",
        automaticDid: Boolean = false,
        dismissals: Int = 1,
        firstHolderKeyId: String? = null,
        retainResults: Boolean = false,
        beforeResponse: suspend () -> Unit = {},
    ): SigningAttempt {
        val attempt = SigningAttempt(records)
        val holder = crypto2SigningKey(keyId)
        val dismissAt = when {
            first == FirstResponse.RejectNonce -> 2
            firstHolderKeyId != null -> 1
            else -> targets.size
        }
        keys.addCrypto2Key(object : Crypto2Key by holder {
            override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                if (++attempt.prompts in dismissAt until (dismissAt + dismissals))
                    throw KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Signing dismissed")
                requireNotNull(holder.capabilities.signer).sign(data, algorithm)
            })
        })
        DidService.minimalInit()
        val registration = Crypto2DidService.registerByKey("key", holder)
        val did = registration.did
        val issuerKey = JWKKey.generate(KeyType.secp256r1)
        val issued = issuedCredentialBody(signedTestCredential(issuerKey, did))
        val firstDid = firstHolderKeyId?.let {
            val firstHolder = crypto2SigningKey(it)
            keys.addCrypto2Key(firstHolder)
            Crypto2DidService.registerByKey("key", firstHolder).did
        }
        val firstIssued = firstDid?.let { issuedCredentialBody(signedTestCredential(issuerKey, it)) } ?: issued
        val http = client { request ->
            when (request.url.toString()) {
                ISSUER_METADATA -> jsonResponse(issuerMetadata(proofRequired = true, nonceEndpoint = first == FirstResponse.RejectNonce,
                    configurationIds = targets, bindingMethods = listOf(if (automaticDid) "did:key" else "jwk")))
                AS_METADATA -> jsonResponse(authorizationServerMetadata(authorizationCode = browser))
                TOKEN_ENDPOINT -> {
                    check(++attempt.exchanges == 1) { "Single-use grant was redeemed twice" }
                    jsonResponse(grantedToken("retained", configurations = targets) {
                        put("expires_in", tokenSeconds)
                        put("refresh_token", "unused-refresh")
                    })
                }
                NONCE_ENDPOINT -> jsonResponse("""{"c_nonce":"nonce-${++attempt.nonces}"}""")
                CREDENTIAL_ENDPOINT -> {
                    attempt.requests++
                    if (automaticDid) assertEquals(did, jwtPart(request.proofJwt(), 0)["kid"]?.jsonPrimitive?.content?.substringBefore('#'))
                    beforeResponse()
                    when (if (attempt.requests == 1) first else FirstResponse.Store) {
                        FirstResponse.Store -> jsonResponse(if (attempt.requests == 1) firstIssued else issued)
                        FirstResponse.Defer -> jsonResponse("""{"transaction_id":"first-pending","interval":10}""", HttpStatusCode.Accepted)
                        FirstResponse.RejectNonce -> jsonResponse("""{"error":"invalid_nonce"}""", HttpStatusCode.BadRequest)
                    }
                }
                DEFERRED_ENDPOINT -> { attempt.polls++; jsonResponse(issued) }
                else -> error("Unexpected issuance request")
            }
        }
        var allowAutomaticDid = automaticDid
        attempt.open = { WalletIssuanceSessionService(Wallet("signing-recovery", keyStores = listOf(keys),
            holderDidPolicy = if (automaticDid) HolderDidPolicy.OptIn(if (allowAutomaticDid) ({ did }) else null)
                else HolderDidPolicy.WalletDefault,
            credentialStores = listOf(attempt.credentials)), runtimeState = WalletIssuanceSessionState("signing-recovery", records, retainResults),
            httpClient = http, now = { attempt.now }) }
        val wallet = attempt.open()
        allowAutomaticDid = false
        val session = wallet.start((if (browser) authRequest() else preAuthorizedRequest(targets)).copy(keyId = keyId, did = did.takeUnless { automaticDid }))
        val authorization = if (browser) wallet.beginAuthorization(session.id) else null
        attempt.advance(secondsBeforeExchange)
        val outcome = if (authorization != null) {
            wallet.continueAuthorization(WalletIssuanceAuthorizationCallback(session.id, callback(authorization, "once")))
        } else {
            val selections = firstHolderKeyId?.let { id ->
                listOf(WalletCredentialSelection(targets.first(), holderBindings = listOf(CredentialHolderBinding(id, firstDid)))) +
                    targets.drop(1).map { WalletCredentialSelection(it) }
            }
            wallet.continuePreAuthorized(session.id, credentials = selections)
        }
        attempt.failure = assertIs<WalletIssuanceOutcome.Failed>(outcome)
        assertTrue(attempt.failure.signingApprovalRequired)
        assertEquals(1, attempt.exchanges)
        assertTrue(records.records.values.none { "unused-refresh" in it.payload })
        return attempt
    }

    private fun authRequest() = WalletIssuanceSessionRequest(
        offerJson = buildJsonObject {
            put("credential_issuer", ISSUER)
            put("credential_configuration_ids", Json.parseToJsonElement("""["test-credential"]"""))
            put("grants", Json.parseToJsonElement("""{"authorization_code":{"issuer_state":"issuer-state"}}"""))
        },
        clientId = "wallet-client",
        redirectUri = Url(REDIRECT_URI),
    )

    private fun preAuthorizedRequest(
        configurationIds: List<String> = listOf("test-credential"),
    ) = WalletIssuanceSessionRequest(
        offerJson = buildJsonObject {
            put("credential_issuer", ISSUER)
            put("credential_configuration_ids", buildJsonArray {
                configurationIds.forEach { add(Json.parseToJsonElement(Json.encodeToString(it))) }
            })
            put(
                "grants",
                Json.parseToJsonElement(
                    """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"pre-code"}}"""
                ),
            )
        },
        clientId = "wallet-client",
        redirectUri = Url(REDIRECT_URI),
    )

    private fun requestWithIssuer(issuer: String): WalletIssuanceSessionRequest =
        preAuthorizedRequest().copy(
            offerJson = Json.parseToJsonElement(
                preAuthorizedRequest().offerJson.toString().replace(ISSUER, issuer)
            ).jsonObject,
        )

    private fun callback(authorization: WalletIssuanceAuthorization, code: String, issuer: String? = ISSUER) =
        "${authorization.redirectUri}?code=$code&state=${authorization.state}" + (issuer?.let { "&iss=$it" } ?: "")

    private suspend fun signedTestCredential(key: JWKKey, subject: String = "did:key:holder"): String = key.signJws(
        """{"iss":"https://issuer.example","sub":"$subject","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"$subject","given_name":"Ada"}}}"""
            .encodeToByteArray()
    )

    private fun issuedCredentialBody(credential: String): String = buildJsonObject {
        put("notification_id", "notification-id")
        put("credentials", Json.parseToJsonElement("""[{"credential":${Json.encodeToString(credential)}}]"""))
    }.toString()

    private fun issuerMetadataWithNotification(): String =
        issuerMetadata(proofRequired = false).replace(
            "\"deferred_credential_endpoint\":\"$DEFERRED_ENDPOINT\",",
            "\"notification_endpoint\":\"$NOTIFICATION_ENDPOINT\",\"deferred_credential_endpoint\":\"$DEFERRED_ENDPOINT\",",
        )

    private fun issuerMetadata(
        proofRequired: Boolean,
        nonceEndpoint: Boolean = true,
        configurationIds: List<String> = listOf("test-credential"),
        proofAlgorithms: List<String> = listOf("ES256"),
        bindingMethods: List<String> = listOf("jwk"),
        formatFields: String = """"format":"jwt_vc_json","credential_definition":{"type":["VerifiableCredential","TestCredential"]}""",
    ): String {
        val proofAlgorithmsJson = proofAlgorithms.joinToString(",") { "\"$it\"" }
        val configurations = configurationIds.joinToString(",") { id ->
            """
            "$id":{
              $formatFields
              ${if (proofRequired) ",\"cryptographic_binding_methods_supported\":${Json.encodeToString(bindingMethods)},\"proof_types_supported\":{\"jwt\":{\"proof_signing_alg_values_supported\":[$proofAlgorithmsJson]}}" else ""}
            }
            """.trimIndent()
        }
        return """
        {
          "credential_issuer":"$ISSUER",
          "credential_endpoint":"$CREDENTIAL_ENDPOINT",
          ${if (nonceEndpoint) "\"nonce_endpoint\":\"$NONCE_ENDPOINT\"," else ""}
          "deferred_credential_endpoint":"$DEFERRED_ENDPOINT",
          "credential_configurations_supported":{
            $configurations
          }
        }
        """.trimIndent()
    }

    private fun issuerMetadataWithCredentialDisplay(): String = """
        {
          "credential_issuer":"$ISSUER",
          "credential_endpoint":"$CREDENTIAL_ENDPOINT",
          "display":[{"name":"Example Issuer","locale":"en"}],
          "credential_configurations_supported":{
            "test-credential":{
              "format":"jwt_vc_json",
              "credential_definition":{"type":["VerifiableCredential","TestCredential"]},
              "credential_metadata":{
                "display":[{
                  "name":"Personal ID",
                  "locale":"en",
                  "logo":{"uri":"https://issuer.example/pid.png","alt_text":"PID logo"},
                  "description":"Government identity",
                  "background_color":"#12107c",
                  "background_image":{"uri":"https://issuer.example/pid-bg.png"},
                  "text_color":"#FFFFFF"
                }]
              }
            }
          }
        }
    """.trimIndent()

    private fun attestedAuthorizationServerMetadata() = """
        {
          "issuer":"$ISSUER",
          "authorization_endpoint":"$AUTHORIZATION_ENDPOINT",
          "token_endpoint":"$TOKEN_ENDPOINT",
          "response_types_supported":["code"],
          "authorization_details_types_supported":["openid_credential"],
          "pushed_authorization_request_endpoint":"$PAR_ENDPOINT",
          "challenge_endpoint":"$CHALLENGE_ENDPOINT",
          "token_endpoint_auth_methods_supported":["attest_jwt_client_auth"],
          "client_attestation_signing_alg_values_supported":["ES256"],
          "client_attestation_pop_signing_alg_values_supported":["ES256"]
        }
    """.trimIndent()

    private fun authorizationServerMetadata(
        dpop: Boolean = false,
        authorizationCode: Boolean = true,
        responseIssuer: Boolean = false,
        advertiseSelectedGrant: Boolean = true,
        dpopAlgorithms: List<String>? = null,
        anonymousPreAuthorized: Boolean = false,
    ) = """
        {
          "issuer":"$ISSUER",
          ${if (authorizationCode || !advertiseSelectedGrant) "\"authorization_endpoint\":\"$AUTHORIZATION_ENDPOINT\"," else ""}
          "token_endpoint":"$TOKEN_ENDPOINT",
          "authorization_details_types_supported":["openid_credential"],
          "response_types_supported":["code"]
          ${if (advertiseSelectedGrant) ""","grant_types_supported":["${if (authorizationCode) "authorization_code" else "urn:ietf:params:oauth:grant-type:pre-authorized_code"}"]""" else ""}
          ${if (dpop) ",\"dpop_signing_alg_values_supported\":[${(dpopAlgorithms ?: listOf("ES256")).joinToString(",") { "\"$it\"" }}]" else ""}
          ${if (responseIssuer) ",\"authorization_response_iss_parameter_supported\":true" else ""}
          ${if (anonymousPreAuthorized) ",\"pre-authorized_grant_anonymous_access_supported\":true" else ""}
        }
    """.trimIndent()

    private suspend fun HttpRequestData.proofJwt(): String {
        val proofs = Json.parseToJsonElement(bodyText()).jsonObject.getValue("proofs").jsonObject
        return proofs.getValue(ProofType.JWT.value).jsonArray.single().jsonPrimitive.content
    }

    private suspend fun HttpRequestData.bodyText(): String =
        body.toByteArray().decodeToString()

    private suspend fun didDocument(did: String, keyId: String, key: JWKKey) = buildJsonObject {
        put("id", did)
        put("verificationMethod", buildJsonArray {
            add(buildJsonObject {
                put("id", keyId)
                put("controller", did)
                put("type", "JsonWebKey2020")
                put("publicKeyJwk", Json.parseToJsonElement(key.getPublicKey().exportJWK()))
            })
        })
    }

    private fun jwtPart(jwt: String, index: Int) =
        Json.parseToJsonElement(jwt.split('.')[index].decodeFromBase64Url().decodeToString()).jsonObject

    private suspend fun crypto2SigningKey(id: String) =
        CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId(id),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )

    private suspend fun mdocCredential(
        holderKey: Crypto2Key,
        signer: Crypto2Key? = null,
        profiled: Boolean = false,
        expired: Boolean = false,
    ): String {
        val historical = if (expired) Clock.System.now() - 2.days else null
        val issuerKey = signer ?: crypto2SigningKey("issuer-" + holderKey.id.value)
        val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        val certificates = if (profiled) {
            val authority = crypto2SigningKey("test-iaca")
            val root = X509CertificateUtil.createSelfSignedCertificate(authority, algorithm) {
                profileIaCaRootCertificate(issuerDnCountryCode = "AT", issuerDnCommonName = "Test IACA", issuerUri = ISSUER)
                if (historical != null) validity = X509Certificate.Validity(historical - 1.days, historical + 1.days)
            }
            val signerCertificate = X509CertificateUtil.createCertificate(authority, root, algorithm) {
                profileDocumentSignerCertificate(
                    crlDistributionPointUri = "$ISSUER/crl",
                    issuerUri = ISSUER,
                    subjectKey = issuerKey,
                    subjectDnCountryCode = "AT",
                    subjectDnCommonName = "Test signer",
                )
                if (historical != null) validity = X509Certificate.Validity(historical - 1.days, historical + 1.days)
            }
            listOf(signerCertificate, root)
        } else {
            listOf(X509CertificateUtil.createSelfSignedCertificate(issuerKey, algorithm) {
                subjectDn = "CN=Wallet issuance session test issuer"
            })
        }
        val holderPublicJwk = holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk
        val issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = issuerKey,
            signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = certificates.map { CoseCertificate(it.encodedDer.toByteArray()) },
            holderKey = holderPublicJwk.toCoseKey(),
            docType = MDOC_DOCTYPE,
            signedAt = historical,
            validFrom = historical,
            validUntil = historical?.plus(60.seconds),
            data = MdocIssuer.MdocUniversalIssuanceData(
                namespaces = mapOf(
                    MDOC_NAMESPACE to JsonObject(
                        mapOf("given_name" to kotlinx.serialization.json.JsonPrimitive("Ada"))
                    )
                )
            ),
        )
        return coseCompliantCbor.encodeToByteArray(
            Document.serializer(),
            Document(docType = MDOC_DOCTYPE, issuerSigned = issuerSigned),
        ).encodeToBase64Url()
    }

    private companion object {
        const val ISSUER = "https://issuer.example"
        const val ISSUER_METADATA = "$ISSUER/.well-known/openid-credential-issuer"
        const val AS_METADATA = "$ISSUER/.well-known/oauth-authorization-server"
        const val AUTHORIZATION_ENDPOINT = "$ISSUER/authorize"
        const val TOKEN_ENDPOINT = "$ISSUER/token"
        const val REDIRECTED_TOKEN_ENDPOINT = "$TOKEN_ENDPOINT/redirected"
        const val CREDENTIAL_ENDPOINT = "$ISSUER/credential"
        const val NONCE_ENDPOINT = "$ISSUER/nonce"
        const val DEFERRED_ENDPOINT = "$ISSUER/deferred"
        const val NOTIFICATION_ENDPOINT = "$ISSUER/notification"
        const val PAR_ENDPOINT = "$ISSUER/par"
        const val CHALLENGE_ENDPOINT = "$ISSUER/challenge"
        const val REDIRECT_URI = "wallet.example:/callback"
        const val MDOC_DOCTYPE = "org.iso.18013.5.1.mDL"
        const val MDOC_NAMESPACE = "org.iso.18013.5.1"
    }

    @Suppress("DEPRECATION")
    private class StaticAttestationProvider(
        private val jwt: String =
            "eyJhbGciOiJFUzI1NiJ9.e30.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
    ) : WalletAttestationProvider {
        var calls = 0
            private set

        override suspend fun getAttestationJwt(instanceKey: Key, clientId: String): String {
            calls += 1
            return jwt
        }
    }

    private class RecordingCredentialStore : WalletCredentialStore {
        val credentials = mutableListOf<StoredCredential>()

        override suspend fun getCredential(id: String): StoredCredential? = credentials.find { it.id == id }
        override suspend fun listCredentials(): Flow<StoredCredential> = flowOf(*credentials.toTypedArray())
        override suspend fun addCredential(entry: StoredCredential) { credentials += entry }
        override suspend fun removeCredential(id: String): Boolean = credentials.removeAll { it.id == id }
    }

    private class FailingThenRecordingCredentialStore(private val failOn: Int = 1) : WalletCredentialStore {
        val credentials = mutableListOf<StoredCredential>()
        private var writes = 0

        override suspend fun getCredential(id: String): StoredCredential? = credentials.find { it.id == id }
        override suspend fun listCredentials(): Flow<StoredCredential> = flowOf(*credentials.toTypedArray())
        override suspend fun addCredential(entry: StoredCredential) {
            if (++writes == failOn) error("credential write failed")
            credentials += entry
        }
        override suspend fun removeCredential(id: String): Boolean = credentials.removeAll { it.id == id }
    }

    private class RecordingSessionStore : AtomicWalletIssuanceSessionStore {
        val records = linkedMapOf<String, WalletIssuanceSessionRecord>()
        var readsBeforeFailure: Int? = null
        var failNextReadOf: String? = null

        override suspend fun get(id: String): WalletIssuanceSessionRecord? {
            if (id == failNextReadOf) {
                failNextReadOf = null
                throw IOException("Issuance session record temporarily unavailable")
            }
            readsBeforeFailure?.let { left ->
                if (left == 0) {
                    readsBeforeFailure = null
                    throw IOException("Issuance session store temporarily unavailable")
                }
                readsBeforeFailure = left - 1
            }
            return records[id]
        }
        override suspend fun list(): List<WalletIssuanceSessionRecord> = records.values.toList()
        override suspend fun put(record: WalletIssuanceSessionRecord) {
            records[record.id] = record
        }
        override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
            require(replacement == null || expected.id == replacement.id)
            if (records[expected.id] != expected) return false
            if (replacement == null) records.remove(expected.id) else records[expected.id] = replacement
            return true
        }
        override suspend fun remove(id: String): Boolean = records.remove(id) != null
    }

    private class BlockingTransitionSessionStore : AtomicWalletIssuanceSessionStore {
        val records = linkedMapOf<String, WalletIssuanceSessionRecord>()
        val processingWriteStarted = CompletableDeferred<Unit>()

        override suspend fun get(id: String): WalletIssuanceSessionRecord? = records[id]
        override suspend fun list(): List<WalletIssuanceSessionRecord> = records.values.toList()
        override suspend fun put(record: WalletIssuanceSessionRecord) {
            records[record.id] = record
        }
        override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
            require(replacement == null || expected.id == replacement.id)
            if (records[expected.id] != expected) return false
            if ("\"state\":\"PROCESSING\"" in replacement?.payload.orEmpty()) {
                processingWriteStarted.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            if (replacement == null) records.remove(expected.id) else records[expected.id] = replacement
            return true
        }
        override suspend fun remove(id: String): Boolean = records.remove(id) != null
    }

    private class FailingAuthorizationStateStore : AtomicWalletIssuanceSessionStore {
        val records = linkedMapOf<String, WalletIssuanceSessionRecord>()
        private var failAwaitingCallback = true

        override suspend fun get(id: String): WalletIssuanceSessionRecord? = records[id]
        override suspend fun list(): List<WalletIssuanceSessionRecord> = records.values.toList()
        override suspend fun put(record: WalletIssuanceSessionRecord) {
            records[record.id] = record
        }
        override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
            require(replacement == null || expected.id == replacement.id)
            if (records[expected.id] != expected) return false
            if (failAwaitingCallback && "\"state\":\"AWAITING_CALLBACK\"" in replacement?.payload.orEmpty()) {
                failAwaitingCallback = false
                throw AuthorizationStatePersistenceFailure()
            }
            if (replacement == null) records.remove(expected.id) else records[expected.id] = replacement
            return true
        }
        override suspend fun remove(id: String): Boolean = records.remove(id) != null
    }

    private class AuthorizationStatePersistenceFailure : Exception()
}
