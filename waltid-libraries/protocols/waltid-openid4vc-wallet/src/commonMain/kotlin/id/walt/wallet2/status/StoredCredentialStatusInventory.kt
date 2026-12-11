@file:OptIn(ExperimentalObjCRefinement::class)

package id.walt.wallet2.status

import id.walt.wallet2.data.StoredCredential
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * Foreground store integration for deferring credential parsing. Opt in only if these reads
 * apply the same visibility and ordering as the store's status inventory.
 */
interface StoredCredentialStatusInventory : CredentialStatusInventory {
    /** Return one consistent row for [id], null if absent. Keep undecodable rows visible and propagate storage errors. */
    @HiddenFromObjC
    suspend fun readStatusRow(id: String): StoredCredentialStatusRow?

    /**
     * Use the same exclusive ID cursor, limit, visibility and empty end page as [CredentialStatusInventory.statusPage]. Preserve each
     * row until decoding finishes.
     */
    @HiddenFromObjC
    suspend fun statusRows(afterId: String?, limit: Int): List<StoredCredentialStatusRow>
}

/** Exact credential representation, status evidence and notice from a single store read. */
@HiddenFromObjC
interface StoredCredentialStatusRow {
    /** Wallet-local record ID. Scope it to the owning wallet and store. */
    val id: String
    /** Current write revision and optional durable evidence from the same read as the signed bytes. */
    val storedStatus: CredentialStatusStoredRecord?
    /** Notice and acknowledgement from that same read, if present. */
    val notice: CredentialStatusNoticeState?

    /** A collision-resistant digest of the complete stored credential, including disclosures. */
    fun credentialDigest(): String

    /** Decodes the same stored credential. An unreadable row returns null. */
    suspend fun readCredential(): StoredCredential?
}
