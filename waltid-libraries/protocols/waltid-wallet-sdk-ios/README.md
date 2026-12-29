<div align="center">
<h1>walt.id OpenID4VC Wallet Swift Facade</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Swift facade for the walt.id mobile wallet SDK.</p>

<a href="https://walt.id/community">
<img src="https://img.shields.io/badge/Join-The Community-blue.svg?style=flat" alt="Join community!" />
</a>
<a href="https://www.linkedin.com/company/walt-id/">
<img src="https://img.shields.io/badge/-LinkedIn-0072b1?style=flat&logo=linkedin" alt="Follow walt_id" />
</a>

  <h2>Status</h2>
  <p align="center">
    <img src="https://img.shields.io/badge/🟢%20Actively%20Maintained-success?style=for-the-badge&logo=check-circle" alt="Status: Actively Maintained" />
    <br/>
    <em>This project is being actively maintained by the development team at walt.id.<br />Regular updates, bug fixes, and new features are being added.</em>
  </p>
</div>

Start with the [mobile wallet guides](https://docs.walt.id/community-stack/mobile-wallet/getting-started) and the [Swift API reference](https://ios-sdk.docs.walt.id/documentation/walletsdk/). Import `WalletSDK` for the wallet actor, Swift types and error handling. `WalletCore` is the implementation dependency for this checkout.

## Holder keys and existing wallets

The SDK creates a P-256 signing key without a DID by default. Set `enableHolderDid` in
`SigningIdentityConfiguration` to create a `did:jwk` for new identities and enable automatic
selection. Additional keys need a separate `didMethod` to register a DID. A proof-bound W3C JWT
credential needs a matching DID. For offers with several configurations, pass the reviewed
choices explicitly. On retry, repeat those choices to reuse the accepted keys.

Use a fresh wallet ID for this development SDK. Alpha01 databases require a DID and cannot
be opened here. Keep the existing installation and backups separate. Recovery only lists
current-format records, and credentials may need to be reissued.

## Add the SDK

Use macOS, Xcode and an iOS app targeting 18.5 or later. From the Identity root, assemble the local binary for the same checkout as the Swift package.

```sh
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
```

In Xcode, add `waltid-libraries/protocols/waltid-wallet-sdk-ios` as a local package. SwiftPM finds `WalletCore.xcframework` in the sibling Kotlin module’s `build/XCFrameworks/release` directory.

### Choosing Swift package products

Link `WalletSDK` in a single executable. For an app with an Identity Document Provider extension, link `WalletSDKShared` in both targets. [Choose products, embedding settings and optional adapters](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#choose-swift-package-products).

The framework includes arm64 device and simulator builds. For Release builds on an Apple silicon simulator, select that simulator and build only its active architecture.

For encrypted transfer between installations, see [Backup and recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery). The holder can restore eligible signed values and request replacements from trusted issuers. Signing keys stay on the original device.

## Open a wallet

Start with fresh storage for the first public release. The SDK cannot upgrade preview wallets. Keep the original installation and its keys if you need that data. Keep the new wallet's app storage, custom keys and stores separate. On iOS, use a separate App Group for shared storage and update the app and extension together.

This first read lists credential cards (an empty array for a new wallet).

<!-- doc-snippet:start swift-open-wallet -->
```swift
import WalletSDK

func storedCards() async throws -> [CredentialSummary] {
    let wallet = try await Wallet()
    let cards: [CredentialSummary]
    do {
        cards = try await wallet.credentialSummaries()
    } catch {
        try? await Task { try await wallet.close() }.value
        throw error
    }
    try await Task { try await wallet.close() }.value
    return cards
}
```
<!-- doc-snippet:end swift-open-wallet -->

For signing, [configure the wallet and its identity](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk). Follow the [issuance](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) and [presentation](https://docs.walt.id/community-stack/mobile-wallet/present-credentials) guides alongside the [compiled Swift example](Tests/WalletSDKTests/WalletJourney.swift). It covers browser callbacks, consent and cleanup.

See [NFC handover and delivery](../waltid-openid4vc-wallet-mobile/docs/proximity.md#nfc-handover-and-delivery) for CardSession eligibility and field loss during a reader tap.

## Transaction history

The open wallet records its own operations. Use [transaction history](https://docs.walt.id/community-stack/mobile-wallet/transaction-history) to review a decision offline or prepare a signed report. The app asks the holder before sharing the report or erasing an entry.

## Contributing

[Build, test and qualify the SDK](../../../docs/mobile-wallet-development.md). The [native iOS demo](../../../waltid-applications/waltid-wallet-demo-ios/README.md) shows the Swift API in an app.

[Apache License 2.0](../../../LICENSE)
