# Check the Maven packages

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
