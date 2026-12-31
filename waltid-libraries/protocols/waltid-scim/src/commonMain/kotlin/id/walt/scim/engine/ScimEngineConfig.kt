package id.walt.scim.engine

import id.walt.scim.document.DocumentParser
import id.walt.scim.filter.FilterLimits
import id.walt.scim.patch.PatchRequestParser
import kotlinx.serialization.json.JsonObject

/**
 * Engine settings. The defaults follow the design document (§4.5, §4.7, §7.4, §7.7). How input is interpreted
 * (lenient, RFC, interop profile, vendor variants) is per connection and comes from
 * [id.walt.scim.context.ScimRequestContext.compat].
 *
 * @property maxWriteAttempts attempts for a write that hits a storage conflict when the client sent no `If-Match`.
 * @property retryBackoffMillis base delay between attempts; each retry waits a random time up to twice the previous.
 * @property retryAfterSeconds sent with 503 when the attempts are exhausted.
 * @property singleWriter must be set to run with a store that has no conditional writes. Only safe with exactly one
 *   server instance.
 * @property exposedResourceTypes narrows the resource types the store declares; it can never widen them.
 * @property maxInlineMembers the largest `members` list returned inline; larger groups answer 400 `tooMany` unless
 *   the client excludes members (design §4.7).
 * @property authenticationSchemes advertised verbatim in `/ServiceProviderConfig` (RFC 7643 §5).
 */
data class ScimEngineConfig(
    val defaultPageSize: Int = 100,
    val maxPageSize: Int = 1000,
    val filterLimits: FilterLimits = FilterLimits(),
    val maxWriteAttempts: Int = 3,
    val retryBackoffMillis: Long = 20,
    val retryAfterSeconds: Int = 1,
    val singleWriter: Boolean = false,
    val exposedResourceTypes: Set<String>? = null,
    val maxOperations: Int = PatchRequestParser.DEFAULT_MAX_OPERATIONS,
    val maxMultiValued: Int = DocumentParser.DEFAULT_MAX_MULTI_VALUED,
    val maxInlineMembers: Int = 10_000,
    val authenticationSchemes: List<JsonObject> = emptyList(),
    val documentationUri: String? = null,
) {
    init {
        require(defaultPageSize in 0..maxPageSize) { "defaultPageSize must be between 0 and maxPageSize" }
        require(maxWriteAttempts >= 1) { "maxWriteAttempts must be at least 1" }
        require(maxInlineMembers >= 0) { "maxInlineMembers must not be negative" }
    }
}

/** What the engine returns: the HTTP status, the SCIM body (if any) and headers such as `Location` and `ETag`. */
data class ScimResponse(
    val status: Int,
    val body: JsonObject?,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * The query parameters of a search (RFC 7644 §3.4.2). Values are raw, as received.
 *
 * @property viaPost true for `POST /.search`. A GET filter that names a `returned: never` attribute such as `password`
 *   puts sensitive data in the URI and is refused with 403 `sensitive` (RFC 7644 §7.5.2).
 */
data class SearchParams(
    val filter: String? = null,
    val startIndex: Int? = null,
    val count: Int? = null,
    val sortBy: String? = null,
    val sortOrder: String? = null,
    val attributes: String? = null,
    val excludedAttributes: String? = null,
    val viaPost: Boolean = false,
)
