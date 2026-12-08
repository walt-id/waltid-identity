# Module Mobile Wallet SDK

[Add the SDK to your app](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) and use the reference for the same revision. For a native Swift app, use the [WalletSDK reference](https://ios-sdk.docs.walt.id/documentation/walletsdk/).

## Open a wallet

Add `waltid-openid4vc-wallet-mobile` to your Android app or to the Kotlin source set shared by your Android and iOS targets. Use [Wallet](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet/index.html) and [WalletConfiguration](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet-configuration/index.html) in shared code. Import the [open extension](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/open.html) in each platform source set.

```kotlin
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open
```

Call `Wallet.open(context, config)` on Android and `Wallet.open(config)` on iOS. On Android, supply the current activity when an operation needs a prompt. Pass the handle to shared code and finish active work before closing it.

## Follow a wallet operation

Start in `id.walt.wallet2.mobile` and its feature packages. Import shared types directly from the packages linked in the signatures. The mobile dependency brings in these contracts, including results, errors and interfaces your app can implement.

- [Receive credentials](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) with [startIssuance](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet/start-issuance.html). Handle [WalletIssuanceOutcome](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet/id.walt.wallet2.handlers/-wallet-issuance-outcome/index.html) from `id.walt.wallet2.handlers` when continuing the exchange.
- [Check credential status](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status) with [refreshCredentialStatuses](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet/refresh-credential-statuses.html). Follow the result into `id.walt.wallet2.status` and `id.walt.credentials.status`.
- [Present credentials](https://docs.walt.id/community-stack/mobile-wallet/present-credentials) with [previewPresentation](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet/preview-presentation.html). Review disclosures and any `id.walt.wallet2.consent` transaction data before submitting. Check [PresentationResult](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile.presentation/-presentation-result/index.html) for remaining delivery steps.
- [Choose trust policies](https://docs.walt.id/community-stack/mobile-wallet/security) separately for [credential receipt](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet/id.walt.wallet2.issuance/-credential-receipt-trust/index.html) and [verifier identity](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vp-clientidprefix/id.walt.openid4vp.clientidprefix/-client-id-trust-configuration/index.html).
- For the [system picker](https://docs.walt.id/community-stack/mobile-wallet/digital-credentials-api), use the [digital credential adapters](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile.digitalcredentials/index.html) for your platform. For [nearby sharing](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing), start with [startProximityPresentation](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile/-wallet/start-proximity-presentation.html) and configure reader trust.

## Customize storage and recovery

Use [WalletPersistence](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile.persistence/-wallet-persistence/index.html) and the [database key provider](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.persistence.encryption/-database-encryption-key-provider/index.html) for [custom keys and storage](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage). Keep wallet operations on the handle even when your app supplies a store.

For [backup and recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery), register your providers before opening the wallet. Add only the optional modules you use. In the module list, look for the following imports on the corresponding target.

- Android Block Store uses `id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery` from `waltid-openid4vc-wallet-recovery-blockstore`.
- iOS Keychain uses `id.walt.wallet2.recovery.keychain.KeychainIdentityRecovery` from `waltid-openid4vc-wallet-recovery-keychain`.
- Enterprise custody uses `id.walt.wallet2.custody.enterprise.EnterpriseIdentityKeyCustodian` from `waltid-openid4vc-wallet-custody-enterprise`.

The module list also covers independent uses of shared libraries, including server APIs. For mobile integration, rely on the wallet entry points, their linked contracts and the documented adapters. Generated database queries, the underlying schema and `id.walt.wallet2.mobile.swiftinterop` belong to the SDK implementation. Use the wallet and store interfaces for persistence and the Swift package for native Swift calls.
