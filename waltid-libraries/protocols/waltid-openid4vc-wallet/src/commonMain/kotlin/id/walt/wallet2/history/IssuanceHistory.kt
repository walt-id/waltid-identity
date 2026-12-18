package id.walt.wallet2.history

import id.walt.credentials.display.CredentialTitles
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

internal fun issuanceOffer(issuer: String, signed: Boolean, offered: List<String>) = HistoryIssuance(
    issuer = issuer.substringBefore('?').substringBefore('#').take(512),
    issuerMetadataSigned = signed,
    offered = offered.map { it.take(256) },
)

internal suspend fun WalletHistoryStore.recordOffer(session: String, offer: WalletIssuanceOfferPreview) {
    val issuer = offer.issuer
    advanceIssuance(session) { facts, links ->
        val issuance = issuanceOffer(issuer.identifier, issuer.metadataProvenance is WalletIssuanceMetadataProvenance.Signed,
            offer.credentials.map { it.configurationId })
        val local = if (displayLocales == null) links else links.copy(
            issuerName = issuer.name.historyName(),
            credentialNames = buildMap {
                for (card in offer.credentials) {
                    if (card.configurationId.length > 256) continue
                    val title = card.name.historyName() ?: card.fallbackTitle().historyName()
                    if (title != null && title != card.configurationId) put(card.configurationId, title)
                }
            },
        )
        facts.copy(issuance = issuance) to local
    }
}

private fun WalletIssuanceCredentialPreview.fallbackTitle(): String {
    if (vct == null && doctype == null) return format
    val type = buildJsonObject {
        vct?.let { put("vct", it) }
        doctype?.let { put("docType", it) }
    }
    return CredentialTitles.fromPayload(format, type.toString())
}

internal fun HistoryIssuance.withSelections(selections: List<ResolvedWalletCredentialSelection>): HistoryIssuance {
    val copies = selections.groupBy { it.selection.credentialConfigurationId }
        .mapValues { (_, targets) -> targets.sumOf { it.bindings.size } }
    return copy(selectedCopies = copies, copiesRequested = copies.values.sum())
}

/** Portable operation IDs cannot be used to resume an issuance session. */
internal fun issuanceHistoryId(session: String) =
    SHA256().digest(("walt.id/issuance/history/v1/" + session).encodeToByteArray()).toHexString()

/** Bind a reviewed migration issuer visit to its original local issuance operation. */
suspend fun WalletHistoryStore.markMigrationReissuance(session: String) {
    val entry = get(issuanceHistoryId(session)) ?: return
    if (entry.type != "CredentialIssuance" || entry.provenance != HistoryProvenance.Wallet) return
    record(WalletHistoryEvent(entry.id, Instant.parse(requireNotNull(entry.time)), "CredentialReissuance",
        requireNotNull(entry.facts), entry.links))
}

internal suspend fun WalletHistoryStore.advanceIssuance(session: String,
    change: (HistoryFacts, HistoryLinks) -> Pair<HistoryFacts, HistoryLinks>) {
    val row = get(issuanceHistoryId(session)) ?: return
    val old = row.facts ?: return
    if (old.outcome !in setOf(HistoryOutcome.Pending, HistoryOutcome.DeliveryUnconfirmed)) return
    val (facts, refs) = change(old, row.links)
    record(WalletHistoryEvent(row.id, Instant.parse(requireNotNull(row.time)), row.type, facts, refs))
}

internal suspend fun WalletHistoryStore.issuanceResult(result: WalletIssuanceOutcome, resolvedPending: String? = null,
    copies: List<StoredCredential> = emptyList(),
) {
    val saved = when (result) {
        is WalletIssuanceOutcome.Stored -> result.credentialIds
        is WalletIssuanceOutcome.Deferred -> result.storedCredentialIds
        is WalletIssuanceOutcome.Failed -> result.storedCredentialIds
        is WalletIssuanceOutcome.Cancelled -> emptyList()
    }
    val delivered = copies.filter { it.id in saved }
    val targets = when (result) {
        is WalletIssuanceOutcome.Stored -> result.storedTargets
        is WalletIssuanceOutcome.Deferred -> result.storedTargets
        is WalletIssuanceOutcome.Failed -> result.storedTargets
        is WalletIssuanceOutcome.Cancelled -> emptyMap()
    }.mapValues { it.value.credentialConfigurationId }
    // A real delivery after erasure gets a new identity, without reviving the deleted offer.
    if (resolvedPending != null && saved.isNotEmpty() && get(issuanceHistoryId(result.sessionId)) == null) {
        val delivery = issuanceHistoryId("delivery/$resolvedPending")
        if (get(delivery) == null) record(WalletHistoryEvent(id = delivery, type = "CredentialIssuance",
            facts = HistoryFacts(HistoryOutcome.Completed, issuance = HistoryIssuance(copiesSaved = saved.size)),
            links = HistoryLinks(credentialIds = saved, configurationById = targets).withCredentials(delivered)))
        return
    }
    advanceIssuance(result.sessionId) { facts, links ->
        val ids = (links.credentialIds + saved).distinct()
        val pending = when (result) {
            is WalletIssuanceOutcome.Cancelled -> if (resolvedPending == null) emptyList() else links.pendingIds - resolvedPending
            else -> (links.pendingIds.filter { it != resolvedPending } + when (result) {
                is WalletIssuanceOutcome.Deferred -> result.credentials.map { it.id }
                is WalletIssuanceOutcome.Failed -> result.deferredCredentials.map { it.id }
                else -> emptyList()
            }).distinct()
        }
        val stage = when (result) {
            is WalletIssuanceOutcome.Cancelled -> if (pending.isEmpty()) HistoryOutcome.Declined else HistoryOutcome.Pending
            is WalletIssuanceOutcome.Failed -> when {
                result.error.canRetryOffer || pending.isNotEmpty() -> HistoryOutcome.Pending
                result.error.code in setOf(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN, WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN) -> HistoryOutcome.DeliveryUnconfirmed
                else -> HistoryOutcome.Failed
            }
            else -> if (pending.isEmpty()) HistoryOutcome.Completed else HistoryOutcome.Pending
        }
        val reason = when {
            result is WalletIssuanceOutcome.Cancelled && pending.isEmpty() -> HistoryReason.UserDeclined
            result is WalletIssuanceOutcome.Failed -> when (result.error.code) {
                WalletIssuanceErrorCode.CRYPTO -> HistoryReason.KeyUnavailable
                WalletIssuanceErrorCode.STORAGE, WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN -> HistoryReason.StorageUnavailable
                WalletIssuanceErrorCode.NETWORK -> HistoryReason.NetworkUnavailable
                WalletIssuanceErrorCode.AUTHORIZATION_FAILED -> HistoryReason.AuthenticationRejected
                WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN -> HistoryReason.DeliveryUnknown
                else -> HistoryReason.ProtocolFailure
            }
            pending.isNotEmpty() -> HistoryReason.PendingIssuance
            else -> null
        }
        val configurations = (links.configurationById + targets).toMutableMap()
        val localSave = links.awaitingSave.intersect(pending.toSet()).toMutableSet()
        if (result is WalletIssuanceOutcome.Deferred) result.credentials.forEach {
            configurations[it.id] = it.credentialConfigurationId
        }
        if (result is WalletIssuanceOutcome.Failed) result.deferredCredentials.forEach { item ->
            item.credentialConfigurationId?.let { configurations[item.id] = it }
            if (item.status == WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE) localSave.add(item.id)
        }
        facts.copy(outcome = stage, reason = reason, issuance = (facts.issuance ?: HistoryIssuance()).copy(copiesSaved = ids.size)) to
            links.copy(credentialIds = ids, pendingIds = pending, awaitingSave = localSave,
                configurationById = configurations.filterKeys { it in ids || it in pending }).withCredentials(delivered)
    }
}
