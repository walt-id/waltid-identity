# Getting Started

Create a ``Wallet`` actor, initialize a signing identity, and keep the actor as the
native iOS entry point for wallet operations.

## Overview

### Configure a Wallet

Start with a stable ``WalletConfiguration/walletID``. The identifier is used by
the wallet core for persisted local state, so apps should treat it as an
application-level wallet identity rather than as a screen-local value.

```swift
import WalletSDK

let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        keyAuthorization: .init(
            policy: .biometricCurrentSet,
            prompt: WalletKeyUseAuthorizationPrompt(
                message: "Authorize wallet signing",
                cancelText: "Cancel"
            )
        )
    )
)
```

``WalletConfiguration`` uses managed encrypted local persistence by default.
Apps that own database-key recovery can pass ``WalletPersistence`` with
``DatabaseKeySource/provided(_:)`` and a
``DatabaseEncryptionKeyProvider`` implementation.

Apps can provide ``WalletPersistence/credentialStore`` or ``WalletPersistence/didStore`` when they own credential or DID durability. Even when an app supplies both a credential store and a DID store, opening the wallet still opens SQLCipher for signing-identity state and pending issuance.
Omitted stores use the encrypted local database. The signing identity’s `storage` records whether its key uses hardware, native storage or the encrypted database. Credential and DID stores can
be supplied independently. This example assumes app-defined store types that
implement the corresponding protocols.

<!-- doc-snippet:start swift-credential-and-did-overrides -->
```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            credentialStore: AppCredentialStore(),
            didStore: AppDidStore()
        )
    )
)
```
<!-- doc-snippet:end swift-credential-and-did-overrides -->

Use `import WalletSDK` with either the `WalletSDK` or the `WalletSDKShared` product. When the app and its Identity Document Provider extension both use the wallet, link `WalletSDKShared` in both targets and embed it once in the containing app. Import each optional adapter by its module name.

### Initialize the signing identity

Call ``SigningIdentityManager/initialize()`` before issuance or presentation
flows that need wallet key material.

```swift
guard case .active(let identity) = try await wallet.signingIdentity.initialize() else {
    // Show pending setup or an unavailable identity before continuing.
    return
}
print(identity.keyID)
```

By default, initialization creates a P-256 key without a holder DID. SD-JWT VC and mdoc can
use the key directly. Proof-bound W3C JWT credentials and DID-only offers require a DID that
matches the key and an issuer-supported DID method. To create a `did:jwk` for a new identity and allow automatic
selection, pass `signingIdentity: .init(enableHolderDid: true)` to `WalletConfiguration`.
Opening or restoring preserves the original optional DID. Use `keyID` as the stable key reference.

Opening a database that required holder DIDs reports ``WalletError/storage(_:)``. Open a fresh wallet ID.
Keep the original wallet if you still need its credentials.

The wallet chooses the binding at acceptance and keeps it across restarts. To retry a rejected
transaction code, resend the same reviewed choices with the session ID and corrected code.
Start a new offer to change holders after acceptance.

For W3C credentials with different holder DIDs, enable automatic selection and omit the single
DID override. The wallet checks each registered subject DID against the credential’s bound key.

Additional keys also default to no DID. For a DID-bound batch, call
`try await wallet.createIssuanceHolderKeys(count: 2, didMethod: "key")` and use the returned
bindings with `.existing(bindings)`.

Use ``Wallet/keyUseAuthorizationPreflight(keyType:policy:)`` to check a
protected request before creating a key. `biometricCurrentSet` is immutable per
key, P-256 only, requires strong biometrics without passcode fallback, and is
supported only on a physical Secure Enclave device. Changing the default does
not change an existing key. The host app must also declare
`NSFaceIDUsageDescription` in `Info.plist` before using this policy; the
simulator cannot validate Secure Enclave or Face ID behavior.

Use `.biometricTimedReuse(timeoutSeconds:)` for a fixed 1–30 second interval
after successful strong-biometric authorization. The interval does not slide on
signing and the policy accepts newly enrolled biometrics. The SDK defers protected-key access while
biometrics are unavailable to avoid query failures during enrollment reset. This policy is not a
recovery guarantee. Check the
preflight result's `reuseEnforcement` and `timeoutValidation`: iOS reports
provider-process enforcement with provider-configuration-only validation.
The Apple adapter retains a per-key LocalAuthentication context for that interval; native
Keychain metadata does not expose the interval for independent readback. Timed reuse is recent
provider authentication, not consent for issuance, presentation, or another wallet action.

For TS-12 payments, the SDK requests fresh native biometrics for each payment proof
even when this interval is still open. The payment signer is single-use, expires
with the configured interval and closes on completion or cancellation. Ordinary
key operations retain their reuse behavior; the app still owns informed payment consent.

Use the returned ``SigningIdentity/did`` when a verifier flow needs an
explicit wallet DID.
