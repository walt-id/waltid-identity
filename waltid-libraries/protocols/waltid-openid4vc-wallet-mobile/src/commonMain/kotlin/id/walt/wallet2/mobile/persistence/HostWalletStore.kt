package id.walt.wallet2.mobile.persistence

/** Opens an independent connection to the host's protected durable store for one wallet. */
public fun interface HostWalletStore {
    /** Reopen the same wallet ID after process death. Fail closed when storage is locked or damaged. */
    @Throws(Exception::class)
    public suspend fun open(walletId: String): HostWalletConnection
}

/**
 * Wallet-scoped storage connection. All processes sharing the wallet must coordinate through
 * the same durable store. Values are SDK-owned and may contain credentials, tokens or key material.
 */
public interface HostWalletConnection {
    /** Return existing records from one consistent read. Missing keys are omitted. */
    @Throws(Exception::class)
    public suspend fun read(keys: List<WalletRecordKey>): List<WalletRecord>

    /**
     * Return at most [limit] records in ascending unsigned UTF-8 ID order in [collection].
     * [afterId] is exclusive. A null cursor starts at the first ID.
     */
    @Throws(Exception::class)
    public suspend fun page(collection: String, afterId: String?, limit: Int): List<WalletRecord>

    /**
     * Compare every version and apply all changes in one durable transaction across connections.
     * A null expected version requires absence. A failed comparison returns false without writes.
     * Return true only after durable commit. An error or cancellation may race with acknowledgement.
     */
    @Throws(Exception::class)
    public suspend fun commit(conditions: List<WalletRecordCondition>, changes: List<WalletRecordChange>): Boolean

    /**
     * Reserve exclusive access before any irreversible key or record deletion. Throw when another
     * handle uses this wallet. Hold the reservation until [erase] or [close].
     */
    @Throws(Exception::class)
    public suspend fun reserveErasure()

    /** Erase this wallet's records and host-owned protection material under its reservation. Safe to retry. */
    @Throws(Exception::class)
    public suspend fun erase()

    /** Release this connection and its reservations without changing wallet records. Safe to repeat. */
    @Throws(Exception::class)
    public suspend fun close()
}

/** Wallet-local record address. Both components are opaque, case-sensitive SDK identifiers. */
public data class WalletRecordKey(public val collection: String, public val id: String)

/** SDK-assigned unique write version and versioned, confidential payload. Preserve both exactly. */
public class WalletRecordValue(public val version: String, public val payload: String) {
    override fun toString(): String = "WalletRecordValue(redacted)"
}

/** One address and its current value returned by a snapshot read or a page. */
public class WalletRecord(public val key: WalletRecordKey, public val value: WalletRecordValue)

/** Version required for one record when the transaction commits. Null requires an absent record. */
public class WalletRecordCondition(public val key: WalletRecordKey, public val version: String?)

/** Put [value] at [key], or remove that record when [value] is null. */
public class WalletRecordChange(public val key: WalletRecordKey, public val value: WalletRecordValue?)

/** Action the integrating app can take when its storage cannot complete a wallet operation. */
public enum class HostWalletStorageFailure {
    /** Protected data is currently locked. */ LOCKED,
    /** The backend cannot currently be reached. */ UNAVAILABLE,
    /** Stored wallet data failed an integrity or format check. */ CORRUPT,
    /** Another open connection holds the wallet or its erasure reservation. */ IN_USE,
}

/** A redacted storage error from a host adapter or the SDK's versioned record reader. */
public class HostWalletStorageException(public val reason: HostWalletStorageFailure, cause: Throwable? = null) :
    IllegalStateException("Host wallet storage: ${reason.name.lowercase()}", cause)

internal suspend inline fun <T> hostStoreCall(block: () -> T): T = try {
    block()
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (failure: HostWalletStorageException) {
    throw failure
} catch (failure: Exception) {
    throw HostWalletStorageException(HostWalletStorageFailure.UNAVAILABLE, failure)
}
