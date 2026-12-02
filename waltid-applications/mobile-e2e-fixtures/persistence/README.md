# Wallet persistence QA

Use synthetic wallets on a disposable emulator or simulator. The Android release host uses system SQLite in credential-encrypted, app-private, no-backup storage. The Swift host uses system SQLite, complete file protection and backup exclusion. The standard consumers use the same application code and the SDK-managed SQLCipher database. The loopback issuer issues a fresh holder-bound PID and checks the issuer signature, original holder key, nonce, audience, disclosure hash and disclosed given name on presentation.

Set `QA` to this directory's absolute path, `OUT` to a new output directory, and `ANDROID_SERIAL` to the disposable emulator. The [migration fixture](../migration/README.md) uses Python 3.11 or newer with `cryptography` and `Pillow`. Run Gradle commands from the Identity repository root.

The [qualification receipt](qualification.json) records the release inputs, downloaded dependencies, distributed and installed binaries, and completed scenarios.

## Build and inspect

The Android `wallet-mobile` job runs both optimized Maven consumers. With a disposable emulator selected by `ANDROID_SERIAL`, the Android SDK in `ANDROID_HOME`, and the fixture Python in `MIGRATION_PYTHON`, run `bash .github/scripts/mobile-ci/run-android-wallet-persistence.sh "$OUT"` to reproduce it. CI uploads the dependency downloads, per-ABI inspection and issue/restart/present results as `android-wallet-persistence`.

The Android fixture generates a temporary signing key for each APK set and deletes it after packaging. Each journey starts with a fresh install of the synthetic app (`id.walt.persistence.consumer`) on the selected emulator. It keeps that installation and its wallet data through all process restarts in the journey.

The Swift bridge job runs the same journey for both Swift packages. For each package it also builds a device archive with `--with-adapters` and checks that the app, extension, Keychain recovery and Enterprise custody share one runtime. It compares all four archived Swift interfaces with the same baseline and uploads `swift-wallet-persistence`.

Supply the Gradle distribution named by the repository wrapper, a file containing bundletool's Java classpath and the Android SDK aapt2 executable. A classpath file can contain just the absolute path to the matching bundletool-all JAR. The Apple probes require Xcode, XcodeGen, XcodeBuildMCP and a booted arm64 simulator. The release probes use empty, independent consumer caches and a single staging repository.

```sh
python3 "$QA/stage-android.py" "$OUT/maven"
for mode in builtin host; do
  python3 "$QA/release-android.py" "$mode" --repository "$OUT/maven" --output "$OUT/android-$mode" \
    --gradle "$GRADLE" --bundletool-classpath "$BUNDLETOOL_CP" --aapt2 "$AAPT2"
done
./gradlew -PenableIosBuild=true --max-workers=1 \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile-core:assembleWalletCoreReleaseXCFramework \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework
for mode in builtin host; do
  python3 "$QA/release-ios.py" "$mode" --output "$OUT/ios-$mode" --simulator "$SIMULATOR_UDID"
done
```

Each output directory contains the resolution log, download inventory and `inspection.json`. Inspect the Android bundle, split APKs and ABI-specific sizes. Inspect both Apple framework slices, the entire device archive and its link maps. SQLCipher must be detectable on the built-in path and absent on the host path. System SQLite is expected in the host sample.

## Receive, interrupt and present

Start the controlled issuer in a separate terminal. The profile file contains the fixture's public trust configuration.

```sh
python3 "$QA/../migration/issuer.py" --port 18760 --profiles "$OUT/release-profiles.json"
```

```sh
adb -s "$ANDROID_SERIAL" reverse --no-rebind tcp:18760 tcp:18760
for mode in host builtin; do
  python3 "$QA/exercise-android.py" --device "$ANDROID_SERIAL" --apks "$OUT/android-$mode/delivered.apks" \
    --bundletool-classpath "$BUNDLETOOL_CP" --output "$OUT/android-$mode/journey.json"
done
```

The driver force-stops the application with its wallet open after issuance, verifies one credential on relaunch, submits its holder proof and verifies erasure on a subsequent launch. Each successful run adds one PID and one acceptance to the issuer's counters. Run the native Swift driver against the same issuer after the Android drivers finish. The verifier counters belong to this fixture process.

```sh
for mode in host builtin; do
  python3 "$QA/exercise-ios.py" "$mode" --simulator "$SIMULATOR_UDID" --release "$OUT/ios-$mode"
done
```

The Swift driver installs the release app, terminates it after each operation and checks one accepted presentation. The host configuration also exercises async reads and writes, cancellation, a thrown locked-store error, conditional rollback and wallet-scoped erasure. On either release app, tap **Share** and choose **Wallet storage check**. Expect **Sharing checked** after the action extension opens the same identity and observes the foreground grant policy. The generated Xcode scheme includes `SharingUITests` for this check. To inspect optional key recovery and custody products in the same app and extension, repeat the host archive with `release-ios.py host --with-adapters` in another empty output directory.

## Upgrade an encrypted wallet in place

Build the following task in a detached checkout of the supported baseline and again in the candidate checkout. Use the candidate's absolute init-script path for both. Both builds need the same Android test signing identity. The fixtures support the pre-public-API factory on `a036db6e9809a33a22edcc615ecca0efa143142d` and the public API on `b0171cd4ebee4e6376c771cbbff06d8c9f76022a`.

```sh
./gradlew -PenableAndroidBuild=true -PenableIosBuild=false -I "$QA/upgrade.init.gradle" \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleAndroidDeviceTest
python3 "$QA/upgrade-android.py" --device "$ANDROID_SERIAL" --seed-apk "$SEED_APK" \
  --candidate-apk "$CANDIDATE_APK" --output "$OUT/upgrade.json"
```

Use the Android device-test APK under the mobile module's `build/outputs/apk` in each checkout. The driver compares the application UID and reopens the seed under its original path and key. The candidate verifies the DID, holder key, issuer signature, stored pending record and status revision, then erases the disposable wallet.

For an iOS in-place upgrade, build the standard release XCFramework in the public-API baseline checkout, then use its actual Swift package and the candidate's staged standard package. Keep the issuer running and serialize this test with the presentation drivers.

```sh
python3 "$QA/upgrade-ios.py" --baseline "$BASELINE_CHECKOUT" --candidate "$OUT/ios-builtin/package" \
  --simulator "$SIMULATOR_UDID" --output "$OUT/ios-upgrade"
```

Both builds use the same bundle ID. Before candidate open, the driver compares the original encrypted bytes at the same app-relative database path and the protected witness. iOS can reassign the sandbox directory UUID during an update. The candidate checks the original DID, credential, pending issuance session and foreground status grant, presents to the verifier using the original binding and erases the wallet.

## Resume a selected import and erase one of two wallets

Install the candidate device-test APK. The migration suite creates the source data, selects items and history, closes the destination during an issuer visit and again after the offer returns. It checks the same session on reopen, the issuer's exact PID/badge counts, consent, ordering and duplicate suppression. The conformance suite opens an unrelated wallet and a second handle to the first. Erasure must fail while the peer is open, succeed after close and leave the other identity usable.

```sh
adb -s "$ANDROID_SERIAL" install -r "$CANDIDATE_APK"
python3 "$QA/../migration/with-issuer.py" --port 18761 --serial "$ANDROID_SERIAL" -- \
  adb -s "$ANDROID_SERIAL" shell am instrument -w -e migrationFixture true -e migrationPort 18761 \
  -e class id.walt.wallet2.mobile.test.WalletMigrationJourneyTest \
  id.walt.wallet2.mobile.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am instrument -w \
  -e class id.walt.wallet2.mobile.test.PersistenceConformanceTest \
  id.walt.wallet2.mobile.test/androidx.test.runner.AndroidJUnitRunner
```


To run the cross-platform import, keep the issuer on 18760. Produce the synthetic portable file on Android and use it in the release Swift apps. Each Swift operation terminates the app. The driver checks that the returned offer retains its original session, one issuer replacement arrives, two selected credentials survive and one history entry is restored.

```sh
adb -s "$ANDROID_SERIAL" shell am instrument -w -e migrationFixture true -e migrationPort 18760 \
  -e class 'id.walt.wallet2.mobile.test.WalletMigrationJourneyTest#moveToFreshWalletAndReissuePidFirst' \
  id.walt.wallet2.mobile.test/androidx.test.runner.AndroidJUnitRunner
for mode in host builtin; do
  python3 "$QA/exercise-ios.py" "$mode" --interop --simulator "$SIMULATOR_UDID" --release "$OUT/ios-$mode"
done
```

For authorization, deferred issuance and the staged-save checkpoint, run `PersistenceContinuationTest` alongside `WalletMigrationJourneyTest` in the device-test command on port 18761. It exercises both backends and checks the issuer counters after reopening. `PersistenceConformanceTest` also starts a separate Android process and kills it after database unlink to verify key-provider cleanup on the next open.
