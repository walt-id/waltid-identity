package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt

/**
 * Key protection for this wallet.
 *
 * @constructor New keys require the current biometric set by default. Supply prompt text appropriate to the
 * protected operation.
 */
public data class WalletKeyAuthorization(
    /** Authorization required for newly created keys. Existing keys retain their policy. */
    public val policy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet,
    /** Text presented for protected signing operations. */
    public val prompt: KeyUseAuthorizationPrompt = KeyUseAuthorizationPrompt(),
)
