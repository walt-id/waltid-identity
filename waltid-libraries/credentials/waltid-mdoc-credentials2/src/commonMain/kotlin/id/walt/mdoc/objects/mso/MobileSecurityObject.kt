package id.walt.mdoc.objects.mso

import id.walt.mdoc.encoding.requireSupportedMdocVersion
import id.walt.mdoc.encoding.TransformingSerializerTemplate
import id.walt.mdoc.objects.digest.ValueDigestList
import io.ktor.http.*
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlin.jvm.JvmInline

/**
 * The issuer signs this Mobile Security Object (MSO) to bind the document type, element digests, device key
 * and validity under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §9.1.2.4. Verify the
 * issuer signature and trust path before relying on those bindings.
 *
 * @constructor Supply the digests of the actual encoded issuer items and the intended device public key.
 *   Call precheck separately for structural checks.
 */
@Serializable
data class MobileSecurityObject(
    /** MSO format version. The structural check accepts major version 1 with a numeric minor version. */
    @SerialName("version")
    val version: String,

    /**
     * Hash algorithm for every namespace, for example SHA-256. Use the same algorithm when checking
     * disclosed items.
     */
    @SerialName("digestAlgorithm")
    val digestAlgorithm: String,

    /** Expected hashes by namespace and digest ID. Verify against the original tagged issuer item bytes. */
    @SerialName("valueDigests")
    val valueDigests: Map<String, @Contextual ValueDigestList>,

    /** Public key for device authentication and any permissions to attest device data. */
    @SerialName("deviceKeyInfo")
    val deviceKeyInfo: DeviceKeyInfo,

    /** Document type covered by the issuer signature. Match it to the presented document. */
    @SerialName("docType")
    val docType: String,

    /** Signing time, validity window and optional planned refresh. */
    @SerialName("validityInfo")
    val validityInfo: ValidityInfo,

    /** Optional references for a separate status check. Absence provides no current status verdict. */
    @SerialName("status")
    val status: Status? = null
) {
    /**
     * Rejects unsupported version syntax, repeated digest IDs within a namespace and invalid timestamp
     * ordering. Check the current time, signatures, item digests and status separately.
     */
    fun precheck() {
        requireSupportedMdocVersion(version)
        valueDigests.forEach { (namespace, digests) ->
            require(digests.entries.map { it.key }.distinct().size == digests.entries.size) {
                "MSO contains duplicate DigestIDs for namespace $namespace"
            }
        }
        validityInfo.precheck()
    }
}

/**
 * Status references carried in an MSO. The nested ISO list references and flat ETSI TS 119 472-1 §5.2.10.1
 * fields describe different profiles. See [wallet status coverage](https://docs.walt.id/concepts/credential-lifecycle/credential-status-and-revocation) before
 * choosing a resolver.
 *
 * @constructor Populate the fields required by the selected profile. The constructor permits partial
 *   combinations and performs no lookup.
 */
@Serializable
data class Status(
    /** Optional ISO reference for looking up an issuer-assigned byte identifier. */
    @SerialName("identifier_list")
    val identifierList: IdentifierListInfo? = null,
    /** Optional ISO reference for looking up an indexed value in a status list token. */
    @SerialName("status_list")
    val statusList: StatusListInfo? = null,
    // ETSI TS 119 472-1 §5.2.10.1 flat status members (for ETSI ISO-mdoc QEAA/PuB-EAA).
    /** Mechanism identifier in the flat ETSI status representation. */
    @SerialName("type")
    val type: String? = null,
    /** Meaning assigned to the flat ETSI status value by the issuer profile. */
    @SerialName("purpose")
    val purpose: String? = null,
    /** Position in the flat ETSI list. Validate the range before lookup. */
    @SerialName("index")
    val index: Int? = null,
    /**
     * List location for the flat ETSI representation. Check the issuer and fetch policy before following
     * it.
     */
    @SerialName("uri")
    val uri: UniformResourceIdentifier? = null
) {
    /**
     * An identifier-list reference under ISO/IEC 18013-5 §9.1.2.6. Match the identifier bytes using the
     * issuer’s authenticated list.
     *
     * @constructor Keep the binary identifier and optional certificate unchanged. The instance retains both
     *   arrays.
     */
    @Serializable
    data class IdentifierListInfo(
        /**
         * Issuer-defined identifier of this MSO within the revocation (identifier) list.
         *
         * Per ISO/IEC 18013-5 §9.1.2.6, `Identifier = bstr` — a CBOR byte string. Issuers that
         * encode `id` as a CBOR integer or text string are NOT conformant to ISO/IEC 18013-5.
         */
        @SerialName("id")
        val id: ByteArray,
        /** URI where the identifier list (status list token) can be fetched. */
        @SerialName("uri")
        val uri: UniformResourceIdentifier,
        /**
         * Optional certificate (DER-encoded X.509, a CBOR `bstr`) whose public key signed the
         * top-level certificate in the `x5chain` of the MSO revocation list (ISO 18013-5 §9.1.2.6).
         */
        @SerialName("certificate")
        val certificate: ByteArray? = null,
    ) {
        /** Compares the URI and the contents of the identifier and certificate arrays. */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is IdentifierListInfo) return false
            if (!id.contentEquals(other.id)) return false
            if (uri != other.uri) return false
            if (certificate != null) {
                if (other.certificate == null) return false
                if (!certificate.contentEquals(other.certificate)) return false
            } else if (other.certificate != null) return false
            return true
        }

        /** Uses the URI and both arrays by content. Mutating either array can change the hash. */
        override fun hashCode(): Int {
            var result = id.contentHashCode()
            result = 31 * result + uri.hashCode()
            result = 31 * result + (certificate?.contentHashCode() ?: 0)
            return result
        }
    }

    /**
     * A position in a list identified by URI. See [Token Status List draft 21](https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html) for the referenced token
     * model.
     *
     * @constructor Supply the zero-based position and list URI together. Authenticate the list and check
     *   its bounds before reading a value.
     */
    @Serializable
    data class StatusListInfo(
        /** Unsigned zero-based entry index in the referenced list. */
        @SerialName("idx")
        val index: ULong,
        /** URI identifying the list or its status token. Apply local fetch and trust policy before use. */
        @SerialName("uri")
        val uri: UniformResourceIdentifier,
    )
}

/**
 * A URI represented by a Ktor URL. Parsing can normalize the supplied text. Check allowed schemes and
 * destinations before network use.
 *
 * @constructor Wraps an existing Ktor URL. Preserve original signed bytes separately.
 */
@Serializable
@JvmInline
value class UniformResourceIdentifier(
    @Serializable(with = KtorUrlSerializer::class)
    private val url: Url
) {
    /** Parses text through Ktor. Malformed input can throw. */
    constructor(string: String) : this(Url(string))

    /** Text produced by Ktor for this URL, which can differ from the original input. */
    val string: String
        get() = url.toString()

    /** Writes a Ktor URL as text and parses that text when decoding. */
    object KtorUrlSerializer : KSerializer<Url> by TransformingSerializerTemplate(
        parent = String.serializer(),
        encodeAs = {
            it.toString()
        },
        decodeAs = {
            Url(it)
        }
    )
}

