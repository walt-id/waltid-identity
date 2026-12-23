# Wallet migration test issuer

This synthetic OID4VCI issuer and OID4VP verifier run on loopback. Keep one process running for the entire migration. A restart generates a new signing key. The public profile file provisions independent issuer trust in each test wallet. Use Python 3.11 or newer with `cryptography` and `Pillow`.

## Prepare the wallets

From the Identity checkout run the following commands. Reserve port 18740 and use disposable wallets on one Android emulator and two iOS simulator builds.

```sh
python3 -m venv /tmp/wallet-migration-venv
/tmp/wallet-migration-venv/bin/pip install cryptography Pillow
/tmp/wallet-migration-venv/bin/python waltid-applications/mobile-e2e-fixtures/migration/issuer.py --profiles /tmp/wallet-migration-profiles.json --wrpac-anchor /tmp/wallet-history-ca.pem
```

In another terminal, set `ANDROID_SERIAL` to the test emulator and install the preview build. Point the app at the local issuer so requests that need transaction-data profiles can run without the public demo backend.

```sh
adb reverse tcp:18740 tcp:18740
./gradlew -PenableAndroidBuild=true \
  -PwalletMigrationProfilesFile=/tmp/wallet-migration-profiles.json \
  -PwalletHistoryTestCaFile=/tmp/wallet-history-ca.pem \
  -PtransactionDataProfiles.url=http://localhost:18740/transaction-data-profiles \
  :waltid-applications:waltid-wallet-demo-compose:androidApp:installPreviewDebug
./gradlew -PenableIosBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework
```

For both iOS projects, open the `iosApp` scheme in Debug. The native app uses the release WalletCore framework. Set these launch environment variables in each scheme.

| Variable | Value |
| --- | --- |
| `WALLET_MIGRATION_PROFILES` | Contents of `/tmp/wallet-migration-profiles.json` |
| `WALLET_HISTORY_TEST_CA_PEM` | Contents of `/tmp/wallet-history-ca.pem` |
| `WALLET_TEST_HTTP_ORIGIN` | `http://localhost:18740` |
| `TRANSACTION_DATA_PROFILES_URL` | `http://localhost:18740/transaction-data-profiles` |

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

The generated CA authenticates the test verifier. If you restart the fixture, update the Android build and both iOS schemes with the new profiles and CA.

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

Select the emulator in `ANDROID_SERIAL`. If you used the manual setup, stop the issuer and remove its forwarding rule with `adb reverse --remove tcp:18740`. The wrapper starts one issuer for both tests and removes its forwarding rule when it exits.

The SDK test saves three credential types in an encrypted file. The preview app imports it through Android Files, completes reissuance and checks that a second import issues nothing. It then presents the restored PID. If the share sheet fails to open, the report must stay `Prepared`. The test retries the same receipt, checks that cancellation is saved and finishes the deferred issuance.

```sh
/tmp/wallet-migration-venv/bin/python waltid-applications/mobile-e2e-fixtures/migration/with-issuer.py -- \
  sh -ec './gradlew -PenableAndroidBuild=true \
    :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:connectedAndroidDeviceTest \
    -Pandroid.testInstrumentationRunnerArguments.migrationFixture=true \
    -Pandroid.testInstrumentationRunnerArguments.class=id.walt.wallet2.mobile.test.WalletMigrationJourneyTest
  ./gradlew -PenableAndroidBuild=true \
    "-PwalletMigrationProfilesFile=$WALLET_MIGRATION_PROFILES_FILE" \
    "-PwalletHistoryTestCaFile=$WALLET_HISTORY_TEST_CA_FILE" \
    -PtransactionDataProfiles.url=http://localhost:18740/transaction-data-profiles \
    :waltid-applications:waltid-wallet-demo-compose:androidApp:connectedPreviewDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.migrationUi=true \
    -Pandroid.testInstrumentationRunnerArguments.class=id.walt.walletdemo.compose.android.WalletMigrationUiTest'
```

For an SDK-only run, keep the manual fixture and port forwarding active and run the first `./gradlew` command directly. This also produces the encrypted sample for Swift. Run `iosAppTests/WalletIntegrationTests/testMigrationKotlinFileRoundTrip` in the native iOS project with `WALLET_MIGRATION_INTEROP=1` in the **test runner** environment. Rerun that Gradle command with `-Pandroid.testInstrumentationRunnerArguments.migrationReadSwift=true` to authenticate the new Swift export. The in-memory interop endpoints accept a bounded encrypted sample. They disappear when the fixture exits. Both iOS projects also run `iosAppUITests/WalletMigrationUITests/testOnboardingSelectionAndSettingsResume` with the same test-runner environment and file. The tests cover fresh onboarding, cancellation, per-item and history consent, and pending work after relaunch.

### iOS simulator suites

Both demo test bundles include `wallet-migration-reference.json`. The normal suites authenticate this Kotlin-produced document, exercise onboarding consent and resume, and check the Swift re-export without starting a server. The vector contains one signed synthetic visitor pass, two issuer descriptors and one deletion. Its example passphrase and issuer verification key are public. The fixture signer is generated in memory. The visitor pass in this archived example expires in 2100.

To regenerate it, start the fixture using the setup above and add `--public-vector waltid-applications/mobile-e2e-fixtures/migration/wallet-migration-reference.json` to the issuer command. Run `WalletMigrationJourneyTest` against that server. The Kotlin wallet posts its encrypted export and the fixture writes the matching public profiles and example passphrase alongside it. Ordinary live runs generate a fresh passphrase and short-lived credentials.

With `WALLET_MIGRATION_INTEROP=1`, the same iOS tests read a fresh Kotlin export from the running fixture and send the Swift export back for Android to authenticate. Set `WALLET_MIGRATION_INTEROP_URL` in the test-runner environment when the fixture uses a different local port.
