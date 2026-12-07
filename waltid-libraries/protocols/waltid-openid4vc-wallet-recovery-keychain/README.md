# iOS Keychain recovery

Optional integration for the mobile wallet identity lifecycle. The base SDK does not depend on or register this provider.

Register `KeychainIdentityRecovery(namespace, accessGroup)` in `SigningIdentityConfiguration.recoveryProviders`. Signing keys and synchronizable recovery records use separate accessibility settings. Swift apps import the `WalletSDKKeychainRecovery` module. Select its [static or dynamic product](../waltid-wallet-sdk-ios/README.md#choosing-swift-package-products) for your app layout.

Local OS acceptance does not prove cloud delivery or availability on another device.
See [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery) for registration, protection, receipts and retry decisions.
