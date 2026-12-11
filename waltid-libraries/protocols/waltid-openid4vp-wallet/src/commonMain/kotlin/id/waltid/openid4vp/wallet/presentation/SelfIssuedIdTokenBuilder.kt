@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet.presentation

import id.walt.crypto.keys.Key
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.supportsJwsAlgorithm
import id.walt.crypto2.keys.toPublicJwk
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.did.dids.DidService
import id.waltid.openid4vp.wallet.WalletCrypto2KeyAdapter
import id.waltid.openid4vp.wallet.WalletPresentationIntegrationApi
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Builds a Self-Issued ID Token per SIOPv2 §6 and OID4VP 1.0 §"Combining this specification
 * with SIOPv2", for use with `response_type=vp_token id_token`.
 *
 * The ID Token is signed with the holder's key. The `sub` and `iss` are both set to the
 * JWK Thumbprint Subject Syntax Type URI (`urn:ietf:params:oauth:jwk-thumbprint:sha-256:<thumbprint>`)
 * when a DID is not available, or to the holder DID when one is provided.
 *
 * References:
 * - SIOPv2 §6 "Self-Issued ID Token"
 * - SIOPv2 §4.1 "Subject Syntax Types"
 * - OID4VP 1.0 §"Combining this specification with SIOPv2"
 */
object SelfIssuedIdTokenBuilder {

    private val log = KotlinLogging.logger { }

    /** Returns the negotiated DID, or null for a JWK thumbprint. */
    @WalletPresentationIntegrationApi
    fun subjectDid(request: AuthorizationRequest, did: String?, preferThumbprint: Boolean = false): String? {
        val metadata = requireNotNull(request.clientMetadata) { "Verifier metadata is required for a Self-Issued ID Token" }
        val types = requireNotNull(metadata.subjectSyntaxTypesSupported) {
            "Verifier metadata must contain subject_syntax_types_supported for a Self-Issued ID Token"
        }
        require(types.isNotEmpty()) { "Verifier subject_syntax_types_supported must not be empty" }
        val thumbprint = JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE in types
        if (preferThumbprint && thumbprint) return null
        if (did != null && did.startsWith("did:")) {
            val method = did.split(':', limit = 3).take(2).joinToString(":")
            if ("did" in types || method in types) return did
        }
        require(thumbprint) { "Verifier and holder have no compatible subject syntax type" }
        return null
    }

    @Deprecated("Use the Crypto2Key overload")
    suspend fun build(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
    ): String = buildWithKey(authorizationRequest, holderKey, holderDid, null)

    suspend fun build(
        authorizationRequest: AuthorizationRequest,
        holderKey: Crypto2Key,
        holderDid: String?,
        holderBindingAudience: String? = null,
    ): String = buildWithKey(authorizationRequest, null, holderDid, holderKey, holderBindingAudience)

    /**
     * Creates a signed Self-Issued ID Token for the given authorization request.
     *
     * @param authorizationRequest the original authorization request
     * @param holderKey the wallet's holder key (used for signing and as subject)
     * @param holderDid optional DID; when non-null, used as `sub`/`iss` instead of JWK thumbprint
     * @return the compact-serialized signed ID Token (JWS)
     */
    @Deprecated("Use the Crypto2Key overload")
    suspend fun build(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
        holderBindingAudience: String? = null,
    ): String = buildWithKey(authorizationRequest, holderKey, holderDid, holderCrypto2Key, holderBindingAudience)

    @OptIn(WalletPresentationIntegrationApi::class)
    private suspend fun buildWithKey(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key?,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
        holderBindingAudience: String? = null,
    ): String {
        val crypto2Key = holderCrypto2Key ?: holderKey?.let { WalletCrypto2KeyAdapter.signingKey(it) }
        require(crypto2Key != null || holderKey != null) { "A holder signing key is required" }
        val publicJwk = crypto2Key?.let { key ->
            requireNotNull(key.capabilities.publicKeyExporter) { "Holder key does not export public material" }
                .exportPublicKey()
                .toPublicJwk(key.spec)
        }
        val publicKey = if (crypto2Key == null) requireNotNull(holderKey).getPublicKey() else null

        val did = subjectDid(authorizationRequest, holderDid)
        val sub = did ?: "${JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE}:sha-256:${
            publicJwk?.let { Jwk.sha256Thumbprint(it) } ?: requireNotNull(publicKey).getThumbprint()
        }"
        val subJwk = if (did == null) {
            publicJwk?.let(Jwk::parse) ?: requireNotNull(publicKey).exportJWKObject()
        } else null

        val now = Clock.System.now()
        val exp = now + 5.minutes
        val signingAlgorithm = JwsAlgorithm.parse(
            authorizationRequest.clientMetadata?.idTokenSignedResponseAlg ?: ClientMetadata.DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG
        )
        if (crypto2Key != null) {
            require(crypto2Key.spec.supportsJwsAlgorithm(signingAlgorithm) &&
                crypto2Key.capabilities.supportsSignatureAlgorithm(signingAlgorithm.toSignatureAlgorithm())) {
                "Verifier requires ID token algorithm ${signingAlgorithm.identifier}, but holder key uses ${crypto2Key.spec}"
            }
        } else {
            val legacyKey = requireNotNull(holderKey)
            require(signingAlgorithm.identifier == legacyKey.keyType.jwsAlg) {
                "Verifier requires ID token algorithm ${signingAlgorithm.identifier}, but holder key uses ${legacyKey.keyType.jwsAlg}"
            }
        }

        val headers = buildJsonObject {
            put("typ", "JWT")
            put("alg", signingAlgorithm.identifier)
            if (did != null) {
                // Include kid for DID-based subject so verifier can find the correct key
                val keyId = crypto2Key?.id?.value ?: requireNotNull(holderKey).getKeyId()
                put("kid", DidService.resolveAuthenticationMethodId(did, keyId))
            }
        }

        val payload = buildJsonObject {
            // iss = sub per SIOPv2 §6: "this claim MUST be set to the value of the sub claim"
            put("iss", sub)
            put("sub", sub)
            put("aud", JsonPrimitive(holderBindingAudience ?: authorizationRequest.clientId))
            put("nonce", JsonPrimitive(authorizationRequest.nonce))
            put("iat", JsonPrimitive(now.epochSeconds))
            put("exp", JsonPrimitive(exp.epochSeconds))

            // sub_jwk: REQUIRED when Subject Syntax Type is JWK Thumbprint (SIOPv2 §6)
            if (subJwk != null) {
                put("sub_jwk", subJwk)
            }
        }

        log.trace { "Building Self-Issued ID Token: sub=$sub, aud=${holderBindingAudience ?: authorizationRequest.clientId}" }

        return if (crypto2Key != null) {
            CompactJws.sign(
                payload = Json.encodeToString(payload).encodeToByteArray(),
                key = crypto2Key,
                algorithm = signingAlgorithm,
                protectedHeader = headers,
            )
        } else requireNotNull(holderKey).signJws(payload.toString().encodeToByteArray(), headers)
    }

    private const val JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE = "urn:ietf:params:oauth:jwk-thumbprint"

}
