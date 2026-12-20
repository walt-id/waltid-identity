@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)

package id.walt.wallet2.status

import id.walt.credentials.status.Check
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.CredentialStatusEntry
import id.walt.credentials.status.CredentialStatusFreshness
import id.walt.credentials.status.CredentialStatusKind
import id.walt.credentials.status.CredentialStatusRefreshAction
import id.walt.credentials.status.Observation
import id.walt.credentials.status.StatusMeaning
import id.walt.credentials.status.StatusTestIssuer
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusProtocol
import id.walt.credentials.status.protocol
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import kotlinx.serialization.ExperimentalSerializationApi
import id.walt.credentials.status.TokenStatus
import id.walt.credentials.status.entries
import id.walt.credentials.status.failure
import id.walt.credentials.status.hasConflict
import id.walt.credentials.status.lastObservation
import id.walt.credentials.status.meaning
import id.walt.credentials.status.presentation
import id.walt.credentials.status.withFailure
import id.walt.credentials.formats.W3C11
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.webdatafetching.WebDataFetcherManager
import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.RequestEngineConfiguration
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi

class WalletCredentialStatusServiceTest {
    @Test
    fun rejectedStatusProxyDoesNotKeepTheCallerAlive() {
        val id = "wallet-credential-status"
        val proxy = RequestEngineConfiguration.SocksProxyConfiguration("proxy.invalid", 1080)
        val owner = Job()
        try {
            val settings = WebDataFetchingConfiguration(engine = RequestEngineConfiguration(proxy = proxy))
            WebDataFetcherManager.appendConfiguration(id, settings)
            val failure = assertFailsWith<IllegalArgumentException> {
                WalletCredentialStatusService(Wallet("wallet"), parentScope = CoroutineScope(owner)).close()
            }
            assertTrue(id in failure.message.orEmpty())
            owner.complete()
            assertTrue(owner.isCompleted)
        } finally {
            owner.cancel()
            WebDataFetcherManager.appendConfiguration(id, WebDataFetchingConfiguration.Default)
        }
    }

    @Test
    fun identifierListObservationSurvivesWalletServiceRestart() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val uri = "https://status.example/identifier-list"
        val identifier = byteArrayOf(1, 2, 3)
        val credential = StoredCredential("mdoc", issuer.credential(Status(identifierList =
            Status.IdentifierListInfo(identifier, UniformResourceIdentifier(uri)))))
        val store = Store().apply { addCredential(credential) }
        var requests = 0
        val body = issuer.identifierList(uri, listOf(identifier))
        HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(body, headers = headersOf(HttpHeaders.ContentType, "application/identifierlist+cwt")) }
        })).use { client ->
            fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
                now = { issuer.at }, trustPolicyId = "iso-identifier-list", parentScope = backgroundScope)
            service().use {
                it.refresh(mode = CredentialStatusRefreshMode.FORCE)
                assertEquals(StatusMeaning.REVOKED, it.snapshot().credentials.single().status.entries.single().meaning)
            }
            val persisted = assertNotNull(store.snapshots[credential.id])
            store.snapshots[credential.id] = Json.decodeFromString(Json.encodeToString(persisted))
            val before = requests
            service().use {
                val restored = it.snapshot().credentials.single().status.entries.single()
                assertEquals(StatusMeaning.REVOKED, restored.meaning)
                assertEquals(StatusProtocol.ISO_MSO_IDENTIFIER_LIST, restored.protocol)
                assertEquals(before, requests, "Reopening must use persisted evidence without fetching")
            }
        }
    }

    @Test
    fun defaultWalletReopensUnsupportedProofFailuresAndCanRefreshWithoutReissuing() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = StoredCredential("resident", issuer.credential())
        val store = Store().apply { addCredential(credential) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(issuer.list(), headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt")) }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, parentScope = backgroundScope)
        try {
            val unchecked = service().use {
                val entry = it.snapshot().credentials.single().status.entries.single()
                it.refresh(mode = CredentialStatusRefreshMode.FORCE)
                entry
            }
            val saved = assertNotNull(store.snapshots[credential.id])
            val observed = assertIs<CredentialStatusEntry.Token>(saved.metadata.entries.single())
            for (prior in listOf(observed, unchecked)) {
                store.snapshots[credential.id] = saved.copy(metadata = CredentialStatus.references(listOf(
                    prior.withFailure(CheckFailure.Reason.UNSUPPORTED_PROOF, at),
                )))
                at += 1.seconds
                service().use { reopened ->
                    val before = requests
                    val restored = reopened.snapshot().credentials.single()
                    assertEquals(CredentialStatusRefreshAction.CHECK, restored.presentation.action)
                    assertNull(restored.status.entries.single().failure)
                    assertEquals(prior.lastObservation()?.checkedAt, restored.status.entries.single().lastObservation()?.checkedAt)
                    assertEquals(before, requests, "Restore must remain local")
                    reopened.refresh(mode = CredentialStatusRefreshMode.FORCE)
                    assertEquals(before + 1, requests)
                    assertEquals(StatusMeaning.CLEAR, reopened.snapshot().credentials.single().status.entries.single().meaning)
                    assertEquals(credential, store.getCredential(credential.id), "Recovery must preserve the issued credential")
                }
            }
        } finally { client.close() }
    }

    @Test
    fun singleCredentialReadsUseDirectLookupAndKeepFirstStorePrecedence() = runTest {
        val credential = StoredCredential("resident", StatusTestIssuer.create().credential(), label = "first")
        val lookups = mutableListOf<Int>()
        fun store(index: Int, entry: StoredCredential? = null): WalletCredentialStore {
            val delegate = Store().apply { entry?.let { credentials[it.id] = it } }
            return object : WalletCredentialStore by delegate {
                override suspend fun getCredential(id: String): StoredCredential? {
                    lookups += index
                    return delegate.getCredential(id)
                }
                override suspend fun listCredentials() = error("A single-ID read must not enumerate unrelated credentials")
            }
        }
        val wallet = Wallet("wallet", credentialStores = listOf(store(0), store(1, credential), store(2, credential.copy(label = "second"))))
        val client = HttpClient(MockEngine { error("Local reads must not fetch issuer status") })
        try {
            WalletCredentialStatusService(wallet, client, parentScope = backgroundScope).use { service ->
                val read = assertNotNull(service.readCredential("resident"))
                assertEquals(WalletCredentialReference(1, "resident"), read.reference)
                assertEquals("first", read.credential.label)
                assertEquals(listOf(0, 1), lookups)
                lookups.clear()
                assertNull(service.readCredential("missing"))
                assertEquals(listOf(0, 1, 2), lookups)
            }
        } finally { client.close() }
    }

    @Test
    fun snapshotsDetachCollectionsValidateTheirTimeAndKeepStoreScopedIdentities() {
        val at = Instant.fromEpochSeconds(1_800_000_000)
        val first = WalletCredentialStatus(WalletCredentialReference(0, "same-id"), CredentialStatus.references(), at)
        val second = WalletCredentialStatus(WalletCredentialReference(1, "same-id"), CredentialStatus.references(), at)
        val records = mutableListOf(first, second)
        val active = mutableSetOf(first.reference, second.reference)
        val snapshot = WalletCredentialStatusSnapshot(at, records, active)
        records.clear(); active.clear()
        assertEquals(listOf(first, second), snapshot.credentials)
        assertEquals(setOf(first.reference, second.reference), snapshot.refreshing)
        runCatching { (snapshot.credentials as MutableList<WalletCredentialStatus>).clear() }
        runCatching { (snapshot.refreshing as MutableSet<WalletCredentialReference>).clear() }
        assertEquals(listOf(first, second), snapshot.credentials)
        assertEquals(setOf(first.reference, second.reference), snapshot.refreshing)
        assertFailsWith<IllegalArgumentException> { WalletCredentialStatusSnapshot(at, listOf(first, first)) }
        assertFailsWith<IllegalArgumentException> { WalletCredentialStatusSnapshot(at + 1.seconds, listOf(first)) }
    }

    private open class Store : WalletCredentialStore, CredentialStatusSnapshotStore {
        val credentials = linkedMapOf<String, StoredCredential>()
        val snapshots = mutableMapOf<String, PersistedCredentialStatus>()
        var beforeSave: (suspend (PersistedCredentialStatus) -> Unit)? = null
        var beforeCommit: (suspend (CredentialStatusStoredRecord) -> Unit)? = null
        override suspend fun getCredential(id: String) = credentials[id]
        override suspend fun listCredentials() = credentials.values.toList().asFlow()
        override suspend fun addCredential(entry: StoredCredential) { credentials[entry.id] = entry }
        override suspend fun removeCredential(id: String): Boolean { snapshots.remove(id); return credentials.remove(id) != null }
        private val records = mutableMapOf<String, CredentialStatusStoredRecord>()
        override suspend fun readCredentialStatusRecord(credentialId: String): CredentialStatusStoredRecord? {
            val saved = records[credentialId]
            val snapshot = snapshots[credentialId]
            if (saved?.snapshot == snapshot) return saved
            return CredentialStatusStoredRecord("injected-${snapshot.hashCode()}", snapshot).also { records[credentialId] = it }
        }
        override suspend fun compareAndSetCredentialStatus(credential: StoredCredential, expected: CredentialStatusStoredRecord?, updated: CredentialStatusStoredRecord): Boolean {
            beforeCommit?.invoke(updated)
            updated.snapshot?.let { beforeSave?.invoke(it) }
            if (credentials[credential.id]?.statusFingerprint() != credential.statusFingerprint() || readCredentialStatusRecord(credential.id) != expected) return false
            records[credential.id] = updated
            if (updated.snapshot == null) snapshots.remove(credential.id) else snapshots[credential.id] = updated.snapshot
            return true
        }
    }

    @Test
    fun detachedReviewBindsPolicySignedBytesAndCurrentManagedEvidenceWithoutNetworking() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = StoredCredential("resident", issuer.credential())
        val store = Store().apply { addCredential(credential) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var cacheControl = "no-store"
        var value = 0u
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(issuer.list(value, ttl = 600), headers = Headers.build {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    append(HttpHeaders.CacheControl, cacheControl)
                })
            }
        }))
        fun service(walletId: String = "wallet", policy: String? = "test-v1", managed: Boolean = true) = WalletCredentialStatusService(
            Wallet(walletId, credentialStores = listOf(if (managed) store else object : WalletCredentialStore by store {})),
            client, now = { at }, trustPolicyId = policy, parentScope = backgroundScope,
        )
        try {
            val detached = service().use { initial ->
                initial.refresh(mode = CredentialStatusRefreshMode.FORCE)
                initial.captureReviewState()
            }
            assertEquals(1, detached.recordCount)
            for (mismatch in listOf(service(walletId = "other"), service(policy = "other-policy"), service(policy = null))) {
                mismatch.use { assertFailsWith<CredentialStatusReviewChangedException> { it.restoreReviewState(detached) } }
            }
            // A later ordinary request's managed write must take precedence over the old clear review.
            at += 31.seconds; cacheControl = "max-age=600"; value = 1u
            service().use { it.refresh(mode = CredentialStatusRefreshMode.FORCE) }
            service().use { restored ->
                restored.restoreReviewState(detached)
                assertEquals(CredentialStatusKind.INVALID, restored.snapshot().credentials.single().presentation.kind)
            }
            assertEquals(2, requests)
            store.addCredential(credential.copy(credential = issuer.credential(index = 1)))
            service().use { replaced ->
                replaced.restoreReviewState(detached)
                assertEquals(CredentialStatusKind.NOT_CHECKED, replaced.snapshot().credentials.single().presentation.kind)
            }
            assertEquals(2, requests, "Restoring a review must remain local")
            // Custom adapters without snapshot storage also retain evidence only for this active review.
            val custom = service(managed = false).use { initial ->
                initial.refresh(mode = CredentialStatusRefreshMode.FORCE)
                initial.captureReviewState()
            }
            assertEquals(1, custom.recordCount)
            service(managed = false).use { reopened ->
                reopened.restoreReviewState(custom)
                assertEquals(CredentialStatusKind.INVALID, reopened.snapshot().credentials.single().presentation.kind)
            }
            assertEquals(3, requests)
        } finally { client.close() }
    }

    @Test
    fun outOfOrderServicesCannotReplaceNewerDurableEvidence() = runTest {
        for (policy in listOf("test-v1", null)) {
            val issuer = StatusTestIssuer.create()
            val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
            var at = Instant.fromEpochSeconds(1_800_000_000)
            var body = issuer.list()
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler {
                    respond(body, headers = Headers.build {
                        append(HttpHeaders.ContentType, "application/statuslist+jwt")
                        append(HttpHeaders.CacheControl, "max-age=600")
                    })
                }
            }))
            fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
                now = { at }, trustPolicyId = policy, parentScope = backgroundScope)
            val waiting = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            store.beforeSave = { snapshot ->
                if (snapshot.metadata.entries.single().meaning == StatusMeaning.CLEAR) {
                    waiting.complete(Unit)
                    resume.await()
                }
            }
            val first = service()
            val second = service()
            try {
                val older = async { first.refresh(mode = CredentialStatusRefreshMode.FORCE) }
                waiting.await()
                at += 1.seconds
                body = issuer.list(value = 1u)
                second.refresh(mode = CredentialStatusRefreshMode.FORCE)
                resume.complete(Unit)
                val result = older.await().single()
                assertEquals(if (policy == null) CredentialStatusRefreshOutcome.DEFERRED else CredentialStatusRefreshOutcome.COMPLETED,
                    result.outcome, "A stable policy is required to merge another service's current evidence")
                if (policy == null) assertTrue(result.status.presentation(at).lastKnown,
                    "Evidence from an unknown policy remains historical after contention")
                service().use { cold ->
                    assertEquals(CredentialStatusKind.INVALID, cold.snapshot().credentials.single().presentation.kind)
                }
            } finally { first.close(); second.close(); client.close() }
        }
    }

    @Test
    fun deletionAtTheAtomicCommitReportsRemovedRatherThanDeferred() = runTest {
        val issuer = StatusTestIssuer.create()
        val at = Instant.fromEpochSeconds(1_800_000_000)
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        val client = HttpClient(MockEngine { respond(issuer.list(), headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt")) })
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        store.beforeSave = { store.removeCredential("resident") }
        try {
            assertEquals(CredentialStatusRefreshOutcome.REMOVED, service.refresh(mode = CredentialStatusRefreshMode.FORCE).single().outcome)
            assertTrue(service.snapshot().credentials.isEmpty())
            assertTrue(store.snapshots.isEmpty())
        } finally { service.close(); client.close() }
    }

    @Test
    fun delayedNoStorePurgeCannotEraseANewerCacheableObservation() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var body = issuer.list()
        var cache = "max-age=600"
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt"); append(HttpHeaders.CacheControl, cache)
            }) }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        val first = service()
        val second = service()
        try {
            first.refresh(mode = CredentialStatusRefreshMode.FORCE)
            at += 1.seconds
            body = issuer.list(value = 1u)
            cache = "no-store"
            val waiting = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            store.beforeCommit = { if (it.snapshot == null) { waiting.complete(Unit); resume.await() } }
            val purge = async { first.refresh(mode = CredentialStatusRefreshMode.FORCE) }
            waiting.await()
            at += 1.seconds
            body = issuer.list()
            cache = "max-age=600"
            second.refresh(mode = CredentialStatusRefreshMode.FORCE)
            resume.complete(Unit)
            purge.await()
            service().use { cold ->
                val entry = cold.snapshot().credentials.single().status.entries.single()
                assertEquals(StatusMeaning.CLEAR, entry.meaning)
                assertEquals(at, entry.lastObservation()!!.checkedAt)
            }
        } finally { first.close(); second.close(); client.close() }
    }

    @Test
    fun reviewGuardReconcilesStatusCommittedByAnotherServiceWithoutIssuerNetworking() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var body = issuer.list()
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(body, headers = Headers.build {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    append(HttpHeaders.CacheControl, "max-age=600")
                })
            }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        val presenting = service()
        val refreshing = service()
        try {
            presenting.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val reviewed = presenting.snapshot().credentials.single().presentation.advisoryRevision
            val guard = presenting.reviewGuard(setOf("resident"), mapOf("resident" to reviewed))
            guard.check()

            at += 1.seconds
            body = issuer.list(value = 1u)
            refreshing.refresh(mode = CredentialStatusRefreshMode.FORCE)

            assertFailsWith<CredentialStatusReviewChangedException> { guard.check() }
            assertEquals(CredentialStatusKind.INVALID, presenting.readCredential("resident")!!.presentation.kind)
            assertEquals(2, requests, "Guard and credential reads only reconcile locally stored evidence")
        } finally { presenting.close(); refreshing.close(); client.close() }
    }

    @Test
    fun anotherWritersClearRetiresTheReviewAndRequiresListRevalidation() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var restricted = false
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(issuer.list(if (restricted) 1u else 0u, ttl = 600), headers = Headers.build {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    append(HttpHeaders.CacheControl, if (restricted) "no-store" else "max-age=600")
                })
            }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        client.use {
            service().use { presenting ->
                presenting.refresh()
                val clear = presenting.snapshot().credentials.single().presentation
                assertEquals(CredentialStatusKind.CHECKED, clear.kind)
                val guard = presenting.reviewGuard(setOf("resident"), mapOf("resident" to clear.advisoryRevision))
                guard.check()
                restricted = true
                at += 1.seconds
                service().use { other ->
                    other.refresh(mode = CredentialStatusRefreshMode.FORCE)
                    assertEquals(CredentialStatusKind.INVALID, other.snapshot().credentials.single().presentation.kind)
                }
                assertNull(assertNotNull(store.readCredentialStatusRecord("resident")).snapshot)
                assertFailsWith<CredentialStatusReviewChangedException> { guard.check() }
                assertEquals(CredentialStatusKind.NOT_CHECKED, presenting.readCredential("resident")!!.presentation.kind)
                assertEquals(CredentialStatusKind.NOT_CHECKED, presenting.snapshot().credentials.single().presentation.kind)
                assertEquals(2, requests)
                presenting.refresh()
                assertEquals(3, requests)
                assertEquals(CredentialStatusKind.INVALID, presenting.snapshot().credentials.single().presentation.kind)
                service().use { cold ->
                    assertEquals(CredentialStatusKind.NOT_CHECKED, cold.snapshot().credentials.single().presentation.kind)
                }
            }
        }
    }

    @Test
    fun aClearedRowCannotJoinAListFetchStartedBeforeItsClear() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.credential()
        val store = Store().apply {
            addCredential(StoredCredential("a", credential))
            addCredential(StoredCredential("b", credential))
        }
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                val order = ++requests
                if (order == 2) { waiting.complete(Unit); resume.await() }
                respond(issuer.list(if (order <= 2) 0u else 1u, ttl = 600), headers = Headers.build {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    append(HttpHeaders.CacheControl, if (order <= 2) "max-age=600" else "no-store")
                })
            }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochSeconds(1_800_000_000) }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        val a = setOf(WalletCredentialReference(0, "a"))
        val b = setOf(WalletCredentialReference(0, "b"))
        client.use {
            service().use { foreground ->
                foreground.refresh(b)
                val older = async { foreground.refresh(a, CredentialStatusRefreshMode.FORCE) }
                waiting.await()
                service().use { writer -> writer.refresh(b, CredentialStatusRefreshMode.FORCE) }
                val afterClear = async { foreground.refresh(b) }
                runCurrent()
                resume.complete(Unit)
                older.await()
                afterClear.await()
                assertEquals(CredentialStatusKind.INVALID, foreground.readCredential("b")!!.presentation.kind)
                assertNull(assertNotNull(store.readCredentialStatusRecord("b")).snapshot)
                assertEquals(4, requests)
            }
        }
    }

    @Test
    fun aPartialClearWinsEvenWhenAnotherRefreshAndSnapshotOverlapIt() = runTest {
        val issuer = StatusTestIssuer.create()
        val sibling = buildJsonObject {
            put("id", "${issuer.uri}#1")
            put("type", "BitstringStatusListEntry")
            put("statusPurpose", "revocation")
            put("statusListIndex", "1")
            put("statusListCredential", issuer.uri)
        }
        val credential = StoredCredential("resident", issuer.w3cCredential(extraEntries = listOf(sibling)))
        val store = Store().apply { addCredential(credential) }
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var stall = false
        val body = issuer.w3cList()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                if (stall) { waiting.complete(Unit); resume.await() }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/vc+jwt"))
            }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochSeconds(1_800_000_000) }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        try {
            service.refresh()
            val before = assertNotNull(store.readCredentialStatusRecord("resident"))
            val snapshot = assertNotNull(before.snapshot)
            assertEquals(listOf(StatusMeaning.CLEAR, StatusMeaning.CLEAR), snapshot.metadata.entries.map { it.meaning })
            stall = true
            val earlier = async { service.refresh(mode = CredentialStatusRefreshMode.FORCE) }
            waiting.await()
            val partial = CredentialStatusStoredRecord("other-writer",
                snapshot.copy(metadata = CredentialStatus.references(snapshot.metadata.entries.take(1))))
            assertTrue(store.compareAndSetCredentialStatus(credential, before, partial))
            assertEquals(listOf(StatusMeaning.CLEAR, null), service.snapshot().credentials.single().status.entries.map { it.meaning })
            resume.complete(Unit)
            assertEquals(CredentialStatusRefreshOutcome.DEFERRED, earlier.await().single().outcome)
            assertEquals(partial, store.readCredentialStatusRecord("resident"))
        } finally { resume.complete(Unit); service.close(); client.close() }
    }

    @Test
    fun reconcilingAnOlderStoreWritePreservesNewerInstanceOwnedNoStoreEvidence() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var body = issuer.list()
        var cacheControl = "max-age=600"
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(body, headers = Headers.build {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    append(HttpHeaders.CacheControl, cacheControl)
                })
            }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val older = store.snapshots.getValue("resident")
            at += 1.seconds
            body = issuer.list(value = 1u)
            cacheControl = "no-store"
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val latest = service.snapshot().credentials.single()
            assertEquals(CredentialStatusKind.INVALID, latest.presentation.kind)
            assertTrue(store.snapshots.isEmpty())

            // A slower independent writer can finish an older check after this instance's refresh.
            store.snapshots["resident"] = older
            val reconciled = service.snapshot().credentials.single()
            assertEquals(latest.status, reconciled.status)
            service.reviewGuard(setOf("resident"), mapOf("resident" to latest.presentation.advisoryRevision)).check()
            assertEquals(2, requests)
            assertEquals(older, store.snapshots.getValue("resident"), "A read must not persist instance-only evidence")
        } finally { service.close(); client.close() }
    }

    @Test
    fun failedRefreshCannotPersistRetainedNoStoreEvidenceButANewCacheableObservationCan() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var body = issuer.list(value = 1u)
        var response = HttpStatusCode.OK
        var cacheControl = "no-store"
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, response, Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt")
                append(HttpHeaders.CacheControl, cacheControl)
            }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val observed = service.snapshot().credentials.single().status.entries.single().lastObservation()
            assertTrue(store.snapshots.isEmpty())

            at += 1.seconds
            response = HttpStatusCode.ServiceUnavailable
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val retained = service.snapshot().credentials.single().status.entries.single()
            assertEquals(CheckFailure.Reason.TRANSPORT, retained.failure)
            assertEquals(observed, retained.lastObservation())
            assertTrue(store.snapshots.isEmpty(), "Failure cannot make the retained no-store observation persistable")

            at += 1.seconds
            response = HttpStatusCode.OK
            cacheControl = "max-age=600"
            body = issuer.list()
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertEquals(StatusMeaning.CLEAR, store.snapshots.values.single().metadata.entries.single().meaning)
        } finally { service.close(); client.close() }
    }

    @Test
    fun cacheableConflictingResponseCannotPersistAnEarlierNoStoreObservation() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.w3cCredential())) }
        var at = Instant.fromEpochSeconds(1_800_000_000)
        var body = issuer.w3cList(value = 1u)
        var cacheControl = "no-store"
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/vc+jwt")
                append(HttpHeaders.CacheControl, cacheControl)
            }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val observed = service.snapshot().credentials.single().status.entries.single().lastObservation()
            at += 1.seconds
            cacheControl = "max-age=600"
            body = issuer.w3cList()
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val conflict = service.snapshot().credentials.single().status.entries.single()
            assertTrue(conflict.hasConflict)
            assertEquals(observed, conflict.lastObservation())
            assertTrue(store.snapshots.isEmpty(), "A new cacheable response cannot change the retained observation's storage policy")
        } finally { service.close(); client.close() }
    }

    @Test
    fun retryingABoundedBatchReachesDeferredCredentialsEvenWhenEarlierListsExpireImmediately() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store()
        for (id in listOf("first", "second", "third")) store.addCredential(StoredCredential(id, issuer.credential()))
        val body = issuer.list(ttl = 1)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt"); append(HttpHeaders.CacheControl, "no-store, max-age=0")
            }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochMilliseconds(1_800_000_000_000 + testScheduler.currentTime) }, parentScope = backgroundScope)
        try {
            val completed = mutableSetOf<String>()
            repeat(3) {
                val result = service.refresh(maxItems = 1)
                completed += result.single { it.outcome == CredentialStatusRefreshOutcome.COMPLETED }.reference.credentialId
                assertEquals(2, result.count { it.outcome == CredentialStatusRefreshOutcome.DEFERRED })
                advanceTimeBy(1000)
            }
            assertEquals(setOf("first", "second", "third"), completed)
        } finally { service.close(); client.close() }
    }

    @Test
    fun irreversibleW3cResultsAreRetainedWhileSuspensionAndTokenInvalidCanClear() = runTest {
        val issuer = StatusTestIssuer.create()
        for (purpose in listOf("revocation", "refresh", "suspension", "token")) {
            val token = purpose == "token"
            val store = Store().apply { addCredential(StoredCredential("resident",
                if (token) issuer.credential() else issuer.w3cCredential(purpose = purpose))) }
            var body = if (token) issuer.list(value = 1u) else issuer.w3cList(value = 1u, purpose = purpose)
            var at = Instant.fromEpochSeconds(1_800_000_000)
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { respond(body, headers = Headers.build {
                    append(HttpHeaders.ContentType, if (token) "application/statuslist+jwt" else "application/vc+jwt")
                }) }
            }))
            val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
                now = { at }, trustPolicyId = "test-v1", parentScope = backgroundScope)
            try {
                service.refresh(mode = CredentialStatusRefreshMode.FORCE)
                val original = service.snapshot().credentials.single().status.entries.single().lastObservation()!!
                body = if (token) issuer.list() else issuer.w3cList(purpose = purpose)
                at += 1.seconds
                service.refresh(mode = CredentialStatusRefreshMode.FORCE)
                val updated = service.snapshot().credentials.single().status.entries.single()
                if (purpose in listOf("revocation", "refresh")) {
                    val conflict = assertIs<Check.Conflict<*>>(assertIs<CredentialStatusEntry.Bitstring>(updated).check, purpose)
                    assertEquals(original, conflict.retained, purpose)
                    assertEquals(original, store.snapshots.values.single().metadata.entries.single().lastObservation(), purpose)
                } else {
                    assertEquals(StatusMeaning.CLEAR, updated.meaning, purpose)
                }
            } finally { service.close(); client.close() }
        }
    }

    @Test
    fun localReadsPreserveCallerMetadataAndFailedRefreshKeepsThePriorObservation() = runTest {
        val issuer = StatusTestIssuer.create()
        val signed = assertIs<W3C11>(issuer.credential())
        val entry = StoredCredential("resident", signed.copy(credentialData = JsonObject(signed.credentialData - "status")),
            metadata = buildJsonObject { put("custom", "retained") })
        val store = Store().apply { addCredential(entry) }
        var body = issuer.list(value = 1u)
        var status = HttpStatusCode.OK
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(body, status, Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt"); append(HttpHeaders.CacheControl, "max-age=600")
            }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochMilliseconds(1_800_000_000_000 + testScheduler.currentTime) },
            trustPolicyId = "test-direct-trust-v1", parentScope = backgroundScope)
        try {
            val read = service.readCredentials().single()
            assertEquals(entry.metadata, read.credential.metadata)
            assertEquals(CredentialStatusKind.NOT_CHECKED, read.presentation.kind)
            assertEquals(0, requests)
            assertEquals(Instant.fromEpochMilliseconds(1_800_000_000_000), service.snapshot().nextRefreshAt)
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val first = service.snapshot().credentials.single().status.entries.single().lastObservation()!!
            assertEquals(first.freshUntil, service.snapshot().nextRefreshAt)
            status = HttpStatusCode.ServiceUnavailable
            advanceTimeBy(1000)
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val failedEntry = assertIs<CredentialStatusEntry.Token>(service.snapshot().credentials.single().status.entries.single())
            val failed = assertIs<Check.Failed<TokenStatus>>(failedEntry.check)
            assertEquals(CheckFailure.Reason.TRANSPORT, failed.cause)
            assertEquals<Observation<*>?>(first, failed.previous)
            assertEquals(failed.attemptedAt + 30.seconds, service.snapshot().nextRefreshAt)
            assertEquals(entry.metadata, service.readCredentials().single().credential.metadata)
            assertEquals(StatusMeaning.INVALID, failedEntry.meaning)
            assertEquals(2, requests)
            val malformedProjection = assertIs<W3C11>(entry.credential).copy(
                credentialData = JsonObject(entry.credential.credentialData + ("status" to JsonPrimitive(true))))
            store.credentials[entry.id] = entry.copy(credential = malformedProjection)
            advanceTimeBy(1000)
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val retained = assertIs<CredentialStatusEntry.Token>(service.snapshot().credentials.single().status.entries.single())
            val latestFailure = assertIs<Check.Failed<TokenStatus>>(retained.check)
            assertEquals(CheckFailure.Reason.TRANSPORT, latestFailure.cause)
            assertEquals<Observation<*>?>(first, latestFailure.previous,
                "Projection drift must not erase the original canonical evidence after a failed refresh")
            assertEquals(StatusMeaning.INVALID, retained.meaning)
            assertEquals(3, requests, "A malformed projection must not suppress the canonical signed reference")
        } finally { service.close(); client.close() }
    }

    @Test
    fun freshnessExpiryEmitsWithoutNetworkAndRestartRequiresTheSameTrustPolicy() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        val body = issuer.list(ttl = 30)
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt"); append(HttpHeaders.CacheControl, "max-age=600")
            }) }
        }))
        fun service(policy: String?) = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochMilliseconds(1_800_000_000_000 + testScheduler.currentTime) },
            trustPolicyId = policy, parentScope = backgroundScope)
        val initial = service("policy-v1")
        try {
            initial.refresh()
            val same = service("policy-v1")
            assertEquals(CredentialStatusFreshness.FRESH, same.snapshot().credentials.single().presentation.freshness)
            same.close()
            val changed = service("policy-v2")
            assertEquals(CredentialStatusFreshness.STALE, changed.snapshot().credentials.single().presentation.freshness)
            changed.close()
            val unknown = service(null)
            assertEquals(CredentialStatusFreshness.STALE, unknown.snapshot().credentials.single().presentation.freshness)
            unknown.close()
            val values = async { initial.observe().take(2).toList() }
            runCurrent()
            advanceTimeBy(30_001); runCurrent()
            val snapshots = values.await()
            assertEquals(CredentialStatusFreshness.FRESH, snapshots.first().credentials.single().presentation.freshness)
            assertEquals(CredentialStatusKind.OUT_OF_DATE, snapshots.last().credentials.single().presentation.kind)
            assertEquals(1, requests)
        } finally { initial.close(); client.close() }
    }

    @Test
    fun deletingCredentialOrDetachingStoreDuringRefreshCannotPersistAResult() = runTest {
        val issuer = StatusTestIssuer.create()
        val body = issuer.list()
        for (detachStore in listOf(false, true)) {
            val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
            val stores = mutableListOf<WalletCredentialStore>(store)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { entered.complete(Unit); release.await(); respond(body,
                    headers = Headers.build { append(HttpHeaders.ContentType, "application/statuslist+jwt") }) }
            }))
            val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = stores), client, parentScope = backgroundScope)
            try {
                val work = async { service.refresh(mode = CredentialStatusRefreshMode.FORCE) }
                entered.await()
                if (detachStore) stores.clear() else store.removeCredential("resident")
                release.complete(Unit)
                assertEquals(CredentialStatusRefreshOutcome.REMOVED, work.await().single().outcome)
                assertTrue(store.snapshots.isEmpty())
                assertTrue(service.snapshot().credentials.isEmpty())
            } finally { service.close(); client.close() }
        }
    }

    @Test
    fun pruningADeletedRecordDoesNotCancelItsSiblingOrRestoreItsEvidence() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store()
        for (id in listOf("removed", "retained")) store.addCredential(StoredCredential(id, issuer.credential()))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                entered.complete(Unit)
                release.await()
                respond(issuer.list(), headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
            }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochSeconds(1_800_000_000) }, parentScope = backgroundScope)
        try {
            val work = async { service.refresh() }
            entered.await()
            store.removeCredential("removed")
            assertEquals("retained", service.snapshot().credentials.single().reference.credentialId)
            release.complete(Unit)
            assertEquals(mapOf("removed" to CredentialStatusRefreshOutcome.REMOVED,
                "retained" to CredentialStatusRefreshOutcome.COMPLETED),
                work.await().associate { it.reference.credentialId to it.outcome })
            assertEquals(setOf("retained"), store.snapshots.keys)
            assertFailsWith<IllegalArgumentException> { service.refresh(setOf(WalletCredentialReference(0, "removed"))) }
        } finally { release.complete(Unit); service.close(); client.close() }
    }

    @Test
    fun removalBetweenSelectionAndAdmissionIsAnItemOutcome() = runTest {
        lateinit var service: WalletCredentialStatusService
        val issuer = StatusTestIssuer.create()
        val store = object : Store() {
            override suspend fun readCredentialStatusRecord(credentialId: String): CredentialStatusStoredRecord? {
                if (credentialId == "b" && removeCredential("a")) service.snapshot()
                return super.readCredentialStatusRecord(credentialId)
            }
        }
        for (id in listOf("a", "b")) store.addCredential(StoredCredential(id, issuer.credential()))
        val body = issuer.list()
        val client = HttpClient(MockEngine { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt")) })
        service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochSeconds(1_800_000_000) }, parentScope = backgroundScope)
        try {
            assertEquals(listOf(CredentialStatusRefreshOutcome.REMOVED, CredentialStatusRefreshOutcome.COMPLETED),
                service.refresh().map { it.outcome })
            assertEquals(setOf("b"), store.snapshots.keys)
        } finally { service.close(); client.close() }
    }

    @Test
    fun statusPagesCanBeShortButCannotRepeatIds() = runTest {
        var repeat = false
        val store = object : Store(), CredentialStatusInventory {
            override suspend fun statusPage(afterId: String?, limit: Int): List<CredentialStatusInput> =
                when (if (repeat) null else afterId) {
                    null -> listOf(CredentialStatusInput.Unreadable("a"))
                    "a" -> listOf(CredentialStatusInput.Unreadable("b"))
                    else -> emptyList()
                }
            override suspend fun readStatusInput(id: String) = error("Page already contains its inputs")
            override suspend fun acknowledgeStatusNotice(credentialId: String, version: String) = error("No notices")
            override suspend fun compareAndSetCredentialStatusAndNotice(
                credential: StoredCredential, expected: CredentialStatusStoredRecord?, updated: CredentialStatusStoredRecord,
                transition: (CredentialStatusNoticeState?) -> CredentialStatusNoticeState?,
            ) = error("Unreadable rows cannot be refreshed")
        }
        WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), parentScope = backgroundScope).use { service ->
            assertEquals(listOf("a", "b"), service.snapshot().credentials.map { it.reference.credentialId })
            val results = service.refresh()
            assertEquals(listOf("a", "b"), results.map { it.reference.credentialId })
            assertTrue(results.all { it.status is CredentialStatus.DiscoveryFailed })
            repeat = true
            assertFailsWith<IllegalStateException> { service.snapshot() }
            assertFailsWith<IllegalStateException> { service.refresh() }
        }
    }

    @Test
    fun cancellingOneOwnerDoesNotCancelACoalescedRequestForAnother() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        val body = issuer.list()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; entered.complete(Unit); release.await(); respond(body,
                headers = Headers.build { append(HttpHeaders.ContentType, "application/statuslist+jwt") }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client, parentScope = backgroundScope)
        try {
            val first = async { service.refresh(mode = CredentialStatusRefreshMode.FORCE) }
            entered.await()
            val second = async { service.refresh(mode = CredentialStatusRefreshMode.FORCE) }
            runCurrent()
            first.cancelAndJoin()
            release.complete(Unit)
            assertEquals(CredentialStatusRefreshOutcome.COMPLETED, second.await().single().outcome)
            assertEquals(1, requests)
        } finally { service.close(); client.close() }
    }
    @Test
    fun observerSeesCredentialAddedDuringInitialReadWithoutAnotherNotification() = runTest {
        val added = StoredCredential("new", StatusTestIssuer.create().credential())
        lateinit var wallet: Wallet
        val store = object : Store() {
            override suspend fun listCredentials() = super.listCredentials().also {
                // Commit after capturing the empty inventory, before returning it to the observer.
                if (credentials.isEmpty()) wallet.addCredential(added)
            }
        }
        wallet = Wallet("wallet", credentialStores = listOf(store))
        val service = WalletCredentialStatusService(wallet, parentScope = backgroundScope)
        wallet.attachCredentialStatusService(service)
        val lastSnapshot = async { service.observe().last() }
        try {
            runCurrent()
        } finally {
            service.close()
        }
        assertEquals(listOf(added.id), lastSnapshot.await().credentials.map { it.reference.credentialId })
    }

    @Test
    fun noStorePurgesTheManagedSnapshotAndClosingFinishesObservers() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        val body = issuer.list()
        var cacheControl = "max-age=600"
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = Headers.build {
                append(HttpHeaders.ContentType, "application/statuslist+jwt"); append(HttpHeaders.CacheControl, cacheControl)
            }) }
        }))
        val wallet = Wallet("wallet", credentialStores = listOf(store))
        val service = WalletCredentialStatusService(wallet, client, now = { Instant.fromEpochSeconds(1_800_000_000) }, trustPolicyId = "test-v1", parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertTrue(store.snapshots.isNotEmpty())
            cacheControl = "no-store"
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertTrue(store.snapshots.isEmpty())
            val reopened = WalletCredentialStatusService(wallet, client, trustPolicyId = "test-v1", parentScope = backgroundScope)
            assertEquals(CredentialStatusKind.NOT_CHECKED, reopened.snapshot().credentials.single().presentation.kind)
            reopened.close()
            val observer = async { service.observe().toList() }
            runCurrent()
            service.close(); runCurrent()
            assertTrue(observer.isCompleted)
            assertTrue(observer.await().isNotEmpty())
        } finally { service.close(); client.close() }
    }

    @Test
    fun reviewedWarningsIgnoreNewCheckTimesButDetectASelectedFreshnessChange() = runTest {
        val issuer = StatusTestIssuer.create()
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential())) }
        val body = issuer.list(ttl = 30)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = Headers.build { append(HttpHeaders.ContentType, "application/statuslist+jwt") }) }
        }))
        var at = Instant.fromEpochSeconds(1_800_000_000)
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client, now = { at }, parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val rendered = service.snapshot().credentials.single().presentation.advisoryRevision
            val guard = service.reviewGuard(setOf("resident"), mapOf("resident" to rendered, "unselected" to "ignored"))
            at += Duration.parse("1s")
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            guard.check()
            at += Duration.parse("31s")
            assertFailsWith<CredentialStatusReviewChangedException> { guard.check() }
            service.reviewGuard(setOf("resident"), mapOf("resident" to service.snapshot().credentials.single().presentation.advisoryRevision)).check()
        } finally { service.close(); client.close() }
    }

    @Test
    fun notYetValidBecomesDueAtItsStartWithoutTreatingItAsExpired() = runTest {
        val issuer = StatusTestIssuer.create()
        val start = Instant.fromEpochSeconds(1_800_000_060)
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.credential(validFrom = start.epochSeconds))) }
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(issuer.list(), headers = Headers.build { append(HttpHeaders.ContentType, "application/statuslist+jwt") }) }
        }))
        val service = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { Instant.fromEpochMilliseconds(1_800_000_000_000 + testScheduler.currentTime) }, parentScope = backgroundScope)
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val waiting = service.snapshot()
            assertEquals(CheckFailure.NotYetValid(start), waiting.credentials.single().presentation.failure)
            assertEquals(CredentialStatusRefreshAction.NONE, waiting.credentials.single().presentation.action)
            assertEquals(start, waiting.nextRefreshAt)
            assertEquals(0, requests)
            assertEquals(CredentialStatusRefreshOutcome.UNCHANGED, service.refresh(mode = CredentialStatusRefreshMode.FORCE).single().outcome)
            val snapshots = async { service.observe().take(2).toList() }
            runCurrent(); advanceTimeBy(60_001); runCurrent()
            assertEquals(CredentialStatusRefreshAction.RETRY, snapshots.await().last().credentials.single().presentation.action)
            service.refresh()
            assertEquals(1, requests)
            assertEquals(CredentialStatusKind.CHECKED, service.snapshot().credentials.single().presentation.kind)
        } finally { service.close(); client.close() }
    }

    @Test
    fun restoreRejectsAnOldSchemaAndSameIdEvidenceWithADifferentProtocolOrPurpose() = runTest {
        val issuer = StatusTestIssuer.create()
        val at = Instant.fromEpochSeconds(1_800_000_000)
        val store = Store().apply { addCredential(StoredCredential("resident", issuer.w3cCredential())) }
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { requests++; respond(issuer.w3cList(), headers = Headers.build { append(HttpHeaders.ContentType, "application/vc+jwt") }) }
        }))
        fun service() = WalletCredentialStatusService(Wallet("wallet", credentialStores = listOf(store)), client,
            now = { at }, trustPolicyId = "stable-policy", parentScope = backgroundScope)
        val first = service()
        try { first.refresh(mode = CredentialStatusRefreshMode.FORCE) } finally { first.close() }
        val valid = assertNotNull(store.snapshots["resident"])
        val id = valid.metadata.entries.single().referenceId
        val wrongProtocol = Json.decodeFromString(CredentialStatus.serializer(), """{"type":"references","entries":[{"type":"mso","referenceId":"$id","check":{"type":"observed","observation":{"value":"REVOKED","checkedAt":"$at","freshUntil":"$at"}}}]}""")
        val wrongPurpose = Json.decodeFromString(CredentialStatus.serializer(), Json.encodeToString(CredentialStatus.serializer(), valid.metadata)
            .replace("\"purpose\":\"revocation\"", "\"purpose\":\"suspension\""))
        assertNotEquals(valid.metadata, wrongPurpose)
        try {
            for (saved in listOf(valid.copy(schemaVersion = 1), valid.copy(metadata = wrongProtocol), valid.copy(metadata = wrongPurpose))) {
                store.snapshots["resident"] = saved
                val reopened = service()
                try { assertEquals(CredentialStatusKind.NOT_CHECKED, reopened.snapshot().credentials.single().presentation.kind) }
                finally { reopened.close() }
            }
            assertEquals(1, requests, "Restore and local reads must not contact the status endpoint")
        } finally { client.close() }
    }

}
