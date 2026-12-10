package id.walt.openid4vci.tokens.jwt.refresh

import id.walt.openid4vci.repository.authorization.AuthorizationGrantRepository
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.openid4vci.tokens.jwt.Crypto2JwtSigningKey
import id.walt.openid4vci.tokens.jwt.Crypto2JwtSigningKeyResolver
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.openid4vci.tokens.jwt.JwtSigningKeyResolver
import id.walt.openid4vci.tokens.jwt.JwtTokenSigner
import id.walt.openid4vci.tokens.jwt.compactJwsSignature
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import org.kotlincrypto.random.CryptoRand

const val KEYCLOAK_REFRESH_TOKEN_TYPE = "Refresh"

class JwtRefreshTokenIssuer internal constructor(
    private val signer: JwtTokenSigner,
) : RefreshTokenIssuer {

    @Deprecated("Use the Crypto2Key constructor or crypto2 resolver factory")
    constructor(
        signingKeyResolver: JwtSigningKeyResolver,
    ) : this(
        signer = JwtTokenSigner(signingKeyResolver),
    )

    constructor(
        signingKey: Key,
        algorithm: JwsAlgorithm,
        keyId: String = signingKey.id.value,
    ) : this(
        signer = JwtTokenSigner(Crypto2JwtSigningKeyResolver {
            Crypto2JwtSigningKey(signingKey, algorithm, keyId)
        }),
    )

    override suspend fun issue(request: RefreshTokenGenerationRequest): String {
        require(request.issuer.isNotBlank()) { "issuer is required for refresh token generation" }
        require(request.subject.isNotBlank()) { "subject is required for refresh token generation" }

        val claims = buildMap<String, Any?> {
            put(JwtPayloadClaims.JWT_ID, generateTokenId())
            put(JwtPayloadClaims.ISSUER, request.issuer)
            put(JwtPayloadClaims.SUBJECT, request.subject)
            put(JwtPayloadClaims.AUDIENCE, request.issuer)
            put(JwtPayloadClaims.ISSUED_AT, request.issuedAt.epochSeconds)
            put(JwtPayloadClaims.EXPIRATION, request.expiresAt.epochSeconds)
            put(JwtPayloadClaims.TYPE, KEYCLOAK_REFRESH_TOKEN_TYPE)
            request.clientId?.takeIf { it.isNotBlank() }?.let {
                put(JwtPayloadClaims.AUTHORIZED_PARTY, it)
            }
            request.authorizationGrantId?.let { put(AuthorizationGrantRepository.ACCESS_TOKEN_CLAIM, it) }
            request.sessionId?.takeIf { it.isNotBlank() }?.let { put(JwtPayloadClaims.SESSION_ID, it) }
            request.scopes.takeIf { it.isNotEmpty() }?.let { put(JwtPayloadClaims.SCOPE, it.joinToString(" ")) }
        }

        return signer.sign(claims)
    }

    override fun signature(token: String): String =
        compactJwsSignature(token, "Refresh token")

    private fun generateTokenId(): String =
        CryptoRand.nextBytes(ByteArray(TOKEN_ID_BYTES)).encodeToBase64Url()

    companion object {
        private const val TOKEN_ID_BYTES = 32

        fun crypto2(resolver: Crypto2JwtSigningKeyResolver): JwtRefreshTokenIssuer =
            JwtRefreshTokenIssuer(JwtTokenSigner(resolver))
    }
}
