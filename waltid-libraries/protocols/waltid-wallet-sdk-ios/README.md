# Swift WalletSDK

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

This first read returns the locally stored credentials (an empty array for a new wallet).

<!-- doc-snippet:start swift-open-wallet -->
```swift
import WalletSDK

func storedCredentials() async throws -> [Credential] {
    let wallet = try await Wallet()
    let credentials: [Credential]
    do {
        credentials = try await wallet.credentials()
    } catch {
        try? await Task { try await wallet.close() }.value
        throw error
    }
    try await Task { try await wallet.close() }.value
    return credentials
}
```
<!-- doc-snippet:end swift-open-wallet -->

For a signing session, keep the actor open. Default biometric signing requires a physical device with Secure Enclave and enrolled biometrics. Set `NSFaceIDUsageDescription` in the host app for Face ID. [Configure a wallet and initialize its signing identity](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk).

1. [Receive a credential](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials). Call `startIssuance`, show the offer and accept the selected grant. Inspect `IssuanceOutcome` for stored IDs and deferred work.
2. [Present a credential](https://docs.walt.id/community-stack/mobile-wallet/present-credentials). Call `previewPresentation`, review the holder’s selection and pass the confirmed review to `submitPresentation`. Deliver any prepared response.

The [compiled Swift journey](Tests/WalletSDKTests/WalletJourney.swift) connects both flows, including browser callbacks, consent and cleanup. Browse the [hosted Swift API reference](https://ios-sdk.docs.walt.id/documentation/walletsdk/) or [generate DocC for this checkout](../../../docs/mobile-wallet-development.md#api-documentation-checks).

For the contracts in this checkout, see the [Wallet actor](Sources/WalletSDK/Wallet.swift), [issuance grants](Sources/WalletSDK/Issuance/IssuanceSession.swift) and [presentation results](Sources/WalletSDK/Presentation/PresentationResult.swift).

## Contributing

[Build, test and qualify the SDK](../../../docs/mobile-wallet-development.md). The [native iOS demo](../../../waltid-applications/waltid-wallet-demo-ios/README.md) shows the Swift API in an app.

[Apache License 2.0](../../../LICENSE)
