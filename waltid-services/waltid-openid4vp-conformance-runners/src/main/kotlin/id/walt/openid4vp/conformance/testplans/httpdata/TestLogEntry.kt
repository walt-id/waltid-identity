package id.walt.openid4vp.conformance.testplans.httpdata

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * A single entry of a conformance-suite test log (`GET /api/log/{testId}`).
 *
 * Only the fields the runners act on are modelled; the suite adds many more.
 */
@Serializable
data class TestLogEntry(
    @SerialName("_id")
    val id: String? = null,
    val src: String? = null,
    val msg: String? = null,
    /** `SUCCESS`, `FAILURE`, `WARNING`, `INFO`, `REVIEW`, ... - absent for plain log lines. */
    val result: String? = null,
    /** Spec sections this entry checks, e.g. `OID4VP-1FINAL-8.2`. */
    val requirements: List<String> = listOf(),
    /** Placeholder token for an image the tester is expected to upload. */
    val upload: String? = null,
    /** The uploaded image, once a placeholder has been filled. */
    val img: String? = null,
    /** The suite retires unused prompts when a protocol response completes the test. */
    @SerialName("image_no_longer_required")
    val imageNoLongerRequired: Boolean = false,
    /**
     * Value the suite compared, when this entry is a check.
     *
     * A gateway status here is a number (`502`). Other checks put strings or objects in the same
     * field, so this stays a [JsonElement] and callers pick out the numeric HTTP status themselves.
     */
    val actual: JsonElement? = null,
    /** Status checked by EnsureHttpStatusCodeIsAnyOf, including a credential endpoint response. */
    @SerialName("http_status")
    val httpStatus: JsonElement? = null,
    /**
     * HTTP status on a request/response log line (`response_status_code`).
     *
     * A Cloudflare Quick Tunnel records `502`, `503`, or `504` here when it cannot reach the
     * issuer. The suite then interrupts the module. Kept as a [JsonElement] so a non-numeric
     * value cannot fail decoding of the rest of the log.
     */
    @SerialName("response_status_code")
    val responseStatusCode: JsonElement? = null,
    // The suite flattens the extracted authorization response into its condition log entry.
    @SerialName("vp_token")
    val vpToken: JsonElement? = null,
    val error: JsonElement? = null,
    /** ExtractVP1FinalBrowserApiResponse captures the received DigitalCredential envelope. */
    @SerialName("api_result")
    val apiResult: JsonElement? = null,
    // DecryptResponse records the compact JWE under value and its decrypted payload under claims.
    val value: JsonElement? = null,
    val claims: JsonElement? = null,
    /** The owning suite test, distinct from the log entry's own _id. */
    val testId: String? = null,
    /** Suite verdict recorded by AbstractTestModule on its FINISHED entry. */
    @SerialName("testmodule_result")
    val testModuleResult: String? = null,
    /** The encrypted form field recorded by ExtractAuthorizationEndpointResponseFromFormBody. */
    val response: JsonElement? = null,
) {
    /** An image placeholder that is still waiting to be filled. */
    val isPendingUpload: Boolean get() = upload != null && img == null && !imageNoLongerRequired
}
