<div align="center">
  <h1>iOS Keychain recovery</h1>
  <p>by <a href="https://walt.id">walt.id</a></p>
  <p>Optional signing identity recovery for the mobile wallet on iOS.</p>
</div>

Optional integration for the mobile wallet identity lifecycle. The base SDK does not depend on or register this provider.

Register `KeychainIdentityRecovery(namespace)` in `SigningIdentityConfiguration.recoveryProviders`. Signing keys and synchronizable recovery records use separate accessibility settings. Swift apps import the `WalletSDKKeychainRecovery` module. Select its [static or dynamic product](../waltid-wallet-sdk-ios/README.md#choosing-swift-package-products) for your app layout.

Local OS acceptance does not prove cloud delivery or availability on another device.
See the [identity recovery guide](../waltid-openid4vc-wallet-mobile/docs/identity-recovery.md) for configuration, security boundaries and the replaceable provider contract.
