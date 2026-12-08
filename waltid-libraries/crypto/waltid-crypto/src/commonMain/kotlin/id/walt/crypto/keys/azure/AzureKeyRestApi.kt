package id.walt.crypto.keys.azure

import id.walt.crypto.exceptions.*
import id.walt.crypto.keys.*
import id.walt.crypto.keys.KeyUtils.rawSignaturePayloadForJws
import id.walt.crypto.keys.KeyUtils.signJwsWithRawSignature
import id.walt.crypto.keys.azure.AzureKeyRestApi.AzureKeyFunctions.azureJsonDataBody
import id.walt.crypto.keys.azure.AzureKeyRestApi.AzureKeyFunctions.fetchAccessToken
import id.walt.crypto.keys.azure.AzureKeyRestApi.AzureKeyFunctions.keyTypeToAzureKeyMapping
import id.walt.crypto.keys.azure.AzureKeyRestApi.AzureKeyFunctions.parseAzurePublicKey
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto.utils.JsonUtils.toJsonElement
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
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
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger { }
private const val AZURE_KEY_VAULT_PROVIDER = "Azure Key Vault"

@OptIn(ExperimentalJsExport::class)
@JsExport
@Serializable
@SerialName("azure-rest-api")
class AzureKeyRestApi(
    /**
     * Azure Key Vault key URL used for REST operations
     * (`https://{vault}.vault.azure.net/keys/{name}/{version}`).
     * This is an ops locator, not a public kid — use [getKeyId] for publishing.
     */
    val id: String,
    var auth: AzureAuth? = null,
    private var _keyType: KeyType? = null,
    var _publicKey: DirectSerializedKey? = null,
) : Key() {

    /** Vault URL for Azure Key Vault HTTP operations. */
    val keyIdUrl: String get() = id

    @Transient
    private lateinit var accessToken: String

    @Transient
    private lateinit var accessTokenExpiration: Instant

    @Transient
    private var cachedPublicKeyId: String? = null

    private fun updateKeyType() {
        _keyType = _publicKey?.key?.keyType
    }

    @JsExport.Ignore
    suspend fun fetchAndUpdatePublicKey() {
        _publicKey = DirectSerializedKey(getPublicKeyFromAzureKms(keyIdUrl))
        cachedPublicKeyId = null
    }

    @JsExport.Ignore
    suspend fun updateAccessToken() {
        val accessTokenResponse = fetchAccessToken(auth!!)

        accessToken = accessTokenResponse.accessToken
        accessTokenExpiration = accessTokenResponse.expiration
    }

    @JsExport.Ignore
    suspend fun ensureAccessTokenValid() {
        if (auth?.clientSecret.isNullOrBlank()) {
            logger.warn { "Cannot refresh Azure access token: clientSecret is not available" }
            return
        }

        if (!this::accessToken.isInitialized || accessTokenExpiration <= Clock.System.now()) {
            updateAccessToken()
        }
    }

    @JsExport.Ignore
    override suspend fun init() {
        if (auth?.clientSecret.isNullOrBlank()) {
            logger.debug { "Skipping Azure key init: credentials not available" }
            return
        }

        ensureAccessTokenValid()

        if (_publicKey == null) fetchAndUpdatePublicKey()
        if (_keyType == null) updateKeyType()
    }

    override var keyType: KeyType
        get() = _keyType ?: error("Getting keyType without calling init() first")
        set(value) {
            _keyType = value
        }

    override val hasPrivateKey: Boolean
        get() = true

    override fun toString(): String = "[Azure ${keyType.name} key @ ${auth?.keyVaultUrl} - $keyIdUrl]"

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getKeyId(): String {
        cachedPublicKeyId?.let { return it }
        val publicKeyId = getPublicKey().getThumbprint()
        cachedPublicKeyId = publicKeyId
        return publicKeyId
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getThumbprint(): String = getPublicKey().getThumbprint()

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportJWK(): String = getPublicKey().exportJWK()

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportJWKObject(): JsonObject = PublicKeyIds.run { publicJwkForPublish() }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun exportPEM(): String = throw UnsupportedOperationException("PEM export is not available for remote Azure keys")

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    /**
     * Executes Azure sign operation, and converts Azure signature to DER by default (for ECC keys)
     * @param ieeeP1363Signature set to true to leave signature in Azure IEEE P1363 format (no conversion)
     */
    suspend fun signRawAzure(plaintext: ByteArray, ieeeP1363Signature: Boolean): ByteArray {
        require(!auth?.clientSecret.isNullOrBlank()) { "Azure clientSecret is required for signing operations" }
        ensureAccessTokenValid()

        val digest = keyType.digestForSignature(plaintext)
        val base64UrlEncoded = digest.encodeToBase64Url()

        val signingAlgorithm = keyType.jwsAlg

        val body = buildJsonObject {
            put("alg", JsonPrimitive(signingAlgorithm))
            put("value", JsonPrimitive(base64UrlEncoded))
        }
        val signatureResponse = client.post("$keyIdUrl/sign?api-version=7.4") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody(body)
        }
        var signature = signatureResponse.azureJsonDataBody()["value"]!!.jsonPrimitive.content.decodeFromBase64Url()

        // Convert signature from Azure IEEE P1363 to default DER format for raw sign
        // if not explicitly asked to leave it in IEEE P1363 with `ieeeP1363Signature`
        if (!ieeeP1363Signature && keyType in KeyTypes.EC_KEYS) {
            signature = EccUtils.convertP1363toDER(signature)
        }

        return signature
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun signRaw(plaintext: ByteArray, customSignatureAlgorithm: String?): ByteArray {
        return signRawAzure(plaintext, ieeeP1363Signature = false)
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun signJws(
        plaintext: ByteArray,
        headers: Map<String, JsonElement>
    ): String {
        val (header, payload, toSign) = rawSignaturePayloadForJws(plaintext, headers, keyType)
        val rawSignature = signRawAzure(toSign, ieeeP1363Signature = true)
        val jws = signJwsWithRawSignature(rawSignature, header, payload)

        return jws
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun verifyRaw(signed: ByteArray, detachedPlaintext: ByteArray?, customSignatureAlgorithm: String?): Result<ByteArray> {

        val publicKey = getPublicKey()
        val verification = publicKey.verifyRaw(signed, detachedPlaintext)
        return Result.success(
            verification.getOrThrow()
        )
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun verifyJws(signedJws: String): Result<JsonElement> {
        val publicKey = getPublicKey()
        val verification = publicKey.verifyJws(signedJws)
        return verification
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getPublicKey(): Key = _publicKey?.key ?: error("Init was not called before public key was requested")

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getPublicKeyRepresentation(): ByteArray = getPublicKey().getPublicKeyRepresentation()

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun getMeta(): KeyMeta = AzureKeyMeta(getKeyId())

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    override suspend fun deleteKey(): Boolean {
        ensureAccessTokenValid()
        val response = client.delete("$keyIdUrl?api-version=7.4") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
        }
        return response.status.isSuccess()
    }

    @Serializable
    data class KeyCreateRequest(
        val kty: String,
        val crv: String? = null,
        @SerialName("key_size")
        val keySize: Int? = null,

        )


    @JsExport.Ignore
    suspend fun getPublicKeyFromAzureKms(keyId: String): Key {
        ensureAccessTokenValid()

        val keyResponse = client.get("$keyId?api-version=7.4") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
        }.azureJsonDataBody()

        val publicKeyJson = (keyResponse["key"] ?: error("Missing key in response")).jsonObject

        val parsedAzurePublicKey = parseAzurePublicKey(publicKeyJson)

        return parsedAzurePublicKey.publicKey
    }

    object AzureKeyFunctions {
        private val responseJson = Json { ignoreUnknownKeys = true }

        // See: https://docs.azure.cn/en-us/key-vault/keys/about-keys-details
        internal fun keyTypeToAzureKeyMapping(type: KeyType): Pair<String, String?> =
            when (type) {
                KeyType.Ed25519 -> throw KeyTypeNotSupportedException(type.name)
                KeyType.secp256k1 -> "EC" to "P-256K" // Azure uses old "P-256K" instead of modern "secp256k1"
                else -> type.jwkKty to type.jwkCurve
            }

        internal fun azureKeyToKeyTypeMapping(crv: String?, kty: String): KeyType =
            KeyTypes.getKeyTypeByJwkId(jwkKty = kty, jwkCrv = crv)

        data class ParsedAzurePublicKey(
            val kid: String,
            val azureKeyType: String,
            val curve: String?,
            val keyType: KeyType,
            val publicKey: JWKKey
        )

        /** Shared Azure response conversion for the REST and SDK adapters. HSM protection is not a JWK key type. */
        suspend fun parseAzurePublicKey(publicKeyJson: JsonObject): ParsedAzurePublicKey {
            val kid = publicKeyJson["kid"]?.jsonPrimitive?.content ?: error("No key id in key response")
            val azureKeyType = publicKeyJson["kty"]?.jsonPrimitive?.content ?: error("Missing key type in public key response")
            val crvFromResponse = publicKeyJson["crv"]?.jsonPrimitive?.content
            val jwkKeyType = when (azureKeyType) {
                "EC-HSM" -> "EC"
                "RSA-HSM" -> "RSA"
                else -> azureKeyType
            }
            // Vault URL kids are ops locators - strip before import so getKeyId()/exports use thumbprint.
            val publicKeyJsonModified = publicKeyJson.toMutableMap().apply {
                remove("key_ops")
                remove("kid")
                put("kty", JsonPrimitive(jwkKeyType))
            }
            val materialOnly = JWKKey.importJWK(publicKeyJsonModified.toMap().toJsonElement().toString())
                .getOrElse { exception -> throw IllegalArgumentException("Invalid JWK in public key: $publicKeyJson", exception) }
            val thumbprint = materialOnly.getThumbprint()
            val publicKey = JWKKey.importJWK(
                JsonObject(materialOnly.exportJWKObject() + ("kid" to JsonPrimitive(thumbprint))).toString()
            ).getOrElse { exception ->
                throw IllegalArgumentException("Failed to assign public thumbprint kid: $publicKeyJson", exception)
            }

            val keyType = if (jwkKeyType == "RSA") {
                publicKey.keyType
            } else {
                azureKeyToKeyTypeMapping(crvFromResponse, jwkKeyType)
            }

            return ParsedAzurePublicKey(kid, azureKeyType, crvFromResponse, keyType, publicKey)
        }


        @JvmBlocking
        @JvmAsync
        @JsPromise
        @JsExport.Ignore
        suspend fun fetchAccessToken(auth: AzureAuth): AzureTokenResponseParsed {

            val time = Clock.System.now()
            val response = client.post("https://login.microsoftonline.com/${auth.tenantId}/oauth2/v2.0/token") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    listOf(
                        "grant_type" to "client_credentials",
                        "client_id" to auth.clientId,
                        "client_secret" to (auth.clientSecret),
                        "scope" to "https://vault.azure.net/.default"
                    ).formUrlEncode()
                )
            }
            val bodyStr = response.bodyAsText()

            if (!response.status.isSuccess()) ExternalKmsError.requestFailed(
                provider = AZURE_KEY_VAULT_PROVIDER,
                operation = "access token retrieval",
                message = "returned HTTP ${response.status.value} ${response.status.description}: ${bodyStr.ifBlank { "empty response" }}",
            )

            val parsedResponse = runCatching { responseJson.decodeFromString<AzureTokenResponse>(bodyStr) }.getOrElse { ex ->
                ExternalKmsError.requestFailed(
                    provider = AZURE_KEY_VAULT_PROVIDER,
                    operation = "access token retrieval",
                    message = if (bodyStr.isBlank()) "returned an empty response instead of JSON" else "returned invalid JSON: $bodyStr",
                    cause = ex,
                )
            }

            check(parsedResponse.tokenType.lowercase() == "bearer") { "Can only handle bearer access tokens!" }

            return AzureTokenResponseParsed(
                accessToken = parsedResponse.accessToken,
                expiration = time + parsedResponse.expiresIn.seconds
            )
        }

        internal suspend fun HttpResponse.azureJsonDataBody(operation: String = "request"): JsonObject {
            val bodyStr = bodyAsText()

            if (!status.isSuccess()) ExternalKmsError.requestFailed(
                provider = AZURE_KEY_VAULT_PROVIDER,
                operation = operation,
                message = "returned HTTP ${status.value} ${status.description}: ${bodyStr.ifBlank { "empty response" }}",
            )

            return runCatching { responseJson.parseToJsonElement(bodyStr).jsonObject }.getOrElse {
                ExternalKmsError.requestFailed(
                    provider = AZURE_KEY_VAULT_PROVIDER,
                    operation = operation,
                    message = if (bodyStr.isBlank()) "returned an empty response instead of JSON" else "returned invalid JSON: $bodyStr",
                    cause = it,
                )
            }
        }

        @Serializable
        data class AzureTokenResponse(
            @SerialName("token_type")
            val tokenType: String,

            @SerialName("expires_in")
            val expiresIn: Int,

            @SerialName("ext_expires_in")
            val extExpiresIn: Int,

            @SerialName("access_token")
            val accessToken: String
        )

        @Serializable
        data class AzureTokenResponseParsed(
            val accessToken: String,
            val expiration: Instant
        )
    }

    companion object : AzureKeyCreator {
        private val client = HttpClient {
            install(ContentNegotiation) {
                json(Json {
                    prettyPrint = true
                    ignoreUnknownKeys = true
                })
            }
        }

        @JsExport.Ignore
        override suspend fun generate(type: KeyType, metadata: AzureKeyMetadata): AzureKeyRestApi {
            return runCatching {
                val keyName = metadata.name ?: Random.nextInt().toString()

                val accessTokenResponse = fetchAccessToken(metadata.auth)
                val (kty, crv) = keyTypeToAzureKeyMapping(type)
                val keyRequestBody = if (kty == "RSA") {
                    KeyCreateRequest(
                        kty = kty,
                        keySize = when (type) {
                            KeyType.RSA3072 -> 3072
                            KeyType.RSA4096 -> 4096
                            else -> 2048
                        }
                    )
                } else {
                    KeyCreateRequest(
                        kty = kty,
                        crv = crv!!
                    )
                }
                val response = client.post("${metadata.auth.keyVaultUrl}/keys/$keyName/create?api-version=7.4") {
                    contentType(ContentType.Application.Json)
                    bearerAuth(accessTokenResponse.accessToken)
                    setBody(keyRequestBody)
                }.azureJsonDataBody("key generation")

                val parsedAzurePublicKey = parseAzurePublicKey(response.jsonObject["key"]?.jsonObject!!)

                val createdKey = AzureKeyRestApi(
                    id = parsedAzurePublicKey.kid, // vault URL for ops
                    auth = metadata.auth,
                    // Prefer requested type: Azure kty/crv cannot distinguish RSA key sizes.
                    _keyType = type,
                    _publicKey = DirectSerializedKey(parsedAzurePublicKey.publicKey)
                )
                createdKey.auth?.clientSecret = metadata.auth.clientSecret

                createdKey
            }.getOrElse {
                ExternalKmsError.generationFailed(AZURE_KEY_VAULT_PROVIDER, type.name, it)
            }
        }
    }
}
