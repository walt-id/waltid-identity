package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure

internal fun recoveryProviderFailure(cause: Exception): SigningIdentityFailure = (cause as? IdentityProviderException)?.failure?.toIdentityFailure()
    ?: SigningIdentityFailure.ProviderUnavailable

internal fun IdentityProviderFailure.toIdentityFailure(): SigningIdentityFailure = when (this) {
    IdentityProviderFailure.InteractionRequired -> SigningIdentityFailure.ProviderInteractionRequired
    IdentityProviderFailure.Rejected -> SigningIdentityFailure.ProviderRejected
    IdentityProviderFailure.Conflict -> SigningIdentityFailure.ProviderConflict
    IdentityProviderFailure.ConfirmationPending -> SigningIdentityFailure.ProviderConfirmationPending
    IdentityProviderFailure.TemporarilyUnavailable -> SigningIdentityFailure.ProviderUnavailable
}

internal fun signingIdentityFailure(cause: Throwable): SigningIdentityFailure =
    (cause as? KeyUseAuthorizationException)?.failure?.toIdentityFailure() ?: SigningIdentityFailure.NativeOperationFailed

internal fun KeyUseAuthorizationFailure.toIdentityFailure(): SigningIdentityFailure = when (this) {
    KeyUseAuthorizationFailure.UnsupportedCombination -> SigningIdentityFailure.UnsupportedPolicy
    KeyUseAuthorizationFailure.ProtectedKeyUnavailable -> SigningIdentityFailure.KeyUnavailable
    KeyUseAuthorizationFailure.InvalidStoredKeyMetadata -> SigningIdentityFailure.InvalidRecoveryRecord
    KeyUseAuthorizationFailure.BiometricUnavailable -> SigningIdentityFailure.BiometricUnavailable
    KeyUseAuthorizationFailure.BiometricNotEnrolled -> SigningIdentityFailure.BiometricNotEnrolled
    KeyUseAuthorizationFailure.DeviceCredentialNotSet -> SigningIdentityFailure.DeviceCredentialNotSet
    KeyUseAuthorizationFailure.InteractionContextUnavailable, KeyUseAuthorizationFailure.AuthorizationNotCompleted ->
        SigningIdentityFailure.AuthorizationNotCompleted
}
