package id.walt.wallet2.persistence.stores

import id.walt.credentials.CredentialParser
import id.walt.wallet2.data.HolderKeyBinding
import id.walt.wallet2.data.HolderKeyBindingErrorCode
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.serializedCredential
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.WalletCredentialInventory
import id.walt.wallet2.data.WalletCredentialSummary
import id.walt.wallet2.data.toCredentialSummary
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.status.CredentialStatusInventory
import id.walt.wallet2.status.StoredCredentialStatusInventory
import id.walt.wallet2.status.StoredCredentialStatusRow
import id.walt.wallet2.persistence.db.Credentials
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Instant

private val json = Json { ignoreUnknownKeys = true }

/**
 * SQLDelight-backed implementation of [WalletCredentialStore] for mobile wallets.
 */
internal class SqlDelightCredentialStore private constructor(
    private val queries: WalletPersistenceQueries,
    private val status: SqlDelightStatusInventory,
) : WalletCredentialStore, WalletCredentialInventory, WalletCredentialIdIndex,
    CredentialStatusInventory by status, StoredCredentialStatusInventory {
    /** Opens the foreground credential store in the already-open database. */
    public constructor(queries: WalletPersistenceQueries) : this(queries, SqlDelightStatusInventory(queries))

    /** Reads the current unparsed status row for wallet-local [id], or returns null if the credential is absent. */
    override suspend fun readStatusRow(id: String): StoredCredentialStatusRow? = status.readStatusRow(id)

    /**
     * Reads up to [limit] unparsed status rows in wallet-local ID order, strictly after [afterId].
     * A null [afterId] starts at the first row. The supported [limit] is 1 through 1,001.
     */
    override suspend fun statusRows(afterId: String?, limit: Int): List<StoredCredentialStatusRow> =
        status.statusRows(afterId, limit)

    /**
     * Loads a stored credential by wallet-local identifier.
     */
    override suspend fun getCredential(id: String): StoredCredential? {
        val row = queries.selectCredentialById(id).executeAsOneOrNull() ?: return null
        return row.toStoredCredential()
    }

    /**
     * Emits all stored credentials from the mobile database.
     */
    override suspend fun listCredentials(): Flow<StoredCredential> = flow {
        queries.selectAllCredentials().executeAsList().forEach { row ->
            emit(row.toStoredCredential())
        }
    }

    internal fun migrationRecords(): Flow<StoredCredential> = flow {
        var offset = 0L
        while (true) {
            val page = queries.migrationCredentialPage(offset).executeAsList()
            if (page.isEmpty()) break
            for (row in page) emit(row.toStoredCredential())
            offset += page.size
        }
    }

    /** Reads IDs in record order without decoding credentials. */
    override suspend fun orderedCredentialIds(): List<String> = queries.selectCredentialIds().executeAsList()

    /** Reads display fields in record order without loading signed payloads. */
    override suspend fun credentialSummaries(): List<WalletCredentialSummary> =
        queries.selectCredentialSummaries { id, format, issuer, subject, label, addedAt, types, metadata ->
            WalletCredentialSummary(id, format, issuer, subject, label,
                Instant.fromEpochMilliseconds(addedAt).toString(), types, metadata)
        }.executeAsList()

    /**
     * Stores a credential and its display metadata.
     */
    override suspend fun addCredential(entry: StoredCredential) {
        storeInTransaction(entry)
    }

    /** Writes through the same SQL connection as a wallet migration receipt. May join its transaction. */
    internal fun storeInTransaction(entry: StoredCredential) {
        val rawString = entry.serializedCredential
        val summary = entry.toCredentialSummary()
        queries.transaction {
            queries.deleteCredentialStatusForReplacement(entry.id, rawString)
            queries.insertCredential(
                id = entry.id,
                format = entry.credential.format,
                label = entry.label,
                added_at = entry.addedAt?.toEpochMilliseconds() ?: Clock.System.now().toEpochMilliseconds(),
                metadata = summary.metadataJson,
                issuer = summary.issuer,
                subject = summary.subject,
                type_metadata = summary.typeMetadataJson,
                holder_key_binding = entry.holderKeyBinding?.let { json.encodeToString(HolderKeyBinding.serializer(), it) },
                serialized_credential = rawString,
            )
        }
    }

    /**
     * Removes a credential by wallet-local identifier.
     */
    override suspend fun removeCredential(id: String): Boolean = queries.transactionWithResult {
        queries.deleteCredentialStatus(id)
        queries.deleteCredentialById(id)
        queries.credentialStatusChanges().executeAsOne() == 1L
    }

    private suspend fun Credentials.toStoredCredential(): StoredCredential {
        val (_, credential) = CredentialParser.detectAndParse(serialized_credential)
        return StoredCredential(
            id = id,
            credential = credential,
            label = label,
            addedAt = Instant.fromEpochMilliseconds(added_at),
            metadata = metadata?.let { json.decodeFromString(JsonObject.serializer(), it) },
            holderKeyBinding = holder_key_binding?.let { decodeHolderKeyBinding(it) },
        )
    }

    private fun Credentials.decodeHolderKeyBinding(serialized: String): HolderKeyBinding = try {
        json.decodeFromString(HolderKeyBinding.serializer(), serialized)
    } catch (cause: Exception) {
        throw HolderKeyBindingException(
            code = HolderKeyBindingErrorCode.BINDING_INVALID,
            credentialId = id,
            message = "Credential '$id' has an invalid persisted holder-key binding",
            cause = cause,
        )
    }
}
