package id.walt.wallet2.history

import kotlinx.serialization.Serializable

@Serializable
data class HistorySummary(val name: String, val action: String)

@Serializable
data class HistoryDetailRow(val label: String, val value: String)

@Serializable
data class HistorySection(val title: String, val rows: List<HistoryDetailRow>)

@Serializable
data class HistoryIdentity(val role: String, val name: String, val assurance: String, val rows: List<HistoryDetailRow>)

/** Passive review content, independent of the current inventory, request processor and network. */
@Serializable
data class HistoryDetail(
    val title: String, val time: String?, val outcome: String, val source: String, val reportable: Boolean,
    val identity: HistoryIdentity?, val sections: List<HistorySection>,
) {
    val rows: List<HistoryDetailRow> get() = buildList {
        add(HistoryDetailRow("Time", time ?: "Unavailable"))
        add(HistoryDetailRow("Outcome", outcome))
        add(HistoryDetailRow("Source", source))
        identity?.let { add(HistoryDetailRow(it.role, it.name)); addAll(it.rows) }
        sections.forEach { addAll(it.rows) }
    }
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
        "W2WPresentation" -> "Shared with another wallet"
        "W2WPresentationRequest" -> "Requested from another wallet"
        "CredentialIssuance", "CredentialReissuance" -> "Issuance details"
        "CredentialDeletion" -> if (result == "Completed") "Credential removed" else "Credential removal"
        "KeyLifecycle" -> "Key event"
        "StatusListSync" -> "Status-list sync"
        "SecurityException" -> "Security event"
        "PseudonymGeneration" -> "Pseudonym created"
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
    ?: recordedPresentation?.parties?.firstOrNull() ?: facts?.issuer?.substringAfter("://")?.substringBefore('/')?.substringAfterLast('@')

fun HistoryEntry.summary(): HistorySummary {
    val action = when {
        type == "DPAReport" -> when (facts?.outcome) {
            HistoryOutcome.Cancelled -> "Report cancelled"
            HistoryOutcome.HandoffStarted -> "Report handoff started"
            else -> "Report prepared"
        }
        sharing -> when (facts?.outcome) {
            HistoryOutcome.Declined -> "Declined request"
            HistoryOutcome.Completed -> "Shared identity details"
            HistoryOutcome.Prepared -> "Prepared response"
            HistoryOutcome.Failed -> "Sharing failed"
            HistoryOutcome.DeliveryUnconfirmed -> "Delivery unconfirmed"
            else -> "Sharing request"
        }
        issuance -> when (facts?.outcome) {
            HistoryOutcome.Completed -> if (type == "CredentialReissuance") "Credential reissued" else "Received credentials"
            HistoryOutcome.Declined -> "Declined offer"
            HistoryOutcome.Failed -> "Issuance failed"
            HistoryOutcome.DeliveryUnconfirmed -> "Issuance unconfirmed"
            else -> "Credential offer"
        }
        else -> facts?.operation ?: title()
    }
    return HistorySummary(partyName ?: when {
        sharing -> "Unknown requester"
        issuance -> "Unknown issuer"
        else -> "Wallet"
    }, action)
}

private fun String.words() = replace('_', ' ').replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase()
    .replaceFirstChar(Char::uppercase)

fun HistoryEntry.details(): HistoryDetail {
    val outcome = when (facts?.outcome) {
        HistoryOutcome.Declined -> if (sharing) "Declined before sharing" else "Declined"
        HistoryOutcome.DeliveryUnconfirmed -> "Delivery unconfirmed"
        HistoryOutcome.HandoffStarted -> "Handoff started"
        HistoryOutcome.Pending -> if (facts.reason == HistoryReason.PendingIssuance) "Issuance pending" else "Outcome unknown"
        else -> facts?.outcome?.name ?: if (result == "NotCompleted") "Not completed" else result
    }
    val source = when (provenance) {
        HistoryProvenance.Wallet -> "This wallet"
        HistoryProvenance.Imported -> "Imported history"
        HistoryProvenance.Legacy -> "Earlier wallet record"
    }
    val party = facts?.relyingParty
    val identity = if (!sharing && !issuance) null else HistoryIdentity(
        if (issuance) "Issuer" else "Relying party",
        partyName ?: "Authenticated identity unavailable",
        when {
            provenance != HistoryProvenance.Wallet -> "As recorded by the source wallet"
            party != null || !facts?.trustedReaderNames.isNullOrEmpty() -> "Verified at the time"
            facts?.issuerMetadataSigned == true -> "Signed issuer metadata"
            facts?.issuer != null -> "Issuer address"
            else -> "No verified name recorded"
        },
        buildList {
            party?.let {
                add(HistoryDetailRow("Registered identifier", it.identifier))
                add(HistoryDetailRow("Member State", it.memberState))
                it.contacts.forEach { value -> add(HistoryDetailRow("Certificate contact", value)) }
                add(HistoryDetailRow("Certificate SHA-256", it.certificateSha256))
            }
            facts?.issuer?.let { add(HistoryDetailRow("Issuer address", it)) }
            recordedPresentation?.parties?.forEach { add(HistoryDetailRow("Recorded party name", it)) }
        })
    val sections = buildList {
        fun section(title: String, block: MutableList<HistoryDetailRow>.() -> Unit) {
            val rows = buildList(block)
            if (rows.isNotEmpty()) add(HistorySection(title, rows))
        }
        fun MutableList<HistoryDetailRow>.row(label: String, value: String?) {
            if (!value.isNullOrBlank()) add(HistoryDetailRow(label, value))
        }
        section("Transaction") {
            addAll(recordedDetails)
            if (facts == null && recordedDetails.isEmpty() && recordedPresentation == null)
                row("Decision", "Decision details weren’t recorded")
            row("Operation", facts?.operation)
            row("Protection", facts?.protection)
            row("Reason", facts?.reason?.name?.words())
            row("Verifier notification", facts?.notification?.name?.words())
        }
        section("Credentials") {
            facts?.offered?.distinct()?.forEach { configuration ->
                val count = facts.selectedCopies[configuration]
                row(configuration, count?.let { "Selected × $it" } ?: "Offered")
            }
            facts?.selectedCopies?.filterKeys { it !in facts.offered }?.forEach { (name, count) -> row(name, "Selected × $count") }
            row("Requested copies", facts?.copiesRequested?.toString())
            row("Saved copies", facts?.copiesSaved?.toString())
        }
        val requested = facts?.requested ?: recordedPresentation?.requested.orEmpty()
        val shared = facts?.disclosed ?: recordedPresentation?.presented.orEmpty()
        val prepared = facts?.constructed.orEmpty()
        val selected = facts?.selected.orEmpty()
        val inherent = facts?.unavoidable.orEmpty()
        val fields = (shared + prepared + requested + selected + inherent).distinct()
        fields.groupBy { it.credentialType }.forEach { (credential, claims) ->
            section(credential) {
                for (claim in claims) {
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
                    row(claim.path.joinToString(" › ") { it.words() }, status)
                }
            }
        }
        section("Payment authorization") {
            paymentHistoryLabels.forEach { (key, label) -> row(label, facts?.approvedPayment?.get(key)) }
        }
    }
    return HistoryDetail(title(), time, outcome, source, reportable, identity, sections)
}
