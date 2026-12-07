package id.walt.wallet2.persistence.keys

import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.PlatformKeyConfiguration
import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.Serializable

/**
 * Request to create one wallet signing key.
 *
 * @constructor Choose a stable logical ID, the required key capabilities and localized prompt text.
 */
public data class WalletKeyCreationRequest(
    /** Logical identifier assigned to the generated key. Recovery can change its native alias. */
    public val id: KeyId,
    /** Capabilities that the generated key must satisfy. */
    public val requirements: WalletKeyRequirements,
    /** Text for the system authorization prompt on supported platforms. */
    public val prompt: KeyUseAuthorizationPrompt = KeyUseAuthorizationPrompt(),
    /** Native alias; identity recovery uses a fresh alias while preserving the logical key ID. */
    public val nativeAlias: String = id.value,
)

/**
 * Capabilities required from a wallet signing key.
 *
 * @constructor Provide at least one usage. An empty usage set raises [IllegalArgumentException].
 */
@Serializable
public data class WalletKeyRequirements(
    /** Required key type, curve or size. */
    public val spec: KeySpec,
    /** Nonempty set of operations that this key must support. */
    public val usages: Set<KeyUsage>,
    /** Authentication required for private-key use. The default requests none. */
    public val authorizationPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None,
    /** Required native protection. The wallet checks the observed key properties. */
    public val protection: WalletKeyProtection = WalletKeyProtection.PlatformDefault,
    /** Additional backend settings. Use the default for platform-independent requirements. */
    public val platform: PlatformKeyConfiguration = PlatformKeyConfiguration.Default,
    /** Fresh native generation challenge; import cannot satisfy native key-generation attestation. */
    public val attestationChallenge: BinaryData? = null,
) {
    init {
        require(usages.isNotEmpty()) { "Wallet key usages cannot be empty" }
    }
}

/** Signing-key protection is independent of the authorization needed to use the key. */
@Serializable
public enum class WalletKeyProtection {
    /** Preserves the historical native policy, including hardware required by biometric defaults. */
    PlatformDefault,
    /** Creation fails unless the native backend observes secure hardware. */
    HardwareRequired,
    /** Hardware is preferred; actual protection is reported separately. */
    HardwarePreferred,
    /** Native storage without a hardware requirement; iOS uses ordinary Keychain. */
    NativeStorage,
}
