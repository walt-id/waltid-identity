package id.walt.wallet2.mobile

import id.walt.did.dids.Crypto2DidService
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.migration.HostMigrationStorage
import id.walt.wallet2.mobile.persistence.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun openHostWallet(config: WalletConfiguration, store: HostWalletStore, platform: WalletPlatformServices): Wallet {
    WalletDidSupport.ensureInitialized()
    val lease = WalletStorageLease("host/${platform.keyNamespace}", platform.keyNamespace, emptyList())
    val erasing = WalletRecordKey("lifecycle", "erasing")

    suspend fun open(owner: WalletStorageLease?): Pair<Wallet, Boolean> {
        val connection = hostStoreCall { store.open(config.walletId) }
        try {
            currentCoroutineContext().ensureActive()
            val records = HostRecords(connection)
            val erasePending = when (records.get(erasing)) {
                null -> false
                "1" -> true
                else -> throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
            }
            val journal = HostSigningIdentityJournal(records)
            journal.read() // Reject damaged identity metadata before initialization can generate a replacement.
            val credentials = HostCredentialStore(records)
            val cleanup = WalletPersistenceOwner(
                close = { hostStoreCall { connection.close() } },
                openForDeletion = { open(null).first },
                storageLease = owner,
                reserveErasure = {
                    hostStoreCall { connection.reserveErasure() }
                    records.transaction { write(erasing, "1") }
                },
                eraseStorage = { hostStoreCall { connection.erase() } },
            )
            val wallet = openPersistentWallet(
                config = config,
                platform = platform,
                keyStore = HostSigningKeyStore(platform.keys, records, journal),
                didStore = HostDidStore(records, journal),
                journal = journal,
                credentialStore = credentials,
                issuanceSessionStore = HostIssuanceSessionStore(records),
                migration = HostMigrationStorage(records, credentials),
                managedStatus = true,
                enrollment = null,
                didService = Crypto2DidService,
                persistenceOwner = cleanup,
                deleteLocalPersistence = {},
            )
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
