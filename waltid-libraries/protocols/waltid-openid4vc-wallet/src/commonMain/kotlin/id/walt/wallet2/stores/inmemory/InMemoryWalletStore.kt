package id.walt.wallet2.stores.inmemory

import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletDescriptor
import id.walt.wallet2.stores.WalletStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
/**
 * In-memory [WalletStore] implementation.
 *
 * Shipped in the base library and used as the OSS default.
 * All data is lost on process restart — no setup required.
 *
 * Stores live [Wallet] objects directly alongside their [WalletDescriptor].
 * The server’s `WalletResolver` assembles [Wallet] instances from descriptors for
 * persistent backends; for in-memory we keep the wallet object directly for
 * efficiency and expose it via [getWallet].
 *
 * For persistence, replace this with a [WalletStore] implementation backed
 * by Exposed/SQL or another datastore.
 *
 * @constructor Start an empty process-local wallet registry.
 */
class InMemoryWalletStore : WalletStore {

    private val wallets = mutableMapOf<String, Wallet>()
    private val descriptors = mutableMapOf<String, WalletDescriptor>()
    private val accountWallets = mutableMapOf<String, MutableList<String>>()

    /** Direct wallet access - used by the in-memory WalletResolver path. */
    override suspend fun loadWallet(walletId: String): Wallet? = wallets[walletId]

    /** Stores the live wallet object; returns true so WalletResolver skips descriptor serialization. */
    override suspend fun saveWallet(wallet: Wallet): Boolean {
        wallets[wallet.id] = wallet
        return true
    }

    // Keep the old direct-access functions for callers in this module
    /** Returns the live wallet by ID or null if absent. The caller shares the same mutable stores. */
    fun getWallet(walletId: String): Wallet? = wallets[walletId]
    /** Registers the live wallet by ID, replacing any previous entry. Account membership is maintained separately. */
    fun putWallet(wallet: Wallet) { wallets[wallet.id] = wallet }

    override suspend fun loadDescriptor(walletId: String): WalletDescriptor? =
        descriptors[walletId]

    override suspend fun saveDescriptor(descriptor: WalletDescriptor) {
        descriptors[descriptor.id] = descriptor
    }

    override suspend fun deleteWallet(walletId: String) {
        wallets.remove(walletId)
        descriptors.remove(walletId)
        accountWallets.values.forEach { it.removeAll { mappedWalletId -> mappedWalletId == walletId } }
        accountWallets.entries.removeAll { it.value.isEmpty() }
    }

    override suspend fun listWalletIds(): Flow<String> = wallets.keys.toList().asFlow()

    override suspend fun linkWalletToAccount(accountId: String, walletId: String) {
        accountWallets.getOrPut(accountId) { mutableListOf() }.apply {
            if (walletId !in this) add(walletId)
        }
    }

    override suspend fun getWalletIdsForAccount(accountId: String): List<String>? =
        accountWallets[accountId]?.toList()
}
