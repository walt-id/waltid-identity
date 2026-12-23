package id.walt.wallet2.mobile

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retain the selected views for the whole handle, including erasure after close. */
internal class WalletStoreOverrides(config: WalletConfiguration) {
    val walletId = config.walletId
    val credentials = config.persistence.credentialStore?.invoke(walletId)
    val dids = config.persistence.didStore?.invoke(walletId)
}

/** Coordinates in-process handles that can erase the same database, key namespace or host store. */
internal class WalletStorageLease(
    private val database: String,
    private val keyNamespace: String,
    overrides: WalletStoreOverrides,
    val writer: WalletWriter = WalletWriter(database),
) {
    suspend fun open() = mutex.withLock {
        if (owners.any { it.erasing && overlaps(it) }) throw WalletStorageInUseException("Wallet storage is being erased")
        if (owners.any { other -> walletId != other.walletId && stores.any { ours -> other.stores.any(ours::sameView) } }) {
            throw WalletStorageInUseException("A custom store view is already open for another wallet ID")
        }
        owners.add(this)
        Unit
    }

    suspend fun beginErase(): AutoCloseable = mutex.withLock {
        if (owners.any { it !== this && overlaps(it) }) {
            throw WalletStorageInUseException("Close other wallets using this storage before erasing it")
        }
        val permit = writer.acquire()
        owners.add(this)
        erasing = true
        permit
    }

    suspend fun close() = mutex.withLock {
        if (!erasing) owners.remove(this)
        Unit
    }

    suspend fun finishErase() = mutex.withLock {
        owners.remove(this)
        erasing = false
    }

    private fun overlaps(other: WalletStorageLease) =
        database == other.database || keyNamespace == other.keyNamespace ||
            // Factories can return a fresh view of the same partition for every open.
            (walletId == other.walletId && stores.isNotEmpty() && other.stores.isNotEmpty()) ||
            stores.any { ours -> other.stores.any(ours::mayShareStorage) }

    private val walletId = overrides.walletId
    private val stores = listOfNotNull(overrides.credentials, overrides.dids).map {
        (it as? WalletStoreAdapter)?.storeOwner ?: WalletStoreOwner(it)
    }
    private var erasing = false

    private companion object {
        val mutex = Mutex()
        val owners = mutableSetOf<WalletStorageLease>()
    }
}

/** Exposes the original storage owner when a platform integration wraps a host store. */
internal interface WalletStoreAdapter {
    val storeOwner: WalletStoreOwner
}

/** Retains the adapter so its process-local reference identity stays valid for the lifetime of the lease. */
internal class WalletStoreOwner(private val reference: Any, private val hostIdentity: Long? = null) {
    fun sameView(other: WalletStoreOwner): Boolean =
        reference === other.reference || hostIdentity != null && hostIdentity != 0L && hostIdentity == other.hostIdentity

    // Swift value views have no reference identity. They may still share their backing store.
    fun mayShareStorage(other: WalletStoreOwner): Boolean =
        sameView(other) || hostIdentity == 0L && other.hostIdentity == 0L
}

/** Storage is busy. Wait for active work or close overlapping handles, then retry. */
public class WalletStorageInUseException internal constructor(message: String) : IllegalStateException(message)
