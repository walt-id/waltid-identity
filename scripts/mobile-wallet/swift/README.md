# Wallet SDK for iOS

> **Alpha for evaluation.** Mobile APIs, binary compatibility and stored wallet formats may change between alphas and before the stable release. Upgrading may require code changes, a fresh wallet and credential reissuance. Keep existing wallet data separate.

Use a fresh installation and disposable credentials. In Xcode add this repository as a package dependency. Select the exact release tag and add `WalletSDK` to a single app. Import `WalletSDK` in Swift. Use the iOS 27.2 simulator for this evaluation. The package declares a 15.4 deployment target, but a linked Signum object was built for 18.5. Earlier runtime support remains unverified. The binary supports arm64 devices and Apple silicon simulators. When building Release for a simulator, select the simulator and build only its active architecture.

For a host and extension, link `WalletSDKShared` in both and embed the shared runtime once in the app. If you need the optional Keychain recovery or Enterprise custody adapters, pair their static products with the single-app configuration and their dynamic products with the shared configuration. Their Swift module names omit the `Static` suffix. SwiftPM resolves the pinned SQLCipher dependency.

Start with a storage check.

```swift
import WalletSDK

func firstOpen() async throws -> [CredentialSummary] {
    let wallet = try await Wallet()
    do {
        let cards = try await wallet.credentialSummaries()
        try await wallet.close()
        return cards
    } catch {
        try? await Task { try await wallet.close() }.value
        throw error
    }
}
```

See the [mobile wallet guides](https://docs.walt.id/community-stack/mobile-wallet/getting-started) for signing setup, receipt and presentation. Check the release notes for qualified scenarios and limitations.
