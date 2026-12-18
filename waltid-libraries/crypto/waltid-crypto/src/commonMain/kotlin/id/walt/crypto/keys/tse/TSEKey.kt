package id.walt.crypto.keys.tse

import id.walt.crypto.exceptions.*
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.TseKeyMeta
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.keys.signatureDigestName
import id.walt.crypto.utils.Base64Utils.base64toBase64Url
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto.utils.JsonUtils.toJsonElement
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.*
import love.forte.plugin.suspendtrans.annotation.JsPromise
import love.forte.plugin.suspendtrans.annotation.JvmAsync
import love.forte.plugin.suspendtrans.annotation.JvmBlocking
import kotlin.io.encoding.Base64
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport
import kotlin.random.Random

private val logger = KotlinLogging.logger { }
private const val TSE_PROVIDER = "HashiCorp Vault Transit"

// Vault Transit signatures are "vault:v{N}:<base64>", N being the signing key version.
internal fun stripVaultSignaturePrefix(signature: String): String = signature.substringAfterLast(':')

// Vault's sign defaults (sha2-256, RSA-PSS) do not match the key's JWS alg (SHA-384/512 for
// P-384/P-521 and RSA-3072/4096, PKCS#1 v1.5 for RS*). Ed25519 takes no hash parameter.
internal fun vaultSignParameters(keyType: KeyType): Map<String, String> =
    if (keyType == KeyType.Ed25519) emptyMap()
    else buildMap {
        put("hash_algorithm", "sha2-" + keyType.signatureDigestName.removePrefix("SHA-"))
        if (keyType.jwkKty == "RSA") put("signature_algorithm", "pkcs1v15")
    }

// Vault signs with the latest key version, so the public key must come from `keys[latest_version]`.
internal fun latestVaultPublicKey(keyData: JsonObject): String? = vaultPublicKey(keyData, keyVersion = null)

// The public key Vault signs with: the pinned version when there is one, else the latest.
// Vault keys the `keys` map by the version as a string ("1", "2"), hence toString().
internal fun vaultPublicKey(keyData: JsonObject, keyVersion: Int?): String? {
    val version = keyVersion?.toString() ?: keyData["latest_version"]?.jsonPrimitive?.content ?: "1"
    return keyData["keys"]?.jsonObject?.get(version)?.jsonObject?.get("public_key")?.jsonPrimitive?.content
}

// Without key_version Vault signs with the latest version, which moves on every rotation.
internal fun vaultSignBody(plaintext: ByteArray, keyType: KeyType, keyVersion: Int?): JsonObject = buildJsonObject {
    put("input", plaintext.encodeToBase64())
    vaultSignParameters(keyType).forEach { (name, value) -> put(name, value) }
    keyVersion?.let { put("key_version", it) }
}

@OptIn(ExperimentalJsExport::class)
@JsExport
@Suppress("TRANSIENT_IS_REDUNDANT")
@Serializable
@SerialName("tse")
// Works with the Hashicorp Transit Secret Engine
class TSEKey(
    val server: String,
    private val auth: TSEAuth? = null,
    @Deprecated("use TSEAuth in `auth` instead") private val accessKey: String? = null,
    private val namespace: String? = null,
    val id: String,
    private var _publicKey: ByteArray? = null,
    private var _keyType: KeyType? = null,
    // Pins signing and the published public key to one Vault key version. Null follows the latest.
    val keyVersion: Int? = null,
) : Key() {

    init {
        // Vault signs key_version 0 with the latest version and refuses only negatives,
        // so 0 would silently undo the pin (measured on Vault v2.1.1, 2026-10-02).
        require(keyVersion == null || keyVersion > 0) { "keyVersion must be positive, got $keyVersion" }
        // A cached public key may belong to another version; signRaw can skip init(), so drop it here.
        if (keyVersion != null) _publicKey = null
    }

    @Suppress("DEPRECATION")
    @Transient
    private val effectiveAuth: TSEAuth = auth ?: TSEAuth(
        accessKey = accessKey ?: throw IllegalArgumentException("Either auth or accessKey must be provided")
    )

    private suspend fun httpRequest(
        method: HttpMethod = HttpMethod.Get,
        url: String = "keys/$id",
        body: JsonObject? = null
    ): HttpResponse {
        return http.request {
            this.url("$server/$url")
            this.method = method

            header("X-Vault-Token", effectiveAuth.getCachedLogin(server))
            namespace?.let { header("X-Vault-Namespace", namespace) }

            body?.let { this.setBody(body) }
        }
    }

    @Transient
    override var keyType: KeyType
        get() = _keyType!!
        set(value) {
            _keyType = value
        }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun init() {
        if (_keyType == null) _keyType = retrieveKeyType()
        _publicKey = retrievePublicKey() // a deserialized key may predate a Vault key rotation
    }

    private suspend fun getBackingPublicKey(): ByteArray = _publicKey ?: retrievePublicKey().also { _publicKey = it }

    private fun throwTSEError(msg: String): Nothing =
        throw RuntimeException("Invalid TSE server ($server) response: $msg")

    private suspend fun retrievePublicKey(): ByteArray {
        logger.debug { "Retrieving public key: ${this.id}" }

        val keyStr = vaultPublicKey(httpRequest(HttpMethod.Get, "keys/$id").tseJsonDataBody(), keyVersion)
            ?: throw KeyNotFoundException(id = id, message = "Vault key '$id' has no public key for version ${keyVersion ?: "latest"}")

        return decodeVaultPublicKey(keyStr)
    }

    private suspend fun retrieveKeyType(): KeyType = tseKeyToKeyTypeMapping(
        httpRequest()
            .tseJsonDataBody().jsonObject["type"]?.jsonPrimitive?.content ?: throwTSEError("No type in data response")
    )

    override val hasPrivateKey: Boolean
        get() = true

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getKeyId(): String = getPublicKey().getKeyId()

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getThumbprint(): String {
        TODO("Not yet implemented")
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportJWK(): String = throw IllegalArgumentException("The private key should not be exposed.")

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportJWKObject(): JsonObject =
        throw IllegalArgumentException("The private key should not be exposed.")

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportPEM(): String = throw IllegalArgumentException("The private key should not be exposed.")

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun signRaw(plaintext: ByteArray, customSignatureAlgorithm: String?): ByteArray {
        if (_keyType == null) init() // sign parameters depend on the key type
        val signature = httpRequest(HttpMethod.Post, "sign/$id", vaultSignBody(plaintext, keyType, keyVersion))
            .tseJsonDataBody().jsonObject["signature"]?.jsonPrimitive?.content
            ?: throw MissingSignatureException(
                "No signature returned from TSE server"
            )

        return Base64.decode(stripVaultSignaturePrefix(signature))
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun signJws(plaintext: ByteArray, headers: Map<String, JsonElement>): String {
        val header = Json.encodeToString(
            mutableMapOf(
                "typ" to "JWT".toJsonElement(),
                "alg" to keyType.jwsAlg.toJsonElement(),
            ).apply { putAll(headers) }).encodeToByteArray().encodeToBase64Url()

        val payload = plaintext.encodeToBase64Url()

        val signable = "$header.$payload"

        val signatureBase64 = Base64.encode(signRaw(signable.encodeToByteArray()))
        val signatureBase64Url = signatureBase64.base64toBase64Url()

        return "$signable.$signatureBase64Url"
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun verifyRaw(signed: ByteArray, detachedPlaintext: ByteArray?, customSignatureAlgorithm: String?): Result<ByteArray> {
        check(detachedPlaintext != null) { "An detached plaintext is needed." }

        // Vault's verify endpoint needs the "vault:v{N}:" prefix, which raw signature bytes do not carry.
        return getPublicKey().verifyRaw(signed, detachedPlaintext, customSignatureAlgorithm)
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun verifyJws(signedJws: String): Result<JsonElement> {
        val parts = signedJws.split(".")
        check(parts.size == 3) { "Invalid JWT part count: ${parts.size} instead of 3" }

        val header = parts[0]
        val headers: Map<String, JsonElement> = Json.decodeFromString(header.decodeFromBase64Url().decodeToString())
        headers["alg"]?.let {
            val algValue = it.jsonPrimitive.content
            check(algValue == keyType.jwsAlg) { "Invalid key algorithm for JWS: JWS has $algValue, key is ${keyType.jwsAlg}!" }
        }

        val payload = parts[1]
        val signature = parts[2].decodeFromBase64Url()

        val signable = "$header.$payload".encodeToByteArray()

        return verifyRaw(signature, signable).map {
            val verifiedPayload = it.decodeToString().substringAfter(".").decodeFromBase64Url().decodeToString()
            Json.parseToJsonElement(verifiedPayload).jsonObject
        }
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun getEncodedPublicKey(): String = // TODO add to base Key
        lazyOf(
            vaultPublicKey(httpRequest().tseJsonDataBody(), keyVersion)
                ?: throw KeyNotFoundException(message = "No keys/<${keyVersion ?: "latest_version"}>/public_key in data response")
        ).value

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getPublicKey(): Key {
        logger.debug { "Getting public key: $keyType" }

        return JWKKey.importRawPublicKey(
            type = keyType,
            rawPublicKey = getBackingPublicKey(),
            metadata = null,
        )
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getPublicKeyRepresentation(): ByteArray = getBackingPublicKey()

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getMeta(): TseKeyMeta = TseKeyMeta(getKeyId())

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun deleteKey(): Boolean {
        TODO("Not yet implemented")
    }

    override fun toString(): String = "[TSE ${keyType.name} key @ $server]"

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun delete() {
        httpRequest(HttpMethod.Post, "keys/$id/config", buildJsonObject { put("deletion_allowed", true) })
        httpRequest(HttpMethod.Delete)
    }

    companion object : TSEKeyCreator {
        /**
        See https://developer.hashicorp.com/vault/api-docs/secret/transit#type
        for key types.
         */
        private fun keyTypeToTseKeyMapping(type: KeyType) = when (type) {
            KeyType.Ed25519 -> "ed25519"
            KeyType.secp256r1 -> "ecdsa-p256"
            KeyType.secp384r1 -> "ecdsa-p384"
            KeyType.secp521r1 -> "ecdsa-p521"
            KeyType.RSA -> "rsa-2048"
            KeyType.RSA3072 -> "rsa-3072"
            KeyType.RSA4096 -> "rsa-4096"
            KeyType.secp256k1 -> throw KeyTypeNotSupportedException(type.name)
        }

        /**
        See https://developer.hashicorp.com/vault/api-docs/secret/transit#type
        for key types.
         */
        private fun tseKeyToKeyTypeMapping(type: String) = when (type) {
            "ed25519" -> KeyType.Ed25519
            "ecdsa-p256" -> KeyType.secp256r1
            "ecdsa-p384" -> KeyType.secp384r1
            "ecdsa-p521" -> KeyType.secp521r1
            "rsa-2048" -> KeyType.RSA
            "rsa-3072" -> KeyType.RSA3072
            "rsa-4096" -> KeyType.RSA4096
            else -> throw KeyTypeNotSupportedException(type)
        }

        internal fun decodeVaultPublicKey(publicKey: String): ByteArray {
            val base64PublicKey = publicKey.lineSequence()
                .filterNot { it.trim().startsWith("-----") }
                .joinToString("")
                .replace("\\s".toRegex(), "")

            return runCatching { Base64.decode(base64PublicKey) }.getOrElse {
                ExternalKmsError.requestFailed(
                    provider = TSE_PROVIDER,
                    operation = "public key decoding",
                    message = "Vault returned a public key that is neither PEM nor base64 encoded",
                    cause = it,
                )
            }
        }

        @JvmBlocking
        @JvmAsync
        @JsPromise
        @JsExport.Ignore
        suspend fun HttpResponse.tseJsonDataBody(operation: String = "request"): JsonObject {
            val bodyStr = bodyAsText()

            if (!status.isSuccess()) ExternalKmsError.requestFailed(
                provider = TSE_PROVIDER,
                operation = operation,
                message = "returned HTTP ${status.value} ${status.description}: ${bodyStr.ifBlank { "empty response" }}",
            )

            val json = runCatching { Json.parseToJsonElement(bodyStr).jsonObject }.getOrElse {
                ExternalKmsError.requestFailed(
                    provider = TSE_PROVIDER,
                    operation = operation,
                    message = if (bodyStr.isBlank()) "returned an empty response instead of JSON" else "returned invalid JSON: $bodyStr",
                    cause = it,
                )
            }

            return json["data"]?.jsonObject
                ?: ExternalKmsError.requestFailed(
                    provider = TSE_PROVIDER,
                    operation = operation,
                    message = "response did not contain a data object: $bodyStr",
                )
        }

        @JvmBlocking
        @JvmAsync
        @JsPromise
        @JsExport.Ignore
        override suspend fun generate(type: KeyType, metadata: TSEKeyMetadata): TSEKey {

            return runCatching {
                logger.debug { "Generating TSE key ($type)" }

                val keyData = http.post("${metadata.server}/keys/k${metadata.id ?: Random.nextInt()}") {
                    header("X-Vault-Token", metadata.auth.getCachedLogin(metadata.server))
                    metadata.namespace?.let { header("X-Vault-Namespace", metadata.namespace) }
                    setBody(mapOf("type" to keyTypeToTseKeyMapping(type)))
                }.tseJsonDataBody("key generation")

                val keyName = keyData["name"]?.jsonPrimitive?.content
                    ?: throw TSEError.MissingKeyNameException()

                val publicKeyStr = latestVaultPublicKey(keyData)
                    ?: throw TSEError.MissingKeyDataException()

                TSEKey(
                    server = metadata.server,
                    auth = metadata.auth,
                    namespace = metadata.namespace,
                    id = keyName,
                    _publicKey = decodeVaultPublicKey(publicKeyStr),
                    _keyType = type
                ) // both fields come from the creation response; init() would refetch them
            }.getOrElse {
                ExternalKmsError.generationFailed(TSE_PROVIDER, type.name, it)
            }
        }

        private val http = HttpClient {
            install(ContentNegotiation) {
                json()
            }
            defaultRequest {
                header(HttpHeaders.ContentType, ContentType.Application.Json)
            }
        }
    }
}
