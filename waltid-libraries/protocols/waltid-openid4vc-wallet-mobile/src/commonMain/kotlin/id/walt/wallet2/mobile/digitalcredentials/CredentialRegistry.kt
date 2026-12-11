package id.walt.wallet2.mobile.digitalcredentials

/**
 * Credential metadata shared with the operating system's out-of-process matcher.
 * [fields] and [display] can contain the holder’s personal data. The signed credential and wallet keys stay in the wallet.
 *
 * @constructor Include only fields and artwork suitable for sharing with the platform matcher outside the wallet
 * process.
 */
public data class RegistryEntry(
    /**
     * Opaque platform identifier. Value-bearing Android entries change with the card. Path-only Android
     * entries and Identity Document Services use a stable identifier that cannot establish displayed values.
     */
    public val registryEntryId: String,
    /** Wallet-local credential identifier. */
    public val credentialId: String,
    /** Credential format represented by the entry. */
    public val format: DigitalCredentialFormat,
    /** Credential type or mdoc document type. */
    public val type: String,
    /** Decoded claim values available to the platform matcher. */
    public val fields: List<RegistryField>,
    /** Title and artwork shown in the platform credential picker. */
    public val display: RegistryEntryDisplay,
)

/**
 * One matcher-visible field. Values are individual decoded claims, never the raw credential payload.
 *
 * @constructor Pair a format-specific path with one decoded JSON value. The disclosure flag describes the
 * credential, independently of matcher visibility.
 */
public data class RegistryField(
    /** Format-specific claim path. */
    public val path: List<String>,
    /** Claim value encoded as JSON, or JSON null for a path without a published value. */
    public val valueJson: String,
    /** Whether this claim is selectively disclosable. */
    public val selectivelyDisclosable: Boolean,
)

/** Outcome of replacing operating-system entries or saving a projection for the host to publish. */
public sealed interface CredentialRegistrationResult {
    /** Whether the platform can currently accept registrations. */
    public val available: Boolean
    /** Entries applied or saved by this attempt. An unavailable attempt acknowledges zero entries. */
    public val entryCount: Int
    /** Diagnostic when registration could not complete or the platform is unavailable. */
    public val reason: String?

    /**
     * The platform accepted the replacement. Zero means its registry was explicitly cleared.
     *
     * @constructor Report the nonnegative count accepted by the platform. Use zero for a successful clear.
     */
    public data class Applied(
        /** Number of entries accepted by the platform. Zero confirms a clear. */
        override val entryCount: Int,
    ) : CredentialRegistrationResult {
        /** True because the platform accepted this replacement. */
        override val available: Boolean get() = true
        /** Always null after a successful platform replacement. */
        override val reason: String? get() = null
        init { require(entryCount >= 0) }
    }

    /**
     * Desired entries were saved. The host still has to publish them to the operating system.
     *
     * @constructor Report the nonnegative saved count. Supply a reason if publication is unavailable. The host
     * still needs to reconcile the platform registry.
     */
    public data class ProjectionSaved(
        /** Number of desired entries saved for the host to publish. */
        override val entryCount: Int,
        /** Why platform publication is unavailable, or null when the host can proceed. */
        override val reason: String? = null,
    ) : CredentialRegistrationResult {
        /** True when the adapter reported no obstacle to publication. The host must still publish. */
        override val available: Boolean get() = reason == null
        init { require(entryCount >= 0) }
    }

    /**
     * The adapter could not replace or save entries. A previous set may still be in effect.
     *
     * @constructor Explain why replacement failed. Earlier entries may still be visible.
     */
    public data class Unavailable(
        /** Why the adapter could neither replace nor save entries. */
        override val reason: String,
    ) : CredentialRegistrationResult {
        /** False for this attempt. Previous entries may remain registered. */
        override val available: Boolean get() = false
        /** Always zero because this attempt acknowledged no changes. Earlier registrations may remain. */
        override val entryCount: Int get() = 0
    }
}

/** Platform adapter for metadata-only registration. Android framework types never cross this boundary. */
public interface CredentialRegistry : CredentialRegistrationTarget {
    /** Current platform capability and registration state. */
    public val capabilities: DigitalCredentialCapabilities

    /**
     * Synchronizes the platform registry named [registryId] to exactly [records].
     *
     * Reusing [registryId] must replace that registry's previous entries rather than add to them,
     * so a credential the wallet no longer holds stops being offered. Implementations need not be
     * atomic, but must report failure instead of throwing: the wallet state this projects has
     * already been committed.
     */
    public suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
    ): CredentialRegistrationResult

    /**
     * Remove this wallet's presentation entries while retaining its credentials.
     * The default replaces the named registry with an empty list. Report any failure as
     * [CredentialRegistrationResult.Unavailable]. Leave other wallets and app-wide issuance options alone.
     */
    public suspend fun withdraw(registryId: String): CredentialRegistrationResult =
        replace(registryId, emptyList())

    /**
     * Registers OpenID4VCI creation options (what the wallet can receive via CREATE_CREDENTIAL).
     *
     * Distinct from [replace], which projects currently stored credentials for presentation.
     * Default is a no-op for platforms without an issuance-provider integration.
     */
    public suspend fun registerCreationOptions(): CredentialRegistrationResult =
        CredentialRegistrationResult.Unavailable("This adapter does not advertise issuance options")
}

// A disabled wallet can still remove entries left by an earlier opt-in. Resolve the native adapter
// only for that explicit operation, without reading credentials or touching the platform on open.
internal class DisabledCredentialRegistry(
    private val platform: () -> CredentialRegistry = { UnavailableCredentialRegistry },
) : CredentialRegistry by UnavailableCredentialRegistry {
    override suspend fun withdraw(registryId: String): CredentialRegistrationResult = platform().withdraw(registryId)
}

/** Registry used when the current platform or application has no registration integration. */
internal object UnavailableCredentialRegistry : CredentialRegistry {
    /** Capability snapshot reporting that no registry integration is available. */
    override val capabilities: DigitalCredentialCapabilities =
        DigitalCredentialCapabilities(
            platform = "unknown",
            platformAvailable = false,
            minimumOsVersion = "not available",
            registrationAvailable = false,
            capabilities = emptyList(),
        )

    /**
     * Leaves any existing platform entries untouched and returns [CredentialRegistrationResult.Unavailable].
     */
    override suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
    ): CredentialRegistrationResult = CredentialRegistrationResult.Unavailable("Digital credential registration is unavailable")
}
