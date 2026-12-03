package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.PlatformKeyFacts

/** Public identity details. Never contains a seed, private key or database encryption key.
 * @property id Stable identity identifier, preserved across recovery.
 * @property keyId Logical signing-key identifier, independent of the installation's native alias.
 * @property did Exact DID bound to this signing key.
 * @property publicJwk Public P-256 JWK, without private material.
 * @property storage Configured signing backend; hardware claims are in [keyFacts].
 * @property authorization Private-key use policy, separate from app authentication.
 * @property keyFacts Observed native origin, protection and evidence.
 * @property recovery Latest known backup or restoration state.
 * @property custody Additional private-key custodians, independent of recovery. */
@kotlinx.serialization.Serializable
public data class SigningIdentity(
    public val id: String,
    public val keyId: String,
    public val did: String,
    public val publicJwk: String,
    public val storage: SigningIdentityKeyStorage,
    public val authorization: KeyUseAuthorizationPolicy,
    public val keyFacts: PlatformKeyFacts,
    public val recovery: SigningIdentityRecoveryState = SigningIdentityRecoveryState.Disabled,
    public val custody: List<IdentityCustodyReference> = emptyList(),
)

/** Backup status says what is known, separately from native signing-key protection. */
@kotlinx.serialization.Serializable
public sealed interface SigningIdentityRecoveryState {
    /** No recovery secret has been submitted. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Disabled")
    public data object Disabled : SigningIdentityRecoveryState
    /** Deletion was submitted; OS local acceptance does not prove removal from the cloud or other devices.
     * @property reference Record for which deletion was requested.
     * @property receipt Evidence returned by the provider. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.RemovalRequested")
    public data class RemovalRequested(public val reference: IdentityBackupReference, public val receipt: RecoveryReceipt) : SigningIdentityRecoveryState
    /** This installation retrieved and successfully restored the original signing key.
     * @property reference Record used for restoration. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Recovered")
    public data class Recovered(public val reference: IdentityBackupReference) : SigningIdentityRecoveryState
    /** A provider accepted the record; the receipt states the actual delivery evidence.
     * @property reference Submitted record.
     * @property receipt Evidence returned by the provider. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("id.walt.wallet2.mobile.identity.IdentityRecoveryState.Submitted")
    public data class Submitted(
        public val reference: IdentityBackupReference,
        public val receipt: RecoveryReceipt,
    ) : SigningIdentityRecoveryState
}
