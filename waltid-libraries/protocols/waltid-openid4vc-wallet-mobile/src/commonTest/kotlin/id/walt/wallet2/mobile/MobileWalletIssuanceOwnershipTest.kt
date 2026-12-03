package id.walt.wallet2.mobile

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.handlers.*
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class MobileWalletIssuanceOwnershipTest {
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

            for (session in listOf(pending, fixture.wallet.startIssuance(request))) {
                val message = if (authorization) {
                    assertFailsWith<IllegalArgumentException> { fixture.wallet.beginAuthorizationIssuance(session.id) }.message
                } else {
                    val failure = assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123"))
                    assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
                    failure.error.message
                }
                assertContains(assertNotNull(message), "requires a supported DID")
            }
            assertEquals(0, fixture.tokenCalls)
            assertEquals(holder.did, fixture.dids.listDids().toList().single().did)
        }
    }

    @Test fun acceptedDidBindingSurvivesDisablingAutomaticSelectionOnRetry() = runTest {
        val fixture = fixture(InMemoryIssuanceSessionStore(), "did:key")
        val holder = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
        val session = fixture.wallet.startIssuance(request().copy(keyId = holder.keyId))
        repeat(2) {
            assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123"))
            fixture.automaticDid = false
            fixture.wallet = fixture.reopen()
        }
        assertEquals(2, fixture.tokenCalls)
    }

    @Test fun invalidSessionAndExcessCopiesDoNotGenerateKeys() = runTest {
        val fixture = fixture()
        assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance("missing", "123", listOf(selection(2))))
        val session = fixture.wallet.startIssuance(request())
        assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(3))))
        assertEquals(0, fixture.created)
        assertEquals(0, fixture.tokenCalls)
    }

    @Test fun validationFailureCleansOnlyNewKeysForBothGrants() = runTest {
        for (authorization in listOf(false, true)) {
            val fixture = fixture()
            val session = fixture.wallet.startIssuance(request(authorization))
            // The missing second binding fails core resolution after the first configuration's key was prepared.
            val selections = listOf(selection(1), MobileWalletCredentialSelection("other",
                MobileWalletCredentialHolders.Existing(listOf(MobileWalletHolderBinding("missing")))))
            if (authorization) assertFails { fixture.wallet.beginAuthorizationIssuance(session.id, selections) }
            else assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", selections))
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
            assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(2))))
            fixture.wallet = fixture.reopen()
        }
        assertEquals(2, fixture.created)
        assertEquals(2, fixture.tokenCalls)
        assertEquals(List<KeyUseAuthorizationPolicy>(2) { KeyUseAuthorizationPolicy.BiometricCurrentSet }, fixture.generatedPolicies)
        assertEquals(3, fixture.keys.listKeys().toList().size)
        assertTrue(fixture.dids.listDids().toList().isEmpty())
        assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(1))))
        assertEquals(2, fixture.created)
        assertEquals(2, fixture.tokenCalls)
    }

    @Test fun retryAfterRestartKeepsRequestedDidSeparateFromResolvedProof() = runTest {
        for (method in listOf("jwk", "did:key")) {
            val fixture = fixture(InMemoryIssuanceSessionStore(), method)
            val holders = MobileWalletCredentialHolders.Existing(fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key"))
            val selections = listOf(MobileWalletCredentialSelection("identity", holders))
            val session = fixture.wallet.startIssuance(request())
            repeat(2) {
                assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", selections))
                fixture.wallet = fixture.reopen()
            }
            assertEquals(2, fixture.tokenCalls, method)
        }
    }

    @Test fun olderAcceptedSelectionsCanBeRetriedWithoutChangingTheirProof() = runTest {
        for (method in listOf("jwk", "did:key")) {
            val records = InMemoryIssuanceSessionStore()
            val fixture = fixture(records, method)
            val holder = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
            val session = fixture.wallet.startIssuance(request().copy(keyId = holder.keyId, did = holder.did))
            suspend fun retry(binding: MobileWalletHolderBinding?) = fixture.wallet.continuePreAuthorizedIssuance(
                session.id, "123", binding?.let {
                    listOf(MobileWalletCredentialSelection("identity", MobileWalletCredentialHolders.Existing(listOf(it))))
                })
            retry(holder)
            assertEquals(1, fixture.tokenCalls)
            val row = records.list().single()
            val data = Json.parseToJsonElement(row.payload).jsonObject
            val item = data.getValue("selections").jsonArray.single().jsonObject
            // The previous writer copied the resolved proof key and verification method into the selection.
            val proof = item.getValue("bindings").jsonArray.single().jsonObject
            val binding = JsonObject(proof.filterKeys { it == "keyId" || it == "did" }.filterValues { it != JsonNull })
            val selection = JsonObject(item.getValue("selection").jsonObject + ("holderBindings" to JsonArray(listOf(binding))))
            val legacy = JsonObject(data + mapOf(
                "request" to JsonObject(data.getValue("request").jsonObject - "explicitDid"),
                "selections" to JsonArray(listOf(JsonObject(item + ("selection" to selection)))),
            ))
            records.put(row.copy(payload = legacy.toString()))
            fixture.automaticDid = false
            fixture.wallet = fixture.reopen()
            val other = fixture.wallet.createIssuanceHolderKeys(1, didMethod = "key").single()
            for (changed in listOf(other, holder.copy(did = other.did))) {
                val failure = assertIs<WalletIssuanceOutcome.Failed>(retry(changed))
                assertContains(failure.error.message, "Omit selections")
            }
            assertEquals(1, fixture.tokenCalls)
            retry(holder)
            assertEquals(2, fixture.tokenCalls, method)
            retry(holder.copy(did = null))
            assertEquals(3, fixture.tokenCalls, method)
            retry(null)
            assertEquals(4, fixture.tokenCalls, method)
        }
    }

    @Test fun cancellationDuringPreparationCleansKeysBeforeIssuerWork() = runTest {
        val fixture = fixture(afterGenerate = { if (it == 2) currentCoroutineContext().cancel() })
        val session = fixture.wallet.startIssuance(request())
        val operation = launch { fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(2))) }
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
            if (authorization) assertFails { fixture.wallet.beginAuthorizationIssuance(session.id, listOf(selection(2))) }
            else assertIs<WalletIssuanceOutcome.Failed>(fixture.wallet.continuePreAuthorizedIssuance(session.id, "123", listOf(selection(2))))
            assertTrue(attemptedCheckpoint)
            assertEquals(2, fixture.created)
            assertEquals(3, fixture.keys.listKeys().toList().size)
            assertTrue(fixture.dids.listDids().toList().isEmpty())
            assertEquals(0, fixture.tokenCalls)
        }
    }

    private fun selection(count: Int) = MobileWalletCredentialSelection("identity", MobileWalletCredentialHolders.NewKeys(count))

    private fun request(authorization: Boolean = false) = MobileWalletIssuanceRequest(
        offer = MobileWalletCredentialOffer.InlineJson("""{
            "credential_issuer":"https://issuer.example",
            "credential_configuration_ids":["identity","other"],
            "grants":${if (authorization) """{"authorization_code":{}}""" else """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code","tx_code":{"input_mode":"numeric","length":3}}}"""}
        }"""), keyId = "default",
    )

    private class Fixture(val keys: InMemoryMobileWalletKeyStore, val dids: InMemoryDidStore) {
        lateinit var wallet: MobileWallet
        lateinit var reopen: () -> MobileWallet
        var created = 0
        var automaticDid = true
        var tokenCalls = 0
        val generatedPolicies = mutableListOf<KeyUseAuthorizationPolicy>()
    }

    private suspend fun fixture(records: WalletIssuanceSessionStore? = null, bindingMethod: String = "jwk", afterGenerate: suspend (Int) -> Unit = {}): Fixture {
        val fixture = Fixture(InMemoryMobileWalletKeyStore(), InMemoryDidStore())
        suspend fun key(id: String) = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        ).also { fixture.keys.addCrypto2Key(it) }
        key("default")
        val configuration = """{"format":"dc+sd-jwt","vct":"identity","cryptographic_binding_methods_supported":["$bindingMethod"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}"""
        val client = HttpClient(MockEngine) {
            engine { addHandler { request ->
                val (body, status) = when (request.url.encodedPath) {
                    "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"https://issuer.example","credential_endpoint":"https://issuer.example/credential","batch_credential_issuance":{"batch_size":2},"credential_configurations_supported":{"identity":$configuration,"other":$configuration}}""" to HttpStatusCode.OK
                    "/.well-known/oauth-authorization-server" -> """{"issuer":"https://issuer.example","token_endpoint":"https://issuer.example/token","authorization_endpoint":"https://issuer.example/authorize","response_types_supported":["code"],"authorization_details_types_supported":["openid_credential"]}""" to HttpStatusCode.OK
                    "/token" -> {
                        fixture.tokenCalls++
                        """{"error":"invalid_grant"}""" to HttpStatusCode.BadRequest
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
