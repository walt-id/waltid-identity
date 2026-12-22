package id.walt.wallet2.status

import id.walt.wallet2.data.StoredCredential

/** The signed data required for status work. An unreadable record still occupies its place in the inventory. */
sealed interface CredentialStatusInput {
    /** Nonblank wallet-local ID. Keep unreadable entries addressable by this same ID. */
    val id: String

    /**
     * Readable input from one consistent store view.
     *
     * @constructor Pair the signed record with its current evidence revision and notice, including any
     * acknowledgement.
     */
    data class Signed(
        /** The signed record used for discovery, authentication and conditional writes. */
        val credential: StoredCredential,
        /** Current write revision and optional durable evidence from the same read as the signed bytes. */
        val storedStatus: CredentialStatusStoredRecord? = null,
        /** Notice and acknowledgement from that same read, if present. */
        val notice: CredentialStatusNoticeState? = null,
    ) : CredentialStatusInput {
        /** Wallet-local record ID. Scope it to the owning wallet and store. */
        override val id: String get() = credential.id
    }

    /**
     * A present row whose signed bytes cannot be decoded. Other rows remain eligible for checks.
     * Propagate storage failures and cancellation instead of classifying them as bad bytes.
     *
     * @constructor Keep the actual ID so the host can locate the damaged row.
     */
    data class Unreadable(
        /** ID of the present but undecodable record. */
        override val id: String,
    ) : CredentialStatusInput
}

/** Optional status-only paging over the same wallet and records as [CredentialStatusNoticeStore.readStatusInput]. */
interface CredentialStatusInventory : CredentialStatusNoticeStore {
    /**
     * Return up to [limit] rows in stable ID order, starting strictly after [afterId], or at the beginning for
     * null. Include unreadable IDs once. Short pages are allowed. Only an empty page ends the scan. Duplicate
     * IDs and oversized pages fail the scan. Throw on storage errors.
     */
    suspend fun statusPage(afterId: String?, limit: Int): List<CredentialStatusInput>
}
