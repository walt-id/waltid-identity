package id.walt.wallet2.mobile

import id.walt.did.dids.Crypto2DidService
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.migration.HostMigrationStorage
import id.walt.wallet2.mobile.persistence.*
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class WalletPlatformServices(
    val keys: PlatformManagedKeyProvider,
    val registry: CredentialRegistry,
    val projection: RegistryProjection,
    val ble: BleProximityTransportFactory,
    val nfc: NfcHostPlatformAdapter?,
    val wifi: WifiAwareProximityTransportFactory?,
    val keyNamespace: String,
    val historyKeys: id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider,
)

internal suspend fun openHostWallet(config: WalletConfiguration, store: HostWalletStore, platform: WalletPlatformServices): Wallet {
    WalletDidSupport.ensureInitialized()
    val lease = WalletStorageLease("host/${platform.keyNamespace}", platform.keyNamespace, emptyList())
    val erasing = WalletRecordKey("lifecycle", "erasing")

    suspend fun open(owner: WalletStorageLease?): Pair<Wallet, Boolean> {
        val connection = hostStoreCall { store.open(config.walletId) }
        try {
            currentCoroutineContext().ensureActive()
            val records = HostRecords(connection)
            val erasePending = records.get(erasing)?.let { require(it == "1"); true } ?: false
            val journal = HostSigningIdentityJournal(records)
            journal.read() // Reject damaged identity metadata before initialization can generate a replacement.
            val credentials = HostCredentialStore(records)
            val historyKey = platform.historyKeys.getOrCreateKey(config.walletId, "wallet-history-v1").material
            val history = id.walt.wallet2.mobile.history.HistoryAuthentication(config.walletId, historyKey)
            val cleanup = WalletPersistenceOwner({ hostStoreCall { connection.close() } }, { open(null).first }, owner,
                reserveHostErasure = {
                    hostStoreCall { connection.reserveErasure() }
                    records.transaction { write(erasing, "1") }
                }, eraseHost = {
                    hostStoreCall { connection.erase() }
                    platform.historyKeys.deleteKey(config.walletId, "wallet-history-v1")
                })
            val migration = HostMigrationStorage(records, credentials, history)
            val keys = id.walt.wallet2.mobile.history.AuditedKeyProvider(platform.keys, migration)
            val wallet = openPersistentWallet(config, keys, HostSigningKeyStore(keys, records, journal),
                HostDidStore(records, journal), journal, credentials, HostIssuanceSessionStore(records),
                migration, true, null, Crypto2DidService,
                platform.registry, platform.projection, platform.ble, platform.nfc, platform.wifi, cleanup, {})
            return wallet to erasePending
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { connection.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            }
            throw failure
        }
    }

    // A durable erasure intent survives process death between native-key deletion and record removal.
    while (true) {
        lease.open()
        try {
            val (wallet, erasePending) = open(lease)
            try {
                if (!erasePending) {
                    wallet.recoverMigration()
                    return wallet
                }
                wallet.deleteLocalData()
            } catch (failure: Throwable) {
                withContext(NonCancellable) { wallet.close() }
                throw failure
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { lease.cancelErase(reopen = false) }
            throw failure
        }
    }
}
