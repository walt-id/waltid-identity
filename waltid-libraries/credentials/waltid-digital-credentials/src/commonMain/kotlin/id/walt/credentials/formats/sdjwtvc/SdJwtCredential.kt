package id.walt.credentials.formats

import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.presentations.DcSdJwtPresentationValidationError
import id.walt.credentials.presentations.PresentationValidationExceptionFunctions.presentationRequireSuccess
import id.walt.credentials.presentations.PresentationValidationExceptionFunctions.presentationThrowError
import id.walt.credentials.signatures.*
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.w3c.schemes.JwsSignatureScheme
import id.walt.did.dids.DidService
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A credential with a `vct` type and optional [SD-JWT disclosures](https://www.rfc-editor.org/rfc/rfc9901.html#section-4.2).
 * Protect both the original wire representation and the expanded claims.
 *
 * @constructor Keep the signed token, parsed claims and disclosures from the same credential together.
 * Supplied disclosures require the original payload and digest map.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("vc-sd_jwt")
data class SdJwtCredential(
    /** Model label supplied at construction. Inspect the payload itself when presence of `@context` affects policy. */
    val dmtype: CredentialDetectorTypes.SDJWTVCSubType,

    /** Disclosure digest sets grouped by claim path, when available. Some digests can be decoys. */
    override val disclosables: Map<String, Set<String>>? = null,
    /** Available private disclosures. Select only those approved for a specific request. */
    override val disclosures: List<SdJwtSelectiveDisclosure>? = null,
    /** Original combined SD-JWT when retained. Sharing it can reveal every supplied disclosure. */
    override val signedWithDisclosures: String? = null,

    /** Parsed claim view, which can include values from supplied disclosures. */
    override val credentialData: JsonObject,
    /** Original payload before disclosure expansion, when retained. */
    override val originalCredentialData: JsonObject? = null,

    /** Claimed issuer identifier, if available. Authenticate the signer before relying on it. */
    @EncodeDefault
    override var issuer: String? = null,
    /** Claimed subject identifier, if available. It can differ from the presenter. */
    @EncodeDefault
    override var subject: String? = null,

    /** Parsed signature information, if present. Its presence alone gives no verification result. */
    override val signature: CredentialSignature?,
    /** Compact issuer JWT without disclosures, when available. */
    override val signed: String?,
) : DigitalCredential(), SelectivelyDisclosableVerifiableCredential {
    /** OpenID format `dc+sd-jwt` for the SD-JWT VC family. */
    override val format: String = "dc+sd-jwt"

    /** Resolves a candidate signer through the older key API. Unsigned credentials return null. */
    @Deprecated("Use getSignerCrypto2Key()")
    override suspend fun getSignerKey(): Key? =
        when (signature) {
            null -> null
            is JwtBasedSignature -> signature.getJwtBasedIssuer(credentialData)
            else -> throw NotImplementedError("Not yet implemented: Retrieve issuer key from SdJwtCredential with ${signature::class.simpleName} signature")
        }

    /** Resolves a candidate JWT issuer key. Missing signatures return null. Lookup can contact remote services and throw. */
    override suspend fun getSignerCrypto2Key(): Crypto2Key? = when (signature) {
        null -> null
        is JwtBasedSignature -> JwsSignatureScheme().getIssuerCrypto2KeyInfo(
            requireNotNull(signed) { "Cannot resolve signer key for unsigned credential" }
        ).resolved.key
        else -> throw UnsupportedOperationException("Crypto2 signer-key resolution is not implemented for ${signature::class.simpleName}")
    }

    /** Reads an embedded JWK or resolves a holder DID through the older key API. */
    override suspend fun getHolderKey(): Key? {
        val cnf = credentialData["cnf"]?.jsonObject
            ?: return null

        val key: Key = when {
            cnf.contains("jwk") -> {
                val cnfJwk = cnf["jwk"]!!.jsonObject
                val jwkKeyImportRes = JWKKey.importJWK(cnfJwk.toString())
                val jwkKey = presentationRequireSuccess(jwkKeyImportRes, DcSdJwtPresentationValidationError.CNF_JWK_CANNOT_PARSE_JWK)
                jwkKey
            }

            cnf.contains("kid") -> {
                val holderKidRes = runCatching { cnf["kid"]!!.jsonPrimitive.content }
                val holderKid = presentationRequireSuccess(holderKidRes, DcSdJwtPresentationValidationError.INVALID_CNF_KID)
                val resolvedKey = presentationRequireSuccess(
                    DidService.resolveToKey(holderKid),
                    DcSdJwtPresentationValidationError.CNF_KID_CANNOT_RESOLVE_DID
                )
                resolvedKey
            }

            else -> {
                presentationThrowError(DcSdJwtPresentationValidationError.MISSING_CNF_METHOD)
            }
        }

        return key
    }

    /** Resolves `cnf.jwk` or `cnf.kid`. Returns null without a supported binding. Invalid keys can throw. */
    override suspend fun getHolderCrypto2Key(): Crypto2Key? = credentialData.resolveHolderCrypto2Key()

    init {
        selfCheck()
    }

    /** Checks a JWT signature using the older key API. Use [verifyCrypto2] to restrict algorithms. */
    @Deprecated("Use verifyCrypto2(publicKey, allowedAlgorithms)")
    override suspend fun verify(publicKey: Key) =
        when (signature) {
            is JwtCredentialSignature, is SdJwtCredentialSignature -> {
                require(signed != null) { "Cannot verify unsigned credential" }
                publicKey.verifyJws(signed)
            }

            is CoseCredentialSignature -> throw UnsupportedOperationException("COSE signature verification for SD-JWT credentials is not yet implemented")
            is DataIntegrityProofCredentialSignature -> throw UnsupportedOperationException("Data Integrity Proof (LDP) signature verification for SD-JWT credentials is not yet implemented")
            null -> throw IllegalArgumentException("Credential contains no signature, cannot verify")
        }

    /**
     * Verify the issuer JWT with the supplied key and allowed JWS algorithms. Returns its payload on success.
     * Missing signed input or an empty JWS set throws for JWT signatures. Verify the disclosure digests and
     * any key-binding JWT separately before relying on expanded claims.
     */
    override suspend fun verifyCrypto2(
        publicKey: Crypto2Key,
        allowedAlgorithms: Crypto2VerificationAlgorithms,
    ): Result<JsonElement> = when (signature) {
        is JwtCredentialSignature, is SdJwtCredentialSignature -> {
            require(signed != null) { "Cannot verify unsigned credential" }
            require(allowedAlgorithms.jws.isNotEmpty()) { "SD-JWT verification requires an explicit JWS allowlist" }
            JwsSignatureScheme().verifyCrypto2(signed, publicKey, allowedAlgorithms.jws)
        }
        is CoseCredentialSignature -> Result.failure(
            UnsupportedOperationException("COSE verification is not supported for SD-JWT credentials")
        )
        is DataIntegrityProofCredentialSignature -> Result.failure(
            UnsupportedOperationException("Data Integrity Proof verification is not implemented")
        )
        null -> Result.failure(IllegalArgumentException("Credential contains no signature, cannot verify"))
    }
}
