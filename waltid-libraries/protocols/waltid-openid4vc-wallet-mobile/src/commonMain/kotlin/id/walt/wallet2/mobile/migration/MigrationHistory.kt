package id.walt.wallet2.mobile.migration

import kotlinx.serialization.json.*
import kotlin.time.Instant

// TS10 §§3.1–3.15. Unrecognized extension fields survive a round trip.
private val party = listOf("interactingPartyIdentifier", "interactingPartyName")
private val service = party + listOf("interactingPartyType", "interactingPartyContact")
private val claims = listOf("listOfClaimsRequested", "listOfClaimsPresented")
private val requiredFields = mapOf(
    "presentation" to service + claims + listOf("isIntermediary", "registrarURL", "purpose", "privacyPolicy",
        "dpaName", "dpaCountry", "dpaContact"),
    "w2wPresentationRequest" to claims,
    "w2wPresentation" to claims,
    "credentialIssuance" to service + listOf("credentialNumberRequested", "credentialNumberIssued", "credentialIdentifier", "isUserTriggered"),
    "credentialDeletion" to listOf("credentialIdentifier", "credentialIssuerIdentifier", "credentialIssuerName"),
    "pseudonymGeneration" to listOf("pseudonym"),
    "pseudonymDeletion" to listOf("pseudonym"),
    "pseudonymousAuthentication" to party + listOf("interactingPartyType", "pseudonym"),
    "certificateIssuance" to service + "certificateIdentifier",
    "certificateDeletion" to listOf("certificateIdentifier", "certificateIssuerIdentifier", "certificateIssuerName"),
    "signingSealing" to service + listOf("signingTransactionIdentifier", "certificateIdentifier", "dtbsr"),
    "dataDeletionRequest" to party + "listOfClaims",
    "dpaReport" to listOf("dpaName", "dpaCountry"),
    "otherTransaction" to listOf("description"),
)

internal fun JsonObject.requiredString(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) {
        "Missing or invalid transaction field $key"
    }

internal fun validateMigrationHistory(events: List<JsonObject>) {
    val ids = mutableSetOf<String>()
    for (event in events) {
        require(ids.add(event.requiredString("transactionIdentifier"))) { "Repeated transaction in migration history" }
        val time = event.requiredString("time")
        require(Instant.parseOrNull(time) != null || Instant.parseOrNull("${time}Z") != null) { "Invalid transaction time" }
        val completed = when (event.requiredString("transactionResult")) {
            "Completed" -> true
            "NotCompleted" -> false
            else -> throw IllegalArgumentException("Invalid transaction result")
        }
        val type = event.requiredString("transactionType")
        val member = when (type) {
            "CredentialReissuance" -> "credentialIssuance"
            "PseudonymPresentation" -> "pseudonymousAuthentication"
            "W2WPresentation" -> "w2wPresentation"
            "W2WPresentationRequest" -> "w2wPresentationRequest"
            "DPAReport" -> "dpaReport"
            "Presentation", "CredentialIssuance", "CredentialDeletion", "PseudonymGeneration", "PseudonymDeletion",
            "CertificateIssuance", "CertificateDeletion", "SigningSealing", "DataDeletionRequest", "OtherTransaction" ->
                type.replaceFirstChar(Char::lowercaseChar)
            else -> throw IllegalArgumentException("Unsupported migration transaction type")
        }
        val detailMembers = event.keys.intersect(requiredFields.keys)
        // TS10 §3.1 nests the detail object. Its §4.1 example puts the same required fields on the transaction.
        val detail = if (detailMembers.isEmpty()) event else {
            require(detailMembers == setOf(member)) { "Transaction details do not match $type" }
            requireNotNull(event[member] as? JsonObject) { "Missing $type transaction details" }
        }
        for (key in requiredFields.getValue(member)) {
            require(validField(key, detail[key], member, completed)) { "Missing or invalid $type field $key" }
        }
        if (member in setOf("presentation", "w2wPresentation", "pseudonymousAuthentication")) {
            if (completed) require("reasonOfNoncompletion" !in detail) else detail.requiredString("reasonOfNoncompletion")
        }
        if (member == "presentation" && detail["isIntermediary"].flag() == false)
            require(listOf("intermediaryIdentifier", "intermediaryName", "intermediaryContact").none(detail::containsKey))
    }
}

private fun JsonElement?.isText() = this is JsonPrimitive && isString && content.isNotBlank()

private fun JsonElement?.oneOrMore(check: (JsonElement) -> Boolean): Boolean = when (this) {
    null, JsonNull -> false
    is JsonArray -> isNotEmpty() && all(check)
    else -> check(this)
}

private fun JsonElement?.flag(): Boolean? = when (this) {
    JsonPrimitive(true), JsonPrimitive("TRUE") -> true
    JsonPrimitive(false), JsonPrimitive("FALSE") -> false
    else -> null
}

private fun validField(key: String, value: JsonElement?, member: String, completed: Boolean): Boolean = when (key) {
    "credentialIssuerIdentifier", "certificateIssuerIdentifier", "interactingPartyIdentifier" -> value.oneOrMore {
        it is JsonObject && it["type"].isText() && it["identifier"].isText()
    }
    "credentialIssuerName", "certificateIssuerName", "interactingPartyName", "dpaName", "dpaCountry", "purpose" -> value.oneOrMore {
        it.isText() || (it is JsonObject && it["content"].isText())
    }
    "privacyPolicy" -> value.oneOrMore { it is JsonObject && it.isNotEmpty() }
    "isIntermediary", "isUserTriggered" -> value.flag() != null
    "credentialNumberRequested", "credentialNumberIssued" -> value is JsonPrimitive && !value.isString && (value.intOrNull ?: -1) >= 0
    "interactingPartyContact", "dpaContact" -> value is JsonArray && value.isNotEmpty() && value.all { it.isText() }
    "listOfClaims", "listOfClaimsRequested", "listOfClaimsPresented" -> value is JsonArray &&
        (value.isNotEmpty() || (!completed && key == "listOfClaimsPresented")) && value.all {
        val paths = (it as? JsonObject)?.get("claims") as? JsonArray
        it is JsonObject && it["credentialIdentifier"].isText() && paths != null && paths.isNotEmpty() && paths.all { path -> path.isText() }
    }
    "pseudonym" -> value is JsonObject && value["value"].isText()
    "description" -> value.oneOrMore { it.isText() }
    "credentialIdentifier" -> if (member == "credentialIssuance") value is JsonArray && value.isNotEmpty() && value.all { it.isText() }
        else value.isText()
    else -> value.isText()
}


internal const val maxEvents = 8192
private val emptyDocumentBytes = migrationJson.encodeToString(MigrationData(emptyList(), emptyList(), emptyList())).length

/** Includes the enclosing document and the commas between recorded transactions. */
internal fun checkMigrationHistoryBudget(count: Long, recordBytes: Long): Int {
    require(count <= maxEvents && emptyDocumentBytes + recordBytes + (count - 1).coerceAtLeast(0) <= MigrationDocument.maxPlaintext) {
        "Wallet history exceeds the migration file limit"
    }
    return count.toInt()
}
