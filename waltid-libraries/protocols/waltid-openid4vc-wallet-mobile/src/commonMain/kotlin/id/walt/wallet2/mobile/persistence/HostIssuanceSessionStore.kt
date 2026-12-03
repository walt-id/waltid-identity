package id.walt.wallet2.mobile.persistence

import id.walt.wallet2.handlers.AtomicWalletIssuanceSessionCreationStore
import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json

internal class HostIssuanceSessionStore(private val records: HostRecords) : AtomicWalletIssuanceSessionCreationStore {
    private fun key(id: String) = WalletRecordKey("issuance", id)

    override suspend fun get(id: String): WalletIssuanceSessionRecord? =
        records.get(key(id))?.let { Json.decodeFromString<WalletIssuanceSessionRecord>(it).also { record -> require(record.id == id) } }

    override suspend fun list(): List<WalletIssuanceSessionRecord> = records.entries("issuance").map { (id, value) ->
        Json.decodeFromString<WalletIssuanceSessionRecord>(value).also { require(it.id == id) }
    }.toList()

    override suspend fun put(record: WalletIssuanceSessionRecord) = records.transaction {
        write(key(record.id), Json.encodeToString(record))
    }

    override suspend fun putIfAbsent(record: WalletIssuanceSessionRecord): Boolean = records.transaction {
        if (get(key(record.id)) != null) return@transaction false
        write(key(record.id), Json.encodeToString(record))
        true
    }

    override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
        require(replacement == null || replacement.id == expected.id)
        return records.transaction {
            val address = key(expected.id)
            if (get(address)?.let { Json.decodeFromString<WalletIssuanceSessionRecord>(it) } != expected) return@transaction false
            write(address, replacement?.let { Json.encodeToString(it) })
            true
        }
    }

    override suspend fun remove(id: String): Boolean = records.transaction {
        if (get(key(id)) == null) return@transaction false
        write(key(id), null)
        true
    }
}
