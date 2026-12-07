# Signing identity and recovery

Create, reopen and recover the wallet's signing identity through ``Wallet/signingIdentity``.
The service preserves the exact key identifier, public key and optional DID across recovery.
It never replaces a missing key or rebinds existing credentials automatically.

## Overview

### Defaults

Read ``SigningIdentityManager/state()`` first. Reuse the active identity. When the wallet
has none, offer restore before creating one. Use ``SigningIdentityManager/initialize()`` when
a new P-256 / `did:jwk` identity with the primary authorization and no backup is acceptable.

For ``SigningIdentityOperationResult/pending(identityID:action:)``, show the requested action.
Resume to complete local cleanup or retry backup at the original destination. Read state again
after cleanup. Before cancelling setup, save and show any outstanding provider reference.
Cancellation returns that possible reference and removes local setup. A provider copy may remain.
See [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery)
for examples and recovery decisions after an interruption.

To customize the authorization prompt when opening the wallet:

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

For an additional key, use ``Wallet/keyUseAuthorizationPreflight(keyType:policy:)`` with `.walletDefault`
or a specific authorization such as `.explicit(.none)`. For a managed signing identity, request creation options. [Platform requirements and policy choices](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#key-use-authorization).

### Explicit choices

```swift
let identities = await wallet.signingIdentity
switch try await identities.creationOptions(intent: .recoverable) {
case .available(let recommended, let alternatives):
    // Present the public metadata for these SDK-issued choices to the user.
    // Pass the selected, unmodified option to identities.create(_:).
    print(recommended.storage, recommended.providerID as Any, alternatives.count)
case .unavailable(let reasons):
    print(reasons)
}
```

Executable options have no public initializer. The shared lifecycle checks their owner,
current prerequisites and native result again at execution. A hardware-plus-recovery
option is never offered on iOS: Secure Enclave keys cannot be imported on a replacement
device. Recoverable iOS identities use ordinary Keychain or encrypted database signing.
Ordinary Keychain access controls remain distinct from hardware execution.

### Optional providers

For a single executable, add `WalletSDKKeychainRecoveryStatic`. Apps that need the dynamic
adapter can select `WalletSDKKeychainRecovery`. Both products expose the same module.
Register the provider in the wallet configuration.

Use the full access group from the signed app’s Keychain entitlements. Replace the example
prefix and bundle ID. Keep the group and namespace stable on devices that should share
recovery records. A write with the same ID succeeds again only for identical bytes and
the same accessibility setting. Deletion can propagate to other devices.

```swift
import WalletSDK
import WalletSDKKeychainRecovery

let recovery = try KeychainIdentityRecovery(namespace: "my-wallet", accessGroup: "ABCDE12345.com.example.wallet")
let configuration = WalletConfiguration(signingIdentity: .init(recoveryProviders: [recovery]))
```

Apps can replace this integration with ``IdentityRecoveryProvider``. Providers
receive secret bytes and must protect them, scope access, and reject conflicting records.
The SDK verifies local readback before accepting submission. OS acknowledgment does not
prove cloud delivery, restoration on another device, or deletion of other device copies.
Deleting wallet data and deleting provider recovery records are separate actions.

### Optional Enterprise custody

For a single executable, add `WalletSDKEnterpriseCustodyStatic`. The dynamic product is
`WalletSDKEnterpriseCustody`. Import `WalletSDKEnterpriseCustody` for either linkage and
register `EnterpriseIdentityKeyCustodian` in ``SigningIdentityConfiguration/keyCustodians``.
Hosts supply a stable ID for each account and destination, the HTTPS KMS resource and an authorizer
for a body-free request. If an import is unverified, check that account for the exact key ID and
public key before retrying.
Select an option from ``SigningIdentityManager/custodyOptions(identityID:)``
and pass it to ``SigningIdentityManager/copyToCustody(_:)`` to import the original signing key.
The SDK verifies the destination public key and records a public reference. The local key remains
available and recovery status stays unchanged. This integration does not store an identity recovery
record or configure remote signing. The ``SigningIdentityKeyPolicy/backupAndCustodyDisabled`` and
``SigningIdentityKeyPolicy/hardwareGenerated`` policies prohibit custody through the manager.
Disabling backup and custody does not establish physical non-exportability.

### Authorization evidence

``SigningIdentity/authorizationEvidence`` distinguishes native attribute inspection from an SDK
creation record bound to the native entry. iOS access-control flags and ACL-protected accessibility
cannot be independently read back through the public Security API. The SDK rejects unowned keys,
policy changes and replaced native entries. Creation records alone cannot prove hardware origin.

Supported generated Secure Enclave configurations use published stable Signum. Import/export,
explicit access groups, passcode-set-only accessibility and per-key timed reuse use the Apple
Keychain adapter. The choice stays internal and is fixed for each existing key. The same public
configuration and failure types apply to both implementations.

### Scope and assurance

``SigningIdentityKeyPolicy`` expresses application constraints, not EUDI, HAIP or eIDAS
certification. ``IssuanceRequest/keyPolicy`` requires the selected identity to already retain
the requested restriction before issuance starts. A restricted request uses that identity for
every proof, including after reopening. Only general-purpose requests allow separate proof keys
or copies because the wallet lacks equivalent policy evidence for those keys. Imported keys retain imported origin even when a platform supports
hardware execution. Native key evidence is not an OpenID4VCI key-attestation JWT.
Credential synchronization and reissuance remain separate from signing-key recovery.

See the Kotlin SDK's [identity lifecycle guide](https://github.com/walt-id/waltid-identity/blob/main/waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/identity-recovery.md)
for the platform matrix and the versioned recovery record specification.

Missing device credentials produce `deviceCredentialNotSet`, separately from missing biometric
enrollment or cancelled approval. A key configured with passcode-set-only accessibility also has a
passcode-bound ownership record: removing the passcode prevents reopening and further use, even
if native token metadata remains. Enabling a passcode again does not restore the key. Recoverable
keys require explicit recovery from their independent backup; Secure Enclave keys cannot be restored.
