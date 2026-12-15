package id.walt.wallet2.history

import kotlinx.serialization.Serializable

/** Read-only presentation of durable facts. Constructing it performs no I/O. */
@Serializable
data class HistoryDetail(val title: String, val rows: List<HistoryDetailRow>, val reportable: Boolean)

@Serializable
data class HistoryDetailRow(val label: String, val value: String)

fun HistoryEntry.details(): HistoryDetail {
    val title = when (type) {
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
    val rows = buildList {
        fun row(label: String, value: String?) { if (value != null) add(HistoryDetailRow(label, value)) }
        fun paths(label: String, paths: List<HistoryClaim>) { paths.forEach {
            row(label, it.credentialType + " · " + it.path.joinToString(" › "))
        } }
        row("Time", time ?: "Unavailable")
        row("Transaction type", type)
        val outcome = when (facts?.outcome) {
            HistoryOutcome.Declined -> if (reportable) "Declined before sharing" else "Declined"
            HistoryOutcome.DeliveryUnconfirmed -> "Delivery unconfirmed"
            HistoryOutcome.HandoffStarted -> "Handoff started"
            HistoryOutcome.Pending -> "Outcome unknown"
            else -> facts?.outcome?.name ?: if (result == "NotCompleted") "Not completed" else result
        }
        row("Outcome", outcome)
        row("Source", when (provenance) {
            HistoryProvenance.Wallet -> "This wallet"
            HistoryProvenance.Imported -> "Imported history"
            HistoryProvenance.Legacy -> "Earlier wallet record"
        })
        if (reportable) {
            val party = facts?.relyingParty
            if (facts?.operation?.startsWith("Nearby") == true) {
                val names = facts.trustedReaderNames
                if (names.isEmpty()) row("Reader", "Authenticated reader unavailable")
                else names.forEach { row("Trusted reader", it) }
            } else row("Relying party", party?.legalName ?: "Authenticated identity unavailable")
            row("Registered identifier", party?.identifier)
            row("Member State", party?.memberState)
            party?.contacts?.forEach { row("Certificate contact", it) }
        }
        addAll(recordedDetails)
        if (facts == null) { if (recordedDetails.isEmpty()) row("Decision", "Decision details weren’t recorded") } else {
            row("Operation", facts.operation)
            row("Protection", facts.protection)
            if (facts.approvedPayment.isNotEmpty()) {
                row("Payment", "Wallet authorization")
                paymentHistoryLabels.forEach { (key, label) -> row(label, facts.approvedPayment[key]) }
            }
            row("Reason", facts.reason?.name)
            row("Issuer", facts.issuer)
            row("Issuer metadata", facts.issuerMetadataSigned?.let { if (it) "Verified signature" else "Unsigned metadata" })
            facts.offered.forEach { row("Offered", it) }
            facts.selectedCopies.forEach { (configuration, count) -> row("Selected", configuration + " × " + count) }
            row("Requested copies", facts.copiesRequested?.toString())
            row("Saved copies", facts.copiesSaved?.toString())
            paths("Requested", facts.requested)
            paths("Selected", facts.selected)
            paths("Unavoidable", facts.unavoidable)
            paths("Shared", facts.disclosed)
            if (facts.outcome == HistoryOutcome.DeliveryUnconfirmed) paths("Prepared for transmission", facts.constructed)
            row("Verifier notification", facts.notification?.name)
        }
    }
    return HistoryDetail(title, rows, reportable && provenance != HistoryProvenance.Legacy)
}
