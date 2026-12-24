package id.walt.commons.auth

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyOperation
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.SignedJWT
import kotlinx.serialization.Serializable
import java.text.ParseException
import java.util.Date

/** Operator-provided OpenID Provider identity and public signing keys. No token-supplied key sources. */
@Serializable
data class ExternalIdTokenTrust(val issuer: String, val jwks: String)

/** Verifies the OpenID Connect code flow ID token received from the configured token endpoint. */
class ExternalIdTokenValidator private constructor(
    private val issuer: String,
    private val clientId: String,
    private val keys: List<RSAKey>,
) {
    class Identity internal constructor(val subject: String)

    fun validate(token: String?, expectedNonce: String? = null): Identity? {
        if (token.isNullOrBlank()) return null
        return try {
            val jwt = SignedJWT.parse(token)
            val header = jwt.header
            if (header.algorithm != JWSAlgorithm.RS256 || !header.criticalParams.isNullOrEmpty()) return null
            val key = keys.singleOrNull { header.keyID == null || it.keyID == header.keyID } ?: return null
            if (!jwt.verify(RSASSAVerifier(key))) return null

            val claims = jwt.jwtClaimsSet
            val now = Date()
            if (claims.issuer != issuer || claims.audience != listOf(clientId)) return null
            if ("azp" in claims.claims && claims.getStringClaim("azp") != clientId) return null
            if (claims.expirationTime?.after(now) != true || claims.issueTime?.after(now) != false ||
                claims.notBeforeTime?.after(now) == true) return null
            if (expectedNonce != null && (expectedNonce.isBlank() || claims.getStringClaim("nonce") != expectedNonce)) return null
            val subject = claims.subject?.takeIf(String::isNotBlank) ?: return null
            Identity(subject)
        } catch (_: ParseException) {
            null
        } catch (_: JOSEException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        /** Only unambiguous public RS256 verification keys are usable, including during key rotation. */
        fun create(trust: ExternalIdTokenTrust?, clientId: String): ExternalIdTokenValidator? {
            if (trust == null || trust.issuer.isBlank() || clientId.isBlank()) return null
            val keys = try {
                JWKSet.parse(trust.jwks).keys.filterIsInstance<RSAKey>().filter { key ->
                    !key.isPrivate && key.size() >= 2048 &&
                        (key.algorithm == null || key.algorithm == JWSAlgorithm.RS256) &&
                        (key.keyUse == null || key.keyUse == KeyUse.SIGNATURE) &&
                        (key.keyOperations == null || KeyOperation.VERIFY in key.keyOperations)
                }
            } catch (_: ParseException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (keys.isEmpty()) return null
            return ExternalIdTokenValidator(trust.issuer, clientId, keys)
        }
    }
}
