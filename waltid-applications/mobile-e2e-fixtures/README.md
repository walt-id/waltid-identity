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

The Enterprise mobile jobs run these journeys against an in-memory Enterprise Wallet
Provider and a separate issuer. The issuer requires both wallet-instance and proof-key
attestation and trusts the test provider's temporary certificate chain. The fixture
creates a session scoped to activation and minting. No deployed service or build-time
token is needed.

From a coordinated checkout, run the matching task in the unified build root.

```sh
./gradlew :waltid-enterprise-integration-tests:enterpriseAndroidMobileIntegrationTest --no-configuration-cache
./gradlew :waltid-enterprise-integration-tests:enterpriseIosMobileIntegrationTest --no-configuration-cache
```

- **Android Compose** uses a disposable API 37 emulator with Google Play services and
  Chrome. The driver installs the production debug APKs on a clean emulator and runs
  each entry point in a fresh process. Opting out must block the requiring issuer and
  allow ordinary issuance. A custom provider must reject an invalid session. After
  replacement in Settings, both a cold offer link and the system Credential Manager
  picker must save credentials. Set `WALLET_SCREENSHOTS` to a local directory for captures.
- **Compose iOS and native iOS** share a UI test. Each simulator selects a preset,
  checks Back, replaces a rejected session and opens a fresh offer after termination.
  Both jobs require the journey in their XCTest results.

Keep fixture credentials, offers and raw diagnostics private. Review captures before sharing.
