package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.WalletFailure
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.*
import kotlin.time.Instant

/** Verify wallet isolation, cursor continuity and purge across independently reopened connections. */
internal suspend fun historyStoreConformance(open: suspend () -> SqlWalletHistory, unrelated: SqlWalletHistory) {
    val store = open()
    val moment = Instant.parse("2026-01-02T10:11:12Z")
    val deleted = WalletHistoryEvent("synthetic-deletion", moment, "CredentialDeletion", HistoryFacts(HistoryOutcome.Completed))
    store.record(deleted)
    repeat(50) { index ->
        store.record(WalletHistoryEvent("synthetic-issued-" + index, moment, "CredentialIssuance", HistoryFacts(HistoryOutcome.Completed)))
    }
    val first = store.page(null, null, 50)
    assertEquals(50, first.entries.size)
    val cursor = assertNotNull(first.nextCursor)
    assertFalse(first.entries.any { it.id == deleted.id })
    assertEquals(deleted.id, open().page(null, cursor, 50).entries.single().id)
    val filtered = store.page("CredentialDeletion", null, 1)
    assertEquals(deleted.id, filtered.entries.single().id)
    assertNull(filtered.nextCursor)
    assertTrue(store.page("DPAReport", null, 1).entries.isEmpty())
    assertFails { unrelated.page(null, cursor, 50) }
    assertFails { store.page("CredentialDeletion", cursor, 50) }
    val declined = WalletHistoryEvent("synthetic-request", moment, "Presentation",
        HistoryFacts(HistoryOutcome.Declined, HistoryReason.UserDeclined, notification = HistoryNotification.Unattempted))
    store.record(declined)
    coroutineScope { List(4) { async { open().record(declined) } }.awaitAll() }
    assertTrue(open().update(declined.id) { current ->
        declined.copy(facts = requireNotNull(current.facts).copy(notification = HistoryNotification.Unconfirmed))
    })
    val reopened = assertNotNull(open().get(declined.id))
    assertEquals(emptyList(), reopened.facts?.disclosed)
    assertEquals(HistoryNotification.Unconfirmed, reopened.facts?.notification)
    assertTrue(reopened.details().reportable)
    assertFalse(store.purge("unknown-event"))
    assertTrue(store.purge(declined.id))
    assertFalse(open().update(declined.id) { error("Erased event") })
    val report = WalletHistoryEvent(type = "DPAReport", facts = HistoryFacts(HistoryOutcome.Prepared),
        links = HistoryLinks(relatedId = declined.id))
    val changed = assertFailsWith<IllegalArgumentException> { store.recordPreparedReport(reopened, report) }
    assertEquals(WalletFailure.invalidInput, WalletFailure.classify(changed))
    assertNull(open().get(report.id))
    store.record(declined)
    assertNull(open().get(declined.id))
    assertNull(unrelated.get(deleted.id))
}
