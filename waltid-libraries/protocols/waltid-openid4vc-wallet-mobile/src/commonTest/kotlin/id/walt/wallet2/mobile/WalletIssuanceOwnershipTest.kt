package id.walt.wallet2.mobile

import id.walt.wallet2.handlers.WalletIssuanceReviewState
import io.ktor.http.parseQueryString
import io.ktor.http.content.OutgoingContent
import kotlinx.serialization.json.*
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import id.walt.wallet2.mobile.issuance.IssuanceSession
import kotlin.test.assertNull
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.handlers.*
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceCredentialSelection
import id.walt.wallet2.mobile.issuance.IssuanceHolderBinding
import id.walt.wallet2.mobile.issuance.IssuanceRequest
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

class WalletIssuanceOwnershipTest {
    @Test
    fun invalidClientRegistrationIsRejectedAtConstruction() {
        for ((client, redirect) in listOf("" to "wallet://callback", "app" to "", "app" to " wallet://callback")) {
            assertFailsWith<IllegalArgumentException> { IssuanceClientRegistration(client, redirect) }
        }
    }

    @Test fun selectionsRejectInvalidHoldersAtConstruction() {
        for (count in listOf(0, -1)) assertFailsWith<IllegalArgumentException> { IssuanceHolders.NewKeys(count) }
        assertFailsWith<IllegalArgumentException> { IssuanceHolders.Existing(emptyList()) }
        assertFailsWith<IllegalArgumentException> { IssuanceHolderBinding(" ") }
        assertFailsWith<IllegalArgumentException> { IssuanceHolderBinding("key", " ") }
        assertFailsWith<IllegalArgumentException> { IssuanceCredentialSelection(" ", IssuanceHolders.NewKeys(1)) }
        assertFailsWith<IllegalArgumentException> { IssuanceCredentialSelection("identity", IssuanceHolders.NewKeys(1), " ") }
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

            val choices = listOf(IssuanceCredentialSelection("identity",
                IssuanceHolders.Existing(listOf(IssuanceHolderBinding(holder.keyId)))))
            for (session in listOf(pending, fixture.wallet.startIssuance(request))) {
                val message = if (authorization) {
                    assertFailsWith<IllegalArgumentException> { assertIs<IssuanceSession.AuthorizationCode>(fixture.wallet.resumeIssuance(session.id)).beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), choices) }.message
                } else {
                    val failure = assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept("123", choices, clientId = "eudiw-abca"))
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

    @Test fun bindingFailuresLocateTheSubmittedChoiceBeforeEitherGrant() = runTest {
        for (authorization in listOf(false, true)) {
            val fixture = fixture(otherBinding = "did:key", retryPar = true)
            val session = fixture.wallet.startIssuance(request(authorization))
            suspend fun reject(choices: List<IssuanceCredentialSelection>): IssuanceBindingFailure = when (session) {
                is IssuanceSession.AuthorizationCode -> assertFailsWith<IssuanceBindingException> {
                    session.beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), choices)
                }.bindingFailure
                is IssuanceSession.PreAuthorized -> assertNotNull(assertIs<WalletIssuanceOutcome.Failed>(
                    session.accept("123", choices, clientId = "eudiw-abca")
                ).error.bindingFailure)
            }
            val generated = reject(listOf(selection(1), IssuanceCredentialSelection("other", IssuanceHolders.NewKeys(2))))
            assertEquals(IssuanceBindingFailureReason.MISSING_DID, generated.reason)
            assertEquals(1, generated.selectionIndex)
            assertNull(generated.holderIndex)
            assertEquals(0, fixture.created)

            val holders = fixture.wallet.createIssuanceHolderKeys(3, didMethod = "key")
            // Submit in reverse offer order. Only the second copy of the first selection is wrong.
            val failure = reject(listOf(
                IssuanceCredentialSelection("other", IssuanceHolders.Existing(listOf(
                    holders[0], holders[1].copy(did = holders[0].did),
                ))),
                IssuanceCredentialSelection("identity", IssuanceHolders.Existing(listOf(holders[2]))),
            ))
            assertEquals(IssuanceBindingFailureReason.INCOMPATIBLE_HOLDER, failure.reason)
            assertEquals(0, failure.selectionIndex)
            assertEquals(1, failure.holderIndex)
            assertEquals(0, fixture.parCalls)
            assertEquals(0, fixture.tokenCalls)
            assertEquals(WalletIssuanceReviewState.EDITABLE, fixture.wallet.issuanceReviewState(session.id))
        }
    }

    @Test fun invalidSessionAndExcessCopiesDoNotGenerateKeys() = runTest {
        val fixture = fixture()
        assertNull(fixture.wallet.resumeIssuance(IssuanceSessionId("missing")))
        val session = fixture.wallet.startIssuance(request())
        assertIs<WalletIssuanceOutcome.Failed>((session as IssuanceSession.PreAuthorized).accept("123", listOf(selection(3)), clientId = "eudiw-abca"))
        assertEquals(0, fixture.created)
        assertEquals(0, fixture.tokenCalls)

        assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept("123", listOf(selection(1)))
        assertEquals(1, fixture.tokenCalls)
    }

    @Test fun validationFailureCleansOnlyNewKeysForBothGrants() = runTest {
        for (authorization in listOf(false, true)) {
            val fixture = fixture()
            val session = fixture.wallet.startIssuance(request(authorization))
            // The missing second binding fails core resolution after the first configuration's key was prepared.
            val selections = listOf(selection(1), IssuanceCredentialSelection("other",
                IssuanceHolders.Existing(listOf(IssuanceHolderBinding("missing")))))
            if (authorization) assertFails { (session as IssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), selections) }
            else assertIs<WalletIssuanceOutcome.Failed>((session as IssuanceSession.PreAuthorized).accept("123", selections, clientId = "eudiw-abca"))
            assertEquals(1, fixture.created)
            assertEquals(listOf("default"), fixture.keys.listKeys().toList().map { it.keyId })
            assertTrue(fixture.dids.listDids().toList().isEmpty())
            assertEquals(0, fixture.tokenCalls)
        }
    }

    @Test fun rejectedTransactionCodeRetriesReuseAcceptedKeysAcrossRestartAndRejectChangedCounts() = runTest {
        val fixture = fixture(records = InMemoryIssuanceSessionStore())
        val id = fixture.wallet.startIssuance(request()).id
        repeat(2) {
            val session = assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(id))
            assertEquals(if (it == 0) null else listOf(selection(2)), session.acceptedCredentials)
            assertIs<WalletIssuanceOutcome.Failed>(session.accept("123", listOf(selection(2)), clientId = "eudiw-abca"))
            fixture.wallet = fixture.reopen()
        }
        val session = assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(id))
        assertIs<WalletIssuanceOutcome.Failed>(session.accept("123", listOf(selection(1)), clientId = "eudiw-abca"))
        assertEquals(2, fixture.tokenCalls)
        assertEquals(2, fixture.created)
        assertEquals(3, fixture.keys.listKeys().toList().size)
    }

    @Test fun singleConfigurationRetryDefaultsOnlyWhenNoExplicitChoiceWasSubmitted() = runTest {
        val fixture = fixture(InMemoryIssuanceSessionStore())
        val offer = request(configurations = listOf("identity"))
        val explicit = fixture.wallet.startIssuance(offer)
        val implicit = fixture.wallet.startIssuance(offer)
        val batch = listOf(selection(2))
        assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(explicit.id)).accept(credentials = batch, clientId = "eudiw-abca"))
        assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(implicit.id)).accept(clientId = "eudiw-abca"))

        fixture.wallet.close()
        val reopened = fixture.reopen()
        val omitted = assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(reopened.resumeIssuance(explicit.id)).accept("456", clientId = "eudiw-abca"))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, omitted.error.code)
        assertEquals(0, fixture.tokenCalls)
        assertIs<WalletIssuanceOutcome.Deferred>(assertIs<IssuanceSession.PreAuthorized>(reopened.resumeIssuance(implicit.id)).accept("456", clientId = "eudiw-abca"))
        CompactJws.verify(fixture.proofs.single(), assertNotNull(fixture.keys.getCrypto2Key("default")), JwsAlgorithm.ES256)
        assertIs<WalletIssuanceOutcome.Deferred>(assertIs<IssuanceSession.PreAuthorized>(reopened.resumeIssuance(explicit.id)).accept("456", batch, clientId = "eudiw-abca"))
        assertEquals(2, fixture.created)
    }

    @Test fun transactionCodeRetryRequiresTheReviewAndReusesItsGeneratedKeysAfterRestart() = runTest {
        val fixture = fixture(records = InMemoryIssuanceSessionStore())
        val session = fixture.wallet.startIssuance(request())
        val batch = listOf(selection(2))
        val missing = assertIs<WalletIssuanceOutcome.Failed>(
            assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept(credentials = batch, clientId = "eudiw-abca"))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, missing.error.code)
        assertTrue(missing.error.canRetryOffer)
        assertEquals(0, fixture.created)

        fixture.wallet.close()
        fixture.wallet = fixture.reopen()
        val omitted = assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept("456", clientId = "eudiw-abca"))
        assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, omitted.error.code)
        assertEquals(0, fixture.tokenCalls)
        assertEquals(WalletIssuanceReviewState.EDITABLE, fixture.wallet.issuanceReviewState(session.id))

        val rejected = assertIs<WalletIssuanceOutcome.Failed>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept("123", batch, clientId = "eudiw-abca"))
        assertEquals(WalletIssuanceErrorCode.ISSUER_RESPONSE, rejected.error.code)
        assertEquals(WalletIssuanceReviewState.ACCEPTED, fixture.wallet.issuanceReviewState(session.id))
        val originalKeys = (1..2).map { assertNotNull(fixture.keys.getCrypto2Key("generated-$it")) }

        fixture.wallet.close()
        fixture.wallet = fixture.reopen()
        assertIs<WalletIssuanceOutcome.Deferred>(assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.resumeIssuance(session.id)).accept("456", batch, clientId = "eudiw-abca"))
        assertEquals(2, fixture.tokenCalls)
        assertEquals(2, fixture.proofs.size)
        originalKeys.forEachIndexed { index, key ->
            CompactJws.verify(fixture.proofs[index], key, JwsAlgorithm.ES256)
        }
        assertEquals(List<KeyUseAuthorizationPolicy>(2) { KeyUseAuthorizationPolicy.BiometricCurrentSet }, fixture.generatedPolicies)
        assertEquals(3, fixture.keys.listKeys().toList().size)
        assertTrue(fixture.dids.listDids().toList().isEmpty())
        assertEquals(2, fixture.created)
        assertEquals(2, fixture.tokenCalls)
    }

    @Test fun reopenedDefaultAndExplicitKeyCanBothRetryWithTheDisplayedSelection() = runTest {
        val existing = IssuanceCredentialSelection("identity", IssuanceHolders.Existing(listOf(IssuanceHolderBinding("default"))))
        for (original in listOf(null, listOf(existing))) {
            val fixture = fixture(InMemoryIssuanceSessionStore())
            val session = assertIs<IssuanceSession.PreAuthorized>(
                fixture.wallet.startIssuance(request(configurations = listOf("identity")))
            )
            val rejected = assertIs<WalletIssuanceOutcome.Failed>(session.accept("123", original, clientId = "eudiw-abca"))
            assertTrue(rejected.error.canRetryOffer)
            fixture.wallet.close()

            val reopened = assertIs<IssuanceSession.PreAuthorized>(fixture.reopen().resumeIssuance(session.id))
            assertEquals(listOf(existing), reopened.acceptedCredentials)
            val changed = existing.copy(credentialIdentifier = "different-dataset")
            val failure = assertIs<WalletIssuanceOutcome.Failed>(reopened.accept("456", listOf(changed)))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
            assertEquals(1, fixture.tokenCalls)
            assertIs<WalletIssuanceOutcome.Deferred>(reopened.accept("456", reopened.acceptedCredentials))
            assertEquals(2, fixture.tokenCalls)
            assertEquals(0, fixture.created)
        }
    }

    @Test fun browserRetryAcceptsTheReopenedDefaultWithoutChangingHolders() = runTest {
        val fixture = fixture(InMemoryIssuanceSessionStore(), retryPar = true)
        val session = assertIs<IssuanceSession.AuthorizationCode>(
            fixture.wallet.startIssuance(request(authorization = true, configurations = listOf("identity")))
        )
        val registration = IssuanceClientRegistration("wallet", "wallet://callback")
        assertFails { session.beginAuthorization(registration) }
        assertEquals(1, fixture.parCalls)
        fixture.wallet.close()

        val reopened = assertIs<IssuanceSession.AuthorizationCode>(fixture.reopen().resumeIssuance(session.id))
        val accepted = assertNotNull(reopened.acceptedCredentials)
        assertFailsWith<IllegalArgumentException> { reopened.beginAuthorization(registration, listOf(selection(1))) }
        assertEquals(1, fixture.parCalls)
        assertEquals(0, fixture.created)
        assertTrue(reopened.beginAuthorization(registration, accepted).request.pushedAuthorizationRequestUsed)
        assertEquals(2, fixture.parCalls)
    }

    @Test fun rejectedCodeKeepsTheAcceptedDidWhenAutomaticSelectionIsDisabledOnReopen() = runTest {
        val fixture = fixture(InMemoryIssuanceSessionStore(), "did:key")
        val holder = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
        val session = assertIs<IssuanceSession.PreAuthorized>(fixture.wallet.startIssuance(request().copy(keyId = holder.keyId)))
        val existing = IssuanceCredentialSelection("identity", IssuanceHolders.Existing(listOf(holder.copy(did = null))))
        val rejected = assertIs<WalletIssuanceOutcome.Failed>(session.accept("123", listOf(existing), clientId = "eudiw-abca"))
        assertTrue(rejected.error.canRetryOffer)
        fixture.wallet.close()
        fixture.automaticDid = false

        val reopened = assertIs<IssuanceSession.PreAuthorized>(fixture.reopen().resumeIssuance(session.id))
        assertEquals(listOf(existing), reopened.acceptedCredentials)
        val changes = listOf(
            null,
            listOf(selection(1)),
            listOf(existing.copy(credentialConfigurationId = "other")),
            listOf(existing.copy(credentialIdentifier = "different-dataset")),
            listOf(existing.copy(holders = IssuanceHolders.Existing(listOf(holder)))),
            listOf(existing.copy(holders = IssuanceHolders.Existing(listOf(IssuanceHolderBinding("default"))))),
        )
        for (change in changes) {
            val failure = assertIs<WalletIssuanceOutcome.Failed>(reopened.accept("456", change))
            assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
        }
        assertEquals(1, fixture.tokenCalls)
        assertEquals(1, fixture.created)
        assertIs<WalletIssuanceOutcome.Deferred>(reopened.accept("456", reopened.acceptedCredentials))
        val proof = fixture.proofs.single()
        assertEquals(holder.did, CompactJws.decodeUnverified(proof).protectedHeader.getValue("kid").jsonPrimitive.content.substringBefore('#'))
        CompactJws.verify(proof, assertNotNull(fixture.keys.getCrypto2Key(holder.keyId)), JwsAlgorithm.ES256)
        assertEquals(2, fixture.tokenCalls)
    }

    @Test fun browserRetryReusesExactlyTheAcceptedGeneratedKeysAfterRestart() = runTest {
        val fixture = fixture(records = InMemoryIssuanceSessionStore(), retryPar = true)
        val session = assertIs<IssuanceSession.AuthorizationCode>(fixture.wallet.startIssuance(request(authorization = true)))
        val registration = IssuanceClientRegistration("wallet", "wallet://callback")
        assertFails { session.beginAuthorization(registration, listOf(selection(2))) }
        assertEquals(1, fixture.parCalls)
        val reopened = assertIs<IssuanceSession.AuthorizationCode>(fixture.reopen().resumeIssuance(session.id))
        assertEquals(listOf(selection(2)), reopened.acceptedCredentials)
        assertFailsWith<IllegalArgumentException> { reopened.beginAuthorization(registration, listOf(selection(1))) }
        assertEquals(1, fixture.parCalls)
        assertFailsWith<IllegalArgumentException> { reopened.beginAuthorization(registration) }
        val authorization = reopened.beginAuthorization(registration, listOf(selection(2)))
        assertTrue(authorization.request.pushedAuthorizationRequestUsed)
        assertEquals(2, fixture.created)
        assertEquals(2, fixture.parCalls)
    }

    @Test fun cancellationDuringPreparationCleansKeysBeforeIssuerWork() = runTest {
        val fixture = fixture(afterGenerate = { if (it == 2) currentCoroutineContext().cancel() })
        val session = fixture.wallet.startIssuance(request())
        val operation = launch { (session as IssuanceSession.PreAuthorized).accept("123", listOf(selection(2)), clientId = "eudiw-abca") }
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
            var keysCreated = false
            val records = object : AtomicWalletIssuanceSessionStore by delegate {
                override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                    if (keysCreated && replacement != null && !attemptedCheckpoint) {
                        // The store may commit before losing its acknowledgement. The keys must survive either outcome.
                        delegate.compareAndSet(expected, replacement)
                        attemptedCheckpoint = true
                        error("Checkpoint acknowledgement lost")
                    }
                    return delegate.compareAndSet(expected, replacement)
                }
            }
            val fixture = fixture(records = records, afterGenerate = { keysCreated = it == 2 })
            val session = fixture.wallet.startIssuance(request(authorization))
            if (authorization) assertFails { (session as IssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("eudiw-abca", "openid://"), listOf(selection(2))) }
            else assertIs<WalletIssuanceOutcome.Failed>((session as IssuanceSession.PreAuthorized).accept("123", listOf(selection(2)), clientId = "eudiw-abca"))
            assertTrue(attemptedCheckpoint)
            assertEquals(2, fixture.created)
            assertEquals(3, fixture.keys.listKeys().toList().size)
            assertTrue(fixture.dids.listDids().toList().isEmpty())
            assertEquals(0, fixture.tokenCalls)
        }
    }

    private fun selection(count: Int) = IssuanceCredentialSelection("identity", IssuanceHolders.NewKeys(count))

    private fun request(authorization: Boolean = false, configurations: List<String> = listOf("identity", "other")) = IssuanceRequest(
        offer = CredentialOfferInput.InlineJson("""{
            "credential_issuer":"https://issuer.example",
            "credential_configuration_ids":${Json.encodeToString(configurations)},
            "grants":${if (authorization) """{"authorization_code":{}}""" else """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code","tx_code":{"input_mode":"numeric","length":3}}}"""}
        }"""),
        keyId = "default",
    )

    private class Fixture(val keys: InMemoryPolicyAwareWalletKeyStore, val dids: InMemoryDidStore) {
        lateinit var wallet: Wallet
        lateinit var reopen: () -> Wallet
        var created = 0
        val proofs = mutableListOf<String>()
        var automaticDid = true
        var tokenCalls = 0
        var parCalls = 0
        val generatedPolicies = mutableListOf<KeyUseAuthorizationPolicy>()
    }

    private suspend fun fixture(
        records: WalletIssuanceSessionStore? = null,
        binding: String = "jwk",
        otherBinding: String = binding,
        retryPar: Boolean = false,
        afterGenerate: suspend (Int) -> Unit = {},
    ): Fixture {
        val fixture = Fixture(InMemoryPolicyAwareWalletKeyStore(), InMemoryDidStore())
        suspend fun key(id: String) = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        ).also { fixture.keys.addCrypto2Key(it) }
        key("default")
        val par = if (retryPar) ""","pushed_authorization_request_endpoint":"https://issuer.example/par"""" else ""
        fun configuration(method: String) = """{"format":"dc+sd-jwt","vct":"identity","cryptographic_binding_methods_supported":["$method"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}"""
        val client = HttpClient(MockEngine) {
            engine { addHandler { request ->
                val (body, status) = when (request.url.encodedPath) {
                    "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"https://issuer.example","credential_endpoint":"https://issuer.example/credential","deferred_credential_endpoint":"https://issuer.example/deferred","batch_credential_issuance":{"batch_size":2},"credential_configurations_supported":{"identity":${configuration(binding)},"other":${configuration(otherBinding)}}}""" to HttpStatusCode.OK
                    "/.well-known/oauth-authorization-server" -> """{"issuer":"https://issuer.example","token_endpoint":"https://issuer.example/token","authorization_endpoint":"https://issuer.example/authorize","response_types_supported":["code"],"authorization_details_types_supported":["openid_credential"]$par}""" to HttpStatusCode.OK
                    "/par" -> if (++fixture.parCalls == 1) """{"error":"temporarily_unavailable"}""" to HttpStatusCode.ServiceUnavailable
                        else """{"request_uri":"urn:example:retry","expires_in":60}""" to HttpStatusCode.Created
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
        fixture.reopen = { Wallet(
            walletId = "ownership", keyStore = fixture.keys, didStore = fixture.dids,
            automaticHolderDid = if (fixture.automaticDid) ({ fixture.dids.getDefaultDid() }) else null,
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
