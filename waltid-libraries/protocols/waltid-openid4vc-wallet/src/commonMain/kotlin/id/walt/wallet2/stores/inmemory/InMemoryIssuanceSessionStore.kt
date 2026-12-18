package id.walt.wallet2.stores.inmemory

import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import id.walt.wallet2.handlers.AtomicWalletIssuanceSessionCreationStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-local issuance state. Closing the process loses pending work and any retained results.
 *
 * @constructor Create a separate empty store for each wallet.
 */
class InMemoryIssuanceSessionStore : AtomicWalletIssuanceSessionCreationStore {
    private val records = linkedMapOf<String, WalletIssuanceSessionRecord>()
    private val mutex = Mutex()

    /** Reads the current record by ID, or null if absent. */
    override suspend fun get(id: String) = mutex.withLock { records[id] }
    /** Returns a snapshot of the records in this instance. */
    override suspend fun list() = mutex.withLock { records.values.toList() }
    /** Adds a record or replaces the one with the same ID under the store lock. */
    override suspend fun put(record: WalletIssuanceSessionRecord) { mutex.withLock { records[record.id] = record } }
    override suspend fun putIfAbsent(record: WalletIssuanceSessionRecord): Boolean = mutex.withLock {
        if (records.containsKey(record.id)) false else { records[record.id] = record; true }
    }
    override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
        require(replacement == null || expected.id == replacement.id) { "Cannot change a continuation record ID" }
        return mutex.withLock {
            if (records[expected.id] != expected) false else {
                if (replacement == null) records.remove(expected.id) else records[expected.id] = replacement
                true
            }
        }
    }
    /** Removes one record. Returns false when it was already absent. */
    override suspend fun remove(id: String) = mutex.withLock { records.remove(id) != null }
}
