# Release the mobile Wallet SDK on Maven

> **Alpha for evaluation.** Mobile APIs, binary compatibility and stored wallet formats may change between alphas and before the stable release. Upgrading may require code changes, a fresh wallet and credential reissuance. Keep existing wallet data separate.

Use one exact version for the SDK and the shared libraries it needs. The entry point is `id.walt.protocols:waltid-openid4vc-wallet-mobile`. The optional modules in that group end in `-custody-enterprise`, `-recovery-blockstore` (Android) and `-recovery-keychain` (iOS). Gradle selects platform artifacts. [Swift package distribution](swift/STAGING.md) is separate.

## Prepare privately

Work from the Identity root on macOS with Python 3.9+, JDK 21 and the [mobile toolchains](../../docs/mobile-wallet-development.md). Follow the [clean build instructions](clean/README.md) to set `WALLET_KLIB_SOURCE_ROOT` for alpha01 and check the host with a short sample. Choose and review the exact commit before staging a full build. Use a fresh output directory outside the checkout and keep it through public verification.

```sh
tools=scripts/mobile-wallet
version=1.4.0-alpha01
out=$(mktemp -d)
repo=$out/build/repository
python3 "$tools/clean/stage.py" --revision "$(git rev-parse HEAD)" --version "$version" --output "$out/build"
python3 "$tools/maven.py" verify "$repo" --version "$version"
python3 "$tools/maven.py" rehearse "$repo" --version "$version" --destination "$out/install"
```

Staging exports committed sources, runs `stageMobileWallet` with a local file destination and scans for developer paths. Only explicit staging enables the additional mobile publications and leaves the normal remote out of the publishing convention. Keep `build.json`, `inventory.sha256` and the repository together. A sample or an incomplete build cannot be published with this tool.

The verifier follows internal dependencies and platform links in POMs and Gradle metadata, including shared variants outside mobile. It checks payloads, checksums and Android matcher assets and notices. Review the inventory and the [project](../../NOTICE.md) and [third-party](../../THIRD-PARTY-NOTICE.md) notices for the actual distribution. Record the inventory SHA-256 printed by the verifier with the source commit and qualification results.

**Install by exact version.** Rehearsal and publication copy only versioned files. Never mirror the staging directory wholesale. Its generated `maven-metadata.xml` files list only this build and would make the alpha the latest release of shared modules. Leave all existing version indexes untouched. Dynamic selectors and version discovery are unsupported for this alpha.

## Qualify the bytes

1. Use `$out/install` as the repository in the [consumer checks](qualification/README.md). Build the standalone Android app, KMP consumer and Compose demo. Check the runtime hashes and run the emulator journey on debug and optimized APKs. Keep the reports with the inventory.
2. Follow the proposed [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) in a separate app. Exercise the demo and the device and browser steps needed for the advertised flows. Check receive, restart, refusal, interruption and sharing against an independent peer. Compare what the holder reviewed with what the verifier accepted. Record the formats, grants, trust setup and platforms exercised.
3. Prepare the exact coordinates, matching source and API references, notices, limitations and alpha warning. Check the impact on released shared libraries. Keep the availability notice accurate until public installation works. Get approval for this specific inventory. Any change to the bytes needs fresh qualification.

### COSE exception for 1.4.0-alpha01

Android inherits `org.cose:cose-java:1.1.1-WALT-SNAPSHOT` through the JVM mdoc library. This is the only approved snapshot. Alongside walt.id releases, add this repository to the consumer settings.

```kotlin
maven("https://maven.waltid.dev/snapshots") {
    content { includeModule("org.cose", "cose-java") }
}
```

Keep the timestamped build available. Record its version and JAR SHA-256 from the runtime reports. The filter limits snapshot resolution to one module but the bytes can still change. Remote checks compare the snapshot JAR with the approved hash. Stop and requalify if it changes. Track the stable replacement in [WAL-1339](https://linear.app/walt-new/issue/WAL-1339).

## Publish only after approval

The destination is [walt.id releases](https://maven.waltid.dev/releases). Confirm with its operator that exact-version writes preserve indexes, including during later maintenance. Require write-once storage or exclusive access for the upload. A server may ignore conditional writes. If these conditions cannot be met, stop and arrange an isolated prerelease repository before proceeding.

Run the read-only preflight. It checks the public COSE dependency, existing indexes and every intended destination path. Allow time for thousands of requests. Check that the version is unused. Supply `MAVEN_USERNAME` and `MAVEN_PASSWORD` through the release environment for the upload only. Set `approved` to the independently reviewed inventory SHA-256.

```sh
python3 "$tools/maven.py" preflight "$repo" --version "$version"
# The next command writes publicly. Stop here until explicitly approved.
python3 "$tools/maven.py" publish "$repo" --version "$version" --approve "$approved"
python3 "$tools/maven.py" check "$repo" --version "$version"
```

Publication rechecks the full build receipt, path scan and destination. It saves the original index hashes beside the receipt in `release-indexes.json` and reads each upload back anonymously. **Publication is not atomic.** On interruption, preserve the directory. Inspect the failure and rerun preflight and publish with `--resume` only for the same approved upload. This accepts byte-identical files and fills gaps. Stop on any mismatch or index change. Involve the repository operator and use a new version for changed artifacts. Never overwrite or delete published versions.

The final read-only check compares all public files and indexes. Repeat consumer checks with `--public` and fresh outputs, then repeat the journeys. Only then mark the package available, update the guide pins and share the tested installation steps.

Run offline tool tests with `python3 -m unittest discover -s scripts/mobile-wallet` and `python3 -m unittest discover -s scripts/mobile-wallet/clean`.
