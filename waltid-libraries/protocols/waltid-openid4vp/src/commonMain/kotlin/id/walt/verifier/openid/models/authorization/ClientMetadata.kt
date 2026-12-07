package id.walt.verifier.openid.models.authorization

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/**
 * Represents the 'client_metadata' parameter.
 * See: Section 5.1 and RFC 7591 for internationalized metadata support.
 *
 * Supports RFC 7591 language-tagged metadata fields (e.g., `client_name#fr-FR`, `logo_uri#en`).
 * Language tags follow BCP 47 format and are case-insensitive.
 *
 * @constructor Describe verifier capabilities, keys and display information. Registration data must
 * come from a trusted source. Parsing these fields alone does not authenticate a request.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable(with = ClientMetadataSerializer::class)
@JsonIgnoreUnknownKeys
data class ClientMetadata(
    /**
     * OPTIONAL. A JSON Web Key Set [RFC 7517](https://www.rfc-editor.org/rfc/rfc7517) that contains one or more public keys,
     * such as those used by the Wallet for response encryption.
     */
    val jwks: Jwks? = null,

    /**
     * REQUIRED when not available to the Wallet via another mechanism.
     * An object defining the formats and proof types of Presentations and Credentials
     * that a Verifier supports. (Corresponds to vp_formats_supported in Verifier Metadata - Section 11.1)
     */
    @SerialName("vp_formats_supported")
    val vpFormatsSupported: Map<String, JsonObject>? = null,

    /**
     * OPTIONAL. Array of strings, where each string is a JWE `enc` algorithm
     * that can be used as the content encryption algorithm for encrypting the Response.
     * See Section 5.1
     */
    @SerialName("encrypted_response_enc_values_supported")
    val encryptedResponseEncValuesSupported: List<String>? = null,

    /** REQUIRED by SIOPv2 when the Verifier requests a Self-Issued ID Token. */
    @SerialName("subject_syntax_types_supported")
    val subjectSyntaxTypesSupported: List<String>? = null,

    /** OPTIONAL JWS algorithm required for a Self-Issued ID Token response. */
    @SerialName("id_token_signed_response_alg")
    val idTokenSignedResponseAlg: String? = null,

    /**
     * OPTIONAL. Redirect / Response URIs registered for this client (RFC 7591 `redirect_uris`).
     *
     * Required on wallet-held pre-registered metadata so unsigned requests can bind to a
     * destination without a signature (OpenID4VP 1.0 §5.9.2 / §14.3.1).
     */
    @SerialName("redirect_uris")
    val redirectUris: List<String>? = null,

    /**
     * OPTIONAL. Human-readable name of the client (Verifier).
     * Supports internationalization via language tags per RFC 7591.
     * Use [clientNameI18n][ClientMetadata.clientNameI18n] for language-specific values.
     */
    @SerialName("client_name")
    val clientName: String? = null,

    /**
     * OPTIONAL. Internationalized client name values.
     * Key is BCP 47 language tag (e.g., "fr-FR", "en", "de").
     * Example: `clientNameI18n = mapOf("fr-FR" to "Nom du Client", "en" to "Client Name")`
     */
    val clientNameI18n: Map<String, String> = emptyMap(),

    /**
     * OPTIONAL. URL string that references a logo for the client.
     * Supports internationalization via language tags per RFC 7591.
     */
    @SerialName("logo_uri")
    val logoUri: String? = null,

    /**
     * OPTIONAL. Internationalized logo URI values.
     * Key is BCP 47 language tag.
     */
    val logoUriI18n: Map<String, String> = emptyMap(),

    /**
     * OPTIONAL. URL string that points to a human-readable Terms of Service.
     * Supports internationalization via language tags per RFC 7591.
     */
    @SerialName("tos_uri")
    val tosUri: String? = null,

    /**
     * OPTIONAL. Internationalized Terms of Service URI values.
     * Key is BCP 47 language tag.
     */
    val tosUriI18n: Map<String, String> = emptyMap(),

    /**
     * OPTIONAL. URL string that points to a human-readable Privacy Policy.
     * Supports internationalization via language tags per RFC 7591.
     */
    @SerialName("policy_uri")
    val policyUri: String? = null,

    /**
     * OPTIONAL. Internationalized Privacy Policy URI values.
     * Key is BCP 47 language tag.
     */
    val policyUriI18n: Map<String, String> = emptyMap(),

    /**
     * OPTIONAL. URL string that points to a web page providing information about the client.
     * Supports internationalization via language tags per RFC 7591.
     */
    @SerialName("client_uri")
    val clientUri: String? = null,

    /**
     * OPTIONAL. Internationalized client URI values.
     * Key is BCP 47 language tag.
     */
    val clientUriI18n: Map<String, String> = emptyMap(),

    /**
     * Additional custom fields that don't match known metadata fields.
     * This includes any language-tagged fields not explicitly handled above.
     */
    val additionalFields: Map<String, JsonElement> = emptyMap(),
) {
    /**
     * Verifier JSON Web Key Set.
     *
     * @constructor Supply public keys for the intended signing or encryption use. Exclude private material.
     */
    @Serializable
    data class Jwks(
        /** Individual public JWK objects with their advertised key identifiers, algorithms and uses. */
        val keys: List<JsonObject>,
    )

    /** Metadata parsing and the default Self-Issued ID Token signature algorithm. */
    companion object {
        /**
         * Default `id_token_signed_response_alg` when the Verifier does not request a specific one.
         *
         * SIOPv2 defines ES256 as the Self-Issued OP default (`id_token_signing_alg_values_supported`),
         * not RS256 as OpenID Connect Dynamic Client Registration does. Holder keys are P-256 in the
         * default mobile setup and cannot sign RS256 at all, so RS256 would make the default
         * `vp_token id_token` flow fail before signing.
         *
         * Shared by the Verifier (request construction and id_token validation) and the Wallet
         * (id_token signing) so all three sides agree on one value.
         */
        const val DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG: String = "ES256"

        private val jsonParser = Json { ignoreUnknownKeys = true }
        /** Decodes an existing JSON value and returns a failure for malformed metadata. No trust check runs. */
        fun fromJson(jsonString: JsonElement): Result<ClientMetadata> {
            return runCatching {
                jsonParser.decodeFromJsonElement<ClientMetadata>(jsonString)
            }
        }

        /** Parses JSON text and returns a failure for malformed metadata. No trust check runs. */
        fun fromJson(jsonString: String): Result<ClientMetadata> {
            return runCatching {
                jsonParser.decodeFromString<ClientMetadata>(jsonString)
            }
        }
    }
}

/**
 * Custom serializer for ClientMetadata that handles RFC 7591 internationalized metadata fields.
 *
 * Language-tagged fields follow the pattern: `field_name#language-tag` (e.g., `client_name#fr-FR`).
 * The language tag is separated from the field name by a `#` character.
 */
@OptIn(ExperimentalSerializationApi::class)
object ClientMetadataSerializer : KSerializer<ClientMetadata> {
    // Fields that support internationalization per RFC 7591
    private val i18nFields = setOf("client_name", "logo_uri", "tos_uri", "policy_uri", "client_uri")

    // Regular (non-i18n) fields
    private val regularFields = setOf(
        "jwks",
        "vp_formats_supported",
        "encrypted_response_enc_values_supported",
        "subject_syntax_types_supported",
        "id_token_signed_response_alg",
        "redirect_uris",
    )

    /** Standard metadata fields. Localized names and extension keys are dynamic. */
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ClientMetadata") {
        element<JsonObject?>("jwks", isOptional = true)
        element<Map<String, JsonObject>?>("vp_formats_supported", isOptional = true)
        element<List<String>?>("encrypted_response_enc_values_supported", isOptional = true)
        element<List<String>?>("subject_syntax_types_supported", isOptional = true)
        element<String?>("id_token_signed_response_alg", isOptional = true)
        element<List<String>?>("redirect_uris", isOptional = true)
        element<String?>("client_name", isOptional = true)
        element<String?>("logo_uri", isOptional = true)
        element<String?>("tos_uri", isOptional = true)
        element<String?>("policy_uri", isOptional = true)
        element<String?>("client_uri", isOptional = true)
    }

    /** Reads JSON metadata and separates language-tagged values from the base display fields. */
    override fun deserialize(decoder: Decoder): ClientMetadata {
        require(decoder is JsonDecoder) { "ClientMetadata can only be deserialized from JSON" }

        val json = decoder.decodeJsonElement().jsonObject
        val jsonParser = Json { ignoreUnknownKeys = true }

        // Extract regular fields
        val jwks = json["jwks"]?.let { jsonParser.decodeFromJsonElement<ClientMetadata.Jwks>(it) }
        val vpFormatsSupported = json["vp_formats_supported"]?.jsonObject?.mapValues { it.value.jsonObject }
        val encryptedResponseEncValuesSupported = json["encrypted_response_enc_values_supported"]
            ?.jsonArray?.map { it.jsonPrimitive.content }
        val subjectSyntaxTypesSupported = json["subject_syntax_types_supported"]
            ?.jsonArray?.map { it.jsonPrimitive.content }
        val idTokenSignedResponseAlg = json["id_token_signed_response_alg"]?.jsonPrimitive?.content
        val redirectUris = json["redirect_uris"]?.jsonArray?.map { it.jsonPrimitive.content }

        // Extract base i18n fields (without language tags)
        val clientName = (json["client_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val logoUri = (json["logo_uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val tosUri = (json["tos_uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val policyUri = (json["policy_uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val clientUri = (json["client_uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content

        // Extract language-tagged fields
        val clientNameI18n = mutableMapOf<String, String>()
        val logoUriI18n = mutableMapOf<String, String>()
        val tosUriI18n = mutableMapOf<String, String>()
        val policyUriI18n = mutableMapOf<String, String>()
        val clientUriI18n = mutableMapOf<String, String>()
        val additionalFields = mutableMapOf<String, JsonElement>()

        // Process all fields to find language-tagged variants
        json.forEach { (key, value) ->
            if (key.contains("#")) {
                val parts = key.split("#", limit = 2)
                if (parts.size == 2) {
                    val fieldName = parts[0]
                    val languageTag = parts[1]

                    when (fieldName) {
                        "client_name" -> {
                            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { clientNameI18n[languageTag] = it }
                        }

                        "logo_uri" -> {
                            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { logoUriI18n[languageTag] = it }
                        }

                        "tos_uri" -> {
                            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { tosUriI18n[languageTag] = it }
                        }

                        "policy_uri" -> {
                            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { policyUriI18n[languageTag] = it }
                        }

                        "client_uri" -> {
                            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { clientUriI18n[languageTag] = it }
                        }

                        else -> {
                            // Unknown i18n field - store in additionalFields
                            additionalFields[key] = value
                        }
                    }
                }
            } else if (!regularFields.contains(key) && !i18nFields.contains(key)) {
                // Unknown non-i18n field - store in additionalFields
                additionalFields[key] = value
            }
        }

        return ClientMetadata(
            jwks = jwks,
            vpFormatsSupported = vpFormatsSupported,
            encryptedResponseEncValuesSupported = encryptedResponseEncValuesSupported,
            subjectSyntaxTypesSupported = subjectSyntaxTypesSupported,
            idTokenSignedResponseAlg = idTokenSignedResponseAlg,
            redirectUris = redirectUris,
            clientName = clientName,
            clientNameI18n = clientNameI18n,
            logoUri = logoUri,
            logoUriI18n = logoUriI18n,
            tosUri = tosUri,
            tosUriI18n = tosUriI18n,
            policyUri = policyUri,
            policyUriI18n = policyUriI18n,
            clientUri = clientUri,
            clientUriI18n = clientUriI18n,
            additionalFields = additionalFields,
        )
    }

    /** Writes the wire names, language-tagged display entries and additional metadata to JSON. */
    override fun serialize(encoder: Encoder, value: ClientMetadata) {
        require(encoder is JsonEncoder) { "ClientMetadata can only be serialized to JSON" }

        val jsonObject = buildJsonObject {
            // Regular fields
            value.jwks?.let { put("jwks", Json.encodeToJsonElement(it)) }
            value.vpFormatsSupported?.let { put("vp_formats_supported", Json.encodeToJsonElement(it)) }
            value.encryptedResponseEncValuesSupported?.let { put("encrypted_response_enc_values_supported", Json.encodeToJsonElement(it)) }
            value.subjectSyntaxTypesSupported?.let { put("subject_syntax_types_supported", Json.encodeToJsonElement(it)) }
            value.idTokenSignedResponseAlg?.let { put("id_token_signed_response_alg", it) }
            value.redirectUris?.let { uris ->
                put("redirect_uris", JsonArray(uris.map(::JsonPrimitive)))
            }

            // Base i18n fields (without language tags)
            value.clientName?.let { put("client_name", it) }
            value.logoUri?.let { put("logo_uri", it) }
            value.tosUri?.let { put("tos_uri", it) }
            value.policyUri?.let { put("policy_uri", it) }
            value.clientUri?.let { put("client_uri", it) }

            // Language-tagged fields
            value.clientNameI18n.forEach { (lang, name) ->
                put("client_name#$lang", name)
            }
            value.logoUriI18n.forEach { (lang, uri) ->
                put("logo_uri#$lang", uri)
            }
            value.tosUriI18n.forEach { (lang, uri) ->
                put("tos_uri#$lang", uri)
            }
            value.policyUriI18n.forEach { (lang, uri) ->
                put("policy_uri#$lang", uri)
            }
            value.clientUriI18n.forEach { (lang, uri) ->
                put("client_uri#$lang", uri)
            }

            // Additional fields (including unknown i18n fields)
            value.additionalFields.forEach { (key, element) ->
                put(key, element)
            }
        }

        encoder.encodeJsonElement(jsonObject)
    }
}
