package id.waltid.openid4vp.wallet.presentation

import id.waltid.openid4vp.wallet.WalletPresentationIntegrationApi
import id.walt.crypto.keys.Key
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.crypto2.jose.supportsJwsAlgorithm
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.JWK_ALGORITHM_METADATA_KEY
import id.walt.crypto2.keys.StorableKey
import id.walt.crypto2.serialization.BinaryData
import id.walt.did.dids.DidService
import id.walt.did.dids.DidUtils.methodFromDid
import id.walt.did.dids.document.models.verification.relationship.VerificationRelationshipType
import id.walt.did.dids.resolver.DidDocumentCrypto2KeyResolver
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.waltid.openid4vp.wallet.WalletCrypto2KeyAdapter
import id.waltid.openid4vp.wallet.requireNoDirectPostRedirect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import id.walt.crypto2.keys.Key as Crypto2Key

/** Builds Self-Issued ID Tokens for OpenID4VP 1.0 Appendix C and SIOPv2 draft 13 §11. */
object SelfIssuedIdTokenBuilder {
    private const val JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE = "urn:ietf:params:oauth:jwk-thumbprint"

    /**
     * Resolves the identity to show before consent, without signing. Returns null for a request
     * without an ID token. Supply the verifier metadata established for this request.
     *
     * If the verifier accepts [holderDid], resolve its authentication method and require a match
     * with [holderKey]. Resolution can involve network access for some DID methods. If no accepted
     * DID is available, the verifier must support the JWK thumbprint syntax.
     */
    suspend fun resolveSubject(
        authorizationRequest: AuthorizationRequest,
        holderKey: Crypto2Key,
        holderDid: String?,
    ): SelfIssuedIdTokenSubject? =
        if (authorizationRequest.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
            prepare(authorizationRequest, null, holderDid, holderKey).subject
        } else null

    /** Resolves the same disclosure for a legacy signing key, without signing. */
    suspend fun resolveSubject(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
    ): SelfIssuedIdTokenSubject? =
        if (authorizationRequest.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
            prepare(authorizationRequest, holderKey, holderDid, null).subject
        } else null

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

    /**
     * Resolves and signs the identity. An installed [PresentationReviewGuard] can reject a change
     * since review before signing. The audience defaults to the verifier client ID. Digital
     * Credentials API callers supply the origin binding in [holderBindingAudience].
     */
    suspend fun build(
        authorizationRequest: AuthorizationRequest,
        holderKey: Crypto2Key,
        holderDid: String?,
        holderBindingAudience: String? = null,
    ): String = buildWithKey(authorizationRequest, null, holderDid, holderKey, holderBindingAudience)

    @Deprecated("Use the Crypto2Key overload")
    suspend fun build(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
        holderBindingAudience: String? = null,
    ): String = buildWithKey(authorizationRequest, holderKey, holderDid, holderCrypto2Key, holderBindingAudience)

    private class SigningDetails(
        val subject: SelfIssuedIdTokenSubject,
        val algorithm: JwsAlgorithm,
        val crypto2Key: Crypto2Key?,
    )

    private suspend fun prepare(
        request: AuthorizationRequest,
        legacyKey: Key?,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
    ): SigningDetails {
        request.requireNoDirectPostRedirect()
        val metadata = requireNotNull(request.clientMetadata) {
            "Verifier metadata is required for a Self-Issued ID Token"
        }
        val types = requireNotNull(metadata.subjectSyntaxTypesSupported) {
            "Verifier metadata must contain subject_syntax_types_supported for a Self-Issued ID Token"
        }
        require(types.isNotEmpty()) { "Verifier subject_syntax_types_supported must not be empty" }
        val did = holderDid?.takeIf {
            it.startsWith("did:") && ("did" in types || "did:${methodFromDid(it)}" in types)
        }
        require(did != null || JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE in types) {
            "Verifier and holder have no compatible subject syntax type"
        }
        val algorithm = JwsAlgorithm.parse(
            metadata.idTokenSignedResponseAlg ?: ClientMetadata.DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG
        )
        val key = holderCrypto2Key ?: legacyKey?.let { WalletCrypto2KeyAdapter.signingKey(it) }
        val publicJwk = if (key != null) {
            val declared = (key as? StorableKey)?.storedKey?.metadata?.get(JWK_ALGORITHM_METADATA_KEY)
            require(
                (declared == null || declared == algorithm.identifier) && key.capabilities.signer != null &&
                    key.spec.supportsJwsAlgorithm(algorithm) &&
                    key.capabilities.supportsSignatureAlgorithm(algorithm.toSignatureAlgorithm())
            ) {
                "Holder key cannot sign ID tokens with ${algorithm.identifier}"
            }
            key.exportPublicJwk()
        } else {
            requireNotNull(legacyKey)
            require(legacyKey.hasPrivateKey) { "A holder signing key is required" }
            require(algorithm.identifier == legacyKey.keyType.jwsAlg) {
                "Verifier requires ID token algorithm ${algorithm.identifier}, but holder key uses ${legacyKey.keyType.jwsAlg}"
            }
            val exported = legacyKey.getPublicKey().exportJWKObject()
            EncodedKey.Jwk(BinaryData(exported.toString().encodeToByteArray()), privateMaterial = false)
        }
        val jwk = Jwk.parse(publicJwk)
        require(!Jwk.containsPrivateMaterial(jwk)) { "Holder public key contains private material" }
        val thumbprint = Jwk.sha256Thumbprint(publicJwk)
        val subject = if (did != null) {
            val keyId = key?.id?.value ?: requireNotNull(legacyKey).getKeyId()
            SelfIssuedIdTokenSubject.Did(did, authenticationMethod(did, thumbprint, keyId))
        } else {
            SelfIssuedIdTokenSubject.JwkThumbprint("$JWK_THUMBPRINT_SUBJECT_SYNTAX_TYPE:sha-256:$thumbprint", jwk.toString())
        }
        return SigningDetails(subject, algorithm, key)
    }

    private val didResolver by lazy {
        DidDocumentCrypto2KeyResolver(resolveDocument = { did ->
            DidService.resolve(did).onSuccess { document ->
                require(document["id"] == JsonPrimitive(did)) { "DID document does not identify the holder" }
            }
        })
    }

    private suspend fun authenticationMethod(did: String, thumbprint: String, keyId: String): String {
        val methods = didResolver.resolveToKeys(did, keyId = null, relationship = VerificationRelationshipType.Authentication)
        val matching = methods.filter { Jwk.sha256Thumbprint(it.exportPublicJwk()) == thumbprint }
        // A local ID can distinguish aliases only after their public keys match.
        val method = matching.singleOrNull() ?: matching.singleOrNull {
            it.id.value == keyId || it.id.value == "$did#$keyId"
        }
        require(method != null && methods.count { it.id == method.id } == 1) {
            "Holder DID must identify one authentication method for the signing key"
        }
        return method.id.value
    }

    private suspend fun buildWithKey(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key?,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
        holderBindingAudience: String? = null,
    ): String {
        val context = currentCoroutineContext()
        val review = context[PresentationReviewGuard]
        val details = try {
            prepare(authorizationRequest, holderKey, holderDid, holderCrypto2Key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            context.ensureActive()
            review?.checkSubject(null)
            throw failure
        }
        context.ensureActive()
        val subject = details.subject
        review?.checkSubject(subject)
        val now = Clock.System.now()
        val headers = buildJsonObject {
            put("typ", "JWT")
            put("alg", details.algorithm.identifier)
            if (subject is SelfIssuedIdTokenSubject.Did) put("kid", subject.keyId)
        }
        val payload = buildJsonObject {
            put("iss", subject.subject)
            put("sub", subject.subject)
            put("aud", JsonPrimitive(holderBindingAudience ?: authorizationRequest.clientId))
            put("nonce", JsonPrimitive(authorizationRequest.nonce))
            put("iat", now.epochSeconds)
            put("exp", (now + 5.minutes).epochSeconds)
            if (subject is SelfIssuedIdTokenSubject.JwkThumbprint) {
                put("sub_jwk", Json.parseToJsonElement(subject.publicKeyJwk))
            }
        }.toString().encodeToByteArray()
        return if (details.crypto2Key != null) {
            CompactJws.sign(payload, details.crypto2Key, details.algorithm, headers)
        } else requireNotNull(holderKey).signJws(payload, headers)
    }
}
