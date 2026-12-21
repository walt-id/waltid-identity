package id.walt.wallet2.handlers

import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

class ReleasedSessionStoreTest {
    @Test fun compiledReleasedImplementerRetainsSnapshotsWithoutTheAtomicCapability() = runTest {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/compat/ReleasedSessionStore.class.bin")).use { it.readBytes() }
        val store = object : ClassLoader(javaClass.classLoader) {
            fun instantiate() = defineClass("ReleasedSessionStore", bytes, 0, bytes.size)
                .getDeclaredConstructor().newInstance() as WalletIssuanceSessionStore
        }.instantiate()
        assertFalse(store is AtomicWalletIssuanceSessionStore)
        val original = WalletIssuanceSessionRecord("record", "session", WalletIssuanceSessionRecordKind.ACTIVE_SESSION, "review", 1)
        store.put(original)
        val runtime = WalletIssuanceSessionState("wallet", store)
        val replacement = original.copy(payload = "accepted", updatedAtEpochMilliseconds = 2)
        assertTrue(runtime.compareAndSet(original, replacement))
        assertFalse(runtime.compareAndSet(original, null))
        assertEquals(listOf(replacement), store.list())
        // A new runtime can read and update the snapshot; no cross-runtime exclusion is promised.
        assertTrue(WalletIssuanceSessionState("wallet", store).compareAndSet(replacement, null))
        assertNull(store.get(original.id))
    }

    @Test fun upgradeResumesOnlyAnUnclaimedRemoteDelivery() = runTest {
        val fixture = batchTestFixture(false)
        val key = fixture.keys.first()
        val jwk = key.legacyKey!!.getPublicKey().exportJWKObject()
        val pending = payload("remote")
            .replace("\"@keyId@\"", JsonPrimitive(key.keyId).toString())
            .replace("\"@publicJwk@\"", JsonPrimitive(jwk.toString()).toString())
        val credential = batchTestCredential(jwk)
        var polls = 0
        val http = batchTestClient(credential = { error("Unexpected issuance") }, deferred = {
            polls++
            assertEquals("released-transaction", it.getValue("transaction_id").jsonPrimitive.content)
            """{"credentials":[{"credential":"$credential"}]}"""
        })
        val records = InMemoryIssuanceSessionStore()
        fun reopen() = WalletIssuanceSessionService(fixture.wallet, httpClient = http, sessionStore = records,
            now = { Instant.fromEpochMilliseconds(4000) })

        val fields = Json.parseToJsonElement(pending).jsonObject
        val claimed = record(JsonObject(fields + ("claimed" to JsonPrimitive(true))).toString())
        records.put(claimed)
        val uncertain = reopen().listIssuanceContinuations().single()
        assertEquals(WalletIssuanceContinuationStatus.REMOTE_OUTCOME_UNCERTAIN, uncertain.status)
        assertEquals(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN,
            assertIs<WalletIssuanceOutcome.Failed>(reopen().resumeDeferred(uncertain.id)).error.code)
        assertEquals(claimed, records.list().single())
        assertEquals(0, polls)

        records.put(record(pending))
        val ready = reopen().listIssuanceContinuations().single()
        assertEquals(WalletIssuanceContinuationStatus.AWAITING_ISSUER, ready.status)
        val stored = assertIs<WalletIssuanceOutcome.Stored>(reopen().resumeDeferred(ready.id))
        assertEquals(stored.credentialIds.single(), fixture.store.listCredentials().toList().single().id)
        assertTrue(reopen().listIssuanceContinuations().isEmpty())
        assertEquals(WalletIssuanceErrorCode.INVALID_SESSION,
            assertIs<WalletIssuanceOutcome.Failed>(reopen().resumeDeferred(ready.id)).error.code)
        assertEquals(1, polls)
    }

    @Test fun upgradedBatchSkipsTheCommittedCardOnRestart() = runTest {
        val fixture = batchTestFixture(false)
        val records = InMemoryIssuanceSessionStore()
        records.put(record(payload("received")))
        val http = batchTestClient(credential = { error("Unexpected issuance") })
        fun reopen() = WalletIssuanceSessionService(fixture.wallet, httpClient = http, sessionStore = records)
        val delivery = reopen().listIssuanceContinuations().single()
        assertEquals(WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE, delivery.status)
        val saves = mutableListOf<String>()
        val partial = assertIs<WalletIssuanceOutcome.Failed>(reopen().resumeDeferred(delivery.id,
            onCredentialStored = {
                saves += it.id
                error("Interrupted after the first save")
            }))
        assertEquals(WalletIssuanceErrorCode.STORAGE, partial.error.code)
        assertEquals(saves.single(), partial.storedCredentialIds.single())
        val completed = assertIs<WalletIssuanceOutcome.Stored>(reopen().resumeDeferred(delivery.id,
            beforeCredentialsStored = { assertEquals(1, it) }, onCredentialStored = { saves += it.id }))
        assertEquals(2, saves.size)
        assertNotEquals(saves.first(), saves.last())
        assertEquals(saves, completed.credentialIds)
        assertEquals(saves.toSet(), fixture.store.listCredentials().toList().map { it.id }.toSet())
        assertTrue(records.list().isEmpty())
    }

    private fun payload(kind: String) =
        checkNotNull(javaClass.getResourceAsStream("/compat/$kind-1.3.1.json")).bufferedReader().use { it.readText() }

    private fun record(payload: String): WalletIssuanceSessionRecord {
        val fields = Json.parseToJsonElement(payload).jsonObject
        val id = fields.getValue("public").jsonObject.getValue("id").jsonPrimitive.content
        val session = fields.getValue("sessionId").jsonPrimitive.content
        return WalletIssuanceSessionRecord("deferred:$id", session, WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL, payload, 3000)
    }
}
