# Release the mobile Wallet SDK

> **Alpha for evaluation.** Mobile APIs, binary compatibility and stored wallet formats may change between alphas and before the stable release. Upgrading may require code changes, a fresh wallet and credential reissuance. Keep existing wallet data separate.

Use one exact version for the SDK and the shared libraries it needs. The entry point is `id.walt.protocols:waltid-openid4vc-wallet-mobile`. The optional modules in that group end in `-custody-enterprise`, `-recovery-blockstore` (Android) and `-recovery-keychain` (iOS). Gradle selects platform artifacts. Native iOS integrations use the [Swift package](https://github.com/walt-id/waltid-wallet-sdk-ios). Both iOS paths require iOS 18.5 or later. The optional Identity Document Provider requires iOS 26.

## Release from GitHub Actions

Follow the [two manual steps](CI.md) to build a candidate and publish its approved inventory. The same [consumer checks](qualification/README.md) run against the candidate and public Maven.

Local and CI builds both produce a `repository/` containing only versioned files, a receipt and a SHA-256 inventory. Install by exact version. Publishing module indexes could change what existing apps resolve.

Before approval, check the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) in a fresh app. Confirm a real browser return, reopen the saved credential, cancel and approve device signing, and compare the disclosed fields with the verifier result. Record the formats, grants, trust setup and platforms exercised. Review notices and dependencies for the actual app.

## COSE exception for evaluation alphas

If the staged graph still requires `org.cose:cose-java:1.1.1-WALT-SNAPSHOT`, use this exact filter alongside walt.id releases. Omit the repository when the graph is clean.

```kotlin
maven("https://maven.waltid.dev/snapshots") {
    content { includeVersion("org.cose", "cose-java", "1.1.1-WALT-SNAPSHOT") }
}
```

Only build `20250317.122639-2` and JAR SHA-256 `f69dbdabcf8ead0b78d6d36098538f0febbfa38b07114b1965816741b671419e` qualify. The filter alone cannot pin mutable bytes. Maven checks the selected build and JAR, and the Android runtime reports verify both again. Record the decision for each cut in [WAL-1970](https://linear.app/walt-new/issue/WAL-1970). Stop and requalify on any change. Retire this workaround once the published metadata and consumers are clean.

## Private rehearsal

On macOS, select Xcode and set `JAVA_HOME` (JDK 21) and `ANDROID_HOME`. From the repository root, choose a new output directory outside the checkout.

```sh
python3 -m unittest discover -s scripts/mobile-wallet
python3 scripts/mobile-wallet/stage.py --revision "$(git rev-parse HEAD)" \
  --version "${version:?Set the candidate version}" --output "$HOME/wallet-$version"
bash scripts/mobile-wallet/prepare-apple.sh "$version" "$(git rev-parse HEAD)" \
  "$HOME/wallet-$version/apple" walt-id/waltid-wallet-sdk-ios
```

Staging exports the commit to a neutral path and downloads dependencies afresh. Kotlin can copy source paths from inline functions, so the build reads the original checkout path from the serialization dependency and makes those paths relative. The archive scan rejects known home directory markers. Keep the receipt, inventory and repository together.

The Apple step needs Xcode 27.2 and an iPhone 17 simulator with the [iOS version pinned for CI](../../.github/ci/ios-simulator-version). It uses a fresh export and a disposable distribution clone. It creates a local Git bundle of the proposed SwiftPM commit, the production ZIP, a versioned Dokka and DocC archive and a test summary. The demo checks contact the public demo services using disposable data. Neither script pushes, tags or publishes.

The distributed static libraries omit debug and local symbols and Swift source locations. Packaging compares exported symbols before and after stripping each slice. The path scan recognizes the upstream OpenSSL resource defaults embedded in the binary. Other home or temporary build paths stop packaging. The original framework stays available for DocC.
