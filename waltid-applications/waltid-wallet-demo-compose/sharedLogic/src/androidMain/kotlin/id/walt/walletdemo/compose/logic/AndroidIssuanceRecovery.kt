package id.walt.walletdemo.compose.logic

import android.content.Context
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Application-owned while a provider is active or a delivery has no durable successor. */
class AndroidIssuanceRecovery {
    private val accounts = mutableMapOf<String, Account>()

    @Synchronized
    internal fun account(id: String): Account = accounts.getOrPut(id) { Account() }

    /** The SDK holds only this detachable reference, never a retired Activity or model. */
    internal class Interaction(@Volatile var current: (() -> FragmentActivity?)? = null) {
        fun activity(): FragmentActivity? = current?.invoke()
    }

    internal class Entry(val wallet: DemoWallet, val interaction: Interaction) {
        var borrowed = true
    }

    internal class Account {
        private val mutex = Mutex()
        private val entries = mutableSetOf<Entry>()
        private var retired = false

        suspend fun register(entry: Entry) = mutex.withLock {
            check(!retired)
            entries.add(entry)
        }

        suspend fun release(entry: Entry) = withContext(NonCancellable) {
            mutex.withLock {
                if (!entry.borrowed) return@withLock
                entry.borrowed = false
                entry.interaction.current = null
                if (retired) {
                    entry.wallet.close()
                    return@withLock
                }
                // Provider handles register before use. The main handle joins only at close.
                entries.add(entry)
                try {
                    withTimeoutOrNull(4_000) { outstanding(entry) }
                } catch (_: Exception) {
                    // Keep ownership on an inconclusive read. The next local listing retries it.
                }
                Unit
            }
        }

        private suspend fun outstanding(entry: Entry): List<WalletDemoDeferredCredential> {
            val live = entry.wallet.listDeferredIssuance().filter { it.persisted != true }
            if (live.isEmpty() && entries.remove(entry)) withContext(NonCancellable) { entry.wallet.close() }
            return live
        }

        private suspend fun owners(): Map<String, Pair<Entry, WalletDemoDeferredCredential>> {
            check(!retired)
            val deliveries = mutableMapOf<String, Pair<Entry, WalletDemoDeferredCredential>>()
            for (entry in entries.filterNot { it.borrowed }) {
                for (delivery in outstanding(entry)) deliveries[delivery.id] = entry to delivery
            }
            return deliveries
        }

        suspend fun list(current: DemoWallet) = mutex.withLock {
            val retained = owners()
            (retained.values.map { it.second } + current.listDeferredIssuance()).distinctBy { it.id }
        }

        suspend fun results(current: DemoWallet, session: String) = mutex.withLock {
            val retained = owners().values.filter { it.second.sessionId == session }.map { it.first }.distinct()
            (retained.flatMap { it.wallet.deliveryResults(session) } + current.deliveryResults(session)).distinctBy { it.deliveryId }
        }

        suspend fun <T> use(current: DemoWallet, id: String, host: () -> FragmentActivity?, action: suspend (DemoWallet) -> T): T =
            mutex.withLock {
                val entry = owners()[id]?.first ?: return@withLock action(current)
                entry.interaction.current = host
                try {
                    action(entry.wallet)
                } finally {
                    entry.interaction.current = null
                    // Inspection failure must not mask a confirmed save, cancellation or original error.
                    withContext(NonCancellable) { runCatching { withTimeoutOrNull(4_000) { outstanding(entry) } } }
                }
            }

        suspend fun reset(current: DemoWallet) = mutex.withLock {
            check(!retired)
            if (entries.isNotEmpty() || current.listDeferredIssuance().any { it.persisted != true }) throw DemoWalletStorageInUse(IllegalStateException(
                "Finish or discard outstanding deliveries and close the provider before resetting this wallet."
            ))
            current.deleteWallet()
            retired = true
        }
    }

    class Provider internal constructor(
        val created: AndroidDemoWallet,
        private val account: Account,
        private val entry: Entry,
    ) {
        suspend fun release() = account.release(entry)
    }

    suspend fun openProvider(context: Context, config: DemoWalletConfig, host: () -> FragmentActivity?): Provider {
        val account = account(config.walletId)
        val interaction = Interaction(host)
        val created = openAndroidDemoWallet(context.applicationContext, config, interaction::activity)
        val entry = Entry(SdkDemoWallet(created.wallet), interaction)
        return try {
            account.register(entry)
            Provider(created, account, entry)
        } catch (failure: Throwable) {
            interaction.current = null
            withContext(NonCancellable) { created.wallet.close() }
            throw failure
        }
    }

    internal fun regular(id: String, account: Account, delegate: ProximityDemoWallet, interaction: Interaction): ProximityDemoWallet {
        val entry = Entry(delegate, interaction)
        return object : ProximityDemoWallet by delegate {
            override suspend fun listDeferredIssuance() = account.list(delegate)
            override suspend fun deliveryResults(sessionId: String) = account.results(delegate, sessionId)
            override suspend fun resumeDeferredIssuance(deferredCredentialId: String) =
                account.use(delegate, deferredCredentialId, interaction::activity) { it.resumeDeferredIssuance(deferredCredentialId) }
            override suspend fun discardDeferredIssuance(deferredCredentialId: String) =
                account.use(delegate, deferredCredentialId, interaction::activity) { it.discardDeferredIssuance(deferredCredentialId) }

            override suspend fun close() = account.release(entry)

            override suspend fun deleteWallet() {
                account.reset(delegate)
                synchronized(this@AndroidIssuanceRecovery) { accounts.remove(id, account) }
            }
        }
    }
}
