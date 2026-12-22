# Check the mobile packages

## Maven

Use the candidate commit, JDK 21 and Android SDK 37. Set `repo` to the absolute path of the candidate’s `repository/`. Each build uses a fresh Gradle home and needs network access. Run each Android check on a fresh emulator.

```sh
q=scripts/mobile-wallet/qualification
out=$(mktemp -d)
: "${version:?Set the candidate version}"
"$q/check.sh" android "$repo" "$version" "$out/android"
"$q/journey.sh" android "$out/android" "$serial"
"$q/check.sh" demo "$repo" "$version" "$out/demo"
"$q/journey.sh" demo "$out/demo" "$other_serial"
"$q/check.sh" kmp "$repo" "$version" "$out/kmp"
```

- **Android** builds a standalone app and runs its R8 release APK. It creates a signing identity and checks that reopening the wallet restores it. Both APKs use a test signature.
- **Demo** builds the Compose preview against the Maven packages. Its debug test receives and presents an mdoc using the public walt.id demo services. An outage can interrupt this check.
- **KMP** compiles the account example for Android and links arm64 iOS device and simulator frameworks on [macOS](../../../docs/mobile-wallet-development.md). Linking leaves device behavior and optional services to separate checks.

After publication, use new output directories and append `--public` to each `check.sh` call. Keep the candidate repository for comparison. Compare both Android runtime reports with the originals and repeat the [device checks](../README.md) for changed builds.

## SwiftPM

The [Apple preparation](../prepare-apple.sh) pins a generated commit in a fresh clone. The demo and its local support packages use that commit. The candidate check serves only the staged binary over loopback. The public check uses the permanent release URL. Both require an unsigned device build, the three selected simulator journeys and the expected package revision in the resolved dependencies. Run these checks in disposable Identity exports because they rewrite the demo project and its support package references.

Inspect the app, Identity Document Provider, shared product and Keychain adapter for linkage to the same WalletSDK framework. The release check records which binary defines WalletCore classes. An empty Xcode framework wrapper alone does not indicate a second runtime.

Use the public SwiftPM version tag in a fresh project after publication. Verify both the version and the package commit. Record the actual OS versions, optional product coverage and any separate physical-device evidence.
