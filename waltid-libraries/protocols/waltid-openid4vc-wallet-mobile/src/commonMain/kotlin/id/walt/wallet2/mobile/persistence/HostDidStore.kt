package id.walt.wallet2.mobile.persistence

import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.mobile.identity.HostSigningIdentityJournal
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal class HostDidStore(private val records: HostRecords, private val journal: HostSigningIdentityJournal) : WalletDidStore {
    private fun key(id: String) = WalletRecordKey("dids", id)
    override suspend fun getDefaultDid() = journal.active()?.did
    override suspend fun getDid(did: String) = records.get(key(did))?.let { WalletDidEntry(did, Json.parseToJsonElement(it).jsonObject) }
    override suspend fun listDids() = records.entries("dids").map { (id, value) -> WalletDidEntry(id, Json.parseToJsonElement(value).jsonObject) }
    override suspend fun addDid(entry: WalletDidEntry) = records.transaction { write(key(entry.did), entry.document.toString()) }
    override suspend fun removeDid(did: String): Boolean = records.transaction {
        if (get(key(did)) == null) return@transaction false
        write(key(did), null)
        true
    }
}
