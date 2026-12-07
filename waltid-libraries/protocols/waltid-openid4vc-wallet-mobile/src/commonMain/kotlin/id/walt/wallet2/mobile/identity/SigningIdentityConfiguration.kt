package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.PlatformKeyConfiguration
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import kotlinx.serialization.Serializable

/**
 * Identity configuration. Native recovery integrations are opt-in dependencies and registrations.
 *
 * @constructor By default the identity inherits wallet authorization and has no backup or custody destinations.
 * Each registration needs a nonblank ID and display name, with IDs unique within each list.
 */
public data class SigningIdentityConfiguration(
    /** Registered providers are trusted with recovery secrets. Empty means backup is disabled. */
    public val recoveryProviders: List<IdentityRecoveryProvider> = emptyList(),
    /** Optional destinations receiving private-key custody; distinct from recovery providers. */
    public val keyCustodians: List<IdentityKeyCustodian> = emptyList(),
    /** Authorization inherited from the wallet configuration unless explicitly overridden. */
    public val authorization: SigningIdentityAuthorization = SigningIdentityAuthorization.WalletDefault,
    /** Host/issuer constraints, not a declaration of EUDI or HAIP certification. */
    public val policy: SigningIdentityKeyPolicy = SigningIdentityKeyPolicy.GeneralPurpose,
    /** Advanced settings for this device's native key backend. */
    public val platform: PlatformKeyConfiguration = PlatformKeyConfiguration.Default,
    /** Explicit alternatives the host permits. Choosing weaker authorization always requires a different option. */
    public val alternativeAuthorizations: List<KeyUseAuthorizationPolicy> = emptyList(),
    /**
     * Minimum evidence for a successful backup, including activation during recoverable setup.
     * A verified restore can activate immediately. When provider confirmation is required the
     * wallet keeps the extra encrypted recovery copy until a backup obtains confirmation.
     */
    public val recoveryConfirmation: RecoveryConfirmation = RecoveryConfirmation.LocalAcceptance,
    /** Whether the additional local recovery record is retained after the required confirmation. */
    public val localRecoveryMaterial: LocalRecoveryMaterialRetention = LocalRecoveryMaterialRetention.Retain,
    /** Create a did:jwk for new identities and allow automatic use of an existing association.
     * Opening or restoring an identity always preserves its original key and optional DID. */
    public val enableHolderDid: Boolean = false,
) {
    init {
        require(keyCustodians.all { it.id.isNotBlank() && it.displayName.isNotBlank() })
        require(keyCustodians.map { it.id }.distinct().size == keyCustodians.size) { "Custodian identifiers must be unique" }
        require(recoveryProviders.all { it.id.isNotBlank() && it.displayName.isNotBlank() })
        require(recoveryProviders.map { it.id }.distinct().size == recoveryProviders.size) {
            "Recovery provider identifiers must be unique"
        }
    }
}

/** Makes inheritance explicit without a nullable authorization policy. */
public sealed interface SigningIdentityAuthorization {
    /** Uses the wallet's configured key-use authorization policy. */
    public data object WalletDefault : SigningIdentityAuthorization
    /**
     * Uses an explicit policy for newly created identities only.
     *
     * @constructor Override the wallet default for newly created signing identities. Existing keys keep their
     * protection.
     */
    public data class Explicit(
        /** Required private-key use authorization. */
        public val policy: KeyUseAuthorizationPolicy,
    ) : SigningIdentityAuthorization
}

/** Constraints retained with the identity and applied to creation, backup and restoration. */
@Serializable
public enum class SigningIdentityKeyPolicy {
    /** Permits recoverable signing identities; credential eligibility is evaluated separately. */
    GeneralPurpose,
    /** Prohibits backup and custody through this manager; does not change the key's exportability. */
    @kotlinx.serialization.SerialName("DeviceBound")
    BackupAndCustodyDisabled,
    /** Requires generation in observed hardware and prohibits signing-secret backup/export. */
    HardwareGenerated,
}

/** Requested lifecycle. Only compatible complete options can be passed to creation. */
public enum class SigningIdentityIntent {
    /** Request creation without a recovery provider. Losing the signing key can prevent future use. */
    WithoutRecovery,
    /** Request options that can back up and later restore the same signing key. */
    Recoverable,
}

/** Execution backend selected by a validated option. NativeStorage does not promise hardware. */
@Serializable
public enum class SigningIdentityKeyStorage {
    /** The selected backend uses protected hardware. Inspect the identity's key facts for observed evidence. */
    @kotlinx.serialization.SerialName("Hardware")
    HardwareBacked,
    /** The platform manages the key. Its actual hardware protection depends on the backend and device. */
    NativeStorage,
    /** The wallet stores software signing material in its encrypted database. */
    EncryptedDatabase,
}

/** Does not erase an operational software signing key; it controls the additional recovery record only. */
public enum class LocalRecoveryMaterialRetention {
    /** Keep the extra local recovery record after provider confirmation so later backup remains possible. */
    Retain,
    /**
     * Remove the extra local record once the configured confirmation threshold is met. The operational signing
     * key remains.
     */
    DiscardAfterConfirmation,
}

/** Attestation is a creation-time request, so challenges are never baked into wallet defaults. */
public sealed interface SigningIdentityAttestationRequest {
    /** No native evidence requested. */
    public data object None : SigningIdentityAttestationRequest
    /**
     * Requests platform generation evidence. The relying party must verify freshness, chain and claims.
     *
     * @constructor Supply a fresh relying-party challenge of 1 to 128 bytes for this creation attempt.
     */
    public data class Native(
        /** Relying-party challenge, containing 1 through 128 bytes. */
        public val challenge: id.walt.crypto2.serialization.BinaryData,
    ) : SigningIdentityAttestationRequest {
        init { require(challenge.size in 1..128) { "Native attestation challenge must contain 1 to 128 bytes" } }
    }
}

/** Minimum evidence required before backup-dependent activation or local-record disposal. */
@Serializable
public enum class RecoveryConfirmation {
    /** Accepts an exact local readback; remote delivery may still be unknown. */
    LocalAcceptance,
    /** Requires the provider to confirm delivery within its documented scope. */
    ProviderConfirmation,
}
