# ``WalletSDKEnterpriseCustody``

Import a copy of an exportable signing identity key into a walt.id Enterprise KMS.

## Overview

Register ``EnterpriseIdentityKeyCustodian`` with the destination and your app's authorization callback. Show the destination and obtain the holder's approval before import. The KMS receives private key material. Local deletion leaves that copy under the KMS operator's control.

See [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery) and [Swift package products](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#choose-swift-package-products). Both linkage choices use `import WalletSDKEnterpriseCustody`.
