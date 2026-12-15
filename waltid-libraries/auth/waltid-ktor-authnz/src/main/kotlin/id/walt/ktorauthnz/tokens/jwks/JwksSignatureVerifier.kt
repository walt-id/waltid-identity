package id.walt.ktorauthnz.tokens.jwks

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.VerifiedJws
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toStoredSoftwareKey
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.ktorauthnz.utils.MetadataCache
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import id.walt.crypto2.keys.Key as Crypto2Key

/** The JWK Set at [jwksUrl] could not be fetched, so no token signed with one of its keys can be checked now. */
class JwksUnavailableException(val jwksUrl: String, cause: Throwable) :
    IllegalStateException("JWKS at $jwksUrl is unavailable: ${cause.message}", cause)

/**
 * Verifies JWS signed by a key of a remote JWK Set, such as the ID tokens or access tokens of an identity provider.
 *
 * The token must name its key (`kid`), and the set must hold exactly one public key with that id. Key sets are cached
 * per URL in [cache]; a key id the cached set lacks is fetched again, but at most once per
 * [MetadataCache.minRefreshInterval], so tokens naming unknown keys cannot make every call reach the provider.
 *
 * A token that is malformed, uses another algorithm, names an unknown key or has a wrong signature fails with
 * [IllegalArgumentException]; a key set that cannot be fetched fails with [JwksUnavailableException].
 */
class JwksSignatureVerifier(
    val cache: MetadataCache<String, List<JsonObject>> = MetadataCache("JWKS"),
    private val http: HttpClient = defaultHttpClient,
) {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    /** [token] verified with the key of [jwksUrl] that its `kid` names, if it is signed with one of [allowedAlgorithms]. */
    suspend fun verify(token: String, jwksUrl: String, allowedAlgorithms: Set<JwsAlgorithm>): VerifiedJws {
        val decoded = CompactJws.decodeUnverified(token)
        val algorithm = decoded.algorithm
        require(algorithm in allowedAlgorithms) { "JWS algorithm ${algorithm.identifier} is not allowed" }
        val kid = decoded.protectedHeader["kid"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("JWS header is missing 'kid' (Key ID).")
        return verifyWithRefresh(token, algorithm) { forceRefresh -> resolveKey(jwksUrl, kid, forceRefresh) }
    }

    /** The key of [jwksUrl] with id [kid], fetched again first if [forceRefresh] or if the cached set lacks it. */
    suspend fun resolveKey(jwksUrl: String, kid: String, forceRefresh: Boolean = false): Crypto2Key {
        suspend fun fetch(): List<JsonObject> {
            val document = try {
                val response = http.get(jwksUrl)
                check(response.status.isSuccess()) { "JWKS at $jwksUrl answered ${response.status}" }
                response.body<JsonObject>()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                throw JwksUnavailableException(jwksUrl, cause)
            }
            return document["keys"]?.jsonArray?.map { it.jsonObject }
                ?: throw IllegalArgumentException("OIDC JWKS response is missing keys")
        }

        fun List<JsonObject>.hasKid() = any { it["kid"]?.jsonPrimitive?.contentOrNull == kid }

        var keys = cache.get(jwksUrl, ::fetch)
        // The provider may have rotated its keys: look again, but not more than once a minute.
        if (forceRefresh || !keys.hasKid()) keys = cache.refresh(jwksUrl, ::fetch)
        val matches = keys.filter { it["kid"]?.jsonPrimitive?.contentOrNull == kid }
        require(matches.size == 1) { "OIDC JWKS must contain exactly one key for kid: $kid" }
        val jwk = matches.single()
        require(!Jwk.containsPrivateMaterial(jwk)) { "OIDC JWKS verification key must be public" }
        val encoded = EncodedKey.Jwk(
            data = BinaryData(Json.encodeToString(jwk).encodeToByteArray()),
            privateMaterial = false,
        )
        return runtime.restore(encoded.toStoredSoftwareKey(KeyId(kid), setOf(KeyUsage.VERIFY)))
    }

    companion object {
        private val defaultHttpClient = HttpClient {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        /**
         * [token] verified with the cached key, and if that fails, once more with the key fetched again: the provider
         * may have replaced the key behind the same `kid`.
         */
        internal suspend fun verifyWithRefresh(
            token: String,
            algorithm: JwsAlgorithm,
            resolveKey: suspend (forceRefresh: Boolean) -> Crypto2Key,
        ): VerifiedJws = try {
            CompactJws.verify(token, resolveKey(false), setOf(algorithm))
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: IllegalArgumentException) {
            CompactJws.verify(token, resolveKey(true), setOf(algorithm))
        }
    }
}
