package id.walt.wallet2.mobile.digitalcredentials

/**
 * Wire identifiers for the [Digital Credentials API](https://www.w3.org/TR/digital-credentials/).
 * Check [DigitalCredentialCapabilities] before advertising a protocol.
 * [OpenID4VP Appendix A](https://openid.net/specs/openid-4-verifiable-presentations-1_0-final.html#appendix-A)
 * defines the signed and unsigned requests and their origin checks.
 */
public object DigitalCredentialProtocols {
    /** Unsigned OpenID4VP Digital Credentials protocol identifier. */
    public const val OPENID4VP_UNSIGNED: String = "openid4vp-v1-unsigned"
    /**
     * Signed OpenID4VP request identifier. Android Credential Manager can support it. Apple's
     * IdentityDocumentServices exposes mdoc requests only.
     */
    public const val OPENID4VP_SIGNED: String = "openid4vp-v1-signed"
    /** Multi-signed OpenID4VP Digital Credentials protocol identifier for JWS JSON requests. */
    public const val OPENID4VP_MULTISIGNED: String = "openid4vp-v1-multisigned"
    /** [ISO 18013-7](https://www.iso.org/standard/91154.html) Annex C. Always review in the app. */
    public const val ISO_MDOC_ANNEX_C: String = "org-iso-mdoc"
    /** Canonical OpenID4VCI Digital Credentials issuance protocol identifier. */
    public const val OPENID4VCI_V1: String = "openid4vci-v1"
}

/** Credential formats exposed through the platform Digital Credentials integration. */
public enum class DigitalCredentialFormat(
    /** Stable credential format identifier reported in capability metadata, never the enum-entry name. */
    public val identifier: String,
) {
    /** ISO mobile document in the `mso_mdoc` format. */
    MDOC("mso_mdoc"),
    /** Selective Disclosure JWT credential in the `dc+sd-jwt` format. */
    SD_JWT_VC("dc+sd-jwt"),
}

/** Authentication applied to a Digital Credentials request. */
public enum class DigitalCredentialRequestProtection(
    /** Stable identifier reported in capability metadata. */
    public val identifier: String,
) {
    /** The platform supplies the requesting origin for an unsigned request. */
    UNSIGNED("unsigned"),
    /** A single signature protects the request. Check the protocol's runtime support. */
    SIGNED("signed"),
    /** Multiple signatures protect the request. Check the protocol's runtime support. */
    MULTISIGNED("multisigned"),
    /** The protocol supports mdoc reader authentication. Inspect the actual preview for coverage and trust. */
    READER_AUTHENTICATED("reader_authenticated"),
}

/** Protection applied to the response returned to the requesting platform. */
public enum class DigitalCredentialResponseProtection(
    /** Stable identifier reported in capability metadata. */
    public val identifier: String,
) {
    /** The protocol returns the response to the platform without encrypting it. */
    UNENCRYPTED("unencrypted"),
    /** The protocol encrypts the response as a JSON Web Encryption object. */
    JWE("jwe"),
    /** The protocol protects the response using Hybrid Public Key Encryption. */
    HPKE("hpke"),
}

/**
 * Platform support for one protocol. Formats and protection modes are alternatives. Actual reader
 * authentication depends on the request and the wallet policy. On Apple it can remain unknown until
 * the platform supplies the raw request after consent.
 *
 * @constructor Describe one protocol's formats and protection modes at runtime. Supply a reason when the
 * combination is unavailable.
 */
public data class DigitalCredentialCapability(
    /** Platform Digital Credentials protocol identifier. */
    public val protocol: String,
    /** Credential formats accepted for this protocol. */
    public val credentialFormats: List<DigitalCredentialFormat>,
    /** Authentication applied to the request. */
    public val requestProtection: List<DigitalCredentialRequestProtection>,
    /** Protection applied to the response. */
    public val responseProtection: List<DigitalCredentialResponseProtection>,
    /** Whether the adapter reports support for this protocol. An individual request can still fail. */
    public val supported: Boolean,
    /** Human-readable reason when [supported][DigitalCredentialCapability.supported] is false. */
    public val unsupportedReason: String? = null,
)

/**
 * Adapter observations for this process. Read again after refresh. A supported protocol can have no
 * eligible cards. Confirm actual registration separately. See the
 * [provider guide](https://docs.walt.id/community-stack/mobile-wallet/digital-credentials-api).
 *
 * @constructor Report platform API availability and registration availability independently, alongside
 * per-protocol support.
 */
public data class DigitalCredentialCapabilities(
    /** Platform integration that produced this snapshot. */
    public val platform: String,
    /** Whether the required platform API is available. */
    public val platformAvailable: Boolean,
    /** Lowest OS version supported by the platform integration. */
    public val minimumOsVersion: String,
    /**
     * Android acknowledged both presentation writes on this adapter's latest replacement. Check
     * per-protocol results for partial success and independent issuance. On Apple this describes
     * the reported ability to register. Only the host can verify Apple's actual store.
     */
    public val registrationAvailable: Boolean,
    /** Per-protocol capability details. */
    public val capabilities: List<DigitalCredentialCapability>,
)
