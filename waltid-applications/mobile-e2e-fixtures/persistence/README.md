# Wallet persistence QA

Use synthetic wallets on a disposable emulator or simulator. The Android release host uses system SQLite in credential-encrypted, app-private, no-backup storage. The Swift host uses system SQLite, complete file protection and backup exclusion. The standard consumers use the same application code and the SDK-managed SQLCipher database. The loopback issuer issues a fresh holder-bound PID and checks the issuer signature, original holder key, nonce, audience, disclosure hash and disclosed given name on presentation.

Set `QA` to this directory's absolute path, `OUT` to a new output directory, and `ANDROID_SERIAL` to the disposable emulator. Use Python with the migration fixture's Cryptography and Pillow dependencies. Run Gradle commands from the Identity repository root.

## Build and inspect

Supply the Gradle distribution named by the repository wrapper, a file containing bundletool's Java classpath and the Android SDK aapt2 executable. The release probes use empty, independent consumer caches and a single staging repository.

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

The driver force-stops the application with its wallet open after issuance, verifies one credential on relaunch, submits its holder proof and verifies erasure on a subsequent launch. Each successful run adds one PID and one acceptance to the issuer's counters. On the iOS release simulator app, tap **Receive**, terminate the app, relaunch, tap **Count**, **Present** and **Erase**. Expect one credential, one accepted presentation and zero credentials after erasure.

## Upgrade an encrypted wallet in place

Build the following task in a detached checkout of the supported baseline and again in the candidate checkout. Use the candidate's absolute init-script path for both. Both builds need the same Android test signing identity. The fixtures support the pre-public-API factory on `a036db6e9809a33a22edcc615ecca0efa143142d` and the public API on `b0171cd4ebee4e6376c771cbbff06d8c9f76022a`.

```sh
./gradlew -PenableAndroidBuild=true -PenableIosBuild=false -I "$QA/upgrade.init.gradle" \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleAndroidDeviceTest
python3 "$QA/upgrade-android.py" --device "$ANDROID_SERIAL" --seed-apk "$SEED_APK" \
  --candidate-apk "$CANDIDATE_APK" --output "$OUT/upgrade.json"
```

Use the Android device-test APK under the mobile module's `build/outputs/apk` in each checkout. The driver compares the application UID and reopens the seed under its original path and key. The candidate verifies the DID, holder key, issuer signature, stored pending record and status revision, then erases the disposable wallet.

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
