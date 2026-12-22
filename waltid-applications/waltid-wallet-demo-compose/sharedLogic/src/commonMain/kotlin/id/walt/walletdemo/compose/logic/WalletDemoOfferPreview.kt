package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.CancellationException

enum class IssuanceReviewState { Editable, Accepted, Unavailable }

/** A failed read leaves the holder choices locked until another attempt can confirm the review. */
suspend fun readIssuanceReviewState(read: suspend () -> IssuanceReviewState): IssuanceReviewState? =
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

data class WalletDemoOfferPreview(
    val issuer: WalletDemoIssuerMetadata,
    val offeredCredentials: List<WalletDemoOfferedCredentialMetadata>,
    val transactionCode: WalletDemoTransactionCodeRequirement?,
    val requiresIssuerAuthentication: Boolean = false,
    val batchSize: Int? = null,
    val holderKeyBudget: Int? = null,
    val selectionLocked: Boolean = false,
    val signingReview: WalletDemoIssuanceOutcome.Failed? = null,
) {
    val awaitingSigning: Boolean get() = signingReview != null
}

fun initialIssuanceCopyCounts(preview: WalletDemoOfferPreview, suggestedCopies: Int = 1): Map<String, Int> {
    val defaultCount = if (preview.holderKeyBudget == 0) 0 else 1
    val credential = preview.offeredCredentials.singleOrNull()
    if (credential == null || suggestedCopies <= 1) {
        return preview.offeredCredentials.associate { it.configurationId to defaultCount }
    }
    val limit = issuanceCopyLimit(preview, emptyMap(), credential.configurationId)
    return mapOf(credential.configurationId to minOf(suggestedCopies, limit))
}

fun issuanceCopyLimit(
    preview: WalletDemoOfferPreview,
    counts: Map<String, Int>,
    configurationId: String,
): Int {
    val perType = (preview.batchSize ?: 1).coerceAtLeast(1)
    val budget = preview.holderKeyBudget ?: return perType
    val reservedByOthers = preview.offeredCredentials.sumOf { credential ->
        if (credential.configurationId == configurationId) 0
        else distinctHolderKeysRequired(counts[credential.configurationId] ?: 1)
    }
    val remaining = (budget - reservedByOthers).coerceAtLeast(0)
    val sharedSingle = if (budget >= 1) 1 else 0
    return minOf(perType, maxOf(sharedSingle, remaining))
}

fun issuanceSelectionFitsHolderBudget(preview: WalletDemoOfferPreview, counts: Map<String, Int>): Boolean {
    val budget = preview.holderKeyBudget ?: return true
    val reserved = preview.offeredCredentials.sumOf { distinctHolderKeysRequired(counts[it.configurationId] ?: 1) }
    val needsCurrentHolder = preview.offeredCredentials.any { (counts[it.configurationId] ?: 1) == 1 }
    val required = if (needsCurrentHolder) maxOf(reserved, 1) else reserved
    return required <= budget
}

/** One copy reuses the current holder. Further copies each need their own stored key. */
private fun distinctHolderKeysRequired(count: Int): Int = if (count > 1) count else 0
