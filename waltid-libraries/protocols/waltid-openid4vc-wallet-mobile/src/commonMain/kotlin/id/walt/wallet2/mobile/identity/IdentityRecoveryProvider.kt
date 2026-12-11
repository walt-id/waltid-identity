package id.walt.wallet2.mobile.identity

/**
 * Trusted recovery integration. Implementations must protect secret records in transit and at rest,
 * scope access to the intended user/application, and make repeated writes of the same ID idempotent.
 * A local write must not be reported as verified cloud delivery. The identity manager can call the
 * provider while serializing an operation. Avoid waiting for another operation on the same manager.
 * Propagate cancellation and use [IdentityProviderException] for actionable provider failures.
 */
public interface IdentityRecoveryProvider {
    /** Bind this ID permanently to one service, account, namespace and protection route. Reopen with a new ID if these change. */
    public val id: String
    /** Provider name suitable for identity settings. */
    public val displayName: String
    /** Current prerequisites and protection of this integration. */
    public suspend fun availability(): RecoveryAvailability
    /**
     * Lists opaque record IDs for the configured namespace and user. Preserve SDK IDs verbatim.
     * Discovery keeps distinct IDs in the current wallet namespace and skips preview records.
     * Keep secrets out of IDs. Return bytes only from [retrieve].
     * Document any broader access the backing service requires to list records.
     */
    public suspend fun list(): List<String>
    /**
     * Stores a secret under [recordId]. Accept repeated writes of the same bytes and reject conflicting
     * content. The manager immediately calls [retrieve] to compare the bytes. Return only the delivery
     * evidence the provider can establish. An interrupted caller may repeat the write.
     */
    public suspend fun store(recordId: String, record: IdentityRecoveryData): RecoveryReceipt
    /** Returns the exact stored bytes. Use null for an absent record and report access failures separately. */
    public suspend fun retrieve(recordId: String): IdentityRecoveryData?
    /** Requests deletion of this record. Report only local acceptance when remote removal is unconfirmed. */
    public suspend fun delete(recordId: String): RecoveryReceipt
}

/**
 * Current status of one configured provider, including providers that cannot offer a backup.
 *
 * @constructor Associate a provider's stable ID and display name with its currently reported prerequisites.
 */
public data class IdentityRecoveryProviderStatus(
    /** Stable configured provider identifier. */
    public val id: String,
    /** Provider name for presentation. */
    public val displayName: String,
    /** Current prerequisites, not evidence of backup delivery. */
    public val availability: RecoveryAvailability,
)

/**
 * Secret bytes crossing the trusted provider boundary. Never log or include them in UI/analytics.
 *
 * @constructor Copies a nonempty secret of at most [MAX_BYTES] bytes. The caller remains responsible for
 * protecting its original buffer.
 */
public class IdentityRecoveryData(bytes: ByteArray) {
    /** Returns a defensive copy for a trusted storage/encryption adapter. */
    public fun copyBytes(): ByteArray = bytes.copyOf()

    /** Redacted representation safe for diagnostic output. */
    override fun toString(): String = "IdentityRecoveryData(redacted)"

    private val bytes: ByteArray = bytes.copyOf()

    init { require(bytes.size in 1..MAX_BYTES) { "Recovery record exceeds the supported size" } }

    /** Recovery record bounds. */
    public companion object {
        /** Upper bound for a single identity record, compatible with Block Store's per-entry limit. */
        public const val MAX_BYTES: Int = 4096
    }
}

/** Current provider prerequisites. Availability is rechecked when executing an option. */
@kotlinx.serialization.Serializable
public sealed interface RecoveryAvailability {
    /**
     * The integration can accept a record with the stated protection and delivery scope.
     *
     * @constructor Describe how the record would be protected and where it could be recovered. Confirm delivery
     * separately after writing.
     */
    @kotlinx.serialization.Serializable
    public data class Available(
        /** Protection supplied by the configured provider. */
        public val protection: RecoveryProtection,
        /** Supported delivery route. Confirm actual delivery from the provider receipt. */
        public val scope: RecoveryScope,
        /**
         * Strongest evidence this integration can eventually return from [IdentityRecoveryProvider.store].
         * The default fits providers that acknowledge a local write only. A particular write can still
         * return a weaker receipt while delivery is pending.
         */
        public val maximumConfirmation: RecoveryConfirmation = RecoveryConfirmation.LocalAcceptance,
        /** Stable, nonsecret identifier for any additional access rule. Change it if that rule changes.
         * The wallet compares it on retry. Keychain reports whenUnlocked or afterFirstUnlock. */
        public val accessPolicy: String? = null,
    ) : RecoveryAvailability
    /**
     * The integration cannot currently meet its configured requirements.
     *
     * @constructor Return a category the host can localize without disclosing provider diagnostics.
     */
    @kotlinx.serialization.Serializable
    public data class Unavailable(
        /** Safe prerequisite category. Use [IdentityProviderFailure.InteractionRequired] for sign-in or unlock. */
        public val reason: IdentityProviderFailure,
    ) : RecoveryAvailability
}

/** Protection of the recovery record, independent of signing-key hardware protection. */
@kotlinx.serialization.Serializable
public enum class RecoveryProtection {
    /** Uses OS-protected device transfer; it does not claim cloud end-to-end encryption. */
    OperatingSystemProtected,
    /** Relies on the OS service's documented end-to-end protection. */
    OperatingSystemEndToEnd,
    /** Provider encrypts/authenticates a portable envelope with a separately recoverable key. */
    ApplicationEncrypted,
}

/** Delivery scope supported by a registered integration. */
@kotlinx.serialization.Serializable
public enum class RecoveryScope {
    /** The provider offers cloud recovery, subject to its account and delivery requirements. */
    Cloud,
    /** The provider supports migration between devices during a device transfer. */
    DeviceTransfer,
    /** Consult the registered provider for the destinations and conditions of recovery. */
    Custom,
}

/** Evidence returned by a backup operation; OS submission is not proof of remote durability. */
@kotlinx.serialization.Serializable
public enum class RecoveryReceipt {
    /** The local service accepted the operation. Remote delivery or deletion may still be pending. */
    AcceptedLocally,
    /** The provider confirmed completion within its documented delivery scope. */
    ConfirmedByProvider,
}

/**
 * A safe identifier for a backup; it carries no signing secret or authorization.
 *
 * @constructor Keep the provider and record IDs together. A reference alone grants no access to the recovery
 * secret.
 */
@kotlinx.serialization.Serializable
public data class IdentityBackupReference(
    /** Stable configured provider identifier. */
    public val providerId: String,
    /** Record identifier within the provider namespace. */
    public val recordId: String,
)

/** Actionable provider failures. Unknown integration errors remain retryable without exposing their messages. */
@kotlinx.serialization.Serializable
public enum class IdentityProviderFailure {
    /** Retry when the provider is reachable or ready. */
    TemporarilyUnavailable,
    /** Complete the provider's user interaction before retrying. */
    InteractionRequired,
    /** The provider refused the operation. Check its policy and account access. */
    Rejected,
    /** The provider found incompatible state. Reconcile the existing record before writing again. */
    Conflict,
    /** The provider has yet to confirm completion. Check the existing operation before resubmitting. */
    ConfirmationPending,
}

/**
 * A trusted integration's structured failure; never includes record bytes or provider credentials.
 *
 * @constructor Report the actionable failure category without exposing provider credentials or recovery bytes.
 */
public class IdentityProviderException(
    /** Action required before retrying the operation. */
    public val failure: IdentityProviderFailure,
) : Exception("Identity provider: $failure")
