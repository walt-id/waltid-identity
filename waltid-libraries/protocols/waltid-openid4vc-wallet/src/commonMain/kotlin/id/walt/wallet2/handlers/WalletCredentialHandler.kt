package id.walt.wallet2.handlers

import id.walt.credentials.CredentialParser
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.withImportedHolderKeyBinding
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Raw import outside an issuance session. Validate issuer trust separately before importing.
 *
 * @constructor Supply an encoded credential and optional wallet label.
 */
@Serializable
data class ImportCredentialRequest(
    /** Encoded credential to parse and store. Treat all claims as sensitive. */
    val rawCredential: String,
    /** Optional local display label with no authority over issuer identity. */
    val label: String? = null,
)

/** Direct credential import for shared wallet integrations that perform their own trust checks. */
object WalletCredentialHandler {
    /** Parses and stores a new card, recording an imported holder binding when available. This bypasses issuance receipt verification. */
    suspend fun importCredential(wallet: Wallet, request: ImportCredentialRequest): StoredCredential {
        val (_, credential) = CredentialParser.detectAndParse(request.rawCredential)
        val stored = StoredCredential(
            id = Uuid.random().toString(),
            credential = credential,
            label = request.label,
            addedAt = Clock.System.now(),
        )
        return wallet.withImportedHolderKeyBinding(stored).also { wallet.addCredential(it) }
    }
}
