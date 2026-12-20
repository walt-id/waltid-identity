package id.walt.credentials.signatures

import id.walt.credentials.keyresolver.JwtKeyResolver
import id.walt.did.dids.document.models.verification.relationship.VerificationRelationshipType
import id.walt.credentials.keyresolver.Crypto2JwtKeyResolver
import id.walt.credentials.keyresolver.ResolvedJwtVerificationKey
import id.walt.crypto.keys.Key
import kotlinx.serialization.json.JsonObject

/** Header and candidate key lookup shared by compact JWT and SD-JWT credential signatures. */
interface JwtBasedSignature {
    /** Decoded protected header, when available. Treat its algorithm, identifiers and keys as unverified input. */
    val jwtHeader: JsonObject?

    /**
     * Resolves the signing key from the credential data or JWT header.
     */
    @Deprecated("Use getCrypto2JwtBasedIssuer(credentialData, resolver)")
    suspend fun getJwtBasedIssuer(credentialData: JsonObject): Key? =
        JwtKeyResolver.resolveFromJwt(jwtHeader, credentialData)

    /**
     * Resolve a candidate key from [credentialData] and [jwtHeader]. By default DID lookup requires
     * an assertion method. Resolution may contact remote services and can return null or throw.
     * Check the selected source and issuer authority independently, then verify the signed bytes.
     */
    suspend fun getCrypto2JwtBasedIssuer(
        credentialData: JsonObject,
        resolver: Crypto2JwtKeyResolver = Crypto2JwtKeyResolver(
            didVerificationRelationship = VerificationRelationshipType.AssertionMethod,
        ),
    ): ResolvedJwtVerificationKey? = resolver.resolveFromJwt(jwtHeader, credentialData)
}
