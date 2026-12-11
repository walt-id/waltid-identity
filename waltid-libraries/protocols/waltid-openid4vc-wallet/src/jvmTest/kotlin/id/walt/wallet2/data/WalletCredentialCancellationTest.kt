package id.walt.wallet2.data

import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class WalletCredentialCancellationTest {
    @Test
    fun interruptedStoreReadCannotReportAnEmptyInventory() = runTest {
        val interrupted = CancellationException("Store read interrupted")
        val store = object : WalletCredentialStore by InMemoryCredentialStore() {
            override suspend fun listCredentials() = flow<StoredCredential> { throw interrupted }
        }
        val wallet = Wallet("test", credentialStores = listOf(store))
        assertSame(interrupted, assertFailsWith<CancellationException> { wallet.streamAllCredentials().toList() })
    }
}
