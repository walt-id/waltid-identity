package id.waltid.openid4vp.wallet.presentation

/**
 * Additional identity disclosed alongside the credentials in a Self-Issued ID Token.
 * The verifier can use this identifier to recognize the holder across presentations.
 */
sealed class SelfIssuedIdTokenSubject {
    /** Exact identifier sent as both the issuer (`iss`) and the subject (`sub`). */
    abstract val subject: String

    /**
     * The verifier receives the holder DID and a reference to its signing key.
     * Some DIDs, including `did:jwk`, encode the public key themselves.
     *
     * @property subject Holder DID.
     * @property keyId DID authentication method sent in the protected `kid` header.
     */
    @ConsistentCopyVisibility
    data class Did internal constructor(override val subject: String, val keyId: String) : SelfIssuedIdTokenSubject()

    /**
     * The verifier receives a key-derived identifier and the public key itself.
     *
     * @property subject SHA-256 JWK thumbprint URI.
     * @property publicKeyJwk JSON object sent in the `sub_jwk` claim.
     */
    @ConsistentCopyVisibility
    data class JwkThumbprint internal constructor(
        override val subject: String,
        val publicKeyJwk: String,
    ) : SelfIssuedIdTokenSubject()

    /** Omits identifying values from diagnostics. */
    final override fun toString(): String = "SelfIssuedIdTokenSubject(<redacted>)"
}
