package id.walt.wallet2.history

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A list item without claim paths, payment terms or navigation targets.
 * [name] is absent for events without a counterparty. In that case, lead with [action].
 */
@Serializable
data class HistorySummary(
    val id: String, val type: String, val time: String?, val provenance: HistoryProvenance,
    val result: String, val outcome: HistoryOutcome?, val name: String?, val action: String,
) {
    override fun toString(): String = "HistorySummary(<redacted>)"
}

@Serializable
data class HistorySummaryPage(val entries: List<HistorySummary>, val nextCursor: String?)

@Serializable
data class HistoryDetailRow(
    val label: String, val value: String,
    /** Local credential or pending item in [HistoryEntry.links], absent for imported or signed evidence. */
    val linkId: String? = null,
) {
    override fun toString(): String = "HistoryDetailRow(<redacted>)"
}

@Serializable
data class HistorySection(val title: String, val rows: List<HistoryDetailRow>, val kind: Kind = Kind.Metadata) {
    enum class Kind { Metadata, Claims, Credentials }
    override fun toString(): String = "HistorySection(<redacted>)"
}

@Serializable
data class HistoryIdentity(val role: String, val name: String, val assurance: String, val rows: List<HistoryDetailRow>) {
    override fun toString(): String = "HistoryIdentity(<redacted>)"
}

/** Passive review content, independent of the current inventory, request processor and network. */
@Serializable
data class HistoryDetail(
    val title: String, val time: String?, val outcome: String, val source: String, val reportable: Boolean,
    val identity: HistoryIdentity?, val sections: List<HistorySection>,
) {
    override fun toString(): String = "HistoryDetail(<redacted>)"
}

/** Stable transaction types and default English labels for a history picker. */
val historyFilters: Map<String, String> = mapOf(
    "Presentation" to "Sharing", "CredentialIssuance" to "Issuance", "CredentialReissuance" to "Reissuance",
    "CredentialDeletion" to "Credential removal", "DPAReport" to "Reports", "KeyLifecycle" to "Keys",
    "StatusListSync" to "Status updates", "SecurityException" to "Security events",
    "W2WPresentation" to "Wallet sharing", "W2WPresentationRequest" to "Wallet requests",
    "PseudonymGeneration" to "New pseudonyms", "PseudonymDeletion" to "Removed pseudonyms",
    "PseudonymPresentation" to "Pseudonymous sign-in", "CertificateIssuance" to "Certificates issued",
    "CertificateDeletion" to "Certificates removed", "SigningSealing" to "Signing and sealing",
    "DataDeletionRequest" to "Erasure requests", "OtherTransaction" to "Other transactions",
)

private fun HistoryEntry.title() = when (type) {
        "Presentation" -> "Sharing details"
        "W2WPresentation" -> if (result == "Completed") "Shared with another wallet" else "Wallet sharing"
        "W2WPresentationRequest" -> if (result == "Completed") "Requested from another wallet" else "Wallet request"
        "CredentialIssuance", "CredentialReissuance" -> "Issuance details"
        "CredentialDeletion" -> if (result == "Completed") "Credential removed" else "Credential removal"
        "KeyLifecycle" -> "Key event"
        "StatusListSync" -> "Status-list sync"
        "SecurityException" -> "Security event"
        "PseudonymGeneration" -> if (result == "Completed") "Pseudonym created" else "Pseudonym creation"
        "PseudonymDeletion" -> "Pseudonym removal"
        "PseudonymPresentation" -> "Pseudonymous sign-in"
        "CertificateIssuance" -> "Certificate issuance"
        "CertificateDeletion" -> "Certificate removal"
        "SigningSealing" -> "Document signing or sealing"
        "DataDeletionRequest" -> "Erasure request"
        "DPAReport" -> "Report to a data protection authority"
        else -> "Transaction details"
    }

private val HistoryEntry.issuance get() = type == "CredentialIssuance" || type == "CredentialReissuance"
private val HistoryEntry.partyName get() = facts?.relyingParty?.legalName ?: facts?.trustedReaderNames?.firstOrNull()
    ?: recordedPresentation?.parties?.firstOrNull() ?: recordedDetails["interactingPartyName"]?.firstOrNull()
    ?: when (type) {
        "CertificateIssuance", "CertificateDeletion" -> recordedDetails["certificateIssuerName"]
        "DPAReport" -> recordedDetails["dpaName"]
        else -> recordedDetails["credentialIssuerName"]
    }?.firstOrNull()
    ?: links.issuerName?.takeIf { issuance && provenance == HistoryProvenance.Wallet }
    ?: facts?.issuance?.issuer?.substringAfter("://")?.substringBefore('/')?.substringAfterLast('@')

private fun HistoryEntry.action(): String =
    when {
        type == "DPAReport" -> when (facts?.outcome) {
            HistoryOutcome.Cancelled -> "Report cancelled"
            HistoryOutcome.HandoffStarted -> "Report handoff started"
            HistoryOutcome.Prepared -> "Report prepared"
            else -> title()
        }
        sharing -> when (facts?.outcome) {
            HistoryOutcome.Declined -> "Declined request"
            HistoryOutcome.Completed -> if (facts.disclosed.isEmpty()) "Sharing completed" else "Shared identity details"
            HistoryOutcome.Prepared -> "Prepared response"
            HistoryOutcome.Failed -> "Sharing failed"
            HistoryOutcome.DeliveryUnconfirmed -> "Delivery unconfirmed"
            else -> "Sharing request"
        }
        issuance -> when (facts?.outcome) {
            HistoryOutcome.Completed -> if (type == "CredentialReissuance") "Credential reissued" else "Received credentials"
            HistoryOutcome.Declined -> "Declined offer"
            HistoryOutcome.Cancelled -> if ((facts.issuance?.copiesSaved ?: 0) > 0) "Partially received" else "Issuance cancelled"
            HistoryOutcome.Failed -> "Issuance failed"
            HistoryOutcome.DeliveryUnconfirmed -> "Issuance unconfirmed"
            HistoryOutcome.Pending -> when {
                facts.reason != HistoryReason.PendingIssuance -> "Issuance outcome unknown"
                links.awaitingSave.isNotEmpty() -> "Waiting to save credentials"
                links.credentialIds.isNotEmpty() -> "Some credentials still pending"
                else -> "Waiting for issuer"
            }
            else -> if (result == "Completed") "Received credentials" else "Credential offer"
        }
        type == "KeyLifecycle" -> {
            val operation = when (facts?.operation) {
                "Generation" -> "Key generation"
                "Destruction" -> "Key destruction"
                "Import" -> "Key import"
                else -> facts?.operation ?: "Key operation"
            }
            when (facts?.outcome) {
                HistoryOutcome.Failed -> "$operation failed"
                HistoryOutcome.Pending, HistoryOutcome.DeliveryUnconfirmed -> "$operation unconfirmed"
                else -> operation
            }
        }
        type == "StatusListSync" -> when (facts?.outcome) {
            HistoryOutcome.Completed -> "Updated credential status"
            HistoryOutcome.Failed -> "Status update failed"
            else -> "Status update unconfirmed"
        }
        type == "SecurityException" -> "Security incident"
        else -> title()
    }

fun HistoryEntry.summary() = HistorySummary(id, type, time, provenance, result, facts?.outcome,
    partyName ?: when {
        sharing -> "Unknown requester"
        issuance -> "Unknown issuer"
        else -> null
    }, action())

private fun String.words() = replace('_', ' ').replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase()
    .replaceFirstChar(Char::uppercase)

// Never collapse two different configurations or disclosure groups under the same title.
private fun Collection<String>.distinctTitles(name: (String) -> String?): Map<String, String> {
    val titles = associateWith { name(it) ?: it }.toMutableMap()
    val owners = titles.keys.groupBy(titles::getValue)
    val conflicts = ArrayDeque(owners.filterValues { it.size > 1 }.keys)
    // An identifier used as a fallback may itself be another item's display name.
    while (conflicts.isNotEmpty()) {
        for (id in owners[conflicts.removeFirst()].orEmpty()) {
            if (titles[id] == id) continue
            titles[id] = id
            conflicts.addLast(id)
        }
    }
    return titles
}

fun HistoryEntry.details(): HistoryDetail {
    val outcome = when (facts?.outcome) {
        HistoryOutcome.Completed -> when {
            sharing -> if (facts.disclosed.isEmpty()) "Sharing completed" else "Identity details shared"
            issuance -> if (type == "CredentialReissuance") "Credentials reissued" else "Credentials received"
            type == "KeyLifecycle" || type == "StatusListSync" -> action()
            else -> "Completed"
        }
        HistoryOutcome.Declined -> if (sharing) "Declined before sharing" else "Declined"
        HistoryOutcome.Cancelled -> if (issuance) action() else "Cancelled"
        HistoryOutcome.DeliveryUnconfirmed -> "Delivery unconfirmed"
        HistoryOutcome.HandoffStarted -> "Handoff started"
        HistoryOutcome.Pending -> if (facts.reason == HistoryReason.PendingIssuance) "Issuance pending" else "Outcome unknown"
        else -> facts?.outcome?.name ?: if (result == "NotCompleted") "Not completed" else result
    }
    val source = when (provenance) {
        HistoryProvenance.Wallet -> "Recorded by this wallet"
        HistoryProvenance.Imported -> "Imported history"
    }
    val party = facts?.relyingParty
    val issue = facts?.issuance
    val identity = if (!sharing && !issuance && type != "DataDeletionRequest") null else HistoryIdentity(
        if (issuance) "Issuer" else "Relying party",
        partyName ?: "Authenticated identity unavailable",
        when {
            provenance != HistoryProvenance.Wallet -> "As recorded by the source wallet"
            party != null || !facts?.trustedReaderNames.isNullOrEmpty() -> "Verified at the time"
            issue?.issuerMetadataSigned == true -> "Signed issuer metadata"
            issuance && links.issuerName != null -> "Issuer-provided name"
            issue?.issuer != null -> "Issuer address"
            else -> "No verified name recorded"
        },
        buildList {
            party?.let {
                add(HistoryDetailRow("Registered identifier", it.identifier))
                add(HistoryDetailRow("Member State", it.memberState))
                it.contacts.forEach { value -> add(HistoryDetailRow("Certificate contact", value)) }
                add(HistoryDetailRow("Certificate SHA-256", it.certificateSha256))
            }
            issue?.issuer?.let { add(HistoryDetailRow("Issuer address", it)) }
            (recordedPresentation?.parties ?: recordedDetails["interactingPartyName"])?.forEach { add(HistoryDetailRow("Recorded party name", it)) }
        })
    val sections = buildList {
        fun section(title: String, kind: HistorySection.Kind = HistorySection.Kind.Metadata, block: MutableList<HistoryDetailRow>.() -> Unit) {
            val rows = buildList(block)
            if (rows.isNotEmpty()) add(HistorySection(title, rows, kind))
        }
        fun MutableList<HistoryDetailRow>.row(label: String, value: String?) {
            if (!value.isNullOrBlank()) add(HistoryDetailRow(label, value))
        }
        section("Transaction") {
            recordedDetails.forEach { (key, values) ->
                val label = when (key) {
                    "credentialIdentifier" -> "Credential type"
                    "credentialIssuerName" -> "Issuer"
                    "certificateIssuerName" -> "Certificate issuer"
                    "interactingPartyName" -> if (identity == null) "Recorded party name" else return@forEach
                    "purpose" -> "Purpose"
                    "dpaName" -> "Authority"
                    "dpaCountry" -> "Authority country"
                    "fileName" -> "Document label"
                    "alias" -> "Alias"
                    "description" -> "Description"
                    "reasonOfNoncompletion" -> "Recorded reason"
                    "credentialNumberRequested" -> "Requested copies"
                    "credentialNumberIssued" -> "Issued copies"
                    else -> return@forEach
                }
                values.forEach { row(label, it) }
            }
            erasureClaims.forEach { row("Erasure requested", it.credentialType + " · " + it.path.joinToString(" › ")) }
            if (facts == null && recordedDetails.isEmpty() && erasureClaims.isEmpty() && recordedPresentation == null)
                row("Decision", "Decision details weren’t recorded")
            row("Operation", facts?.operation)
            row("Protection", facts?.protection)
            if (facts?.reason != HistoryReason.PendingIssuance) row("Reason", facts?.reason?.name?.words())
            row(if (issuance) "Issuer notification" else "Verifier notification", facts?.notification?.name?.words())
        }
        val local = if (provenance == HistoryProvenance.Wallet && (issuance || sharing)) links else HistoryLinks()
        val saved = local.credentialIds.toSet()
        val copies = (local.credentialIds + local.pendingIds).groupBy(local.configurationById::get)
        section("Credentials", HistorySection.Kind.Credentials) {
            val selected = issue?.selectedCopies.orEmpty()
            val configurations = (issue?.offered.orEmpty() + selected.keys + copies.keys).distinct()
            val names = configurations.filterNotNull().distinctTitles(local.credentialNames::get)
            for (configuration in configurations) {
                val ids = copies[configuration].orEmpty()
                val count = configuration?.let(selected::get)
                val title = configuration?.let(names::getValue)
                if (title != null && (ids.isEmpty() || ids.size < (count ?: 0))) {
                    row(title, count?.let { "Selected × $it" } ?: "Offered")
                }
                val byName = if (sharing) ids.groupBy(local.credentialNames::get) else emptyMap()
                ids.forEachIndexed { index, id ->
                    val state = when {
                        sharing -> "Selected for sharing"
                        id in saved -> "Saved"
                        id in local.awaitingSave -> "Waiting to save"
                        else -> "Pending issuance"
                    }
                    val name = title ?: local.credentialNames[id]
                    val peers = byName[name] ?: ids
                    val status = if (name != null && peers.size > 1) {
                        val position = if (sharing) peers.indexOf(id) else index
                        "$state · ${position + 1} of ${peers.size}"
                    } else state
                    val label = name ?: if (ids.size == 1) "Credential" else "Credential ${index + 1}"
                    add(HistoryDetailRow(label, status, id))
                }
            }
        }
        // Keep totals when individual rows cannot account for every copy, for example after import.
        section("Copies") {
            val known = saved.size + local.pendingIds.size
            row("Requested copies", issue?.copiesRequested?.takeIf { known == 0 || it != known }?.toString())
            row("Saved copies", issue?.copiesSaved?.takeIf { known == 0 || it != saved.size }?.toString())
        }
        // Concrete response fields already account for their parent and wildcard selectors.
        val requested = (facts?.requested ?: recordedPresentation?.requested.orEmpty()).mapNotNull { it.field() }
        val shared = (facts?.disclosed ?: recordedPresentation?.presented.orEmpty()).toSet()
        val prepared = facts?.constructed.orEmpty()
        val selected = facts?.selected.orEmpty().mapNotNull { it.field() }
        val inherent = facts?.unavoidable.orEmpty()
        val fields = (shared + prepared + requested + selected + inherent).distinct()
        val groups = fields.groupBy { it.credentialType }
        val titles = groups.keys.distinctTitles { local.cardByType[it]?.let(local.credentialNames::get) }
        groups.forEach { (credential, claims) ->
            val labels = claims.associateWith { it.path.joinToString(" › ") { part -> part.words() } }
            val counts = labels.values.groupingBy { it }.eachCount()
            section(titles.getValue(credential), HistorySection.Kind.Claims) {
                for ((claim, label) in labels) {
                    val status = when {
                        claim in shared && type == "W2WPresentationRequest" -> "Received"
                        claim in shared && claim in inherent -> "Shared · always included"
                        claim in shared -> "Shared"
                        claim in prepared -> "Prepared · delivery unconfirmed"
                        facts?.outcome == HistoryOutcome.Declined -> "Declined"
                        facts?.outcome == HistoryOutcome.Completed && prepared.isNotEmpty() -> "Not shared"
                        claim in selected -> "Selected"
                        else -> "Requested"
                    }
                    // Humanized identifiers can coincide, even within one credential.
                    row(if (counts[label] == 1) label else Json.encodeToString(claim.path), status)
                }
            }
        }
        section("Payment authorization") {
            paymentHistoryLabels.forEach { (key, label) -> row(label, facts?.approvedPayment?.get(key)) }
        }
    }
    return HistoryDetail(title(), time, outcome, source, reportable, identity, sections)
}
