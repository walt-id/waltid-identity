package id.walt.wallet2.history

import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.wallet2.data.StoredCredential
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A credential type and a path within it. Mdoc paths start with the namespace.
 * For a matched SD-JWT the type is its own vct, including when a parent type was requested.
 */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@ConsistentCopyVisibility
data class HistoryClaim internal constructor(
    val credentialType: String,
    val path: List<String>,
    // Preserve query constraints only when they differ from the credential actually used.
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val acceptedTypes: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val coversChildren: Boolean = false,
) {
    constructor(credentialType: String, path: List<String>) : this(credentialType, path, emptyList())

    internal fun field(): HistoryClaim? = when {
        coversChildren -> null
        acceptedTypes.isEmpty() -> this
        else -> HistoryClaim(credentialType, path)
    }

    override fun toString(): String = "HistoryClaim(<redacted>)"

    init {
        require(credentialType.isNotBlank() && path.size in 1..32)
        require(path.all { it.isNotBlank() })
    }
}

/** Identity established by the request verifier from the authenticated leaf. */
@Serializable
data class HistoryRelyingParty(
    val legalName: String, val identifier: String, val memberState: String,
    val certificateSha256: String, val contacts: List<String> = emptyList(),
) {
    override fun toString(): String = "HistoryRelyingParty(<redacted>)"
}

@Serializable
enum class HistoryOutcome {
    Pending, Completed, Declined, Failed, DeliveryUnconfirmed, Prepared, HandoffStarted, Cancelled,
}

@Serializable
enum class HistoryReason { UserDeclined, RequestNotVerified, AuthenticationRejected, KeyUnavailable, StorageUnavailable, NetworkUnavailable, PendingIssuance, ProtocolFailure, IntegrityFailure, Interrupted, DeliveryUnknown }

@Serializable
enum class HistoryNotification { Unattempted, Unconfirmed, Delivered, PreparedForHost }

/** Configurations offered by the issuer, the holder’s choices and the observed save count. */
@Serializable
data class HistoryIssuance(
    val issuer: String? = null,
    val issuerMetadataSigned: Boolean? = null,
    val offered: List<String> = emptyList(),
    val selectedCopies: Map<String, Int> = emptyMap(),
    val copiesRequested: Int? = null,
    val copiesSaved: Int? = null,
) {
    override fun toString(): String = "HistoryIssuance(<redacted>)"

    init {
        require(copiesRequested == null || copiesRequested >= 0)
        require(copiesSaved == null || copiesSaved >= 0)
    }
}

/** Recorded decisions without credential values. Payment terms remain local to the wallet. */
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
    /** Delivery status of the issuer or verifier notification, when applicable. */
    val notification: HistoryNotification? = null,
    val operation: String? = null,
    val protection: String? = null,
    val trustedReaderNames: List<String> = emptyList(),
    val issuance: HistoryIssuance? = null,
    val approvedPayment: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "HistoryFacts(<redacted>)"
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
    "CredentialIssuance", "CredentialReissuance" -> HistoryFacts(outcome, reason, notification = notification, issuance = issuance)
    else -> HistoryFacts(outcome, reason, operation = operation, protection = protection)
}

/** The source presentation evidence supplied by an external TS10 writer. */
@Serializable
data class RecordedPresentation(
    val parties: List<String> = emptyList(),
    val requested: List<HistoryClaim> = emptyList(),
    val presented: List<HistoryClaim> = emptyList(),
) {
    override fun toString(): String = "RecordedPresentation(<redacted>)"
}

// A malformed display hint must never prevent recording the transaction.
internal fun String?.historyName(): String? = this?.trim()?.takeIf {
    it.length in 1..128 && it.none(Char::isISOControl)
}

/** Local references and display names never enter a portable log or a report. */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@ConsistentCopyVisibility
data class HistoryLinks internal constructor(
    val credentialIds: List<String> = emptyList(),
    val relatedId: String? = null, val pendingIds: List<String> = emptyList(),
    val configurationById: Map<String, String> = emptyMap(),
    val awaitingSave: Set<String> = emptySet(),
    private val versions: Map<String, String> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val incompleteDelivery: HistoryReason? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val issuerName: String? = null,
    /** Keyed by offer configuration for issuance, by selected copy for sharing. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val credentialNames: Map<String, String> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) internal val cardByType: Map<String, String> = emptyMap(),
) {
    /** Link a follow-up event to its source, or leave the event unlinked. */
    constructor(relatedId: String? = null) : this(credentialIds = emptyList(), relatedId = relatedId)

    internal fun withCredentials(records: Collection<StoredCredential>): HistoryLinks = copy(
        credentialIds = (credentialIds + records.map { it.id }).distinct(),
        versions = records.associate { it.id to it.historyVersion() } + versions,
    )

    /** Compare the same snapshot that will be displayed. An ID alone is insufficient. */
    fun matches(record: StoredCredential): Boolean =
        record.id in credentialIds && versions[record.id] == record.historyVersion()

    override fun toString(): String = "HistoryLinks(<redacted>)"
}

// A signed SD-JWT can be re-stored with different disclosures under the same ID.
private fun StoredCredential.historyVersion(): String {
    val sd = credential as? SelectivelyDisclosableVerifiableCredential
    val material = buildJsonArray {
        add(credential.format)
        add(credential.signed)
        add(sd?.signedWithDisclosures)
        add(Json.encodeToJsonElement(sd?.disclosures))
        add(Json.encodeToJsonElement(holderKeyBinding))
    }
    return SHA256().digest(material.toString().encodeToByteArray()).toHexString()
}

@Serializable
enum class HistoryProvenance { Wallet, Imported }

@Serializable
data class HistoryEntry(
    val id: String, val time: String?, val type: String, val result: String,
    val provenance: HistoryProvenance, val facts: HistoryFacts? = null,
    val links: HistoryLinks = HistoryLinks(),
    /** Allowlisted source fields keyed by their TS10 member names. These are unverified display values. */
    val recordedDetails: Map<String, List<String>> = emptyMap(),
    val erasureClaims: List<HistoryClaim> = emptyList(),
    val recordedPresentation: RecordedPresentation? = null,
) {
    override fun toString(): String = "HistoryEntry(<redacted>)"

    /** An entry can be signed only when its source and original time are available. */
    val reportable: Boolean get() = sharing && time != null
    internal val sharing: Boolean get() = type in setOf("Presentation", "W2WPresentation", "PseudonymPresentation")
}

@Serializable
data class HistoryPage(val entries: List<HistoryEntry>, val nextCursor: String?)

/** Logical operation identity and observation time survive a retry and a later outcome. */
data class WalletHistoryEvent(
    val id: String = Uuid.random().toString(), val time: Instant = Clock.System.now(),
    val type: String, val facts: HistoryFacts, val links: HistoryLinks = HistoryLinks(),
) {
    override fun toString(): String = "WalletHistoryEvent(<redacted>)"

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
    /** Null keeps identifiers only. An empty list selects the default display in local metadata. */
    val displayLocales: List<String>? get() = null

    suspend fun page(type: String?, cursor: String?, limit: Int): HistoryPage
    suspend fun get(id: String): HistoryEntry?

    /**
     * Apply [change] atomically to the current entry. Return true if the entry exists, even when
     * [change] returns null to leave it untouched. An absent or erased entry returns false.
     * The store may retry [change], so keep it free of side effects.
     */
    suspend fun update(id: String, change: (HistoryEntry) -> WalletHistoryEvent?): Boolean

    suspend fun purge(id: String): Boolean
}
