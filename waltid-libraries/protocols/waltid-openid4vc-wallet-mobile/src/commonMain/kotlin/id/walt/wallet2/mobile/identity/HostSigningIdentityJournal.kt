package id.walt.wallet2.mobile.identity

import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.wallet2.mobile.persistence.HostRecords
import id.walt.wallet2.mobile.persistence.HostWalletStorageException
import id.walt.wallet2.mobile.persistence.HostWalletStorageFailure
import kotlinx.serialization.SerializationException
import id.walt.wallet2.mobile.persistence.WalletRecordKey
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.stores.WalletSigningKeyStore

internal val identityJournalKey = WalletRecordKey("identity", "journal")
internal fun descriptorKey(id: String) = WalletRecordKey("keys", id)

internal class HostSigningIdentityJournal(private val records: HostRecords) : SigningIdentityJournal {
    override suspend fun read(): IdentityRecord? = records.get(identityJournalKey)?.let(::decode)

    private fun decode(value: String): IdentityRecord = try {
        recordJson.decodeFromString<IdentityRecord>(value)
    } catch (failure: SerializationException) {
        throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT, failure)
    }

    override suspend fun write(expected: IdentityRecord, record: IdentityRecord) = records.transaction {
        requireCurrent(expected)
        write(identityJournalKey, recordJson.encodeToString(record))
    }

    override suspend fun reserve(record: IdentityRecord) = records.transaction {
        require(record.phase == IdentityPhase.Preparing)
        requireCurrent(record.previous)
        val stored = get(descriptorKey(record.keyId))?.let(StoredKeyCodec::decodeFromString)
        check(stored == record.previousKey) { "Recovery key ID already exists or changed" }
        write(identityJournalKey, recordJson.encodeToString(record))
    }

    override suspend fun activate(expected: IdentityRecord, record: IdentityRecord, recovery: RecoveryRecord?, confirmation: RecoveryConfirmation): SigningIdentity {
        val active = record.activated(recovery, confirmation)
        write(expected, active)
        return requireNotNull(active.identity)
    }

    override suspend fun rollback(record: IdentityRecord) = records.transaction {
        requireCurrent(record)
        record.previousKey?.let { key -> write(descriptorKey(key.id.value), StoredKeyCodec.encodeToString(key)) }
        write(identityJournalKey, record.previous?.let { recordJson.encodeToString(it) })
    }

    private suspend fun HostRecords.Transaction.requireCurrent(expected: IdentityRecord?) {
        check(get(identityJournalKey)?.let(::decode) == expected) {
            "Signing identity changed during the operation"
        }
    }

    suspend fun active(): SigningIdentity? = read()?.let { record ->
        if (record.phase == IdentityPhase.Active) record.identity else record.previous?.identity
    }
}

internal class HostSigningKeyStore(
    provider: PlatformManagedKeyProvider, private val records: HostRecords, private val journal: HostSigningIdentityJournal,
) : WalletSigningKeyStore(provider) {
    override suspend fun descriptor(id: String) = records.get(descriptorKey(id))
    override fun descriptors() = records.entries("keys")
    override suspend fun saveDescriptor(id: String, value: String) = records.transaction { write(descriptorKey(id), value) }
    override suspend fun deleteDescriptor(id: String) = records.transaction { write(descriptorKey(id), null) }
    override suspend fun activeKeyId() = journal.active()?.keyId
}
