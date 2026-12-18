@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.credentials.signatures.sdjwt

import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto.utils.ShaUtils.calculateSha256Base64Url
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.kotlincrypto.hash.sha2.SHA256

/**
 * Stores [SdJwtSelectiveDisclosure.location] as an array of claim path components.
 * Reads previously stored paths such as `$.birthdate` and `$.nationalities[0]` as well.
 */
object ClaimPathSerializer : KSerializer<List<JsonElement>> {
    private val delegate = ListSerializer(JsonElement.serializer())
    /** List descriptor for the ordered path components written by this serializer. */
    override val descriptor: SerialDescriptor = delegate.descriptor

    /** Writes components in order, preserving string keys, integer indices and null wildcards. */
    override fun serialize(encoder: Encoder, value: List<JsonElement>) =
        delegate.serialize(encoder, value)

    /** Reads a component list. JSON input also accepts previously stored path strings such as `$.names[0]`. */
    override fun deserialize(decoder: Decoder): List<JsonElement> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return delegate.deserialize(decoder)
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonArray -> element.toList()
            is JsonPrimitive -> if (element.isString) parseJsonPath(element.content) else listOf(element)
            else -> emptyList()
        }
    }

    /**
     * Parses a legacy JSONPath-ish string into Claim Path components. Strips a leading `$`,
     * splits on `.`, and turns `[n]` / `[*]` segments into integer indices / null wildcards.
     */
    private fun parseJsonPath(path: String): List<JsonElement> {
        val result = mutableListOf<JsonElement>()
        path.removePrefix("$").split('.').forEach { rawSegment ->
            if (rawSegment.isEmpty()) return@forEach
            // Separate a key from any trailing array-index/wildcard tokens, e.g. "nationalities[0]".
            val bracket = rawSegment.indexOf('[')
            val key = if (bracket >= 0) rawSegment.substring(0, bracket) else rawSegment
            if (key.isNotEmpty()) result.add(JsonPrimitive(key))
            if (bracket >= 0) {
                Regex("""\[([^\]]*)\]""").findAll(rawSegment.substring(bracket)).forEach { m ->
                    val token = m.groupValues[1]
                    val idx = token.toIntOrNull()
                    when {
                        token == "*" -> result.add(JsonNull)
                        idx != null -> result.add(JsonPrimitive(idx))
                        else -> result.add(JsonPrimitive(token))
                    }
                }
            }
        }
        return result
    }
}

/**
 * One [SD-JWT disclosure](https://www.rfc-editor.org/rfc/rfc9901.html#section-4.2).
 * Both its encoded form and its decoded fields can reveal private claims.
 *
 * @constructor Supply a fresh random salt for a new disclosure. For an existing disclosure, preserve
 * the exact encoded text so that the issuer’s digest still matches.
 */
@Serializable
data class SdJwtSelectiveDisclosure(
    /** Per-disclosure secret random value chosen by the issuer to prevent guessing hidden claims. */
    val salt: String,
    /** Object property name. Null identifies an array element. */
    val name: String?,
    /** Disclosed JSON value. It can contain further disclosure digests. */
    val value: JsonElement,

    /**
     * [Claim path](https://www.ietf.org/archive/id/draft-ietf-oauth-sd-jwt-vc-28.html#section-5.6.1)
     * in the fully disclosed credential, or null until resolved. For W3C credentials under a `vc`
     * claim, start at its content. A string selects an object property, a non-negative integer selects
     * an array element and a JSON null selects all array elements. See [ClaimPathSerializer] for storage.
     */
    @Serializable(ClaimPathSerializer::class)
    val location: List<JsonElement>? = null,
    /** Base64url disclosure text. Preserve the exact received string for presentation and digest checks. */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    var encoded: String = makeEncoded(salt, name, value)
) {
    /** Builds the JSON disclosure arrays and encodings used by the instance helpers. */
    companion object {
        /** Builds `[salt, value]` for an array element or `[salt, name, value]` for an object property. */
        fun makeJsonArray(salt: String, name: String?, value: JsonElement): JsonArray {
            val content = mutableListOf<JsonElement>(JsonPrimitive(salt))
            if (name != null) {
                content.add(JsonPrimitive(name))
            }
            content.add(value)
            return JsonArray(content)
        }

        /** Encodes the array’s UTF-8 JSON as base64url for a new disclosure. */
        fun encodeJsonArray(jsonArray: JsonArray) = jsonArray.toString().encodeToByteArray().encodeToBase64Url()
        /** Builds and base64url-encodes a new disclosure. Omit the name by passing null for an array element. */
        fun makeEncoded(salt: String, name: String?, value: JsonElement) = encodeJsonArray(makeJsonArray(salt, name, value))

        /** Encodes the array’s UTF-8 JSON with standard Base64. Use [encodeJsonArray] for SD-JWT. */
        fun encodeJsonArray2(jsonArray: JsonArray) = jsonArray.toString().encodeToByteArray().encodeToBase64()
        /** Builds a standard Base64 representation. Use [makeEncoded] for an SD-JWT disclosure. */
        fun makeEncoded2(salt: String, name: String?, value: JsonElement) = encodeJsonArray2(makeJsonArray(salt, name, value))
    }

    /** Reconstructs the disclosure array from the decoded fields. Its JSON bytes can differ from the original. */
    fun asJsonArray() = makeJsonArray(salt, name, value)
    /** Re-encodes the fields as base64url. Use [encoded] to reproduce a received disclosure. */
    fun asEncoded() = makeEncoded(salt, name, value)
    /** Re-encodes the fields using standard Base64. Preserve [encoded] for SD-JWT presentation. */
    fun asEncoded2() = makeEncoded2(salt, name, value)
    /** Returns the base64url SHA-256 digest of [asEncoded]. For received SHA-256 disclosures use [asHashedFromEncoded]. */
    fun asHashed() = SHA256().digest(asEncoded().encodeToByteArray()).encodeToBase64Url()
    /** Returns the base64url SHA-256 digest of the standard Base64 form. For SD-JWT with SHA-256 use [asHashedFromEncoded]. */
    fun asHashed2() = SHA256().digest(asEncoded2().encodeToByteArray()).encodeToBase64Url()
    /**
     * Applies base64url again to [encoded], hashes that text with SHA-256 and returns a base64url digest.
     * For SD-JWT with SHA-256 use [asHashedFromEncoded].
     */
    fun asHashed3() = SHA256().digest(encoded.encodeToByteArray().encodeToBase64Url().encodeToByteArray()).encodeToBase64Url()

    /**
     * Returns the [RFC 9901 disclosure digest](https://www.rfc-editor.org/rfc/rfc9901.html#section-4.2.3)
     * for SHA-256. The input is the exact [encoded] text and the digest is base64url. Check the issuer’s
     * selected hash algorithm before comparing. Re-creating the input with [asEncoded] can change the digest.
     */
    fun asHashedFromEncoded() = calculateSha256Base64Url(encoded)

    /**
     * Renders this disclosure's [location] as a DIF Presentation
     * Exchange JSONPath string (e.g. `$.credentialSubject.degree.name`, `$.nationalities[0]`).
     *
     * Provided for interoperability with legacy components that select claims using DIF PE
     * `field.path` JSONPath strings. Wildcard (`null`) path components are rendered as `[*]`.
     * Returns `null` when [location] has not been resolved.
     */
    fun locationAsJsonPath(): String? = location?.let { path ->
        buildString {
            append("$")
            path.forEach { segment ->
                when (segment) {
                    is JsonNull -> append("[*]")
                    is JsonPrimitive -> {
                        val intIndex = segment.intOrNull
                        if (!segment.isString && intIndex != null) append("[$intIndex]")
                        else append(".").append(segment.content)
                    }
                    else -> append(".").append(segment.toString())
                }
            }
        }
    }

    /** Reads the fields from a decoded disclosure array. Supply its exact original text in `encoded`. */
    constructor(jsonArray: JsonArray, encoded: String) : this(
        salt = jsonArray[0].jsonPrimitive.content,
        name = if (jsonArray.size == 3) jsonArray[1].jsonPrimitive.content else null,
        value = if (jsonArray.size == 3) jsonArray[2] else jsonArray[1],
        encoded = encoded
    )
}
