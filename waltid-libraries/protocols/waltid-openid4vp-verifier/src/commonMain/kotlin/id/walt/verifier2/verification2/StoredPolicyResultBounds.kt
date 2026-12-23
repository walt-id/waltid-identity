package id.walt.verifier2.verification2

import id.walt.crypto.utils.withoutBulkValues
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.policies2.vp.policies.VPPolicy2
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation.CredentialPolicyResults
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Bounds what a credential policy result contributes to a stored session.
 *
 * A credential policy returns whatever it likes and the verifier keeps it verbatim
 * (`Verifier2SessionCredentialPolicyValidation`: `result = result.getOrNull()`). For a 250 KB portrait
 * mDL that meant `policy_results.vc_policies` held **3,228,057 bytes** of a 10,046,803-byte session -
 * a third full copy of the credential, beside `presented_presentations` (3,230,756) and
 * `presented_credentials` (3,230,732), measured with server-side `$bsonSize`.
 *
 * The other two copies are deliberate: raw as received, and decoded as this version decodes it, are the
 * audit record. Policy results are explicitly allowed to reference instead of repeat -
 * `CredentialPolicyResult.credentialIndex` already says which credential a result belongs to, so the
 * value itself adds nothing that cannot be recovered.
 *
 * The bounding itself lives in `waltid-crypto` beside the conversion that creates the bulk, so the
 * verifier, the wallet credential store and anything else that persists a decoded copy share one
 * implementation and one set of limits.
 *
 * `success`, `error`, `queryId` and `credentialIndex` are untouched - only the free-form payload is
 * bounded, so nothing a caller decides on is affected.
 */
internal fun CredentialPolicyResult.boundedForStorage(): CredentialPolicyResult =
    result?.let { copy(result = it.withoutBulkValues()) } ?: this

// Reserve space for both policy_results and failure.violations, even when another failure takes precedence.
private const val SESSION_DENIAL_BYTES = 128 * 1024
private const val MAX_DENIAL_DEPTH = 64

internal fun CredentialPolicyResults.forStorage(vpPolicies: Map<String, Map<String, VPPolicy2.PolicyRunResult>>): Verifier2PolicyResults {
    fun CredentialPolicyResult.isDenial() = !success && policy is WebhookPolicy && result != null
    val denials = (vcPolicies.asSequence() + specificVcPolicies.values.asSequence().flatten()).filter { it.isDenial() }
    val perCopy = SESSION_DENIAL_BYTES / 2
    // Reserve reasons before assigning space to bodies so a large early response cannot crowd out later reasons.
    val reasonBytes = denials.sumOf { it.error?.jsonStringBytes()?.toLong() ?: 0L }
    val reserved = minOf(reasonBytes, (perCopy / 2).toLong()).toInt()
    val fairReasonBytes = if (reasonBytes > reserved) reserved / denials.count() else null
    var remaining = perCopy - reserved

    fun retain(entry: CredentialPolicyResult): CredentialPolicyResult {
        if (!entry.isDenial()) return entry.boundedForStorage()
        val reason = if (fairReasonBytes == null) entry.error else entry.error?.prefixWithinJsonBytes(fairReasonBytes)
        val body = requireNotNull(entry.result)
        if (body.storageBytesWithin(remaining) != null) {
            val bounded = body.withoutBulkValues()
            val bytes = bounded.storageBytesWithin(remaining)
            if (bytes != null) {
                remaining -= bytes
                return entry.copy(result = bounded, error = reason)
            }
        }
        return entry.copy(result = null, error = reason, resultTruncated = true)
    }

    return Verifier2PolicyResults(
        vpPolicies = vpPolicies,
        vcPolicies = vcPolicies.map(::retain),
        specificVcPolicies = specificVcPolicies.mapValues { (_, entries) -> entries.map(::retain) },
    )
}

// Count without allocating an encoded copy. Surrogate pairs and short control escapes are charged conservatively.
private fun Char.jsonBytes(): Int = when {
    code < 0x20 -> 6
    this == '"' || this == '\\' -> 2
    code <= 0x7f -> 1
    code <= 0x7ff -> 2
    else -> 3
}

private fun String.jsonStringBytes(): Int = 2 + sumOf { it.jsonBytes() }

private fun String.prefixWithinJsonBytes(limit: Int): String {
    var remaining = limit - 2
    val end = indexOfFirst {
        remaining -= it.jsonBytes()
        remaining < 0
    }
    if (end < 0) return this
    return take(end).trimEnd { it.isHighSurrogate() }.ifEmpty { "Webhook policy denied the credential" }
}

/** Conservative cost for both compact JSON and BSON. Stop before expanding a large object, key or deeply nested value. */
private fun JsonElement.storageBytesWithin(limit: Int): Int? {
    var remaining = limit
    fun chargeText(text: String): Boolean {
        if (text.length > remaining) return false
        remaining -= text.jsonStringBytes()
        return remaining >= 0
    }
    fun visit(value: JsonElement, depth: Int): Boolean {
        // Covers container framing, numeric values, type tags and BSON array indices within the budget.
        remaining -= 32
        if (remaining < 0 || depth > MAX_DENIAL_DEPTH) return false
        return when (value) {
            is JsonPrimitive -> chargeText(value.content)
            is JsonArray -> value.all { visit(it, depth + 1) }
            is JsonObject -> value.all { (key, child) -> chargeText(key) && visit(child, depth + 1) }
        }
    }
    return if (visit(this, 0)) limit - remaining else null
}
