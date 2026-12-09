# Rehearse a mobile Wallet SDK release

> **Alpha for evaluation.** Mobile APIs, binary compatibility and stored wallet formats may change between alphas and before the stable release. Upgrading may require code changes, a fresh wallet and credential reissuance. Keep existing wallet data separate.

Use a clean checkout on macOS with the Android and Apple toolchains from the [development guide](../../docs/mobile-wallet-development.md). Record the commit and tool versions. Build the [Swift package](swift/STAGING.md) separately.

## Stage Maven artifacts

Use a fresh output directory and one version for the wallet and the shared libraries it needs. Keep prereleases separate from normal stack releases. Check that the version is unused before publishing.

```sh
stage="$(mktemp -d)"
./gradlew --no-configuration-cache -PenableAndroidBuild=true -PenableIosBuild=true \
  -Pversion=1.4.0-alpha01 -PwalletStagingRepository="$stage" stageMobileWallet
```

This task writes to the file repository only. The staging property leaves the normal walt.id remote out of the Maven convention. It opts the mobile libraries into publication. Without it, regular stack builds leave them out.

The root artifact is `id.walt.protocols:waltid-openid4vc-wallet-mobile`. The optional modules in that group end in `-custody-enterprise`, `-recovery-blockstore` (Android) and `-recovery-keychain` (iOS). Gradle selects platform artifacts. Stage every variant advertised by the shared modules, including variants outside mobile.

## Check the candidate

1. Inspect Gradle metadata, POMs, dependency versions, notices and hashes. Follow every variant link. Build under neutral paths and inspect Kotlin libraries for embedded local paths. Check that the Android wallet AAR includes its matcher assets. Resolve any mutable transitive dependencies before public release. In particular, the mdoc JVM dependency currently needs a COSE snapshot.
2. Start a standalone Android project with a clean Gradle home. Add Google, Maven Central, the walt.id releases repository and the file repository. Restrict the candidate version to the file repository. Leave out Maven Local and composite builds. The current rehearsal also needs the walt.id snapshots repository restricted to `org.cose:cose-java`.
3. Follow the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) using the exact candidate version. Compile a separate KMP consumer for both iOS targets and Android. Build the demo against the same external modules. Check the resolved runtime graph and run an optimized Android build.
4. Receive a disposable credential, close the process, reopen the wallet, review a request and share it. Confirm the peer accepted just the reviewed disclosures. Exercise dismissal, refusal, retry and interrupted delivery. Record the formats, grants, trust setup and platforms actually exercised.
5. Keep the candidate private until release approval. Provide matching references, notices, limitations and the alpha warning. Repeat installation from the public locations. Never overwrite a published version.
