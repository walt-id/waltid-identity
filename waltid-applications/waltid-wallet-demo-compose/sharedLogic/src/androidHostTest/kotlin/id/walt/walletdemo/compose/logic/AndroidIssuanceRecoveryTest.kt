package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class AndroidIssuanceRecoveryTest {
    private class Handle(val id: String) : DemoWallet by RecordingDemoWallet() {
        var pending: WalletDemoDeferredCredential? = WalletDemoDeferredCredential(id, "pid", 0,
            status = WalletDemoContinuationStatus.AwaitingLocalSave, sessionId = "offer-$id", persisted = false)
        var listing: suspend () -> Unit = {}
        var saves = 0
        var closes = 0
        override suspend fun listDeferredIssuance(): List<WalletDemoDeferredCredential> {
            listing()
            return listOfNotNull(pending)
        }
        override suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletDemoIssuanceOutcome {
            check(pending?.id == deferredCredentialId)
            saves++
            pending = null
            return WalletDemoIssuanceOutcome.Stored(listOf("saved-$id"))
        }
        override suspend fun discardDeferredIssuance(deferredCredentialId: String) {
            check(pending?.id == deferredCredentialId)
            pending = null
        }
        override suspend fun close() { closes++ }
        override suspend fun deleteWallet() {}
    }

    private suspend fun AndroidIssuanceRecovery.Account.borrow(handle: Handle) =
        AndroidIssuanceRecovery.Entry(handle, AndroidIssuanceRecovery.Interaction { null }).also { register(it) }

    @Test fun concurrentCloseOfTheMainWalletRetainsOneLiveResponseUntilExplicitResume() = runTest {
        val recovery = AndroidIssuanceRecovery()
        val account = recovery.account("one")
        val handle = Handle("in-memory")
        val sdk = object : MobileDemoWallet, DemoWallet by handle {
            override suspend fun migrationWallet() = error("unused")
            override suspend fun proximityPresentationCapabilities(configuration: ProximityConfiguration) = error("unused")
            override suspend fun startProximityPresentation(configuration: ProximityConfiguration) = error("unused")
        }
        val host = AndroidIssuanceRecovery.Interaction { null }
        val main = recovery.regular("one", account, sdk, host)
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        handle.listing = { entered.complete(Unit); proceed.await() }
        val first = async { main.close() }
        entered.await()
        val second = async { main.close() }
        proceed.complete(Unit)
        first.await()
        second.await()
        assertNull(host.current)
        assertEquals(0, handle.closes)
        val reopened = RecordingDemoWallet()
        assertEquals(handle.pending, account.list(reopened).single())
        account.use(reopened, handle.id, { null }) { it.resumeDeferredIssuance(handle.id) }
        main.close()
        assertEquals(1, handle.saves)
        assertEquals(1, handle.closes)
        assertTrue(account.list(reopened).isEmpty())
    }

    @Test fun failedListingRetainsOriginalWalletAcrossProviderTeardownAndReopens() = runTest {
        val recovery = AndroidIssuanceRecovery()
        val account = recovery.account("one")
        val provider = Handle("delivery")
        val borrowed = account.borrow(provider)
        val ordinary = Handle("other").apply { pending = null }
        provider.listing = { error("Unavailable") }
        account.release(borrowed)
        assertNull(borrowed.interaction.current)
        assertEquals(0, provider.closes)
        assertTrue(recovery.account("two").list(ordinary).isEmpty())
        assertFailsWith<DemoWalletStorageInUse> { account.reset(ordinary) }
        provider.listing = {}
        assertEquals(provider.pending, account.list(ordinary).single())
        val result = account.use(ordinary, provider.id, { null }) { it.resumeDeferredIssuance(provider.id) }
        assertEquals(listOf("saved-delivery"), assertIs<WalletDemoIssuanceOutcome.Stored>(result).credentialIds)
        assertEquals(1, provider.saves)
        assertEquals(0, ordinary.saves)
        assertTrue(account.list(ordinary).isEmpty())
        account.release(borrowed)
        assertEquals(1, provider.closes)
        account.reset(ordinary)
        assertFailsWith<IllegalStateException> { account.list(ordinary) }
    }

    @Test fun independentOwnersSurviveCleanupTimeoutUntilDiscardOrDurableHandoff() = runTest {
        val account = AndroidIssuanceRecovery().account("one")
        val current = RecordingDemoWallet()
        val first = Handle("one")
        val second = Handle("two")
        val durable = Handle("three").also { it.pending = it.pending!!.copy(persisted = true) }
        first.listing = { awaitCancellation() }
        account.release(account.borrow(first))
        first.listing = {}
        account.release(account.borrow(second))
        account.release(account.borrow(durable))
        assertEquals(1, durable.closes)
        assertEquals(setOf("one", "two"), account.list(current).map { it.id }.toSet())
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val discard = async {
            account.use(current, "one", { null }) {
                entered.complete(Unit)
                gate.await()
                it.discardDeferredIssuance("one")
            }
        }
        entered.await()
        val listing = async { account.list(current) }
        gate.complete(Unit)
        discard.await()
        assertEquals(listOf("two"), listing.await().map { it.id })
        assertEquals(1, first.closes)
        assertEquals(0, second.closes)
        second.pending = second.pending!!.copy(persisted = true)
        assertTrue(account.list(current).isEmpty())
        assertEquals(1, second.closes)
    }
}
