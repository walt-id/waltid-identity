# ``WalletSDKKeychainRecovery``

Store signing identity recovery records in synchronizable Keychain items.

## Overview

Register ``KeychainIdentityRecovery`` when opening the wallet. Use the same namespace and entitled access group on each device. Check that the destination can recover the identity before retiring the source device. A recovery record covers the signing identity. The app must arrange any credential transfer separately.

See [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery) and [Swift package products](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#choose-swift-package-products). Both linkage choices use `import WalletSDKKeychainRecovery`.
