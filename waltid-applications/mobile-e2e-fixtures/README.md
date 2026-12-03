# Mobile E2E Fixtures

Shared test fixture code for mobile wallet end-to-end tests.

- `kotlin/DemoPayment.kt` supplies the same exact-number, future-dated TS12 acceptance vectors to Android and the JVM service suite without introducing a mobile dependency into the service.
- `ios/WalletPaymentUI.swift` shares live payment review interactions between Compose iOS and native iOS; the paired Swift backend vectors use decimal numbers.
- `ios/TestHelpers/` contains Swift backend helpers used by iOS XCTest targets.
- `ios/IdentityDocumentTests/` contains assertions over the app side of the app/document-provider
  contract: that a demo's namespace resolves to its own App Group and Keychain group, and that a
  wallet opened the way the extension opens it finds the host app's state and signing key. Both
  wallets run in the test host process, so extension-process entitlements are covered by
  `.github/scripts/mobile-ci/verify-ios-identity-document-provider.sh` and by physical-device
  acceptance instead. It is kept out of `TestHelpers/` because that directory is built as a plain
  framework that links neither XCTest nor WalletSDK; these files are compiled directly into each
  demo's test target instead.

Keep these helpers app-neutral. App-specific UI automation belongs in the app test
target that drives the UI.

## Wallet Provider

Run these opt-in journeys on disposable test devices. From the repository root, start the
loopback fixture in a Python environment with `cryptography` installed.

```sh
python3 waltid-applications/mobile-e2e-fixtures/wallet_provider.py
```

Keep it running through each journey. It generates disposable signing keys. The provider
on port 39206 accepts only a public test marker and assigns the unit ID. The issuer on
39207 verifies the provider signature, wallet proof, nonce and attested key before issuing.
The ordinary issuer on 39208 accepts an unattested proof. The console reports each decision.
Use a fresh offer for each attempt. Never supply a real session to this fixture.

### Android Compose

Use a dedicated API 35 or newer emulator with an empty preview wallet. Set `ANDROID_SERIAL`
to that emulator. Build and install the preview app and its instrumentation target.

```sh
project=:waltid-applications:waltid-wallet-demo-compose:androidApp
./gradlew -PenableAndroidBuild=true "$project:assemblePreviewDebug" "$project:assemblePreviewDebugAndroidTest"
apk=waltid-applications/waltid-wallet-demo-compose/androidApp/build/outputs/apk
adb install -r "$apk/preview/debug/androidApp-preview-debug.apk"
adb install -r "$apk/androidTest/preview/debug/androidApp-preview-debug-androidTest.apk"
for port in 39206 39207 39208; do adb reverse tcp:$port tcp:$port; done
journey() {
  adb shell am instrument -w -e walletProviderJourney "$1" \
    -e class id.walt.walletdemo.compose.android.WalletProviderJourneyTest \
    id.walt.wallet.compose.test.test/androidx.test.runner.AndroidJUnitRunner
}
journey setup
adb shell am force-stop id.walt.wallet.compose.test
journey receive
adb shell am force-stop id.walt.wallet.compose.test
journey create
```

Setup selects a custom provider, verifies rejection of an expired session and replaces it in Settings.
Receive opens a cold issuance link. Create opens the production
Credential Manager activity in a fresh process with a controlled framework request. The wallet must
contain both credentials. To include the system picker, add `-e systemPicker true` to the instrumentation arguments
on an emulator with compatible Google Play services. Run `journey none` separately on an
empty test wallet. It must reject the requiring issuer, leave storage empty, then save an
ordinary credential. Each phase skips the other methods. Check the instrumentation
result, including skips. Add `-e capture true` to save selected screens to the app's external
files directory. Review images before sharing.

### Compose iOS and native iOS

Build the local SDK as described in the [mobile guide](../../docs/mobile-wallet-development.md).
In each demo's `iosApp` scheme, run
`iosAppUITests/WalletProviderJourneyTests/testColdOfferAndSessionReplacement` on an iOS 16.4+
simulator. Set `WALLET_PROVIDER_JOURNEY=1` in the **test runner** environment
(`testRunnerEnv` in XcodeBuildMCP). The shared test uses a fresh wallet, selects the named
preset, observes rejection, replaces the session in Settings and accepts a fresh offer after
relaunch. Inspect the receipt assertion and the screenshots in the XCTest result bundle.
