package id.walt.wallet2.history

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A credential type and a path within it. Mdoc paths start with the namespace. */
@Serializable
data class HistoryClaim(val credentialType: String, val path: List<String>) {
    init {
        require(credentialType.length in 1..1024 && path.size in 1..32)
        require(path.all { it.length in 1..256 })
    }
}

/** Identity established by the request verifier from the authenticated leaf. */
@Serializable
data class HistoryRelyingParty(
    val legalName: String, val identifier: String, val memberState: String,
    val certificateSha256: String, val contacts: List<String> = emptyList(),
)

@Serializable
enum class HistoryOutcome {
    Pending, Completed, Declined, Failed, DeliveryUnconfirmed, Prepared, HandoffStarted, Cancelled,
}

@Serializable
enum class HistoryReason { UserDeclined, RequestNotVerified, AuthenticationRejected, KeyUnavailable, StorageUnavailable, NetworkUnavailable, PendingIssuance, ProtocolFailure, IntegrityFailure, Interrupted, DeliveryUnknown }

@Serializable
enum class HistoryNotification { Unattempted, Unconfirmed, Delivered, PreparedForHost }

/** Values and protocol payloads are deliberately absent. Only producers that observed a stage populate it. */
@Serializable
data class HistoryFacts(
    val outcome: HistoryOutcome,
    val reason: HistoryReason? = null,
    val relyingParty: HistoryRelyingParty? = null,
    val requested: List<HistoryClaim> = emptyList(),
    val selected: List<HistoryClaim> = emptyList(),
    val unavoidable: List<HistoryClaim> = emptyList(),
    val disclosed: List<HistoryClaim> = emptyList(),
    val constructed: List<HistoryClaim> = emptyList(),
    val notification: HistoryNotification? = null,
    val operation: String? = null,
    val protection: String? = null,
    val trustedReaderNames: List<String> = emptyList(),
    val issuer: String? = null,
    val issuerMetadataSigned: Boolean? = null,
    val offered: List<String> = emptyList(),
    val selectedCopies: Map<String, Int> = emptyMap(),
    val copiesRequested: Int? = null,
    val copiesSaved: Int? = null,
    val approvedPayment: Map<String, String> = emptyMap(),
) {
    init {
        require(copiesRequested == null || copiesRequested >= 0)
        require(copiesSaved == null || copiesSaved >= 0)
    }
}

/** Fields safe to disclose in a report. Adding a local fact cannot extend this list implicitly. */
internal fun HistoryFacts.reportFacts() = HistoryFacts(
    outcome, reason, relyingParty, requested, selected, unavoidable, disclosed, constructed, notification,
    trustedReaderNames = trustedReaderNames,
)

/** Only the fields observed for this kind of operation leave the wallet. */
fun HistoryFacts.portableFacts(type: String): HistoryFacts = when (type) {
    "SecurityException" -> HistoryFacts(outcome, reason)
    "Presentation" -> reportFacts().copy(operation = operation)
    "CredentialIssuance", "CredentialReissuance" -> HistoryFacts(outcome, reason, issuer = issuer,
        issuerMetadataSigned = issuerMetadataSigned, offered = offered, selectedCopies = selectedCopies,
        copiesRequested = copiesRequested, copiesSaved = copiesSaved)
    else -> HistoryFacts(outcome, reason, operation = operation, protection = protection)
}

/** The bounded, inert presentation evidence supplied by an external TS10 writer. */
@Serializable
data class RecordedPresentation(
    val parties: List<String> = emptyList(),
    val requested: List<HistoryClaim> = emptyList(),
    val presented: List<HistoryClaim> = emptyList(),
)

/** Local references never enter a portable log or a report. */
@Serializable
data class HistoryLinks(
    val credentialIds: List<String> = emptyList(),
    val relatedId: String? = null, val pendingIds: List<String> = emptyList(),
    val configurationById: Map<String, String> = emptyMap(),
    val awaitingSave: Set<String> = emptySet(),
)

@Serializable
enum class HistoryProvenance { Wallet, Imported, Legacy }

@Serializable
data class HistoryEntry(
    val id: String, val time: String?, val type: String, val result: String,
    val provenance: HistoryProvenance, val facts: HistoryFacts? = null,
    val links: HistoryLinks = HistoryLinks(),
    val recordedDetails: List<HistoryDetailRow> = emptyList(),
    val recordedPresentation: RecordedPresentation? = null,
) {
    /** An entry can be signed only when its source and original time are available. */
    val reportable: Boolean get() = sharing && provenance != HistoryProvenance.Legacy && time != null
    internal val sharing: Boolean get() = type in setOf("Presentation", "W2WPresentation", "PseudonymPresentation")
}

@Serializable
data class HistoryPage(val entries: List<HistoryEntry>, val nextCursor: String?)

/** Logical operation identity and observation time survive a retry and a later outcome. */
data class WalletHistoryEvent(
    val id: String = Uuid.random().toString(), val time: Instant = Clock.System.now(),
    val type: String, val facts: HistoryFacts, val links: HistoryLinks = HistoryLinks(),
) {
    fun requireUpdateOf(prior: HistoryEntry) {
        require(prior.provenance == HistoryProvenance.Wallet && prior.time == time.toString())
        if (prior.type == "CredentialIssuance" && type == "CredentialReissuance") {
            require(prior.facts == facts && prior.links == links)
            return
        }
        require(prior.type == type)
        val previous = requireNotNull(prior.facts)
        require(previous.outcome in setOf(HistoryOutcome.Pending, HistoryOutcome.Prepared,
            HistoryOutcome.DeliveryUnconfirmed, HistoryOutcome.HandoffStarted) ||
            (previous.outcome == HistoryOutcome.Declined && previous.notification == HistoryNotification.Unattempted &&
                previous.copy(notification = facts.notification,
                    requested = if (previous.requested.isEmpty()) facts.requested else previous.requested,
                    relyingParty = previous.relyingParty ?: facts.relyingParty) == facts) ||
            (previous.outcome == HistoryOutcome.Declined && previous.notification == HistoryNotification.Unconfirmed &&
                previous.copy(notification = facts.notification) == facts)) {
            "Completed history cannot be replaced"
        }
    }

    fun portable(): JsonObject = localRecord(facts.portableFacts(type))

    /** Includes the local authorization summary. Never transfer this projection. */
    fun localRecord(): JsonObject = localRecord(facts)

    private fun localRecord(facts: HistoryFacts): JsonObject = buildJsonObject {
        put("transactionIdentifier", id)
        put("time", time.toString())
        // A wallet observation may lack mandatory TS10 party, purpose or issuer details.
        // Keep the observed facts in an extension instead of inventing those fields.
        put("transactionType", "OtherTransaction")
        put("walletHistoryKind", type)
        put("otherTransaction", buildJsonObject { put("description", facts.operation?.takeIf { it.isNotBlank() } ?: type) })
        put("transactionResult", if (facts.outcome == HistoryOutcome.Completed) "Completed" else "NotCompleted")
        put("walletHistoryVersion", 1)
        put("walletHistory", Json.encodeToJsonElement(HistoryFacts.serializer(), facts))
    }
}

/** Bound to one authenticated wallet. Updates may only advance a previously retained operation. */
fun interface WalletHistoryWriter {
    suspend fun record(event: WalletHistoryEvent)
}

/** A cursor belongs to its wallet and filter. The next page is empty only when there are no matching entries left. */
interface WalletHistoryStore : WalletHistoryWriter {
    suspend fun page(type: String?, cursor: String?, limit: Int): HistoryPage
    suspend fun get(id: String): HistoryEntry?
    suspend fun purge(id: String): Boolean
}
