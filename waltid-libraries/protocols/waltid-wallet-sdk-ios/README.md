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

Use `import WalletSDK` in a native iOS app to receive and present credentials. The package wraps the Kotlin core in a Swift actor and exposes Swift models and async operations.

## Add the SDK

Use macOS, Xcode and an iOS app targeting 15.4 or later. From the Identity root, assemble the local binary for the same checkout as the Swift package.

```sh
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
```

In Xcode, add `waltid-libraries/protocols/waltid-wallet-sdk-ios` as a local package. SwiftPM finds `WalletCore.xcframework` in the sibling Kotlin module’s `build/XCFrameworks/release` directory.

### Choosing Swift package products

Link `WalletSDK` in a single executable. For an app with an Identity Document Provider extension, link `WalletSDKShared` in both targets. [Choose products, embedding settings and optional adapters](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#choose-swift-package-products).

## Open a wallet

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

For details, call `try await wallet.credential(id: id)` while the wallet is open. A removed card returns `nil`. [Choose a read for lists, details or full exports](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#list-credentials-and-open-a-detail).

For a signing session, keep the actor open. Default biometric signing requires a physical device with Secure Enclave and enrolled biometrics. Set `NSFaceIDUsageDescription` in the host app for Face ID. [Configure a wallet and initialize its signing identity](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk).

1. [Receive a credential](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials). Call `startIssuance`, show the offer and accept the selected grant. Inspect `IssuanceOutcome` for stored IDs and deferred work. Keep the session ID. If `retry` permits signing, use `pendingIssuanceSigning` to show the remaining requests and ask for fresh approval.
2. [Present a credential](https://docs.walt.id/community-stack/mobile-wallet/present-credentials). Call `previewPresentation`, review the holder’s selection and pass the confirmed review to `submitPresentation`. Deliver any prepared response.

The [compiled Swift journey](Tests/WalletSDKTests/WalletJourney.swift) connects both flows, including browser callbacks, consent and cleanup. Browse the [hosted Swift API reference](https://ios-sdk.docs.walt.id/documentation/walletsdk/) or [generate DocC for this checkout](../../../docs/mobile-wallet-development.md#api-documentation-checks).

For the contracts in this checkout, see the [Wallet actor](Sources/WalletSDK/Wallet.swift), [issuance grants](Sources/WalletSDK/Issuance/IssuanceSession.swift) and [presentation results](Sources/WalletSDK/Presentation/PresentationResult.swift).

## Contributing

[Build, test and qualify the SDK](../../../docs/mobile-wallet-development.md). The [native iOS demo](../../../waltid-applications/waltid-wallet-demo-ios/README.md) shows the Swift API in an app.

[Apache License 2.0](../../../LICENSE)
