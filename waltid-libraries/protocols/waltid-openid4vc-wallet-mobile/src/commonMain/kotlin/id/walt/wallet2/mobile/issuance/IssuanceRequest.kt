package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.mobile.identity.SigningIdentityKeyPolicy

/**
 * Credential offer input for [IssuanceRequest]. Both forms may grant access. Keep their values private.
 *
 * Prefer [Uri] for deep-link / QR offers (`openid-credential-offer://…`).
 * Prefer [InlineJson] when the offer arrives as an inline Credential Offer object,
 * including Digital Credentials API `CREATE_CREDENTIAL` handoffs.
 */
public sealed interface CredentialOfferInput {
    /**
     * Deep-link or QR credential offer URI (`openid-credential-offer://…`).
     *
     * @constructor Takes a nonblank offer URI. The wallet resolves it when starting issuance.
     */
    public data class Uri(
        /** Full offer URI from the QR code or deep link. Keep it out of logs because it can contain a grant. */
        public val value: String,
    ) : CredentialOfferInput {
        /** Diagnostic form that omits the credential offer URI. */
        public override fun toString(): String = "Uri(<redacted>)"

        init {
            require(value.trim().isNotEmpty()) { "Credential offer URI must not be blank" }
        }
    }

    /**
     * Inline Credential Offer JSON object.
     *
     * @constructor Takes a nonblank Credential Offer JSON string. Parsing happens when the wallet starts
     * issuance.
     */
    public data class InlineJson(
        /**
         * Complete Credential Offer JSON object as received. Keep it private because it can contain a grant.
         */
        public val value: String,
    ) : CredentialOfferInput {
        /** Diagnostic form that omits the inline credential offer. */
        public override fun toString(): String = "InlineJson(<redacted>)"

        init {
            require(value.trim().isNotEmpty()) { "Inline credential offer JSON must not be blank" }
        }
    }
}

/**
 * Offer and default holder identity for OpenID4VCI issuance. Changing the holder key for an individual
 * credential leaves the OAuth key unchanged.
 *
 * @constructor Start with an offer. By default the active identity supplies the signing key. Individual
 * credential selections can override holder keys under the general-purpose policy.
 */
public data class IssuanceRequest(
    /** Credential offer as a URI or inline JSON object. */
    public val offer: CredentialOfferInput,
    /**
     * Wallet key for OAuth, DPoP and the default proof. Omit it to use the active signing identity's key.
     */
    public val keyId: String? = null,
    /**
     * Holder DID matching the proof key. Automatic selection of the active identity's DID requires
     * `enableHolderDid`. Supply a matching DID for a different key when the issuer requires one.
     * SD-JWT VC and mdoc prefer direct key binding when the issuer supports it.
     */
    public val did: String? = null,
    /**
     * Minimum policy for the OAuth key and every proof holder. Restricted policies require the active
     * managed identity to retain compatible protection without backup or custody copies. The wallet
     * rechecks this after reopening. It cannot establish equivalent protection for other keys, so
     * use that identity for every target. Separate keys and generated copies require [SigningIdentityKeyPolicy.GeneralPurpose].
     */
    public val keyPolicy: SigningIdentityKeyPolicy = SigningIdentityKeyPolicy.GeneralPurpose,
)

/**
 * One credential instance, backed by an existing platform wallet key.
 *
 * @constructor Reference an existing key by its nonblank wallet ID. Supply a nonblank DID when the issuer
 * requires one.
 */
public data class IssuanceHolderBinding(
    /** Nonblank signing key identifier from this wallet. Constructing a binding never generates a key. */
    public val keyId: String,
    /** Holder DID associated with the key when the issuer requires DID binding. */
    public val did: String? = null,
) {
    init {
        require(keyId.isNotBlank()) { "Holder key ID must not be blank" }
        require(did == null || did.isNotBlank()) { "Holder DID must not be blank" }
    }
}

/** Holder-key choice for one accepted configuration or dataset. */
public sealed interface IssuanceHolders {
    /**
     * Uses keys already owned by the wallet; the SDK never cleans these up on an acceptance error.
     *
     * @constructor Copies a nonempty ordered list with one binding per requested credential instance. The wallet
     * keeps these keys on failure.
     */
    public class Existing(bindings: List<IssuanceHolderBinding>) : IssuanceHolders {
        /** Captured sequence of existing key bindings, one per requested credential instance. */
        public val bindings: List<IssuanceHolderBinding> = buildList { addAll(bindings) }

        init { require(this.bindings.isNotEmpty()) { "At least one holder binding is required" } }

        /** Compares the captured sequence of holder bindings. */
        override fun equals(other: Any?): Boolean = other is Existing && bindings == other.bindings
        /** Uses the ordered holder bindings for the hash. */
        override fun hashCode(): Int = bindings.hashCode()
    }

    /**
     * Creates distinct platform keys inside acceptance, using the active signing identity's
     * authorization policy. This option requires a general-purpose issuance request. For DID binding,
     * supply [Existing] keys with matching DIDs instead.
     * Repeating this choice on an accepted offer reuses those keys. Start another offer for fresh keys.
     *
     * @constructor Request at least one instance. The wallet creates the keys during acceptance.
     */
    public data class NewKeys(
        /** Positive number of credential instances. Acceptance prepares a separate holder key for each. */
        public val count: Int,
    ) : IssuanceHolders {
        init { require(count >= 1) { "At least one holder key must be requested" } }
    }
}

/**
 * Accepted configuration/dataset and its holder-key choice.
 *
 * Select each configuration once, or name individual datasets in that configuration once each.
 * Use [holders] for multiple instances of a target, subject to [IssuanceSession.batchSize].
 *
 * The wallet prepares new keys and attempts to remove them if preparation fails or is cancelled
 * before acceptance. After acceptance they remain wallet-owned even if the issuer outcome is uncertain.
 *
 * @constructor Use a nonblank configuration ID from the offer and one holder strategy. Supply a nonblank dataset
 * ID only when the issuer grants one.
 */
public data class IssuanceCredentialSelection(
    /**
     * Nonblank Credential Configuration ID from the reviewed offer. Use the resulting stored ID for later wallet
     * reads.
     */
    public val credentialConfigurationId: String,
    /**
     * Existing key bindings or the number of new keys to create for this target. Each key requests one
     * credential instance.
     */
    public val holders: IssuanceHolders,
    /**
     * Optional `credential_identifier` for a dataset granted by the issuer. Omit it when selecting by
     * configuration alone.
     */
    public val credentialIdentifier: String? = null,
) {
    init {
        require(credentialConfigurationId.isNotBlank()) { "Credential configuration must not be blank" }
        require(credentialIdentifier == null || credentialIdentifier.isNotBlank()) { "Credential identifier must not be blank" }
    }
}
