package id.walt.wallet2.handlers

import id.walt.credentials.formats.DigitalCredential
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.CredentialFormat
import id.waltid.openid4vp.wallet.presentation.PresentationClaimLocation
import id.waltid.openid4vp.wallet.presentation.PresentationClaimsProjection
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenSubject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * One actual presentation contribution. Different queries may send different partial arrays.
 *
 * @constructor Keep a single contribution together, including its original and received locations.
 */
data class PresentationCredentialClaims(
    /** DCQL credential query ID. Pair it with the wallet credential ID. */
    val queryId: String,
    /** Wallet-local credential ID. The same credential can match several queries. */
    val credentialId: String,
    /** Wire format of this contribution. */
    val format: String,
    /** Effective JSON values. Locations identify binary leaves and map received positions to stored ones. */
    val claims: JsonObject,
    /** True when the response includes the whole credential. Show this even if the verifier requested only part. */
    val wholeCredential: Boolean,
    /** Source and received paths, binary markers and the disclosure tokens responsible for each value. */
    val locations: List<PresentationClaimLocation>,
)

/** Effective claims for the current selection, prepared without signing or submitting. */
class PreparedPresentationReview internal constructor(
    /** What the verifier can read, separately for each selected query and credential pair. */
    val credentials: List<PresentationCredentialClaims>,
    /** Additional holder identity shared with the verifier, or null when no Self-Issued ID Token is included. */
    val idTokenSubject: SelfIssuedIdTokenSubject?,
    private val retention: Map<String, Map<List<JsonElement>, Boolean?>>,
) {
    internal constructor(credentials: List<PresentationCredentialClaims>) : this(credentials, null, emptyMap())

    /**
     * Verifier's DCQL `intent_to_retain` for an mdoc element or one of its children.
     * Use the query ID and source path from this review. Null means the verifier made no
     * statement or the field does not apply. This describes intent and cannot enforce deletion.
     */
    fun intentToRetain(queryId: String, sourcePath: List<JsonElement>): Boolean? =
        retention[queryId]?.get(sourcePath.take(2))
}

internal fun preparePresentationReview(
    matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    idTokenSubject: SelfIssuedIdTokenSubject? = null,
): PreparedPresentationReview = PreparedPresentationReview(buildList {
    for ((queryId, results) in matches) for (match in results) {
        val raw = match.credential as RawDcqlCredential
        val credential = raw.originalCredential as DigitalCredential
        val projection = PresentationClaimsProjection.prepare(credential, match)
        add(PresentationCredentialClaims(
            queryId, raw.id, credential.format, immutableJson(projection.claims).jsonObject, projection.wholeCredential,
            locations = buildList { projection.locations.mapTo(this) { it.snapshot() } },
        ))
    }
}, idTokenSubject, matches.mapValues { (_, results) ->
    val query = results.firstOrNull()?.originalQuery
    if (query?.format != CredentialFormat.MSO_MDOC) return@mapValues emptyMap()
    // Alternatives can name the same element. Never hide a stated intent or infer a promise.
    query.claims.orEmpty().groupBy { it.path }.mapValues { (_, claims) ->
        when {
            claims.any { it.intentToRetain == true } -> true
            claims.all { it.intentToRetain == false } -> false
            else -> null
        }
    }
})

private fun PresentationClaimLocation.snapshot() = copy(
    sourcePath = buildList { addAll(sourcePath) },
    receivedPath = buildList { addAll(receivedPath) },
    sharedBy = buildList { addAll(sharedBy) },
)

// JSON objects expose map entries and arrays expose sublists. Both must be safe to share with the review guard.
private fun immutableJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(buildMap(value.size) { value.mapValuesTo(this) { immutableJson(it.value) } })
    is JsonArray -> JsonArray(buildList(value.size) { value.mapTo(this, ::immutableJson) })
    is JsonPrimitive -> value
}
