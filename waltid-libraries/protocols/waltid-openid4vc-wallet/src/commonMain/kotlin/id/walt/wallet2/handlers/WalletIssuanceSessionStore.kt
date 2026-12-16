package id.walt.wallet2.handlers

import kotlinx.serialization.Serializable

/**
 * What the wallet keeps under a record key. Recompile exhaustive `when` expressions with a
 * branch for [RESULT] and [AUTHORIZATION_BINDING]. A receipt cannot resume an exchange. See [WalletIssuanceSessionStore]
 * for upgrade requirements even when receipt retention is off.
 * [WalletIssuanceSessionState] defaults to retention off. Mobile wallets enable it.
 */
@Serializable
enum class WalletIssuanceSessionRecordKind {
    /** Offer review, browser return, signing decision or an in-flight claim. */
    ACTIVE_SESSION,
    /** One collection request or received batch awaiting local storage. */
    DEFERRED_CREDENTIAL,
    /** Replay protection for client-attestation challenges scoped to an authorization flow. */
    CLIENT_ATTESTATION_FRESHNESS,
    /** Short-lived outcome and local identifiers. Never a resumable protocol request. */
    RESULT,
    /** Private split browser claims and DPoP sender bindings. Older readers cannot decode this kind. */
    AUTHORIZATION_BINDING,
}

/**
 * Opaque issuance continuation stored outside the protocol engine.
 *
 * [payload] can contain authorization codes, PKCE material, access tokens, and deferred
 * transaction identifiers and received credentials awaiting local storage. Implementations must
 * protect its confidentiality and integrity at rest.
 *
 * @constructor Preserve the complete opaque value and timestamp for conditional updates.
 */
@Serializable
data class WalletIssuanceSessionRecord(
    /** Opaque primary key within this wallet. Use the entire record for conditional replacement. */
    val id: String,
    /** Owning session or isolated operation reference. Keep distinct from the record key. */
    val sessionId: String,
    /** Payload category. Preserve unknown or unreadable records until the owner can safely handle them. */
    val kind: WalletIssuanceSessionRecordKind,
    /** Private engine data. Preserve exactly, encrypt and authenticate at rest, and omit from logs. */
    val payload: String,
    /** UTC write time in milliseconds since the Unix epoch. Preserve it on reads. */
    val updatedAtEpochMilliseconds: Long,
)

/**
 * Durable storage boundary for one wallet's issuance continuations. A store instance must be
 * scoped to its wallet; listing or clearing it must never expose another wallet's records.
 *
 * Implementations are an authoritative security boundary and must reject records whose integrity
 * cannot be established. Mobile SDK factories provide an integrity-protected, encrypted SQLDelight
 * implementation. Callers constructing the protocol engine directly may omit the store and receive
 * process-local continuation semantics.
 *
 * Upgrade all readers and writers of a shared store together. Wallet2 1.3.1 cannot read a
 * `polling` marker inside a deferred record, even when receipt retention is disabled. A poll
 * can leave this marker after an interruption. Preserve the record and reconcile the outcome
 * with the issuer. Do not mix versions or roll back to an older reader after new-format writes.
 */
interface WalletIssuanceSessionStore {
    /** Returns the exact record or null when absent. Propagate unreadable or unauthenticated data as a failure. */
    suspend fun get(id: String): WalletIssuanceSessionRecord?

    /** Returns all records for this wallet. Do not silently omit unreadable entries or update their timestamps. */
    suspend fun list(): List<WalletIssuanceSessionRecord>

    /** Writes or replaces the entire record under its ID. Return only after committing the write. */
    suspend fun put(record: WalletIssuanceSessionRecord)

    /** Removes only the named record and returns whether it existed. Propagate storage failures. */
    suspend fun remove(id: String): Boolean
}

/**
 * Atomic continuation updates, coordinated across connections to the backing store.
 *
 * Implement this capability for cross-runtime claim exclusion. The released
 * [WalletIssuanceSessionStore] remains supported with serialized updates within one wallet runtime;
 * its persisted snapshots alone do not exclude concurrent writers in another runtime.
 */
interface AtomicWalletIssuanceSessionStore : WalletIssuanceSessionStore {
    /**
     * Atomically replaces a record only when every stored field equals [expected]. Returns false
     * for a missing or changed record. A null replacement removes the matching record. A non-null
     * replacement must have the same ID. Implementations must
     * coordinate across all connections to the backing store, not just this adapter instance.
     */
    suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean
}

/**
 * Adds atomic creation for records shared by different wallet runtimes. Existing store interfaces
 * remain supported; implement this capability for cross-runtime client-attestation freshness.
 */
interface AtomicWalletIssuanceSessionCreationStore : AtomicWalletIssuanceSessionStore {
    /** Inserts [record] only if its ID is absent across all connections; never replaces an existing row. */
    suspend fun putIfAbsent(record: WalletIssuanceSessionRecord): Boolean
}
