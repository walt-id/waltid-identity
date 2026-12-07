package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.keyresolver.Crypto2JwtKeyResolver
import id.walt.credentials.keyresolver.JwtKeyResolutionSource
import id.walt.credentials.keyresolver.ResolvedJwtVerificationKey
import id.walt.credentials.keyresolver.resolvers.X5CKeyResolver
import id.walt.credentials.signatures.CoseCredentialSignature
import id.walt.credentials.signatures.JwtBasedSignature
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.w3c.schemes.JwsSignatureScheme
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The key that signed a credential and the `x5c` certificate chain it was taken from (base64 DER,
 * leaf first). [x5c] is empty when the key came from a DID or issuer metadata, even if the credential
 * also carries a chain.
 *
 * [CredentialSignaturePolicy] and [X509TrustPolicy] both resolve the key through [resolveIssuerKey],
 * so trust is always decided for the key that verified the signature.
 *
 * A credential that carries an `x5c` chain is rejected unless the chain's leaf certificate holds that
 * key, also when the key was resolved from a DID or issuer metadata: RFC 7515 §4.1.6 requires the
 * first `x5c` certificate to contain the signing key, and a relying party reading the chain must not
 * be shown one that belongs to a different signer.
 */
internal class CredentialIssuerKey(val key: Key, val x5c: List<String>)

internal suspend fun DigitalCredential.resolveIssuerKey(): CredentialIssuerKey {
    val signature = signature
    return when {
        this is MdocsCredential -> {
            val issuerAuth = document.issuerSigned.getParsedIssuerAuthCrypto2()
            CredentialIssuerKey(issuerAuth.signerKey, issuerAuth.x5c)
        }

        signature is JwtBasedSignature -> {
            val signed = requireNotNull(signed) { "Cannot resolve signer key for unsigned credential" }
            val resolved = JwsSignatureScheme().getIssuerCrypto2KeyInfo(signed).resolved
            val x5c = CompactJws.decodeUnverified(signed.substringBefore('~')).protectedHeader["x5c"]
            resolved.toIssuerKey(x5c)
        }

        // W3C VC secured with COSE_Sign1: same resolution as AbstractW3C.getSignerCrypto2Key()
        signature is CoseCredentialSignature -> {
            val x5c = signature.x5cList?.x5c
                ?: throw IllegalArgumentException("Failed to resolve the credential signer key: no x5c in COSE header")
            val x5cJson = JsonArray(x5c.map { JsonPrimitive(it.base64Der) })
            Crypto2JwtKeyResolver().resolveFromJwt(
                jwtHeader = buildJsonObject { put("x5c", x5cJson) },
                jwtPayload = credentialData,
            )?.toIssuerKey(x5cJson) ?: throw IllegalArgumentException("Failed to resolve the credential signer key")
        }

        else -> throw UnsupportedOperationException(
            "Signer-key resolution is not supported for ${this::class.simpleName} with " +
                    (signature?.let { it::class.simpleName } ?: "no signature")
        )
    }
}

/** [x5c] is the chain the credential carries, or `null` when it carries none. */
private suspend fun ResolvedJwtVerificationKey.toIssuerKey(x5c: JsonElement?): CredentialIssuerKey {
    if (source == JwtKeyResolutionSource.X5C) return CredentialIssuerKey(key, certificateChain)
    if (x5c != null) {
        require(x5c is JsonArray) { "The x5c header must be an array of certificates" }
        require(x5cLeafHoldsKey(x5c, key)) {
            "The x5c leaf certificate does not hold the key that signed the credential (resolved from ${source.name})"
        }
    }
    return CredentialIssuerKey(key, emptyList())
}

/** Whether the leaf (first) certificate of [x5c] holds [key]. Throws if the leaf cannot be parsed. */
internal suspend fun x5cLeafHoldsKey(x5c: JsonArray, key: Key): Boolean {
    val leafKey = X5CKeyResolver.restoreKeyFromX5c(x5c, issuerKeyRuntime)
    return Jwk.sha256Thumbprint(leafKey.publicJwk()) == Jwk.sha256Thumbprint(key.publicJwk())
}

private suspend fun Key.publicJwk() =
    (capabilities.publicKeyExporter ?: throw IllegalArgumentException("Key ${id.value} does not support public key export"))
        .exportPublicKey().toPublicJwk(spec)

private val issuerKeyRuntime: CryptoRuntime by lazy { CryptoRuntime(defaultSoftwareKeyProviders()) }
