# Release the mobile Wallet SDK on Maven

> **Alpha for evaluation.** Mobile APIs, binary compatibility and stored wallet formats may change between alphas and before the stable release. Upgrading may require code changes, a fresh wallet and credential reissuance. Keep existing wallet data separate.

Use one exact version for the SDK and the shared libraries it needs. The entry point is `id.walt.protocols:waltid-openid4vc-wallet-mobile`. The optional modules in that group end in `-custody-enterprise`, `-recovery-blockstore` (Android) and `-recovery-keychain` (iOS). Gradle selects platform artifacts. Swift package distribution is separate.

## Release from GitHub Actions

Follow the [two manual steps](CI.md) to build a candidate and publish its approved inventory. The same [consumer checks](qualification/README.md) run against the candidate and public Maven.

Local and CI builds both produce a `repository/` containing only versioned files, a receipt and a SHA-256 inventory. Install by exact version. Publishing module indexes could change what existing apps resolve.

Before approval, check the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) in a fresh app. Confirm a real browser return, reopen the saved credential, cancel and approve device signing, and compare the disclosed fields with the verifier result. Record the formats, grants, trust setup and platforms exercised. Review notices and dependencies for the actual app.

## COSE exception for 1.4.0-alpha01

Android inherits `org.cose:cose-java:1.1.1-WALT-SNAPSHOT` through the JVM mdoc library. This is the only approved snapshot. Alongside walt.id releases, add this repository to the consumer settings.

```kotlin
maven("https://maven.waltid.dev/snapshots") {
    content { includeModule("org.cose", "cose-java") }
}
```

Keep the timestamped build available. Record its version and JAR SHA-256 from the runtime reports. The filter limits snapshot resolution to one module but the bytes can still change. Remote checks compare the snapshot JAR with the approved hash. Stop and requalify if it changes. Track the stable replacement in [WAL-1339](https://linear.app/walt-new/issue/WAL-1339).

## Private rehearsal

On macOS, select Xcode and set `JAVA_HOME` (JDK 21) and `ANDROID_HOME`. From the repository root, choose a new output directory outside the checkout.

```sh
python3 -m unittest discover -s scripts/mobile-wallet
python3 scripts/mobile-wallet/stage.py --revision "$(git rev-parse HEAD)" \
  --version "${version:?Set the candidate version}" --output "$HOME/wallet-$version"
```

Staging exports the commit to a neutral path and downloads dependencies afresh. Kotlin can copy source paths from inline functions, so the build reads the original checkout path from the serialization dependency and makes those paths relative. The archive scan rejects known home directory markers. Keep the receipt, inventory and repository together.
