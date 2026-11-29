package id.walt.wallet2.persistence.stores

import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.wallet2.data.HolderKeyBinding
import id.walt.wallet2.data.HolderKeyBindingErrorCode
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.status.CredentialStatusInventory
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
public class SqlDelightCredentialStore private constructor(
    private val queries: WalletPersistenceQueries,
    status: SqlDelightStatusInventory,
) : WalletCredentialStore, CredentialStatusInventory by status {
    /** Opens the foreground credential store in the already-open database. */
    public constructor(queries: WalletPersistenceQueries) : this(queries, SqlDelightStatusInventory(queries))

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
        var after: String? = null
        do {
            val page = credentialsPage(after, 64)
            for (record in page) emit(record)
            after = page.lastOrNull()?.id
        } while (page.size == 64)
    }

    /** Read a bounded page from the credential ID index, strictly after [afterId]. */
    override suspend fun credentialsPage(afterId: String?, limit: Int): List<StoredCredential> {
        require(limit in 1..512)
        val rows = afterId?.let { queries.nextCredentialPage(it, limit.toLong()) } ?: queries.firstCredentialPage(limit.toLong())
        return rows.executeAsList().map { it.toStoredCredential() }
    }

    /**
     * Stores a credential and its display metadata.
     */
    override suspend fun addCredential(entry: StoredCredential) {
        storeInTransaction(entry)
    }

    /** Writes through the same SQL connection as a wallet migration receipt. May join its transaction. */
    public fun storeInTransaction(entry: StoredCredential) {
        val rawString = entry.credential.serializedForWalletPersistence()
        queries.transaction {
            if (queries.selectCredentialById(entry.id).executeAsOneOrNull()?.serialized_credential != rawString) {
                queries.deleteCredentialStatus(entry.id)
            }
            queries.insertCredential(
                id = entry.id,
                serialized_credential = rawString,
                format = entry.credential.format,
                label = entry.label,
                added_at = entry.addedAt?.toEpochMilliseconds() ?: Clock.System.now().toEpochMilliseconds(),
                metadata = entry.metadata?.let { json.encodeToString(JsonObject.serializer(), it) },
                holder_key_binding = entry.holderKeyBinding?.let { json.encodeToString(HolderKeyBinding.serializer(), it) },
            )
        }
    }

    /**
     * Removes a credential by wallet-local identifier.
     */
    override suspend fun removeCredential(id: String): Boolean {
        val exists = queries.selectCredentialById(id).executeAsOneOrNull() != null
        if (exists) queries.transaction {
            queries.deleteCredentialStatus(id)
            queries.deleteCredentialById(id)
        }
        return exists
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

internal fun DigitalCredential.serializedForWalletPersistence(): String =
    (this as? SelectivelyDisclosableVerifiableCredential)?.signedWithDisclosures?.takeIf { it.isNotBlank() }
        ?: signed?.takeIf { it.isNotBlank() }
        ?: credentialData.toString()
