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
     */
    @ConsistentCopyVisibility
    data class Did internal constructor(
        /** Holder DID sent as both issuer and subject. */
        override val subject: String,
        /** DID authentication method sent in the protected `kid` header. */
        val keyId: String,
    ) : SelfIssuedIdTokenSubject()

    /**
     * The verifier receives a key-derived identifier and the public key itself.
     */
    @ConsistentCopyVisibility
    data class JwkThumbprint internal constructor(
        /** SHA-256 JWK thumbprint URI sent as both issuer and subject. */
        override val subject: String,
        /** Public JWK object encoded as JSON and sent in the `sub_jwk` claim. */
        val publicKeyJwk: String,
    ) : SelfIssuedIdTokenSubject()

    /** Omits identifying values from diagnostics. */
    final override fun toString(): String = "SelfIssuedIdTokenSubject(<redacted>)"
}
