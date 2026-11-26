package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceSession
import kotlin.test.assertNull
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceSessionId
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.handlers.*
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.MobileWalletCredentialHolders
import id.walt.wallet2.mobile.issuance.MobileWalletCredentialOffer
import id.walt.wallet2.mobile.issuance.MobileWalletCredentialSelection
import id.walt.wallet2.mobile.issuance.MobileWalletHolderBinding
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceRequest
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class MobileWalletIssuanceOwnershipTest {
    @Test
    fun invalidClientRegistrationIsRejectedAtConstruction() {
        for ((client, redirect) in listOf("" to "wallet://callback", "app" to "", "app" to " wallet://callback")) {
            assertFailsWith<IllegalArgumentException> { IssuanceClientRegistration(client, redirect) }
        }
    }

    @Test fun selectionsRejectInvalidHoldersAtConstruction() {
        for (count in listOf(0, -1)) assertFailsWith<IllegalArgumentException> { MobileWalletCredentialHolders.NewKeys(count) }
        assertFailsWith<IllegalArgumentException> { MobileWalletCredentialHolders.Existing(emptyList()) }
        assertFailsWith<IllegalArgumentException> { MobileWalletHolderBinding(" ") }
        assertFailsWith<IllegalArgumentException> { MobileWalletHolderBinding("key", " ") }
        assertFailsWith<IllegalArgumentException> { MobileWalletCredentialSelection(" ", MobileWalletCredentialHolders.NewKeys(1)) }
        assertFailsWith<IllegalArgumentException> { MobileWalletCredentialSelection("identity", MobileWalletCredentialHolders.NewKeys(1), " ") }
    }

    @Test fun additionalKeysRegisterOnlyTheRequestedDids() = runTest {
        val fixture = fixture()
        assertNull(fixture.wallet.createIssuanceHolderKeys(1).single().did)
        val binding = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
        assertTrue(assertNotNull(binding.did).startsWith("did:key:"))
        assertEquals(binding.did, fixture.dids.listDids().toList().single().did)
    }

    @Test fun unacceptedOffersUseTheCurrentDidPolicyBeforeEitherGrant() = runTest {
        for (authorization in listOf(false, true)) {
            val fixture = fixture(InMemoryIssuanceSessionStore(), "did:key")
            val holder = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
            val request = request(authorization).copy(keyId = holder.keyId)
            val pending = fixture.wallet.startIssuance(request)
            fixture.wallet.close()
            fixture.automaticDid = false
            fixture.wallet = fixture.reopen()

            val choices = listOf(MobileWalletCredentialSelection("identity",
                MobileWalletCredentialHolders.Existing(listOf(MobileWalletHolderBinding(holder.keyId)))))
            for (session in listOf(pending, fixture.wallet.startIssuance(request))) {
                val message = if (authorization) {
                    assertFailsWith<IllegalArgumentException> { fixture.wallet.beginAuthorizationIssuance(session.id, choices) }.message
                } else {
                    val failure = assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", choices))
                    assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
                    failure.error.message
                }
                assertContains(assertNotNull(message), "requires a supported DID")
                assertEquals(WalletIssuanceReviewState.EDITABLE, fixture.wallet.issuanceReviewState(session.id))
            }
            assertEquals(0, fixture.tokenCalls)
            assertEquals(holder.did, fixture.dids.listDids().toList().single().did)
        }
    }

    @Test fun invalidSessionAndExcessCopiesDoNotGenerateKeys() = runTest {
        val fixture = fixture()
        assertNull(fixture.wallet.resumeIssuance(MobileWalletIssuanceSessionId("missing")))
        val session = fixture.wallet.startIssuance(request())
        assertIs<WalletIssuanceOutcome.Failed>((session as MobileWalletIssuanceSession.PreAuthorized).accept("123", listOf(selection(3)), clientId = "eudiw-abca"))
        assertEquals(0, fixture.created)
        assertEquals(0, fixture.tokenCalls)

        fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(1)))
        assertEquals(1, fixture.tokenCalls)
    }

    @Test fun validationFailureCleansOnlyNewKeysForBothGrants() = runTest {
        for (authorization in listOf(false, true)) {
            val fixture = fixture()
            val session = fixture.wallet.startIssuance(request(authorization))
            // The missing second binding fails core resolution after the first configuration's key was prepared.
            val selections = listOf(selection(1), MobileWalletCredentialSelection("other",
                MobileWalletCredentialHolders.Existing(listOf(MobileWalletHolderBinding("missing")))))
            if (authorization) assertFails { (session as MobileWalletIssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), selections) }
            else assertIs<WalletIssuanceOutcome.Failed>((session as MobileWalletIssuanceSession.PreAuthorized).accept("123", selections, clientId = "eudiw-abca"))
            assertEquals(1, fixture.created)
            assertEquals(listOf("default"), fixture.keys.listKeys().toList().map { it.keyId })
            assertTrue(fixture.dids.listDids().toList().isEmpty())
            assertEquals(0, fixture.tokenCalls)
        }
    }

    @Test fun rejectedTransactionCodeRetriesReuseAcceptedKeysAcrossRestartAndRejectChangedCounts() = runTest {
        val fixture = fixture(records = InMemoryIssuanceSessionStore())
        val session = fixture.wallet.startIssuance(request())
        repeat(2) {
            assertIs<WalletIssuanceOutcome.Failed>((session as MobileWalletIssuanceSession.PreAuthorized).accept("123", listOf(selection(2)), clientId = "eudiw-abca"))
            fixture.wallet = fixture.reopen()
        }
        assertEquals(2, fixture.created)
        assertEquals(3, fixture.keys.listKeys().toList().size)
    }

    @Test fun singleConfigurationRetryDefaultsOnlyWhenNoExplicitChoiceWasSubmitted() = runTest {
        val fixture = fixture(InMemoryIssuanceSessionStore())
        val offer = request(configurations = listOf("identity"))
        val explicit = fixture.wallet.startIssuance(offer)
        val implicit = fixture.wallet.startIssuance(offer)
        val batch = listOf(selection(2))
        assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(explicit.id, credentials = batch))
        assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(implicit.id))

        fixture.wallet.close()
        val reopened = fixture.reopen()
        val omitted = assertIs<WalletIssuanceOutcome.Failed>(reopened.continuePreAuthorizedIssuance(explicit.id, "456"))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, omitted.error.code)
        assertEquals(0, fixture.tokenCalls)
        assertIs<WalletIssuanceOutcome.Deferred>(reopened.continuePreAuthorizedIssuance(implicit.id, "456"))
        CompactJws.verify(fixture.proofs.single(), assertNotNull(fixture.keys.getCrypto2Key("default")), JwsAlgorithm.ES256)
        assertIs<WalletIssuanceOutcome.Deferred>(reopened.continuePreAuthorizedIssuance(explicit.id, "456", batch))
        assertEquals(2, fixture.created)
    }

    @Test fun transactionCodeRetryRequiresTheReviewAndReusesItsGeneratedKeysAfterRestart() = runTest {
        val fixture = fixture(records = InMemoryIssuanceSessionStore())
        val session = fixture.wallet.startIssuance(request())
        val batch = listOf(selection(2))
        val missing = assertIs<WalletIssuanceOutcome.Failed>(
            fixture.wallet.continuePreAuthorizedIssuance(session.id, credentials = batch))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, missing.error.code)
        assertTrue(missing.error.canRetryOffer)
        assertEquals(0, fixture.created)

        fixture.wallet.close()
        fixture.wallet = fixture.reopen()
        val omitted = assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "456"))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, omitted.error.code)
        assertEquals(0, fixture.tokenCalls)
        assertEquals(WalletIssuanceReviewState.EDITABLE, fixture.wallet.issuanceReviewState(session.id))

        val rejected = assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", batch))
        assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, rejected.error.code)
        assertEquals(WalletIssuanceReviewState.ACCEPTED, fixture.wallet.issuanceReviewState(session.id))
        val originalKeys = (1..2).map { assertNotNull(fixture.keys.getCrypto2Key("generated-$it")) }

        fixture.wallet.close()
        fixture.wallet = fixture.reopen()
        assertIs<WalletIssuanceOutcome.Deferred>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "456", batch))
        assertEquals(2, fixture.tokenCalls)
        assertEquals(2, fixture.proofs.size)
        originalKeys.forEachIndexed { index, key ->
            CompactJws.verify(fixture.proofs[index], key, JwsAlgorithm.ES256)
        }
        assertEquals(List<KeyUseAuthorizationPolicy>(2) { KeyUseAuthorizationPolicy.BiometricCurrentSet }, fixture.generatedPolicies)
        assertEquals(3, fixture.keys.listKeys().toList().size)
        assertEquals(2, fixture.dids.listDids().toList().size)
        assertIs<WalletIssuanceOutcome.Failed>((session as MobileWalletIssuanceSession.PreAuthorized).accept("123", listOf(selection(1)), clientId = "eudiw-abca"))
        assertEquals(2, fixture.created)
        assertEquals(2, fixture.tokenCalls)
    }

    @Test fun cancellationDuringPreparationCleansKeysBeforeIssuerWork() = runTest {
        val fixture = fixture(afterGenerate = { if (it == 2) currentCoroutineContext().cancel() })
        val session = fixture.wallet.startIssuance(request())
        val operation = launch { (session as MobileWalletIssuanceSession.PreAuthorized).accept("123", listOf(selection(2)), clientId = "eudiw-abca") }
        operation.join()
        assertTrue(operation.isCancelled)
        assertEquals(2, fixture.created)
        assertEquals(listOf("default"), fixture.keys.listKeys().toList().map { it.keyId })
        assertTrue(fixture.dids.listDids().toList().isEmpty())
        assertEquals(0, fixture.tokenCalls)
    }

    @Test fun uncertainAcceptanceCheckpointRetainsKeys() = runTest {
        for (authorization in listOf(false, true)) {
            val delegate = InMemoryIssuanceSessionStore()
            var attemptedCheckpoint = false
            val records = object : AtomicWalletIssuanceSessionStore by delegate {
                override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                    if (replacement?.payload?.contains("generated-") == true) {
                        // The store may commit before losing its acknowledgement. The keys must survive either outcome.
                        delegate.compareAndSet(expected, replacement)
                        attemptedCheckpoint = true
                        error("Checkpoint acknowledgement lost")
                    }
                    return delegate.compareAndSet(expected, replacement)
                }
            }
            val fixture = fixture(records = records)
            val session = fixture.wallet.startIssuance(request(authorization))
            if (authorization) assertFails { (session as MobileWalletIssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), listOf(selection(2))) }
            else assertIs<WalletIssuanceOutcome.Failed>((session as MobileWalletIssuanceSession.PreAuthorized).accept("123", listOf(selection(2)), clientId = "eudiw-abca"))
            assertTrue(attemptedCheckpoint)
            assertEquals(2, fixture.created)
            assertEquals(3, fixture.keys.listKeys().toList().size)
            assertTrue(fixture.dids.listDids().toList().isEmpty())
            assertEquals(0, fixture.tokenCalls)
        }
    }

    private fun selection(count: Int) = MobileWalletCredentialSelection("identity", MobileWalletCredentialHolders.NewKeys(count))

    private fun request(authorization: Boolean = false, configurations: List<String> = listOf("identity", "other")) = MobileWalletIssuanceRequest(
        offer = MobileWalletCredentialOffer.InlineJson("""{
            "credential_issuer":"https://issuer.example",
            "credential_configuration_ids":${Json.encodeToString(configurations)},
            "grants":${if (authorization) """{"authorization_code":{}}""" else """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code","tx_code":{"input_mode":"numeric","length":3}}}"""}
        }"""),
        keyId = "default",
    )

    private class Fixture(val keys: InMemoryMobileWalletKeyStore, val dids: InMemoryDidStore) {
        lateinit var wallet: MobileWallet
        lateinit var reopen: () -> MobileWallet
        var created = 0
        var automaticDid = true
        var tokenCalls = 0
        val proofs = mutableListOf<String>()
        val generatedPolicies = mutableListOf<KeyUseAuthorizationPolicy>()
    }

    private suspend fun fixture(records: WalletIssuanceSessionStore? = null, bindingMethod: String = "jwk", afterGenerate: suspend (Int) -> Unit = {}): Fixture {
        val fixture = Fixture(InMemoryMobileWalletKeyStore(), InMemoryDidStore())
        suspend fun key(id: String) = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        ).also { fixture.keys.addCrypto2Key(it) }
        key("default")
        val configuration = """{"format":"dc+sd-jwt","vct":"identity","cryptographic_binding_methods_supported":["$bindingMethod"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}"""
        var parCalls = 0
        val client = HttpClient(MockEngine) {
            engine { addHandler { request ->
                val (body, status) = when (request.url.encodedPath) {
                    "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"https://issuer.example","credential_endpoint":"https://issuer.example/credential","deferred_credential_endpoint":"https://issuer.example/deferred","batch_credential_issuance":{"batch_size":2},"credential_configurations_supported":{"identity":$configuration,"other":$configuration}}""" to HttpStatusCode.OK
                    "/.well-known/oauth-authorization-server" -> """{"issuer":"https://issuer.example","token_endpoint":"https://issuer.example/token","authorization_endpoint":"https://issuer.example/authorize","pushed_authorization_request_endpoint":"https://issuer.example/par","response_types_supported":["code"],"authorization_details_types_supported":["openid_credential"]}""" to HttpStatusCode.OK
                    "/par" -> when (++parCalls) {
                        1 -> error("Browser setup interrupted")
                        else -> """{"request_uri":"urn:example:par:retry","expires_in":60}""" to HttpStatusCode.Created
                    }
                    "/token" -> {
                        fixture.tokenCalls++
                        val parameters = parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                        if (parameters["grant_type"] == "authorization_code" || parameters["tx_code"] == "456") {
                            """{"access_token":"access","token_type":"Bearer"}""" to HttpStatusCode.OK
                        } else {
                            """{"error":"invalid_grant"}""" to HttpStatusCode.BadRequest
                        }
                    }
                    "/credential" -> {
                        val payload = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                        fixture.proofs += payload.getValue("proofs").jsonObject.getValue("jwt").jsonArray.map { it.jsonPrimitive.content }
                        """{"transaction_id":"batch","interval":5}""" to HttpStatusCode.Accepted
                    }
                    else -> error("Unexpected issuer request: ${request.url}")
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            } }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        fixture.reopen = { MobileWallet(
            walletId = "ownership", keyStore = fixture.keys,
            didStore = fixture.dids,
            automaticHolderDid = if (fixture.automaticDid) fixture.dids::getDefaultDid else null,
            credentialStore = InMemoryCredentialStore(), issuanceHttpClient = client, issuanceSessionStore = records,
            generateAndPersistHolderKey = { _, policy ->
                fixture.generatedPolicies += policy
                key("generated-${++fixture.created}").also { afterGenerate(fixture.created) }
            },
        ) }
        fixture.wallet = fixture.reopen()
        return fixture
    }
}
