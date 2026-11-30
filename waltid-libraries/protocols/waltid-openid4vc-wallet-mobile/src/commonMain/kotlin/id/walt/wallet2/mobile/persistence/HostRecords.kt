package id.walt.wallet2.mobile.persistence

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/** The SDK owns the envelope, collection names and domain payloads. Hosts retain opaque values. */
@Serializable
private data class RecordEnvelope(val version: Int, val value: String)

internal class HostRecords(private val connection: HostWalletConnection) {
    suspend fun get(key: WalletRecordKey): String? = read(key)?.value?.decode()

    suspend fun read(key: WalletRecordKey): WalletRecord? {
        val records = hostStoreCall { connection.read(listOf(key)) }
        if (records.size > 1 || records.any { it.key != key || it.value.version.isEmpty() }) {
            throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
        }
        return records.singleOrNull()
    }

    /** Read related records as one snapshot without taking a write transaction. */
    suspend fun snapshot(keys: Set<WalletRecordKey>): Map<WalletRecordKey, String> {
        val result = hostStoreCall { connection.read(keys.toList()) }
        return buildMap {
            for (record in result) {
                if (record.key !in keys || record.key in this || record.value.version.isEmpty()) {
                    throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
                }
                put(record.key, record.value.decode())
            }
        }
    }

    suspend fun page(collection: String, after: String?, limit: Int): List<Pair<String, String>> {
        val page = hostStoreCall { connection.page(collection, after, limit) }
        if (page.size > limit || page.any { it.key.collection != collection || it.value.version.isEmpty() }) {
            throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
        }
        var previous = after
        return page.map { record ->
            if (previous?.let { compareUtf8(it, record.key.id) >= 0 } == true) {
                throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
            }
            previous = record.key.id
            record.key.id to record.value.decode()
        }
    }

    fun entries(collection: String): Flow<Pair<String, String>> = flow {
        var cursor: String? = null
        do {
            val page = page(collection, cursor, 64)
            for (entry in page) emit(entry)
            cursor = page.lastOrNull()?.first
        } while (page.size == 64)
    }

    /** The block can be repeated after a competing commit. Only pure decisions and store reads belong here. */
    suspend fun <T> transaction(block: suspend Transaction.() -> T): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            val transaction = Transaction()
            val result = transaction.block()
            currentCoroutineContext().ensureActive()
            if (transaction.commit()) return result
        }
    }

    internal inner class Transaction {
        private val observed = mutableMapOf<WalletRecordKey, WalletRecord?>()
        private val changes = mutableMapOf<WalletRecordKey, String?>()

        suspend fun get(key: WalletRecordKey): String? {
            if (key in changes) return changes[key]
            if (key !in observed) observed[key] = read(key)
            return observed[key]?.value?.decode()
        }

        suspend fun write(key: WalletRecordKey, value: String?) {
            get(key)
            changes[key] = value
        }

        suspend fun commit(): Boolean {
            val conditions = observed.map { (key, record) -> WalletRecordCondition(key, record?.value?.version) }
            val updates = changes.map { (key, content) ->
                val value = content?.let { WalletRecordValue(Uuid.random().toString(), Json.encodeToString(RecordEnvelope(1, it))) }
                WalletRecordChange(key, value)
            }
            return hostStoreCall { connection.commit(conditions, updates) }
        }
    }

    private fun WalletRecordValue.decode(): String {
        val envelope = try {
            Json.decodeFromString<RecordEnvelope>(payload)
        } catch (failure: kotlinx.serialization.SerializationException) {
            throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT, failure)
        }
        if (envelope.version != 1) throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT)
        return envelope.value
    }

    // Kotlin compares UTF-16 code units. On-disk key order is unsigned UTF-8 on both platforms.
    private fun compareUtf8(left: String, right: String): Int {
        val a = left.encodeToByteArray()
        val b = right.encodeToByteArray()
        for (index in 0 until minOf(a.size, b.size)) {
            val diff = (a[index].toInt() and 255) - (b[index].toInt() and 255)
            if (diff != 0) return diff
        }
        return a.size.compareTo(b.size)
    }
}
