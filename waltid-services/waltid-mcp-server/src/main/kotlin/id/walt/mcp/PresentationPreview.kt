package id.walt.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** The parts of a wallet preview that the user approves. Equal previews ask for the same thing. */
data class PresentationPreview(
    val keyId: String?,
    val clientId: String?,
    val verifierName: String?,
    val responseUri: String?,
    val options: List<JsonObject>,
    val requirements: List<List<List<String>>>,
    val transactions: List<JsonObject>,
) {
    constructor(response: JsonObject) : this(
        keyId = response.string("keyId"),
        clientId = response.string("clientId"),
        verifierName = (response["verifier"] as? JsonObject)?.string("name"),
        responseUri = response.string("responseUri"),
        options = response.objects("credentialOptions"),
        requirements = response.objects("credentialRequirements").map { requirement ->
            (requirement["options"] as? JsonArray).orEmpty().map { option ->
                (option as JsonArray).map { (it as JsonPrimitive).content }
            }
        },
        transactions = response.objects("transactionData"),
    )

    fun toJson() = buildJsonObject {
        put("verifier", buildJsonObject {
            put("nameClaimedByVerifier", verifierName)
            put("clientId", clientId)
            put("responseUri", responseUri)
        })
        put("matchingCredentials", JsonArray(options.map { option ->
            buildJsonObject {
                option.pick("queryId", "credentialId", "format", "issuer", "label").forEach { (name, value) -> put(name, value) }
                put("claimsShared", JsonArray(option.sharedClaims().map { JsonPrimitive(it.claimName()) }))
            }
        }))
        if (transactions.isNotEmpty()) {
            put("transactions", JsonArray(transactions.map { JsonObject(it.pick("type", "details")) }))
        }
    }

    /** Picks one credential per query, taking the first satisfiable alternative of each requirement. */
    fun select(allowedIds: Set<String>?): List<JsonObject> {
        val candidates = options
            .filter { allowedIds == null || it.required("credentialId") in allowedIds }
            .groupBy { it.required("queryId") }
        val queries = requirements.flatMap { alternatives ->
            alternatives.firstOrNull { queries -> queries.all { it in candidates } }
                ?: throw ServiceException("No matching credential for the request. See wallet_preview_presentation.")
        }.distinct()
        if (queries.isEmpty()) throw ServiceException("The request does not require any credential, so nothing was shared.")

        return queries.flatMap { query ->
            val matches = candidates.getValue(query)
            if (matches.size > 1 && (allowedIds == null || !matches.first().bool("multiple"))) {
                throw ServiceException(
                    "Several credentials match \"$query\": ${matches.joinToString { it.required("credentialId") }}. " +
                        "Ask the user which to use and pass it in credentialIds.",
                )
            }
            matches
        }
    }

    fun consentMessage(selection: List<JsonObject>): String = buildString {
        appendLine("Share credentials with this verifier?")
        appendLine()
        appendLine("Verifier: ${clean(clientId ?: "unknown")}")
        verifierName?.let { appendLine("Calls itself: ${clean(it)}") }
        responseUri?.let { appendLine("Sent to: ${clean(it)}") }
        for (option in selection) {
            appendLine()
            appendLine("Credential: ${clean(option.string("label") ?: option.required("credentialId"))} (${option.string("format")})")
            option.sharedClaims().forEach { appendLine("- ${clean(it.claimName())}: ${it["value"]?.display()}") }
        }
        for (transaction in transactions) {
            appendLine()
            // Never shortened: approving also authorizes these terms
            appendLine("Also authorizes: ${clean(transaction.string("type").orEmpty(), Int.MAX_VALUE)}")
            appendLine(clean(transaction["details"].toString(), Int.MAX_VALUE))
        }
    }.trimEnd()
}

/** Claims that leave the wallet when no optional claim is selected: required ones and those that cannot be withheld. */
private fun JsonObject.sharedClaims() =
    objects("disclosures").filter { it.bool("required") || !it.bool("selectivelyDisclosable") }

private fun JsonObject.claimName() = string("name") ?: string("path") ?: "unnamed claim"

private fun JsonElement.display() = clean((this as? JsonPrimitive)?.contentOrNull ?: toString())

/** Verifier and credential text must not be able to add lines to the consent message. */
private fun clean(text: String, limit: Int = 200): String {
    val line = text.replace(Regex("[\\p{C}\\p{Zl}\\p{Zp}]+"), " ")
    return if (line.length > limit) "${line.take(limit)}... (${line.length} characters)" else line
}
