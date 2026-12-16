package id.walt.wallet2.history

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.CredentialIssuanceException
import id.walt.wallet2.handlers.CredentialIssuanceStage
import id.walt.wallet2.handlers.ResolvedWalletCredentialSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlin.uuid.Uuid

/** Full-flow custodial callers can receive credentials without creating a reviewed SDK session. */
internal fun Wallet.directIssuanceFlow(
    receive: suspend ProducerScope<StoredCredential>.(DirectIssuanceHistory?) -> Unit,
): Flow<StoredCredential> = channelFlow {
    val store = history as? WalletHistoryStore
    val audit = store?.let { DirectIssuanceHistory(it) }
    audit?.begin()
    try {
        receive(audit)
    } catch (error: CancellationException) {
        // The durable intent survives interruption. No network outcome was observed.
        throw error
    } catch (error: Exception) {
        audit?.failed(error)
        throw error
    }
    audit?.finish()
}

internal class DirectIssuanceHistory(private val store: WalletHistoryStore) {
    val sessionId: String = Uuid.random().toString()

    suspend fun begin() = store.record(WalletHistoryEvent(id = issuanceHistoryId(sessionId),
        type = "CredentialIssuance", facts = HistoryFacts(HistoryOutcome.Pending, HistoryReason.Interrupted)))

    suspend fun decision(issuer: String, signed: Boolean, offered: List<String>,
                         selections: List<ResolvedWalletCredentialSelection>) {
        val copies = selections.groupBy { it.selection.credentialConfigurationId }
            .mapValues { (_, targets) -> targets.sumOf { it.bindings.size } }
        store.advanceIssuance(sessionId) { facts, links ->
            facts.copy(issuance = HistoryIssuance(issuer = issuer.substringBefore('?').substringBefore('#').take(512),
                issuerMetadataSigned = signed, offered = offered.map { it.take(256) },
                selectedCopies = copies, copiesRequested = copies.values.sum())) to links
        }
    }

    suspend fun saved(id: String, configuration: String) = store.advanceIssuance(sessionId) { facts, links ->
        val ids = (links.credentialIds + id).distinct()
        facts.copy(issuance = (facts.issuance ?: HistoryIssuance()).copy(copiesSaved = ids.size)) to links.copy(credentialIds = ids, configurationById = links.configurationById + (id to configuration))
    }

    suspend fun deferred(id: String, configuration: String) = store.advanceIssuance(sessionId) { facts, links ->
        val pending = (links.pendingIds + id).distinct()
        facts.copy(reason = HistoryReason.PendingIssuance) to links.copy(pendingIds = pending, configurationById = links.configurationById + (id to configuration))
    }

    suspend fun finish() = store.advanceIssuance(sessionId) { facts, links ->
        if (links.pendingIds.isEmpty()) facts.copy(outcome = HistoryOutcome.Completed, reason = null) to links
        else facts.copy(outcome = HistoryOutcome.Pending, reason = HistoryReason.PendingIssuance) to links
    }

    suspend fun failed(error: Exception) = store.advanceIssuance(sessionId) { facts, links ->
        val stage = (error as? CredentialIssuanceException)?.failure?.stage
        val uncertain = stage == CredentialIssuanceStage.REQUEST || stage == CredentialIssuanceStage.STORAGE
        val outcome = when {
            links.pendingIds.isNotEmpty() -> HistoryOutcome.Pending
            uncertain -> HistoryOutcome.DeliveryUnconfirmed
            else -> HistoryOutcome.Failed
        }
        val reason = when (stage) {
            CredentialIssuanceStage.REQUEST -> HistoryReason.DeliveryUnknown
            CredentialIssuanceStage.STORAGE -> HistoryReason.StorageUnavailable
            CredentialIssuanceStage.PROOF -> HistoryReason.KeyUnavailable
            else -> HistoryReason.ProtocolFailure
        }
        facts.copy(outcome = outcome, reason = reason) to links
    }
}
