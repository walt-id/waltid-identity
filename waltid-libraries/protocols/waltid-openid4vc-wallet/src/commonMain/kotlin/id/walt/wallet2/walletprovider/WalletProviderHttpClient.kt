package id.walt.wallet2.walletprovider

import id.walt.crypto.keys.Key as LegacyKey
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.encodeToString
import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.handlers.KeyAttestationRequest
import id.waltid.openid4vci.wallet.attestation.WalletAttestationProvider
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The hosted Enterprise Stack demo. The wallet-provider feature is not deployed on this instance,
 * and [SERVICE_PATH] is not provisioned. Calls fail until that deployment is updated.
 */
object EnterpriseDemoWalletProvider {
    /** Example Enterprise host. Replace it with your own provisioned deployment. */
    const val BASE_URL = "https://org4.enterprise.demo.walt.id"
    /** Illustrative service path. Use the path assigned by your provider. */
    const val SERVICE_PATH = "org4.demo.wallet-provider"
}

private val log = KotlinLogging.logger {}

internal class WalletProviderAuthenticationException(reason: String) :
    IllegalStateException("$reason Refresh the provider session and request a new offer.")

internal class WalletUnitRevokedException : IllegalStateException("The Wallet Provider revoked this wallet unit.")

/**
 * Calls one Enterprise Wallet Provider over HTTP for a wallet instance attestation and a key attestation.
 *
 * The unit binding is kept for this client instance. A later receipt of a new holder key refreshes that
 * unit instead of presenting another key's attestation.
 * Keep HTTP logging disabled on the supplied client. Unit paths and attestation responses
 * contain private wallet data. Authentication failures carry recovery guidance. Other rejected requests report only the HTTP status.
 *
 * @constructor Configure one provider base URL and service path per wallet. Supply credentials
 * only for that endpoint. The caller owns the HTTP client. Resolve verification keys against
 * independently trusted material and restrict the requested composition to provider capabilities.
 */
class WalletProviderHttpClient(
    private val baseUrl: String,
    private val servicePath: String,
    private val bearerToken: suspend () -> String?,
    private val hostHeader: String = "",
    /** `wia`, `ka`, or `wia_ka`. Must be a composition this provider is configured to mint. */
    private val composition: String = "wia_ka",
    private val httpClient: HttpClient,
    private val verificationKeyFromJwt: suspend (String) -> Key,
) : WalletAttestationProvider, KeyAttestationProvider {
    /** Uses one fixed session for the lifetime of this client. */
    constructor(
        baseUrl: String,
        servicePath: String,
        bearerToken: String = "",
        hostHeader: String = "",
        composition: String = "wia_ka",
        httpClient: HttpClient,
        verificationKeyFromJwt: suspend (String) -> Key,
    ) : this(baseUrl, servicePath, { bearerToken }, hostHeader, composition, httpClient, verificationKeyFromJwt)

    private val mutex = Mutex()
    private var binding: Binding? = null
    private var learnedVerificationKey: Key? = null

    /** The most recently resolved attestation verification key. Reading before successful resolution
     * throws IllegalStateException. Establish trust in the provider independently. */
    override val verificationKey: Key
        get() = learnedVerificationKey ?: error("Wallet provider has not returned a signed attestation yet")

    /** Obtain a wallet instance attestation for this public key and client ID. This may create or update a remote wallet unit. Keep the returned JWT private. */
    override suspend fun getAttestationJwt(instancePublicKeyJwk: EncodedKey.Jwk, clientId: String): String =
        mutex.withLock {
            val instanceJwk = publicJwk(instancePublicKeyJwk)
            val thumbprint = Jwk.sha256Thumbprint(instancePublicKeyJwk)
            requireSupported("wia")
            val current = binding?.takeIf { it.clientId == clientId }
            val jwt = when {
                current == null -> {
                    val created = post(
                        Operation.Activate,
                        activateBody(clientId, instanceJwk, if (includesKa()) listOf(instanceJwk) else emptyList(), "wia"),
                    )
                    binding = Binding(created.unitId, clientId, thumbprint, created.attestedKeys.ifEmpty { listOf(instanceJwk) })
                    created.wia
                }
                current.instanceThumbprint != thumbprint -> {
                    val refreshed = post(
                        Operation.Refresh,
                        buildJsonObject {
                            put("rotate", "wia")
                            put("instance_jwk", instanceJwk)
                        },
                        unitId = current.unitId,
                    )
                    binding = current.copy(instanceThumbprint = thumbprint)
                    refreshed.wia
                }
                else -> post(Operation.Mint, buildJsonObject { put("need", "wia") }, unitId = current.unitId).wia
            }
            jwt ?: error("Wallet provider did not return a wallet instance attestation")
        }

    /** Exports the legacy key's public JWK and delegates to the same remote wallet unit operation. */
    @Deprecated("Use the EncodedKey.Jwk overload")
    override suspend fun getAttestationJwt(instanceKey: LegacyKey, clientId: String): String {
        val publicJwk = instanceKey.getPublicKey().exportJWKObject()
        val encoded = EncodedKey.Jwk(BinaryData(Json.encodeToString(publicJwk).encodeToByteArray()), false)
        return getAttestationJwt(encoded, clientId)
    }

    /** Sends the public proof key, issuer and optional nonce to obtain a key-attestation JWT. Requires
     * the OAuth client ID. This can create or rotate remote unit state even if the response is lost. */
    override suspend fun attest(request: KeyAttestationRequest): String = mutex.withLock {
        val proofJwk = Jwk.parse(request.proofKey)
        val proofThumbprint = Jwk.sha256Thumbprint(request.proofKey)
        requireSupported("ka")
        val clientId = request.clientId
            ?: error("Wallet provider unit requires the wallet OAuth client id")
        val current = binding?.takeIf { it.clientId == clientId } ?: run {
            val created = post(
                Operation.Activate,
                activateBody(
                    clientId,
                    if (includesWia()) proofJwk else null,
                    listOf(proofJwk),
                    if (includesWia()) "wia" else "ka",
                ),
            )
            Binding(created.unitId, clientId, proofThumbprint, listOf(proofJwk)).also { binding = it }
        }
        val known = current.attestedKeys.map { Jwk.sha256Thumbprint(EncodedKey.Jwk(BinaryData(Json.encodeToString(it).encodeToByteArray()), false)) }
        val response = if (proofThumbprint !in known) {
            val combined = distinctKeys(current.attestedKeys + proofJwk).takeLast(MAX_ATTESTED_KEYS)
            post(
                Operation.Refresh,
                buildJsonObject {
                    put("rotate", "ka")
                    put("attested_keys", JsonArray(combined))
                    put("sign_attested_keys", buildJsonArray { add(proofJwk) })
                    request.nonce?.let { put("nonce", it) }
                    put("credential_issuer", request.credentialIssuer)
                },
                unitId = current.unitId,
            ).also { binding = current.copy(attestedKeys = combined) }
        } else {
            post(
                Operation.Mint,
                buildJsonObject {
                    put("need", "ka")
                    request.nonce?.let { put("nonce", it) }
                    put("credential_issuer", request.credentialIssuer)
                    put("attested_keys", buildJsonArray { add(proofJwk) })
                },
                unitId = current.unitId,
            )
        }
        val jwt = response.ka ?: error("Wallet provider did not return a key attestation")
        learnedVerificationKey = verificationKeyFromJwt(jwt)
        jwt
    }

    private fun includesWia(): Boolean = composition == "wia" || composition == "wia_ka"

    private fun includesKa(): Boolean = composition == "ka" || composition == "wia_ka"

    private fun requireSupported(kind: String) {
        val supported = if (kind == "wia") includesWia() else includesKa()
        if (!supported) error("Wallet provider composition '$composition' does not include $kind")
    }

    private fun activateBody(
        clientId: String,
        instanceJwk: JsonObject?,
        attestedKeys: List<JsonObject>,
        mint: String,
    ) = buildJsonObject {
        instanceJwk?.let { put("instance_jwk", it) }
        if (attestedKeys.isNotEmpty()) put("attested_keys", JsonArray(attestedKeys))
        put("client_id", clientId)
        put("composition", composition)
        put("mint", mint)
        put("sign_tokens", true)
    }

    private suspend fun post(operation: Operation, body: JsonObject, unitId: String? = null): ProviderTokens {
        val path = if (operation == Operation.Activate) operation.segment else "units/${checkNotNull(unitId)}/${operation.segment}"
        val token = try {
            bearerToken()?.trim()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw WalletProviderAuthenticationException("Could not read the Wallet Provider session.")
        }
        val response = try {
            httpClient.post(endpoint(path)) {
                expectSuccess = false
                contentType(ContentType.Application.Json)
                setBody(body.toString())
                token?.takeIf(String::isNotEmpty)?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                hostHeader.trim().takeIf(String::isNotEmpty)?.let { header(HttpHeaders.Host, it) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error("Could not contact wallet provider")
        }
        if (operation != Operation.Activate && response.status == HttpStatusCode.Conflict) {
            throw WalletUnitRevokedException()
        }
        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            throw WalletProviderAuthenticationException("The Wallet Provider rejected authentication.")
        }
        if (!response.status.isSuccess()) {
            error("Wallet provider returned HTTP ${response.status.value}")
        }
        val tokens = try {
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            ProviderTokens(
                unitId = json["unit_id"]?.jsonPrimitive?.content ?: binding?.unitId ?: error("Missing unit_id"),
                wia = json["wia"]?.jsonPrimitive?.contentOrNull,
                ka = json["ka"]?.jsonPrimitive?.contentOrNull,
                attestedKeys = binding?.attestedKeys.orEmpty(),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error("Invalid wallet provider response")
        }
        rememberVerificationKey(tokens.wia)
        rememberVerificationKey(tokens.ka)
        return tokens
    }

    private suspend fun rememberVerificationKey(jwt: String?) {
        if (jwt.isNullOrBlank() || learnedVerificationKey != null) return
        try {
            learnedVerificationKey = verificationKeyFromJwt(jwt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            log.debug { "Could not read a verification key from the wallet provider attestation" }
        }
    }

    private fun endpoint(path: String): String =
        "${baseUrl.trimEnd('/')}/v2/${servicePath.trim('/')}/wallet-provider-api/$path"

    private fun publicJwk(encoded: EncodedKey.Jwk): JsonObject {
        require(!encoded.privateMaterial) { "Wallet provider JWK must not contain private material" }
        return Jwk.parse(encoded).also { require(!Jwk.containsPrivateMaterial(it)) { "Wallet provider JWK must not contain private material" } }
    }

    private suspend fun distinctKeys(keys: List<JsonObject>): List<JsonObject> {
        val seen = mutableSetOf<String>()
        return keys.filter { key ->
            val encoded = EncodedKey.Jwk(BinaryData(Json.encodeToString(key).encodeToByteArray()), false)
            seen.add(Jwk.sha256Thumbprint(encoded))
        }
    }

    private enum class Operation(val segment: String) {
        Activate("units"), Mint("wua"), Refresh("refresh"),
    }

    private data class Binding(
        val unitId: String,
        val clientId: String,
        val instanceThumbprint: String,
        val attestedKeys: List<JsonObject>,
    )

    private data class ProviderTokens(
        val unitId: String,
        val wia: String?,
        val ka: String?,
        val attestedKeys: List<JsonObject>,
    )

    private companion object {
        const val MAX_ATTESTED_KEYS = 20
    }
}

/** Passes the unverified first `x5c` certificate from the JWT header to [restore] as PEM. This helper
 * authenticates neither the chain nor the token. Check the provider against independent trust material
 * before relying on the returned key. Missing or malformed certificate data can throw. */
suspend fun walletProviderVerificationKey(jwt: String, restore: suspend (pem: String) -> Key): Key {
    val x5c = CompactJws.decodeUnverified(jwt).protectedHeader["x5c"] as? JsonArray
        ?: error("Wallet provider attestation has no x5c certificate")
    val encoded = x5c.firstOrNull() as? JsonPrimitive
        ?: error("Wallet provider attestation x5c is empty")
    val body = encoded.content.chunked(64).joinToString("\n")
    return restore("-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n")
}
