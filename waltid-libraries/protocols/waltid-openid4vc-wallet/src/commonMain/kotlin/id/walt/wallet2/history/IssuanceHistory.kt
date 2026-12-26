package id.walt.wallet2.history

import id.walt.credentials.display.CredentialTitles
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.*
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

private fun String.historyIssuer() = substringBefore('?').substringBefore('#').take(512)

internal fun issuanceOffer(issuer: String, signed: Boolean, offered: List<String>) = HistoryIssuance(
    issuer = issuer.historyIssuer(),
    issuerMetadataSigned = signed,
    offered = offered.map { it.take(256) },
)

internal suspend fun WalletHistoryStore.beginIssuance(session: String, issuer: String? = null) =
    record(WalletHistoryEvent(id = issuanceHistoryId(session), type = "CredentialIssuance",
        facts = HistoryFacts(HistoryOutcome.Pending, HistoryReason.Interrupted,
            issuance = issuer?.let { HistoryIssuance(issuer = it.historyIssuer()) })))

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
    update(issuanceHistoryId(session)) { entry ->
        if (entry.type != "CredentialIssuance" || entry.provenance != HistoryProvenance.Wallet) return@update null
        WalletHistoryEvent(entry.id, Instant.parse(requireNotNull(entry.time)), "CredentialReissuance",
            requireNotNull(entry.facts), entry.links)
    }
}

internal suspend fun WalletHistoryStore.advanceIssuance(
    session: String,
    change: (HistoryFacts, HistoryLinks) -> Pair<HistoryFacts, HistoryLinks>,
) = update(issuanceHistoryId(session)) { row ->
    val old = row.facts ?: return@update null
    if (old.outcome != HistoryOutcome.Pending && old.outcome != HistoryOutcome.DeliveryUnconfirmed) return@update null
    val (facts, refs) = change(old, row.links)
    WalletHistoryEvent(row.id, Instant.parse(requireNotNull(row.time)), row.type, facts, refs)
}

internal fun HistoryFacts.withSaved(links: HistoryLinks) =
    copy(issuance = (issuance ?: HistoryIssuance()).copy(copiesSaved = links.credentialIds.size))

// A later success cannot confirm an earlier delivery in the same offer.
internal fun HistoryFacts.withIssuerNotification(status: HistoryNotification) =
    copy(notification = if (notification == null || notification == status) status else HistoryNotification.Unconfirmed)

internal suspend fun WalletHistoryStore.issuanceResult(result: WalletIssuanceOutcome, resolvedPending: String? = null,
    copies: List<StoredCredential> = emptyList(), notification: HistoryNotification? = null, recovered: Set<String> = emptySet(),
) {
    val (saved, storedTargets) = when (result) {
        is WalletIssuanceOutcome.Stored -> result.credentialIds to result.storedTargets
        is WalletIssuanceOutcome.Deferred -> result.storedCredentialIds to result.storedTargets
        is WalletIssuanceOutcome.Failed -> result.storedCredentialIds to result.storedTargets
        is WalletIssuanceOutcome.Cancelled -> copies.map { it.id } to emptyMap<String, CredentialIssuanceTarget>()
    }
    val targets = storedTargets.mapValues { it.value.credentialConfigurationId }
    fun settle(facts: HistoryFacts, links: HistoryLinks, savedIds: List<String>): Pair<HistoryFacts, HistoryLinks> {
        val ids = (links.credentialIds + savedIds).distinct()
        val pending = when (result) {
            is WalletIssuanceOutcome.Cancelled -> if (resolvedPending == null) emptyList() else links.pendingIds - resolvedPending
            else -> (links.pendingIds.filter { it != resolvedPending } + when (result) {
                is WalletIssuanceOutcome.Deferred -> result.credentials.map { it.id }
                is WalletIssuanceOutcome.Failed -> result.deferredCredentials.map { it.id }
                else -> emptyList()
            }).distinct()
        }
        val failure = result as? WalletIssuanceOutcome.Failed
        val reason = when (failure?.error?.code) {
            null -> null
            WalletIssuanceErrorCode.CRYPTO -> HistoryReason.KeyUnavailable
            WalletIssuanceErrorCode.STORAGE, WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN -> HistoryReason.StorageUnavailable
            WalletIssuanceErrorCode.NETWORK -> HistoryReason.NetworkUnavailable
            WalletIssuanceErrorCode.AUTHORIZATION_FAILED -> HistoryReason.AuthenticationRejected
            WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN -> HistoryReason.DeliveryUnknown
            else -> HistoryReason.ProtocolFailure
        }
        // Only a retired delivery can leave a permanent gap while another card is pending.
        val incomplete = when {
            failure != null && failure.retry == null && resolvedPending != null && resolvedPending !in pending -> reason
            links.incompleteDelivery != null -> links.incompleteDelivery
            result is WalletIssuanceOutcome.Cancelled -> HistoryReason.UserDeclined
            else -> null
        }
        val stage = when {
            pending.isNotEmpty() || failure?.retry != null -> HistoryOutcome.Pending
            failure?.error?.code == WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN ||
                failure?.error?.code == WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN -> HistoryOutcome.DeliveryUnconfirmed
            failure != null || (incomplete != null && incomplete != HistoryReason.UserDeclined) -> HistoryOutcome.Failed
            result is WalletIssuanceOutcome.Cancelled && resolvedPending == null && ids.isEmpty() -> HistoryOutcome.Declined
            incomplete != null && (ids.isEmpty() || ids.size != facts.issuance?.copiesRequested) -> HistoryOutcome.Cancelled
            else -> HistoryOutcome.Completed
        }
        val detail = reason ?: when (stage) {
            HistoryOutcome.Declined -> HistoryReason.UserDeclined
            HistoryOutcome.Failed -> incomplete
            HistoryOutcome.Pending -> HistoryReason.PendingIssuance
            else -> null
        }
        val configurations = (links.configurationById + targets).toMutableMap()
        if (result is WalletIssuanceOutcome.Cancelled && resolvedPending != null) {
            configurations[resolvedPending]?.let { configuration -> savedIds.forEach { configurations[it] = configuration } }
        }
        val localSave = links.awaitingSave.intersect(pending.toSet()).toMutableSet()
        if (result is WalletIssuanceOutcome.Deferred) result.credentials.forEach {
            configurations[it.id] = it.credentialConfigurationId
        }
        if (result is WalletIssuanceOutcome.Failed) result.deferredCredentials.forEach { item ->
            item.credentialConfigurationId?.let { configurations[item.id] = it }
            if (item.status == WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE) localSave.add(item.id)
        }
        val updated = links.copy(credentialIds = ids, pendingIds = pending, awaitingSave = localSave,
            incompleteDelivery = incomplete.takeIf { pending.isNotEmpty() },
            configurationById = configurations.filterKeys { it in ids || it in pending }).withCredentials(copies.filter { it.id in savedIds })
        return facts.copy(outcome = stage, reason = detail).withSaved(updated) to updated
    }
    val retained = advanceIssuance(result.sessionId) { facts, links -> settle(facts, links, saved) }
    if (retained || resolvedPending == null) return

    // A delivery after erasure must not bring back cards saved before the retry.
    val delivery = "delivery/$resolvedPending"
    val fresh = copies.map { it.id }.filter { it in saved && it !in recovered }
    val updated = advanceIssuance(delivery) { facts, links ->
        settle(notification?.let(facts::withIssuerNotification) ?: facts, links, fresh)
    }
    if (updated || result is WalletIssuanceOutcome.Cancelled || fresh.isEmpty()) return
    val (facts, links) = settle(HistoryFacts(HistoryOutcome.Pending, notification = notification), HistoryLinks(), fresh)
    record(WalletHistoryEvent(id = issuanceHistoryId(delivery), type = "CredentialIssuance", facts = facts, links = links))
}
