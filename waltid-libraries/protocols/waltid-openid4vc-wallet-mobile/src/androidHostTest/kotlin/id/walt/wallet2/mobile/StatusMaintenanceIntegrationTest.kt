package id.walt.wallet2.mobile

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.credentials.status.CredentialStatusFreshness
import id.walt.credentials.status.StatusMeaning
import id.walt.credentials.status.StatusTestIssuer
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.history.HistoryFacts
import id.walt.wallet2.history.HistoryLinks
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.HistoryReason
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenanceResult
import id.walt.wallet2.mobile.credentials.StatusMaintenanceEnrollmentStore
import id.walt.wallet2.mobile.credentials.StatusMaintenanceBinding
import id.walt.wallet2.mobile.credentials.managedCredentialStatusTrustPolicy
import id.walt.wallet2.mobile.credentials.runCredentialStatusMaintenance
import id.walt.wallet2.mobile.history.SqlWalletHistory
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.walt.wallet2.persistence.stores.SqlDelightStatusMaintenanceStore
import id.walt.wallet2.status.CredentialStatusCommit
import id.walt.wallet2.status.CredentialStatusInput
import id.walt.wallet2.status.CredentialStatusInventory
import id.walt.wallet2.status.CredentialStatusNoticeState
import id.walt.wallet2.status.CredentialStatusNoticeStore
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusRefreshOutcome
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.status.CredentialStatusSnapshotStore
import id.walt.wallet2.status.CredentialStatusStoredRecord
import id.walt.wallet2.status.StoredCredentialStatusInventory
import id.walt.wallet2.status.StoredCredentialStatusRow
import id.walt.wallet2.status.WalletCredentialStatusService
import id.walt.wallet2.status.WalletCredentialReference
import id.walt.wallet2.status.reviewGuard
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class StatusMaintenanceIntegrationTest {
    @Test
    fun maintenanceRecordsOnlyActualAggregateFetchesAndDefersWhenHistoryIsLocked() = withWallet {
        val issuer = add("first")
        store.addCredential(StoredCredential("another-card", issuer.credential(index = 1)))
        val key = ByteArray(32) { 17 }
        val history = SqlWalletHistory(queries, "review", key.copyOf())
        try {
            assertEquals(CredentialStatusMaintenanceResult.Deferred, wake(auditKey = { null }))
            assertTrue(requests.isEmpty())
            assertTrue(history.page("StatusListSync", null, 10).entries.isEmpty())

            wake(auditKey = { key.copyOf() })
            val fetched = history.page("StatusListSync", null, 10).entries.single()
            assertEquals(HistoryFacts(HistoryOutcome.Completed), fetched.facts)
            assertEquals(HistoryLinks(), fetched.links)
            wake(auditKey = { key.copyOf() })
            assertEquals(listOf(issuer.uri), requests)
            assertEquals(listOf(fetched), history.page("StatusListSync", null, 10).entries)

            val unavailable = add("unavailable")
            beforeResponse = { throw java.io.IOException("Synthetic failure") }
            wake(auditKey = { key.copyOf() })
            val events = history.page("StatusListSync", null, 10).entries
            assertEquals(listOf(issuer.uri, unavailable.uri), requests)
            assertEquals(listOf(HistoryFacts(HistoryOutcome.Failed, HistoryReason.NetworkUnavailable), fetched.facts),
                events.map { it.facts })
            assertEquals(HistoryLinks(), events.first().links)
        } finally {
            history.close()
        }
    }

    @Test
    fun coldWorkersMovePastNonRetainableEvidence() = withWallet {
        val first = add("a", cache = "no-store", value = 1u)
        val second = add("b")

        assertEquals(CredentialStatusMaintenanceResult.Finished(1, 0, 1), wake(1))
        assertEquals(CredentialStatusMaintenanceResult.Finished(1, 0, 0), wake(1))
        assertEquals(listOf(first.uri, second.uri), requests)
        assertNull(store.readCredentialStatus("a"))
        assertNotNull(store.readCredentialStatus("b"))
        assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
    }

    @Test
    fun anAttemptLimitAllowsScanningPastFreshEntries() = withWallet {
        add("a")
        add("b")
        assertEquals(2, assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).checked)
        // Finish a rotation at the third record, then wrap to the already fresh first two.
        add("c")
        assertEquals(1, assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).checked)
        store.removeCredential("c")
        add("c")
        assertEquals(CredentialStatusMaintenanceResult.Finished(1, 2, 0), wake(1))
    }

    @Test
    fun multiplePendingNoticesKeepCheckOrderAndAcknowledgeIndependently() = withWallet {
        add("z", value = 2u)
        add("a", value = 1u)
        val first = WalletCredentialReference(0, "z")
        val second = WalletCredentialReference(0, "a")
        val policy = managedCredentialStatusTrustPolicy()
        var now = Clock.System.now()
        fun openService() = WalletCredentialStatusService(
            Wallet("review", credentialStores = listOf(store)), client, now = { now }, trustPolicyId = policy,
        )
        openService().use { wallet ->
            wallet.refresh(setOf(first))
            now += 1.seconds
            wallet.refresh(setOf(second))
            val pending = wallet.snapshot().pendingNotices
            assertEquals(listOf(first, second), pending.map { it.reference })
            wallet.acknowledgeNotice(first, pending.first().version)
            assertEquals(listOf(pending.last()), wallet.snapshot().pendingNotices)
        }
        openService().use { wallet ->
            assertEquals(second, wallet.snapshot().pendingNotices.single().reference)
        }
    }

    @Test
    fun statusWorkIgnoresDisplayDataAndIsolatesAnUnreadableSignedRecord() = withWallet {
        val selected = add("a")
        val unrelated = add("b")
        add("c")
        driver.execute(null, "UPDATE credentials SET metadata = '[]' WHERE id = 'b'", 0)
        driver.execute(null, "UPDATE credentials SET serialized_credential = 'broken' WHERE id = 'c'", 0)

        service().use { foreground ->
            val status = foreground.selectedStatuses(setOf("a")).single()
            foreground.reviewGuard(setOf("a"), mapOf("a" to status.presentation.advisoryRevision)).check()
            assertEquals(CredentialStatusMaintenanceResult.Finished(3, 0, 0), wake())
            assertEquals(listOf(selected.uri, unrelated.uri), requests)
            assertEquals(3, foreground.snapshot().credentials.size)
        }
        assertNotNull(store.readCredentialStatus("b"))
        assertNull(store.readCredentialStatus("c"))
    }

    @Test
    fun approvalReusesStatusOnlyForTheCurrentStoredCredentialAndEvidence() = withWallet {
        val issuer = StatusTestIssuer.create("https://status.example/approved")
        val signed = issuer.sign(buildJsonObject {
            put("iss", issuer.did)
            put("exp", 4_000_000_000)
            put("vct", "urn:example:test")
            putJsonObject("status") {
                putJsonObject("status_list") {
                    put("idx", 0)
                    put("uri", issuer.uri)
                }
            }
        }, "dc+sd-jwt") + "~"
        store.addCredential(StoredCredential("a", CredentialParser.detectAndParse(signed).second))
        setList(issuer, value = 0u)
        assertEquals(1, assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).checked)
        val inventory = CountingStatusInventory(store)

        fun writeFromAnotherConnection(raw: String) {
            open().use { other ->
                other.execute(null, "UPDATE credentials SET serialized_credential = ? WHERE id = 'a'", 1) {
                    bindString(0, raw)
                }
            }
        }

        val policy = managedCredentialStatusTrustPolicy()
        service(policy, inventory).use { foreground ->
            val displayed = foreground.snapshot().credentials.single().presentation
            assertEquals(CredentialStatusFreshness.FRESH, displayed.freshness)
            val guard = foreground.reviewGuard(setOf("a"), mapOf("a" to displayed.advisoryRevision))
            guard.check()
            assertEquals(1, inventory.parses)

            writeFromAnotherConnection(signed + "\n")
            guard.check()
            assertEquals(2, inventory.parses, "A different stored representation must go through the parser")
            assertEquals(2, inventory.pointReads, "A cache miss must decode the row it already read")
            guard.check()
            assertEquals(2, inventory.parses, "The exact stored representation can be reused after a successful parse")

            writeFromAnotherConnection(signed)
            setList(issuer, value = 1u)
            open().use { other ->
                val credentials = SqlDelightCredentialStore(WalletPersistenceDatabase(other).walletPersistenceQueries)
                service(policy, credentials).use { writer ->
                    assertEquals(CredentialStatusRefreshOutcome.COMPLETED,
                        writer.refresh(mode = CredentialStatusRefreshMode.FORCE).single().outcome)
                }
                assertFailsWith<CredentialStatusReviewChangedException> { guard.check() }
                assertEquals(3, inventory.parses, "Approval must see the evidence written on another connection")
                assertTrue(foreground.selectedStatuses(setOf("")).isEmpty())

                val notice = foreground.snapshot().pendingNotices.single()
                assertEquals(3, inventory.parses, "A warm snapshot can use the same evidence as approval")
                assertTrue(credentials.acknowledgeStatusNotice("a", notice.version))
            }
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
            assertEquals(3, inventory.parses, "Reading the new acknowledgement must not require parsing")
        }
    }

    @Test
    fun clearingEvidenceOnASecondConnectionInvalidatesTheForegroundReview() = withWallet {
        val issuer = add("a", value = 0u)
        val policy = managedCredentialStatusTrustPolicy()
        service(policy).use { foreground ->
            foreground.refresh()
            val clear = foreground.snapshot().credentials.single().presentation
            assertEquals(CredentialStatusFreshness.FRESH, clear.freshness)
            val guard = foreground.reviewGuard(setOf("a"), mapOf("a" to clear.advisoryRevision))
            guard.check()
            setList(issuer, value = 1u, cache = "no-store")
            open().use { other ->
                val credentials = SqlDelightCredentialStore(WalletPersistenceDatabase(other).walletPersistenceQueries)
                service(policy, credentials).use { writer ->
                    writer.refresh(mode = CredentialStatusRefreshMode.FORCE)
                }
                assertNull(assertNotNull(credentials.readCredentialStatusRecord("a")).snapshot)
            }
            assertFailsWith<CredentialStatusReviewChangedException> { guard.check() }
            assertEquals(CredentialStatusFreshness.UNKNOWN, foreground.snapshot().credentials.single().presentation.freshness)
            assertEquals(2, requests.size)
            foreground.refresh()
            assertEquals(3, requests.size)
            assertEquals(StatusMeaning.INVALID, foreground.snapshot().pendingNotices.single().kind)
            assertNull(store.readCredentialStatus("a"))
        }
    }

    @Test
    fun selectedStatusHonorsTheStoresOwnView() = withWallet {
        add("a")
        var visible = true
        val view = object : WalletCredentialStore by store, CredentialStatusInventory by store {
            override suspend fun readStatusInput(id: String): CredentialStatusInput? =
                if (visible) store.readStatusInput(id) else null

            override suspend fun statusPage(afterId: String?, limit: Int): List<CredentialStatusInput> =
                if (visible) store.statusPage(afterId, limit) else emptyList()
        }
        service(credentials = view).use { foreground ->
            assertEquals(1, foreground.snapshot().credentials.size)
            visible = false
            assertTrue(foreground.selectedStatuses(setOf("a")).isEmpty())
            assertTrue(foreground.snapshot().credentials.isEmpty())
        }
    }

    @Test
    fun unchangedApprovalReusesStatusAfterDisclosuresAreReplaced() = withWallet {
        val signed = SdJwtExamples.sdJwtVcSignedExample2
        val original = CredentialParser.detectAndParse(signed).second
        val reduced = CredentialParser.detectAndParse(signed.split('~').take(2).joinToString("~", postfix = "~")).second
        assertEquals(original.signed, reduced.signed)
        store.addCredential(StoredCredential("a", original))
        val inventory = CountingStatusInventory(store)
        service(credentials = inventory).use { foreground ->
            val advisory = foreground.snapshot().credentials.single().presentation.advisoryRevision
            val guard = foreground.reviewGuard(setOf("a"), mapOf("a" to advisory))
            guard.check()
            assertEquals(1, inventory.parses)

            store.addCredential(StoredCredential("a", reduced))
            guard.check()
            assertEquals(2, inventory.parses)
            repeat(3) { guard.check() }
            assertEquals(2, inventory.parses)
        }
    }

    @Test
    fun aMatchingForegroundPolicyReusesFreshWorkerEvidenceAndAnotherPolicyRechecks() = withWallet {
        val issuer = add("a")
        wake()
        val policy = assertNotNull(managedCredentialStatusTrustPolicy())
        var pointReads = 0
        val inventory = object : WalletCredentialStore by store, CredentialStatusInventory by store {
            override suspend fun readCredentialStatusRecord(credentialId: String): CredentialStatusStoredRecord? {
                pointReads++
                return store.readCredentialStatusRecord(credentialId)
            }
        }
        service(policy, inventory).use { foreground ->
            assertEquals(CredentialStatusFreshness.FRESH, foreground.snapshot().credentials.single().presentation.freshness)
            assertEquals(CredentialStatusRefreshOutcome.UNCHANGED, foreground.refresh().single().outcome)
            assertEquals(0, pointReads, "A fresh due check should reuse the evidence from the inventory page")
            assertEquals(listOf(issuer.uri), requests)
        }
        // The resolver set is identical, but v1 accepted a wider set of status-list signers.
        val previousPolicy = "waltid.mobile.status.v1:" + policy.substringAfter(':')
        service(previousPolicy).use { previous ->
            assertEquals(CredentialStatusFreshness.STALE, previous.snapshot().credentials.single().presentation.freshness)
            assertEquals(CredentialStatusRefreshOutcome.COMPLETED, previous.refresh().single().outcome)
        }
        service(policy).use { reopened ->
            assertEquals(CredentialStatusFreshness.STALE, reopened.snapshot().credentials.single().presentation.freshness)
            assertEquals(CredentialStatusRefreshOutcome.COMPLETED, reopened.refresh().single().outcome)
        }
        wake()
        assertEquals(List(3) { issuer.uri }, requests)
    }

    @Test
    fun committedAdverseChangesHaveOneSharedAcknowledgementAndRecover() = withWallet {
        val issuer = add("a", value = 2u)
        assertTrue(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
        service(managedCredentialStatusTrustPolicy()).use { foreground ->
            val suspension = foreground.snapshot().pendingNotices.single()
            assertEquals(StatusMeaning.SUSPENDED, suspension.kind)
            foreground.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertEquals(suspension.version, foreground.snapshot().pendingNotices.single().version)

            setList(issuer, value = 1u)
            foreground.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val invalid = foreground.snapshot().pendingNotices.single()
            assertEquals(StatusMeaning.INVALID, invalid.kind)
            assertNotEquals(suspension.version, invalid.version)
            foreground.acknowledgeNotice(suspension.reference, suspension.version)
            assertEquals(invalid, foreground.snapshot().pendingNotices.single())
            foreground.acknowledgeNotice(invalid.reference, invalid.version)
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
        }
        service(managedCredentialStatusTrustPolicy()).use { reopened ->
            assertTrue(reopened.snapshot().pendingNotices.isEmpty())
            reopened.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertTrue(reopened.snapshot().pendingNotices.isEmpty())
            setList(issuer, value = 0u)
            reopened.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
        }
        assertFalse(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
    }

    @Test
    fun restrictedEvidenceCanWarnInSessionAndDoesNotReachTheNextWalletInstance() = withWallet {
        add("a", cache = "no-store", value = 1u)
        service().use { foreground ->
            foreground.refresh()
            val change = foreground.snapshot().pendingNotices.single()
            assertEquals(StatusMeaning.INVALID, change.kind)
            foreground.acknowledgeNotice(change.reference, change.version)
            foreground.refresh(mode = CredentialStatusRefreshMode.FORCE)
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
        }
        service().use { assertTrue(it.snapshot().pendingNotices.isEmpty()) }
        assertNull(store.readCredentialStatus("a"))
        assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
    }

    @Test
    fun anAcknowledgedStatusKeepsItsVersionWhenEvidenceChangesRetention() {
        val cacheable = "max-age=600"
        val restricted = "no-store"
        for ((initial, next) in listOf(cacheable to restricted, restricted to cacheable)) {
            withWallet {
                val issuer = add("a", cache = initial, value = 2u)
                val policy = managedCredentialStatusTrustPolicy()
                service(policy).use { foreground ->
                    foreground.refresh()
                    val original = foreground.snapshot().pendingNotices.single()
                    foreground.acknowledgeNotice(original.reference, original.version)

                    setList(issuer, value = 2u, cache = next)
                    foreground.refresh(mode = CredentialStatusRefreshMode.FORCE)
                    assertTrue(foreground.snapshot().pendingNotices.isEmpty(), "Duplicate warning for $initial to $next")
                    val input = assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a"))
                    if (next == restricted) {
                        assertNull(input.storedStatus?.snapshot)
                        assertNull(input.notice)
                    } else {
                        val notice = assertNotNull(input.notice)
                        assertEquals(original.version, notice.version)
                        assertTrue(notice.acknowledged)
                        val latest = foreground.snapshot().credentials.single().presentation.lastCheckedAt
                        assertEquals(latest, notice.checkedAt)
                    }

                    setList(issuer, value = 1u, cache = next)
                    foreground.refresh(mode = CredentialStatusRefreshMode.FORCE)
                    val change = foreground.snapshot().pendingNotices.single()
                    assertEquals(StatusMeaning.INVALID, change.kind)
                    assertNotEquals(original.version, change.version)
                    foreground.acknowledgeNotice(change.reference, change.version)
                }
                service(policy).use { reopened -> assertTrue(reopened.snapshot().pendingNotices.isEmpty()) }
            }
        }
    }

    @Test
    fun aWorkerCanRetainAnAcknowledgedSessionWarningWithoutShowingItAgain() = withWallet {
        val issuer = add("a", cache = "no-store", value = 2u)
        val policy = managedCredentialStatusTrustPolicy()
        service(policy).use { foreground ->
            foreground.refresh()
            val warning = foreground.snapshot().pendingNotices.single()
            foreground.acknowledgeNotice(warning.reference, warning.version)
            assertNull(store.readCredentialStatus("a"))
            assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)

            setList(issuer, value = 2u, cache = "max-age=600")
            assertTrue(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
            val retained = assertNotNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
            assertFalse(retained.acknowledged)

            // Local status reads can see the new evidence before Home reads the notice.
            foreground.selectedStatuses(setOf("a"))
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
            assertEquals(retained.copy(acknowledged = true), assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
        }
        service(policy).use { reopened -> assertTrue(reopened.snapshot().pendingNotices.isEmpty()) }
    }

    @Test
    fun aRecoveryCommittedByAnotherWorkerKeepsTheNextSuspensionVisible() = withWallet {
        val issuer = add("a", cache = "no-store", value = 2u)
        service(managedCredentialStatusTrustPolicy()).use { foreground ->
            foreground.refresh()
            val first = foreground.snapshot().pendingNotices.single()
            foreground.acknowledgeNotice(first.reference, first.version)

            setList(issuer, value = 0u, cache = "max-age=0")
            assertEquals(1, assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).checked)
            assertNotNull(store.readCredentialStatus("a"))
            assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)

            // The foreground wallet reads neither the clear result nor the next suspension until here.
            setList(issuer, value = 2u, cache = "max-age=600")
            assertTrue(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
            val next = foreground.snapshot().pendingNotices.single()
            assertEquals(StatusMeaning.SUSPENDED, next.kind)
            assertNotEquals(first.version, next.version)
        }
    }

    @Test
    fun aCustomStoreWithNoticesCanReadAndAcknowledgeThemWithoutPaging() = withWallet {
        add("a", value = 2u)
        val custom = object : WalletCredentialStore by store, CredentialStatusNoticeStore by store {}
        val policy = managedCredentialStatusTrustPolicy()
        service(policy, custom).use { foreground ->
            foreground.refresh()
            val notice = foreground.snapshot().pendingNotices.single()
            val row = assertIs<CredentialStatusInput.Signed>(custom.readStatusInput("a"))
            assertEquals(row.notice?.version, notice.version)
            foreground.acknowledgeNotice(notice.reference, notice.version)
        }
        service(policy, custom).use { assertTrue(it.snapshot().pendingNotices.isEmpty()) }
    }

    @Test
    fun aSnapshotOnlyStoreStillShowsSessionNotices() = withWallet {
        add("a", value = 2u)
        val custom = object : WalletCredentialStore by store, CredentialStatusSnapshotStore by store {}
        val policy = managedCredentialStatusTrustPolicy()
        service(policy, custom).use { foreground ->
            foreground.refresh()
            assertEquals(StatusMeaning.SUSPENDED, foreground.snapshot().pendingNotices.single().kind)
        }
        assertNotNull(store.readCredentialStatus("a"))
        assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
        service(policy, custom).use { assertTrue(it.snapshot().pendingNotices.isEmpty()) }
    }

    @Test
    fun dismissingTheDisplayedVersionWhileItMovesToMemoryAcknowledgesIt() = withWallet {
        val issuer = add("a", value = 2u)
        val cleared = CompletableDeferred<Unit>()
        val completeCommit = CompletableDeferred<Unit>()
        val original = store
        val storeAtHandoff = object : WalletCredentialStore by original, CredentialStatusInventory by original {
            override suspend fun compareAndSetCredentialStatusAndNotice(
                credential: StoredCredential,
                expected: CredentialStatusStoredRecord?,
                updated: CredentialStatusStoredRecord,
                transition: (CredentialStatusNoticeState?) -> CredentialStatusNoticeState?,
            ): CredentialStatusCommit {
                val commit = original.compareAndSetCredentialStatusAndNotice(credential, expected, updated, transition)
                if (commit == CredentialStatusCommit.COMMITTED && updated.snapshot == null) {
                    cleared.complete(Unit)
                    completeCommit.await()
                }
                return commit
            }
        }
        service(managedCredentialStatusTrustPolicy(), storeAtHandoff).use { foreground ->
            foreground.refresh()
            val notice = foreground.snapshot().pendingNotices.single()
            setList(issuer, value = 2u, cache = "no-store")
            coroutineScope {
                val refresh = async { foreground.refresh(mode = CredentialStatusRefreshMode.FORCE) }
                try {
                    withTimeout(5.seconds) { cleared.await() }
                    val dismiss = async(start = CoroutineStart.UNDISPATCHED) {
                        foreground.acknowledgeNotice(notice.reference, notice.version)
                    }
                    completeCommit.complete(Unit)
                    refresh.await()
                    dismiss.await()
                } finally {
                    completeCommit.complete(Unit)
                }
            }
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
        }
    }

    @Test
    fun foregroundAndWorkerOverlapCreatesOnlyOneNotice() = withWallet {
        add("a", value = 1u)
        val workerRequested = CompletableDeferred<Unit>()
        val releaseWorker = CompletableDeferred<Unit>()
        val requestCount = AtomicInteger()
        beforeResponse = { _ ->
            if (requestCount.incrementAndGet() == 1) {
                workerRequested.complete(Unit)
                releaseWorker.await()
            }
        }
        coroutineScope {
            val worker = async { wake() }
            try {
                workerRequested.await()
                service(managedCredentialStatusTrustPolicy()).use { foreground ->
                    assertEquals(CredentialStatusRefreshOutcome.COMPLETED, foreground.refresh().single().outcome)
                    val notice = foreground.snapshot().pendingNotices.single()
                    releaseWorker.complete(Unit)
                    assertFalse(assertIs<CredentialStatusMaintenanceResult.Finished>(worker.await()).hasNewNotice)
                    assertEquals(notice.version, foreground.snapshot().pendingNotices.single().version)
                }
            } finally {
                releaseWorker.complete(Unit)
            }
        }
        assertEquals(2, requestCount.get())
    }

    @Test
    fun replacementAfterTheRowReadCannotSplitTheEvidenceAndNotice() = withWallet {
        add("a", value = 2u)
        assertTrue(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
        val policy = managedCredentialStatusTrustPolicy()
        service(policy).use { foreground ->
            assertEquals(StatusMeaning.SUSPENDED, foreground.snapshot().pendingNotices.single().kind)
        }
        val replacement = StatusTestIssuer.create("https://status.example/replacement").credential()
        val original = store
        var replaced = false
        val replacing = object : WalletCredentialStore by original, CredentialStatusInventory by original {
            override suspend fun statusPage(afterId: String?, limit: Int): List<CredentialStatusInput> {
                val page = original.statusPage(afterId, limit)
                if (!replaced) {
                    open().use { writer ->
                        val other = SqlDelightCredentialStore(WalletPersistenceDatabase(writer).walletPersistenceQueries)
                        other.addCredential(StoredCredential("a", replacement))
                    }
                    replaced = true
                }
                return page
            }
        }
        service(policy, replacing).use { foreground ->
            val before = foreground.snapshot()
            val suspension = before.pendingNotices.single()
            assertEquals(StatusMeaning.SUSPENDED, suspension.kind)
            assertEquals(CredentialStatusFreshness.FRESH, before.credentials.single().presentation.freshness)
            assertFalse(suspension.historical)

            val current = foreground.snapshot()
            assertTrue(current.pendingNotices.isEmpty())
            assertEquals(CredentialStatusFreshness.UNKNOWN, current.credentials.single().presentation.freshness)
        }
        assertEquals(replacement.signed, store.getCredential("a")?.credential?.signed)
        assertNull(store.readCredentialStatus("a"))
        assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("a")).notice)
    }

    @Test
    fun interruptedRowDoesNotStarveLaterCredentialsAndRemainsEligibleAfterWraparound() = withWallet {
        val first = add("a", value = 2u)
        val slow = add("b")
        val last = add("c")
        val grant = requireNotNull(SqlDelightStatusMaintenanceStore(queries, "review").read()?.grantId)

        suspend fun scan(expectedCursor: String?, stalled: CompletableDeferred<Unit>? = null) {
            open().use { driver ->
                val session = requireNotNull(SqlDelightStatusMaintenanceStore.admit(driver, "review", grant))
                assertEquals(expectedCursor, session.cursor)
                val inventory = object : CredentialStatusInventory by session.inventory {
                    override suspend fun readStatusInput(id: String): CredentialStatusInput? {
                        if (id == "b" && stalled != null) {
                            stalled.complete(Unit)
                            awaitCancellation()
                        }
                        return session.inventory.readStatusInput(id)
                    }
                }
                WalletCredentialStatusService.refreshMaintenancePage(inventory, session.scanIds(), 3, client,
                    ::managedCredentialStatusTrustPolicy, session::advance, onItem = {}, onNoticeCommitted = {})
            }
        }

        suspend fun interruptAtB(cursor: String?) = withTimeout(10.seconds) {
            val stalled = CompletableDeferred<Unit>()
            val worker = launch { scan(cursor, stalled) }
            stalled.await()
            worker.cancelAndJoin()
        }

        interruptAtB(null)
        assertNotNull(store.readCredentialStatus("a"))
        assertNull(store.readCredentialStatus("b"))
        scan("b")
        assertNotNull(store.readCredentialStatus("c"))
        interruptAtB("c")
        scan("b")
        scan("c")
        assertNotNull(store.readCredentialStatus("b"))
        assertEquals(listOf(first.uri, last.uri, slow.uri), requests)
    }

    @Test
    fun budgetExpiryReportsCommittedNoticeAndDefersTheInterruptedCredential() = withWallet {
        val suspended = add("a", value = 2u)
        val delayed = add("b")
        beforeResponse = { uri -> if (uri == delayed.uri) awaitCancellation() }

        val result = wake(budget = 2.seconds)
        assertEquals(CredentialStatusMaintenanceResult.Finished(1, 0, 1, hasNewNotice = true), result)
        assertEquals(listOf(suspended.uri, delayed.uri), requests)
        service(managedCredentialStatusTrustPolicy()).use { foreground ->
            val notice = foreground.snapshot().pendingNotices.single()
            assertEquals("a", notice.reference.credentialId)
            assertEquals(StatusMeaning.SUSPENDED, notice.kind)
            assertFalse(notice.historical)

            beforeResponse = {}
            assertFalse(assertIs<CredentialStatusMaintenanceResult.Finished>(wake()).hasNewNotice)
            assertEquals(notice.version, foreground.snapshot().pendingNotices.single().version)
        }
    }

    @Test
    fun cancellingTheWorkerAfterACommitLeavesItsVersionedNoticeForUnlock() = withWallet {
        add("a", value = 2u)
        val second = add("b")
        val requested = CompletableDeferred<Unit>()
        beforeResponse = { uri ->
            if (uri == second.uri) {
                requested.complete(Unit)
                awaitCancellation()
            }
        }
        coroutineScope {
            val worker = async { wake() }
            withTimeout(5.seconds) { requested.await() }
            worker.cancel()
            worker.join()
            assertTrue(worker.isCancelled)
        }
        service(managedCredentialStatusTrustPolicy()).use { foreground ->
            val notice = foreground.snapshot().pendingNotices.single()
            assertEquals("a", notice.reference.credentialId)
            foreground.acknowledgeNotice(notice.reference, "stale")
            assertEquals(notice, foreground.snapshot().pendingNotices.single())
            foreground.acknowledgeNotice(notice.reference, notice.version)
            assertTrue(foreground.snapshot().pendingNotices.isEmpty())
        }
        assertNull(store.readCredentialStatus("b"))
    }

    @Test
    fun retiringTheGrantDuringAPartialPassSuppressesItsAlertSignal() = withWallet {
        add("a", value = 2u)
        val second = add("b")
        val requested = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        beforeResponse = { uri ->
            if (uri == second.uri) {
                requested.complete(Unit)
                resume.await()
            }
        }
        coroutineScope {
            val worker = async { wake() }
            try {
                requested.await()
                enrollment.reconcile(automaticChecks = false, resumePaused = false)
            } finally {
                resume.complete(Unit)
            }
            assertEquals(CredentialStatusMaintenanceResult.Ineligible, worker.await())
        }
        service(managedCredentialStatusTrustPolicy()).use {
            assertEquals("a", it.snapshot().pendingNotices.single().reference.credentialId)
        }
        assertNull(store.readCredentialStatus("b"))
    }

    private class CountingStatusInventory(private val store: SqlDelightCredentialStore) :
        WalletCredentialStore by store, StoredCredentialStatusInventory by store {
        var parses = 0
            private set
        var pointReads = 0
            private set

        override suspend fun readStatusRow(id: String): StoredCredentialStatusRow? {
            pointReads++
            return store.readStatusRow(id)?.countingParses()
        }

        override suspend fun statusRows(afterId: String?, limit: Int): List<StoredCredentialStatusRow> =
            store.statusRows(afterId, limit).map { it.countingParses() }

        private fun StoredCredentialStatusRow.countingParses() = object : StoredCredentialStatusRow by this {
            override suspend fun readCredential(): StoredCredential? {
                parses++
                return this@countingParses.readCredential()
            }
        }
    }

    private class Fixture(val driver: JdbcSqliteDriver, val open: () -> JdbcSqliteDriver) {
        val queries = WalletPersistenceDatabase(driver).walletPersistenceQueries
        val store = SqlDelightCredentialStore(queries)
        val enrollment = StatusMaintenanceEnrollmentStore("review", queries) { "database" }
        private val binding = requireNotNull(enrollment.set(CredentialStatusMaintenancePreference.ENABLED)?.binding)
        val requests = mutableListOf<String>()
        private val responses = mutableMapOf<String, Pair<String, String>>()
        var beforeResponse: suspend (String) -> Unit = {}
        val client = HttpClient(MockEngine { request ->
            val uri = request.url.toString()
            requests += uri
            val (list, cache) = responses.getValue(uri)
            beforeResponse(uri)
            respond(list, headers = headersOf(
                HttpHeaders.ContentType to listOf("application/statuslist+jwt"),
                HttpHeaders.CacheControl to listOf(cache),
            ))
        })

        suspend fun add(id: String, cache: String = "max-age=600", value: UInt = 0u): StatusTestIssuer {
            val issuer = StatusTestIssuer.create("https://status.example/$id")
            store.addCredential(StoredCredential(id, issuer.credential()))
            setList(issuer, value, cache)
            return issuer
        }

        suspend fun setList(issuer: StatusTestIssuer, value: UInt, cache: String = "max-age=600") {
            responses[issuer.uri] = issuer.list(value = value, ttl = 600, bits = 2) to cache
        }

        fun service(policy: String? = null, credentials: WalletCredentialStore = store) =
            WalletCredentialStatusService(Wallet("review", credentialStores = listOf(credentials)), client, trustPolicyId = policy)

        suspend fun wake(maxItems: Int = 25, budget: Duration = 10.seconds,
                         auditKey: ((StatusMaintenanceBinding) -> ByteArray?)? = null) =
            runCredentialStatusMaintenance(binding, maxItems, budget, open = { open() }, httpClient = client, auditKey = auditKey)
    }

    private fun withWallet(test: suspend Fixture.() -> Unit) = runBlocking {
        val path = Files.createTempFile("wallet-status-maintenance", ".sqlite")
        try {
            val open = { JdbcSqliteDriver("jdbc:sqlite:$path") }
            open().use { driver ->
                WalletPersistenceDatabase.Schema.create(driver)
                val fixture = Fixture(driver, open)
                fixture.client.use { fixture.test() }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
