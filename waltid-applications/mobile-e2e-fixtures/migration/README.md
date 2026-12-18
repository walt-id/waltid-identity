# Wallet migration test issuer

This synthetic OID4VCI issuer and OID4VP verifier run on loopback. Keep one process running for the entire migration. A restart generates a new signing key. The public profile file provisions independent issuer trust in each test wallet. Use Python 3.11 or newer with `cryptography` and `Pillow`.

## Prepare the wallets

From the Identity checkout run the following commands. Reserve port 18740 and use disposable wallets on one Android emulator and two iOS simulator builds.

```sh
python3 -m venv /tmp/wallet-migration-venv
/tmp/wallet-migration-venv/bin/pip install cryptography Pillow
/tmp/wallet-migration-venv/bin/python waltid-applications/mobile-e2e-fixtures/migration/issuer.py --profiles /tmp/wallet-migration-profiles.json --wrpac-anchor /tmp/wallet-history-ca.pem
```

In another terminal select the test Android emulator in `ANDROID_SERIAL`, forward the fixture, and install the preview debug host. For each iOS project open its `iosApp` scheme in Debug and set the **WALLET_MIGRATION_PROFILES** launch environment variable to the **contents** of the generated public JSON file. Set **WALLET_TEST_HTTP_ORIGIN** to `http://localhost:18740` in each Debug launch environment so the SDK accepts this exact loopback issuer. The native project consumes the release WalletCore framework.

```sh
adb reverse tcp:18740 tcp:18740
./gradlew -PenableAndroidBuild=true -PwalletMigrationProfilesFile=/tmp/wallet-migration-profiles.json -PwalletHistoryTestCaFile=/tmp/wallet-history-ca.pem :waltid-applications:waltid-wallet-demo-compose:androidApp:installPreviewDebug
./gradlew -PenableIosBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework
```

Use `waltid-applications/waltid-wallet-demo-compose/iosApp/iosApp.xcodeproj` for Compose iOS and `waltid-applications/waltid-wallet-demo-ios/iosApp/iosApp.xcodeproj` for native SwiftUI. Use the same build on both sides. Start each installation with a fresh wallet ID, database and key namespace. Choose **No Wallet Provider** for this loopback issuer. Give the source a signing identity. On the destination, you can import before finishing signing-key setup. Use simulator clones or separate test app installations to keep source and destination independent.

Open each URL in the source device's browser and follow **Open credential offer**. Accept in the wallet's normal receive screen. The visitor pass carries a selectively disclosed given name. The PID and staff badge are bound to the source holder. Issue one additional visitor pass, then delete the extra from its details screen to record a transaction. Use **Settings → Import and export** to export. Select the visitor pass and leave history included. On the destination, consent to history separately after unlocking the encrypted file.

## Manual smoke checklist

1. On each host, save a file through the system picker, then cancel a second save. Check the first file still opens. Export a copy with history off and confirm it contains the same selected pass and zero transactions.
2. On another installation, choose a signing-key backup if available. Open **Import wallet data** during setup. Try a wrong passphrase, retry, select the pass and back out. Check that the signing-key choice is unchanged. Reopen the file and check that credential and history selections are clear.
3. Select the pass, PID, badge and history. Finish setup and reopen the same build. Check the pass is available and the PID is the first pending request. Finish both issuer requests and present the visitor pass.
4. Import the original again. Check the existing value is skipped, the history count is unchanged and no issuer call repeats. Delete the pass, reopen the wallet, select the pass again from the original and confirm a fresh restore.
5. Exercise Android to iOS and back. Record the build, platform and whether the system picker or test injection supplied the file. Repeat picker checks on physical Android before release.

| Fixture service | Credential |
| --- | --- |
| `http://localhost:18740/service/pass` | Transferable visitor pass |
| `http://localhost:18740/service/pid` | Device-bound test PID |
| `http://localhost:18740/service/badge` | Device-bound staff badge |

For a selected restore request, use **Visit issuer**, follow **Open credential offer** to return to ordinary issuance. The host can also accept the service's copied offer through **Credential offer from issuer** and **Review issuer offer**. Complete the normal issuance consent screen. `http://localhost:18740/counts` shows successful issued types in order and verified presentations. To present the restored visitor pass, open `http://localhost:18740/verify`, choose **Present given name**, and approve the request.

## Transaction history and reporting

Use the preview Android build with `-PwalletHistoryTestCaFile=/tmp/wallet-history-ca.pem` alongside the migration profile property. For both debug iOS schemes set the launch environment variable `WALLET_HISTORY_TEST_CA_PEM` to the contents of the public PEM file produced by the same issuer process. The generated CA authenticates this disposable verifier. Each fixture restart requires provisioning the new CA.

With the issuer still running, exercise the signed-request dashboard in each real iOS demo. Set `SIMULATOR_UDID` to a booted disposable iPhone and run the following from Identity. The UI test configures the loopback issuer and trust anchor, deselects birth date, checks which fields the verifier received, cancels the receipt handoff and verifies erasure after restarting.

```sh
for demo in waltid-wallet-demo-ios waltid-wallet-demo-compose; do
  TEST_RUNNER_WALLET_HISTORY_FIXTURE_URL=http://127.0.0.1:18740 xcodebuild test \
    -project "waltid-applications/$demo/iosApp/iosApp.xcodeproj" -scheme iosApp -configuration Debug \
    -destination "platform=iOS Simulator,id=$SIMULATOR_UDID" -parallel-testing-enabled NO \
    -only-testing:iosAppUITests/WalletHistoryReportingE2ETests
done
```

1. Open `http://localhost:18740/service/mixed`. Select one PID and one staff badge. The issuer returns the PID immediately and defers the badge. Restart the wallet, open the Home clock and open the issuance entry. Following **View pending issuance** leaves the counters at `/counts` unchanged. After the displayed retry interval, explicitly finish in Pending and check that both exact saved cards appear on the original entry.
2. Get the signed request with `curl -fsS http://localhost:18740/history/presentation`. Open the returned `request` URL in the wallet. The first claim set includes birth date. Deselect it before sharing. The independent verifier decodes given name, family name and the age-over-18 proof. Compare the `fields` response at `/history/result/{state}` with the wallet’s sharing detail. The verified organization is **Synthetic History Verifier**, **NTRAT-QA-1166**, Austria. Repeat with `/history/mismatched-client` and check unavailable identity.
3. Prepare a report and review its excerpt. Cancel sharing once, then use an explicitly chosen local destination. Export the publicly enrolled receipt key separately and run `node scripts/e2e/verify-wallet-receipt.mjs trusted-public.jwk receipt.jws`. A modified signature or different trusted key fails. Export the encrypted log with history selected, purge the original and check the next export and the reopened wallet.

## Automated wallet journey

With port 18740 free and an Android emulator selected, the wrapper starts a fresh fixture, forwards the device and cleans up both resources. The connected wallet-mobile CI phase runs the same test.

```sh
/tmp/wallet-migration-venv/bin/python waltid-applications/mobile-e2e-fixtures/migration/with-issuer.py -- ./gradlew -PenableAndroidBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:connectedAndroidDeviceTest -Pandroid.testInstrumentationRunnerArguments.migrationFixture=true -Pandroid.testInstrumentationRunnerArguments.class=id.walt.wallet2.mobile.test.WalletMigrationJourneyTest
```

To run the source-to-onboarding journey locally in one invocation, use the same isolated preview emulator and the same wrapper. The first Gradle command below issues the three credential types and publishes the encrypted file to the ephemeral fixture. The second opens it through Android Files, cancels a review, selects the credentials and history, visits both issuers, reopens the wallet, verifies that repeat import leaves the issuance count unchanged, and presents the restored disclosure.

```sh
/tmp/wallet-migration-venv/bin/python waltid-applications/mobile-e2e-fixtures/migration/with-issuer.py -- \
  sh -ec './gradlew -PenableAndroidBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:connectedAndroidDeviceTest -Pandroid.testInstrumentationRunnerArguments.migrationFixture=true -Pandroid.testInstrumentationRunnerArguments.class=id.walt.wallet2.mobile.test.WalletMigrationJourneyTest
  ./gradlew -PenableAndroidBuild=true "-PwalletMigrationProfilesFile=$WALLET_MIGRATION_PROFILES_FILE" :waltid-applications:waltid-wallet-demo-compose:androidApp:connectedPreviewDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.migrationUi=true -Pandroid.testInstrumentationRunnerArguments.class=id.walt.walletdemo.compose.android.WalletMigrationUiTest'
```

For cross-platform testing, keep the manual fixture running and use the Gradle command directly. The journey produces a synthetic encrypted file for Swift. Run `iosAppTests/WalletIntegrationTests/testMigrationKotlinFileRoundTrip` in the native iOS project with `WALLET_MIGRATION_INTEROP=1` in the **test runner** environment. Rerun the Android test with `-Pandroid.testInstrumentationRunnerArguments.migrationReadSwift=true` to authenticate the new Swift export. The in-memory interop endpoints accept a bounded encrypted sample. They disappear when the fixture exits. Both iOS projects also run `iosAppUITests/WalletMigrationUITests/testOnboardingSelectionAndSettingsResume` with the same test-runner environment and file. The tests cover fresh onboarding, cancellation, per-item and history consent, and pending work after relaunch.

### iOS simulator suites

Both demo test bundles include `wallet-migration-reference.json`. The normal suites authenticate this Kotlin-produced document, exercise onboarding consent and resume, and check the Swift re-export without starting a server. The vector contains one signed synthetic visitor pass, two issuer descriptors and one deletion. Its example passphrase and issuer verification key are public. The fixture signer is generated in memory. The visitor pass in this archived example expires in 2100.

To regenerate it, start the fixture using the setup above and add `--public-vector waltid-applications/mobile-e2e-fixtures/migration/wallet-migration-reference.json` to the issuer command. Run `WalletMigrationJourneyTest` against that server. The Kotlin wallet posts its encrypted export and the fixture writes the matching public profiles and example passphrase alongside it. Ordinary live runs generate a fresh passphrase and short-lived credentials.

With `WALLET_MIGRATION_INTEROP=1`, the same iOS tests read a fresh Kotlin export from the running fixture and send the Swift export back for Android to authenticate. Set `WALLET_MIGRATION_INTEROP_URL` in the test-runner environment when the fixture uses a different local port.
