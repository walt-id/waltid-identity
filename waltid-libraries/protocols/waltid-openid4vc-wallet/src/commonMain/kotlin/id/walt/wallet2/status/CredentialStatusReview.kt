package id.walt.wallet2.status

import id.walt.errors.ClientFacingError
import id.walt.errors.HttpStatusError
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard

/**
 * A selected advisory is missing, ambiguous or changed. Reread the selection and ask for fresh approval.
 *
 * @constructor Reports a stale decision without exposing credential IDs.
 */
class CredentialStatusReviewChangedException : IllegalStateException("Credential status changed. Review the updated information before sharing."),
    HttpStatusError, ClientFacingError {
    override val status: Int get() = 409
}

/**
 * Capture the exact [selectedIds] and their opaque [reviewed] advisory revisions. Each check rereads local
 * evidence and throws [CredentialStatusReviewChangedException] for a missing, ambiguous or changed selection.
 * Timestamps alone do not change a revision. The caller still binds the selected signed records and
 * disclosures.
 */
fun WalletCredentialStatusService.reviewGuard(selectedIds: Set<String>, reviewed: Map<String, String>): PresentationReviewGuard {
    val selection = selectedIds.toSet()
    val revisions = reviewed.toMap()
    return PresentationReviewGuard {
        val current = selectedStatuses(selection)
        if (selection.any { id ->
                val records = current.filter { it.reference.credentialId == id }
                records.size != 1 || records.single().presentation.advisoryRevision != revisions[id]
            }) throw CredentialStatusReviewChangedException()
    }
}
