package id.walt.crypto.keys

import id.walt.crypto.utils.JsonUtils.prettyJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import love.forte.plugin.suspendtrans.annotation.JsPromise
import love.forte.plugin.suspendtrans.annotation.JvmAsync
import love.forte.plugin.suspendtrans.annotation.JvmBlocking
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/** Encodes the backend-specific key object. Protect it as it can contain private key material. */
object DirectKeySerializer : KSerializer<DirectSerializedKey> {

    /** The wire representation is a JSON object. */
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor
    /**
     * Resolves a serialized key synchronously. Use only trusted records. Invalid data or an unavailable backend can
     * fail resolution.
     */
    override fun deserialize(decoder: Decoder): DirectSerializedKey =
        DirectSerializedKey(resolveSerializedKeyBlocking(decoder.decodeSerializableValue(JsonObject.serializer())))

    /** Writes the backend’s JSON representation, which may contain private data. */
    override fun serialize(encoder: Encoder, value: DirectSerializedKey) =
        encoder.encodeSerializableValue(JsonElement.serializer(), KeySerialization.serializeKeyToJson(value.key))
}

/**
 * Wraps a key for direct JSON serialization.
 *
 * @constructor Pass an existing key. Restrict access to the serialized record.
 */
@Serializable(with = DirectKeySerializer::class)
data class DirectSerializedKey(
    /** Handle to encode or the handle resolved on decoding. */
    val key: Key,
)

/**
 * Provider-backed key. Operations, export formats and failures depend on the backend. Use the public handle when
 * sharing verification material.
 *
 * @constructor Initializes the base of a provider-specific handle. The provider supplies the key material
 * and implements its supported operations.
 */
@JsExport
@OptIn(ExperimentalSerializationApi::class, ExperimentalJsExport::class)
@Serializable
@JsonClassDiscriminator("type")
abstract class Key {

    /** Key family and default JOSE mapping. */
    abstract val keyType: KeyType
    //abstract val metadata: KeyMetadata

    /** Whether this handle provides private-key operations. Export can still be restricted. */
    abstract val hasPrivateKey: Boolean

    /** Returns the identifier used by this backend. Its scope depends on the provider. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun getKeyId(): String

    /**
     * Returns the backend’s key thumbprint. Match the algorithm and encoding required by the protocol before
     * comparing it.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun getThumbprint(): String


    /** Exports JSON Web Key text if supported. Obtain the public handle first to avoid sharing private fields. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun exportJWK(): String

    /** Formats the exported JWK as indented JSON. The result can include private fields. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    open suspend fun exportJWKPretty(): String = prettyJson.encodeToString(Json.parseToJsonElement(exportJWK()))


    /** Returns the exported JWK as a JSON object. It can include private material. Unsupported exports can throw. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun exportJWKObject(): JsonObject

    /** Exports PEM text if supported. Private exports must stay secret. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun exportPEM(): String

    /**
     * Signs the original bytes with private-key access. The optional algorithm override and returned signature
     * representation are backend-specific. Unsupported operations can throw.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun signRaw(plaintext: ByteArray, customSignatureAlgorithm: String? = null): Any

    /**
     * Signs the payload bytes and returns a JWS. Supply any additional JOSE headers the protocol requires. Missing
     * key access or unsupported algorithms can fail.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun signJws(plaintext: ByteArray, headers: Map<String, JsonElement> = emptyMap()): String

    /**
     * Verifies the signature. Supply the original bytes for a detached signature and match the sender’s algorithm
     * when overriding the default. Inspect the result before using the returned message. Malformed input or provider
     * errors can also throw.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun verifyRaw(
        signed: ByteArray,
        detachedPlaintext: ByteArray? = null,
        customSignatureAlgorithm: String? = null
    ): Result<ByteArray>

    /**
     * Checks the JWS signature and returns the JSON payload on success. Establish trust in this key and validate
     * application claims separately. Handle verification failure and parsing exceptions.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun verifyJws(signedJws: String): Result<JsonElement>

    /** Returns the public counterpart for verification or export. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun getPublicKey(): Key

    /**
     * Returns public bytes in the provider’s representation. Check the format before passing them to another
     * provider.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun getPublicKeyRepresentation(): ByteArray

    /** Reads provider-specific metadata. May need network access. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun getMeta(): KeyMeta


    /**
     * Requests deletion and returns the backend’s success indication. Check provider semantics before assuming final
     * deletion. Other copies may remain.
     */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    @Throws(Exception::class)
    abstract suspend fun deleteKey(): Boolean


    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore

    /** The base implementation reports key type and private access. Avoid logging provider representations. */
    override fun toString() = "[walt.id crypto ${if (hasPrivateKey) "private" else "public"} $keyType key]"

    /** Initializes backend resources when required. The base implementation does nothing. */
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    open suspend fun init() {
    }

    /**
     * The default compares type and serialized representation. Handles to the same public material can compare
     * differently.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Key) return false
        if (keyType != other.keyType) return false
        return KeySerialization.serializeKeyToJson(this) == KeySerialization.serializeKeyToJson(other)
    }

    /** The default hashes key type and serialized representation. Avoid mutating keys used in hashed collections. */
    override fun hashCode(): Int =
        31 * keyType.hashCode() + KeySerialization.serializeKeyToJson(this).hashCode()

}

