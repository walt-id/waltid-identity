package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.PlatformKeyFacts

/**
 * Public identity details. Never contains a seed, private key or database encryption key.
 *
 * @constructor Supply the public identity and observed key facts. Recovery defaults to disabled and custody to
 * empty. Constructing this value does not install a key.
 */
@kotlinx.serialization.Serializable
public data class SigningIdentity(
    /** Stable identity identifier, preserved across recovery. */
    public val id: String,
    /** Logical signing-key identifier, independent of the installation's native alias. */
    public val keyId: String,
    /** Exact DID bound to this signing key. */
    public val did: String,
    /** Public P-256 JWK, without private material. */
    public val publicJwk: String,
    /** Configured signing backend. See [keyFacts][SigningIdentity.keyFacts] for observed hardware evidence. */
    public val storage: SigningIdentityKeyStorage,
    /** Private-key use policy, separate from app authentication. */
    public val authorization: KeyUseAuthorizationPolicy,
    /** Observed native origin, protection and evidence. */
    public val keyFacts: PlatformKeyFacts,
    /** Latest known backup or restoration state. */
    public val recovery: SigningIdentityRecoveryState = SigningIdentityRecoveryState.Disabled,
    /** Verified custody references known on this installation. Reconcile separately with each custodian. */
    public val custody: List<IdentityCustodyReference> = emptyList(),
    /** Earlier distinct observations, newest first. Check [SigningIdentity.recovery] first. A receipt describes that operation only. */
    public val earlierRecovery: List<SigningIdentityRecoveryState> = emptyList(),
    /** Imports that may have reached these custodians. Check [SigningIdentity.keyId] and [SigningIdentity.publicJwk] there before retrying. */
    public val unverifiedCustodianIds: List<String> = emptyList(),
)

/** Backup status says what is known, separately from native signing-key protection. */
@kotlinx.serialization.Serializable
public sealed interface SigningIdentityRecoveryState {
    /** This installation has no recorded recovery action. Other installations or cancelled setups can have copies. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Disabled")
    public data object Disabled : SigningIdentityRecoveryState
    /**
     * Submission may have reached the provider. Discover and inspect that record before retrying.
     *
     * @constructor Identify the possible copy whose receipt or readback is still unknown.
     */
    @kotlinx.serialization.Serializable
    public data class SubmissionUncertain(
        /** Destination that may hold the signing secret. */
        public val reference: IdentityBackupReference,
    ) : SigningIdentityRecoveryState
    /**
     * Deletion may have been submitted; OS local acceptance does not prove removal from the cloud or other devices.
     *
     * @constructor Pair the submitted deletion with the strongest evidence returned. Local acceptance can leave
     * remote copies.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.RemovalRequested")
    public data class RemovalRequested(
        /** Record for which deletion was requested. */
        public val reference: IdentityBackupReference,
        /** Null if the deletion outcome is unknown. Check the provider before reporting removal. */
        public val receipt: RecoveryReceipt?,
    ) : SigningIdentityRecoveryState
    /**
     * This installation proved possession of the restored signing key. This state gives no evidence
     * of a current remote backup. Use [Submitted] and its receipt for a subsequent backup.
     *
     * @constructor Identify the record from which this installation restored the original signing key.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Recovered")
    public data class Recovered(
        /** Record used for restoration. */
        public val reference: IdentityBackupReference,
    ) : SigningIdentityRecoveryState
    /**
     * A provider accepted the record; the receipt states the actual delivery evidence.
     *
     * @constructor Record the provider reference and its actual delivery evidence so callers can distinguish
     * local acceptance from confirmation.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Submitted")
    public data class Submitted(
        /** Submitted record. */
        public val reference: IdentityBackupReference,
        /** Evidence returned by the provider. Local acceptance alone does not confirm a remote copy. */
        public val receipt: RecoveryReceipt,
    ) : SigningIdentityRecoveryState
}

/** Complete SDK-issued creation option. It cannot be constructed, copied or deserialized by callers. */
public class SigningIdentityCreationOption internal constructor(
    internal val owner: Any,
    /** Selected signing backend. */
    public val storage: SigningIdentityKeyStorage,
    /** Required private-key authorization. */
    public val authorization: KeyUseAuthorizationPolicy,
    /** Selected backup provider's display name, or null for no backup. */
    public val recoveryProviderName: String?,
    /** Stable account destination. Match it to the registered provider before consent. Null means no transfer. */
    public val providerId: String?,
    /** Provider protection and route, or null when recovery is disabled. */
    public val recoveryAvailability: RecoveryAvailability.Available?,
    /** Native evidence requested at creation. */
    public val attestation: SigningIdentityAttestationRequest,
) {
    /** Whether this option retains a secret from which the same key can be recovered. */
    public val recoverable: Boolean get() = providerId != null
}

/** Complete creation choices, or explicit reasons why the current requirements cannot be met. */
public sealed interface SigningIdentityCreationOptions {
    /** Supported choices, ordered by configured preference. */
    public class Available internal constructor(
        /** Preferred complete choice. */
        public val recommended: SigningIdentityCreationOption,
        /** Other supported choices requiring explicit selection. */
        public val alternatives: List<SigningIdentityCreationOption>,
    ) : SigningIdentityCreationOptions
    /**
     * No complete choice meets current requirements.
     *
     * @constructor Describe the constraints that left the holder with no usable creation option.
     */
    public data class Unavailable(
        /** Localize these blockers. For provider prerequisites, inspect the individual provider statuses. */
        public val reasons: List<SigningIdentityFailure>,
    ) : SigningIdentityCreationOptions
}

/** SDK-issued backup choice using retained recovery material or an exportable signing key. */
public class SigningIdentityBackupOption internal constructor(
    internal val owner: Any,
    /** Identity whose signing secret will be backed up. */
    public val identityId: String,
    /** Selected provider's display name. */
    public val providerName: String,
    /** Stable account destination. Different providers can share [SigningIdentityBackupOption.providerName]. */
    public val providerId: String,
    /** Provider protection and route, rechecked before submission. */
    public val recoveryAvailability: RecoveryAvailability.Available,
)

/** A record discovered through a configured provider; executable recovery options require validation. */
public class SigningIdentityRecoveryCandidate internal constructor(
    internal val owner: Any,
    /** Provider and record identifiers, without a signing secret. */
    public val reference: IdentityBackupReference,
    /** Configured provider's display name. */
    public val providerName: String,
)

/** SDK-issued restoration option tied to a validated record and current destination policy. */
public class SigningIdentityRestorationOption internal constructor(
    internal val owner: Any,
    /** Exact original DID to restore. */
    public val did: String,
    /** Destination signing backend. */
    public val storage: SigningIdentityKeyStorage,
    /** Required private-key authorization on this installation. */
    public val authorization: KeyUseAuthorizationPolicy,
    /** Exact source to show before restoring a signing secret. */
    public val reference: IdentityBackupReference,
    internal val fingerprint: ByteArray,
)

/** Identity availability is distinct from whether credential data exists in the wallet. */
public sealed interface SigningIdentityState {
    /** No identity or conflicting unassociated key/DID exists. */
    public data object Absent : SigningIdentityState
    /**
     * The identity is active and available for signing.
     *
     * @constructor Expose the established identity the wallet can use for signing.
     */
    public data class Active(
        /** Established signing identity. */
        public val identity: SigningIdentity,
    ) : SigningIdentityState
    /**
     * An interrupted setup must be resumed or cancelled before activation.
     *
     * @constructor Identify the unfinished setup and the effects of resuming it.
     */
    public data class Pending(
        /** Identifier of the journaled operation's identity. */
        public val identityId: String,
        /** Review this action with the holder before resuming or cancelling. */
        public val action: SigningIdentityPendingAction,
    ) : SigningIdentityState
    /**
     * Existing state requires attention; a replacement is never generated automatically.
     *
     * @constructor Supply the known identity ID when possible. Resolve the failure before attempting a
     * replacement.
     */
    public data class Unavailable(
        /** Known identity identifier, or null for unassociated state. */
        public val identityId: String?,
        /** Stable failure category. */
        public val reason: SigningIdentityFailure,
    ) : SigningIdentityState
}

/** What resuming interrupted setup would do. Wait for running work to stop before deciding. */
public sealed interface SigningIdentityPendingAction {
    /** Remove provisional local state and restore any previous binding. No upload or automatic retry. */
    public data object CleanUp : SigningIdentityPendingAction

    /** Prove the same key again and potentially resubmit its secret to the original destination. */
    public class RetryBackup internal constructor(
        /** Stable account destination and record ID. An earlier attempt may have reached it. */
        public val reference: IdentityBackupReference,
        /** Reviewed protection and delivery route. A changed route cannot be silently substituted. */
        public val availability: RecoveryAvailability.Available,
        /** Minimum receipt needed to finish enrollment. */
        public val confirmation: RecoveryConfirmation,
        /** Last known blocker, or null when an interruption left the outcome unknown. */
        public val reason: SigningIdentityFailure?,
    ) : SigningIdentityPendingAction
}

/** Safe failure from inspecting or deleting a recovery record. Use [reason] to choose a next action. */
public class SigningIdentityException internal constructor(
    /** Actionable cause without provider diagnostics or secret material. */
    public val reason: SigningIdentityFailure,
) : Exception("Signing identity: $reason")

/** Stable failure categories. Callers can localize them without parsing native error messages. */
public enum class SigningIdentityFailure {
    /** No supported operation meets the requested policy. Review the available options. */
    UnsupportedPolicy,
    /** The choice no longer applies to this wallet or its current state. Fetch fresh options. */
    StaleOption,
    /** The required signing key is missing or inaccessible. Check its availability before continuing. */
    KeyUnavailable,
    /** The selected record is no longer visible. Discover again and check the account. */
    RecoveryRecordMissing,
    /** Check device biometric capability and availability before offering this option again. */
    BiometricUnavailable,
    /** Ask the holder to enroll a biometric or explicitly choose another permitted policy. */
    BiometricNotEnrolled,
    /** Set a device credential before retrying this policy. */
    DeviceCredentialNotSet,
    /** The record failed validation. Select a valid backup for the intended account. */
    InvalidRecoveryRecord,
    /** Key authorization did not complete. Ask the holder before another attempt. */
    AuthorizationNotCompleted,
    /** A local platform operation failed. Read the identity state before retrying. */
    NativeOperationFailed,
    /** The provider cannot currently perform the operation. Check its availability and prerequisites. */
    ProviderUnavailable,
    /** This wallet already has identity state. Inspect it before starting another setup. */
    ExistingIdentity,
    /** Complete the provider's sign-in or other required interaction before retrying. */
    ProviderInteractionRequired,
    /** The provider refused the request. Check the account and provider policy. */
    ProviderRejected,
    /** The provider reported conflicting state. Reconcile the existing record before retrying. */
    ProviderConflict,
    /** The required delivery evidence is outstanding. Check the pending operation before starting another. */
    ProviderConfirmationPending,
}

/** Creation and restore share one lifecycle result. Pending operations are resumable. */
public sealed interface SigningIdentityOperationResult {
    /** Interrupted preparation was rolled back locally. Read state again before offering fresh setup or repair. */
    public data object CleanedUp : SigningIdentityOperationResult


    /**
     * The identity is active and available for signing.
     *
     * @constructor Return the identity ready for signing after creation or restoration.
     */
    public data class Active(
        /** Established signing identity. */
        public val identity: SigningIdentity,
    ) : SigningIdentityOperationResult
    /**
     * An interrupted setup must be resumed or cancelled before activation.
     *
     * @constructor Keep the journaled identity ID with the proposed action for review after interruption.
     */
    public data class Pending(
        /** Identifier of the journaled operation's identity. */
        public val identityId: String,
        /** Review this action with the holder before resuming or cancelling. */
        public val action: SigningIdentityPendingAction,
    ) : SigningIdentityOperationResult
    /**
     * The operation could not complete.
     *
     * @constructor Report why the operation stopped. Read current identity state before starting another setup.
     */
    public data class Failed(
        /** Stable failure category. */
        public val reason: SigningIdentityFailure,
    ) : SigningIdentityOperationResult
}

/**
 * One recovery discovery attempt, including routes that failed without hiding healthy candidates.
 *
 * @constructor Keep successful candidates even if other providers failed. Check failures before concluding that
 * no backups exist.
 */
public data class SigningIdentityRecoveryDiscovery(
    /** Safe references discovered through available providers. */
    public val candidates: List<SigningIdentityRecoveryCandidate>,
    /** Provider failures from the same attempt. */
    public val failures: List<SigningIdentityRecoveryProviderFailure>,
)

/**
 * Redacted provider failure; no private record or native diagnostic is exposed.
 *
 * @constructor Identify the failing provider and a safe next action. Omit private records and native
 * diagnostics.
 */
public data class SigningIdentityRecoveryProviderFailure(
    /** Stable configured provider identifier. */
    public val providerId: String,
    /** Provider name for display. */
    public val providerName: String,
    /** Stable failure category. */
    public val reason: SigningIdentityFailure,
    /** Safe explanation, retaining any unmet provider prerequisite. */
    public val message: String,
)
