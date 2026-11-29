package id.walt.wallet2.history

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/** Local references never enter a portable log or a report. */
@Serializable
data class HistoryLinks(
    val credentialIds: List<String> = emptyList(), val pendingId: String? = null,
    val relatedId: String? = null, val pendingIds: List<String> = emptyList(),
)

@Serializable
enum class HistoryProvenance { Wallet, Imported, Legacy }

@Serializable
data class HistoryEntry(
    val id: String, val time: String?, val type: String, val result: String,
    val provenance: HistoryProvenance, val facts: HistoryFacts? = null,
    val links: HistoryLinks = HistoryLinks(),
    val recordedDetails: List<HistoryDetailRow> = emptyList(),
) {
    val reportable: Boolean get() = type in setOf("Presentation", "W2WPresentation", "PseudonymPresentation")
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

    fun portable(): JsonObject = buildJsonObject {
        put("transactionIdentifier", id)
        put("time", time.toString())
        val localKind = type in setOf("KeyLifecycle", "StatusListSync", "SecurityException")
        put("transactionType", if (localKind) "OtherTransaction" else type)
        if (localKind) {
            put("walletHistoryKind", type)
            put("otherTransaction", buildJsonObject { put("description", facts.operation ?: type) })
        }
        if (type == "CredentialIssuance" || type == "CredentialReissuance") {
            put("credentialIssuance", buildJsonObject {
                facts.copiesRequested?.let { put("credentialNumberRequested", it) }
            })
        }
        put("transactionResult", if (facts.outcome == HistoryOutcome.Completed) "Completed" else "NotCompleted")
        put("walletHistoryVersion", 1)
        put("walletHistory", Json.encodeToJsonElement(HistoryFacts.serializer(), facts))
        if (type == "Presentation") put("presentation", buildJsonObject {
            fun paths(items: List<HistoryClaim>) = kotlinx.serialization.json.buildJsonArray {
                items.groupBy { it.credentialType }.forEach { (credential, fields) ->
                    add(buildJsonObject {
                        put("credentialIdentifier", credential)
                        put("claims", kotlinx.serialization.json.buildJsonArray {
                            fields.distinct().forEach { field -> add(JsonPrimitive(field.path.joinToString("/") {
                                it.replace("~", "~0").replace("/", "~1")
                            }.let { "/$it" })) }
                        })
                    })
                }
            }
            put("listOfClaimsRequested", paths(facts.requested))
            put("listOfClaimsPresented", paths(facts.disclosed))
            facts.reason?.let { put("reasonOfNoncompletion", it.name) }
            facts.relyingParty?.let {
                put("interactingPartyName", buildJsonObject { put("lang", "und"); put("content", it.legalName) })
                put("interactingPartyType", "ServiceProvider")
                put("interactingPartyIdentifier", buildJsonObject { put("type", "urn:oid:2.5.4.97"); put("identifier", it.identifier) })
                if (it.contacts.isNotEmpty()) put("interactingPartyContact", JsonArray((listOf(it.memberState) + it.contacts).map(::JsonPrimitive)))
            }
        })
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
