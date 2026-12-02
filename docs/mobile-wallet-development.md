# Mobile Wallet Development Guide

This guide is for contributors working on the native mobile wallet SDK, demo apps, and mobile integration tests in this repository. It covers the local setup decisions that are easy to miss before opening the project in an IDE or running platform-specific builds.

## Project map

| Goal | Start here |
|------|------------|
| Shared mobile wallet API | [waltid-openid4vc-wallet-mobile](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/README.md) |
| Native iOS Swift API | [WalletSDK](../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md) |
| Mobile persistence | [waltid-openid4vc-wallet-persistence-mobile](../waltid-libraries/protocols/waltid-openid4vc-wallet-persistence-mobile/README.md) |
| Compose demo app | [waltid-wallet-demo-compose](../waltid-applications/waltid-wallet-demo-compose/README.md) |
| iOS demo app | [waltid-wallet-demo-ios](../waltid-applications/waltid-wallet-demo-ios/README.md) |
| Mobile cryptography | [Crypto2](../waltid-libraries/crypto/waltid-crypto2/README.md) and [Signum](../waltid-libraries/crypto/waltid-crypto2-signum/README.md) |

### SDK source layout

The [Kotlin package map](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/README.md#package-map)
and [Swift source map](../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md#source-map)
lead to the wallet entry point and each feature. Keep a feature's public contract first in
its file or type, followed by internal integrations and private helpers. Keep related overloads
together and retain the execution order of stored properties, initializers and enum entries.
Put the primary input and other required arguments first, optional settings next, and a trailing
callback last when the language supports trailing-closure syntax.

## Public API review

Use the [public SDK checklist](sdk-api-review.md) for changes to the Kotlin wallet, Swift façade or shared behavior that reaches mobile callers. Read the affected step in the [Kotlin journey](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/examples/WalletJourney.kt) and the [Swift journey](../waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletJourney.swift). For example, check which issuance inputs the selected grant requires, which review presentation submits, or who protects and erases a supplied store. Record intentional platform differences in [Swift parity decisions](../waltid-libraries/protocols/waltid-wallet-sdk-ios/SwiftParityDecisions.md). See [API contract checks](#api-contract-checks) for the commands.

## IDE guidance

Use Android Studio for Android application and Android Gradle Plugin work. IntelliJ IDEA can still be useful for common Kotlin/JVM code, but should not be treated as the supported Android import/build path while Android plugin support is incomplete for the Android Gradle Plugin used by this repository.

Use Xcode for the iOS app and simulator work. Use the command line for CI-like checks.

The Compose demo app's Android and iOS targets use the mobile wallet SDK with platform-backed keys and local persistence. Its Web/Wasm host is a separate custodial demo using a Wallet API2 server for credential storage and status checks. The browser does not run the mobile SDK, native platform keys or mobile persistence; validate each host through its own integration and evidence lane.

## Whitelabel branding

Both demo apps keep in-app title and brand colours in one demo-scoped object. This is not a Wallet SDK API. Edit the defaults, rebuild, and the header, PIN screens, tint, buttons, and success banners pick up the new brand.

Shared tokens:

| Token | Used for |
|-------|----------|
| `appTitle` | In-app wallet name (Compose header and PIN screens; native Credentials title and Settings) |
| `primary` / `onPrimary` | Accent, buttons, selected nav, and text on that colour |
| `secondary` / `onSecondary` | Secondary accent |
| `primaryContainer` / `onPrimaryContainer` | Success status banners |

### Compose demo

Edit the defaults on `WalletDemoBranding` in:

```text
waltid-applications/waltid-wallet-demo-compose/sharedUI/src/commonMain/kotlin/id/walt/walletdemo/compose/ui/WalletDemoTheme.kt
```

Hosts can also pass a custom instance into `WalletDemoApp` or `WalletDemoTheme` without changing the defaults.

Launcher names stay in platform manifests:

```text
waltid-applications/waltid-wallet-demo-compose/androidApp/src/main/res/values/strings.xml   # app_name
waltid-applications/waltid-wallet-demo-compose/iosApp/iosApp/Info.plist                    # CFBundleDisplayName
waltid-applications/waltid-wallet-demo-compose/iosApp/IdentityDocumentProvider/Info.plist  # CFBundleDisplayName
```

### Native iOS demo

Edit `WalletDemoBranding.default` in:

```text
waltid-applications/waltid-wallet-demo-shared-ios/Sources/WalletDemoSharingUI/WalletDemoBranding.swift
```

Views read colours from `@Environment(\.walletDemoBranding)`. The app root can also inject a custom value:

```swift
ContentView(viewModel: viewModel)
    .environment(\.walletDemoBranding, customBranding)
    .tint(customBranding.primary)
```

Launcher names stay in `CFBundleDisplayName`:

```text
waltid-applications/waltid-wallet-demo-ios/iosApp/iosApp/Info.plist
waltid-applications/waltid-wallet-demo-ios/iosApp/IdentityDocumentProvider/Info.plist
```

See the Compose and native demo READMEs for the shorter per-app notes.

## Local setup

Start from the repository root:

```bash
cp local.properties.example local.properties
```

Configure machine-local paths and platform flags in `local.properties`:

```properties
sdk.dir=/path/to/android-sdk

enableAndroidBuild=true
enableIosBuild=true
# Optional: enables the custodial Web/Wasm demo.
# enableWalletDemoComposeWeb=true
```

`local.properties` is ignored by Git and overrides the tracked defaults in `gradle.properties`. Command-line `-P` flags still take highest precedence for CI and one-off overrides.

Protected mobile keys require platform setup in addition to the Gradle flags.
Android callers must provide a current resumed `FragmentActivity` for each
biometric prompt. iOS callers must run on a physical Secure Enclave device and
declare `NSFaceIDUsageDescription` in the host app's `Info.plist`; simulator
preflight is expected to report `BiometricUnavailable`.

Enable only the platform builds your machine can support. Android requires an Android SDK; native iOS requires macOS and Xcode. The Web/Wasm flag enables the custodial web demo.

## Wallet provider

The sample apps leave the Enterprise Wallet Provider unset. They do not call `https://org4.enterprise.demo.walt.id` or `org4.demo.wallet-provider`. That hosted service is not provisioned. Ordinary Portal2 issuance and presentation are unchanged.

With no provider configured:

- An issuer that does not require attestation never calls a wallet provider.
- An issuer that allows anonymous pre-authorized access can still redeem the token. If it also requires a key attestation, issuance stops before the credential request and stores nothing.
- An issuer whose only token method is `attest_jwt_client_auth`, and which does not allow anonymous access, still receives a token request without a wallet instance attestation. The issuer rejects it, and nothing is stored.

Point a wallet at a test environment with `baseUrl` (Enterprise API origin), `servicePath` (`organization.tenant.service`), and `bearerToken` (an Enterprise session token). An empty bearer sends no `Authorization` header, and the provider rejects the call. `composition` must match that provider: `wia_ka` (default), `wia`, or `ka`. A `ka` provider is used only for key attestations. The unit id lasts for the wallet process; restarting the app activates another unit.

Kotlin:

```kotlin
WalletConfiguration(
    walletId = "consumer-wallet",
    issuance = IssuanceConfiguration(
        walletProvider = WalletProviderConfig(
            baseUrl = "https://{org}.enterprise-sandbox.waltid.dev",
            servicePath = "{org}.{tenant}.wallet-provider",
            bearerToken = enterpriseSessionToken,
            composition = WalletProviderConfig.Composition.WalletInstanceAndKey,
        ),
    ),
)
```

Swift:

```swift
WalletConfiguration(
    walletID: "consumer-wallet",
    issuance: .init(
        walletProvider: WalletProviderConfiguration(
            baseURL: "https://{org}.enterprise-sandbox.waltid.dev",
            servicePath: "{org}.{tenant}.wallet-provider",
            bearerToken: enterpriseSessionToken,
            composition: .walletInstanceAndKey
        )
    )
)
```

The Compose demo turns this on through `DemoWalletConfig`. `walletProviderEnabled` stays `false`. Set it to `true` and supply the test URL, service path, and bearer. The enabled config always uses composition `wia_ka`.

| App | Where to set it |
|-----|-----------------|
| Compose Android | `demoWalletConfig()` in `waltid-applications/waltid-wallet-demo-compose/androidApp/src/main/java/id/walt/walletdemo/compose/android/DemoWalletConfiguration.kt` |
| Compose iOS | `DemoWalletConfig(...)` in `waltid-applications/waltid-wallet-demo-compose/sharedUI/src/iosMain/kotlin/id/walt/walletdemo/compose/ui/WalletDemoIos.kt` |
| Native iOS | `WalletConfiguration.Issuance.walletProvider` in `waltid-applications/waltid-wallet-demo-ios/iosApp/iosApp/ViewModels/WalletViewModel.swift` |

Do not enable the hosted demo constants. They name a provider that is not deployed.

## iOS physical-device and Digital Credentials setup

Physical-device Digital Credentials development must use the walt.id Apple Developer team:

```text
Team ID: 9BB78CFW7Y
```

Do not sign the demo applications or their identity document provider extensions with a Personal Team.

The Apple Developer account is preconfigured with these application identities:

```text
Native
  App:       id.walt.wallet.native
  Provider:  id.walt.wallet.native.identitydocumentprovider
  App Group: group.id.walt.wallet.native

Compose
  App:       id.walt.wallet.compose
  Provider:  id.walt.wallet.compose.identitydocumentprovider
  App Group: group.id.walt.wallet.compose
```

Both host/provider pairs require the Digital Credentials API Mobile Document Provider capability and
share their respective App Group. The demos advertise:

```text
org.iso.18013.5.1.mDL
eu.europa.ec.eudi.pid.1
```

Keychain sharing is configured by the Xcode projects rather than as a separate Developer Portal
identifier:

```text
Native:  id.walt.wallet.native.shared
Compose: id.walt.wallet.compose.shared
```

The host and its provider must resolve the same `$(AppIdentifierPrefix)`-prefixed shared Keychain
group. Only the Info.plist processor expands `$(AppIdentifierPrefix)`; as an `INFOPLIST_KEY_` build
setting it resolves to the bare suffix and matches no entitlement.

Running on a physical device needs:

- access to the walt.id Apple Developer team;
- a valid Apple Development certificate for that team;
- a device registered with that team;
- Xcode automatic signing resolving `DEVELOPMENT_TEAM = 9BB78CFW7Y`.

If signing reports that the provisioning profile does not contain the Mobile Document Provider or App
Group entitlement, do not switch to a Personal Team and do not remove the entitlement. Verify the App
ID and capability assignment in the walt.id Apple Developer account, then refresh automatic
provisioning.

A simulator running iOS 26 or later is a usable end-to-end target: it registers the provider
extension with the system and mediates real requests from Safari. Only `org-iso-mdoc` is available
there, because `DigitalCredential.userAgentAllowsProtocol()` rejects every `openid4vp` variant, so
the OpenID4VP variants of this flow can only be exercised on Android.

What a simulator does not establish is physical-device provisioning or cross-process Keychain access:
its entitlements are the simulated ones the build applied rather than a provisioning profile, and the
shared Keychain group resolves against a simulated `AppIdentifierPrefix`.

## Common checks


Android (Preview Debug):

```bash
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:assemblePreviewDebug
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:connectedAndroidDeviceTest -PenableAndroidBuild=true
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:connectedPreviewDebugAndroidTest -PenableAndroidBuild=true
```

Android (Production Debug):

```bash
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:assembleProductionDebug
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:connectedAndroidDeviceTest -PenableAndroidBuild=true
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:connectedProductionDebugAndroidTest -PenableAndroidBuild=true
```

iOS (Compose):

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
cd waltid-applications/waltid-wallet-demo-compose/iosApp
open iosApp.xcodeproj
xcodebuild test -project iosApp.xcodeproj -scheme iosApp -destination "platform=iOS Simulator,name=iPhone 17" -only-testing:iosAppUITests/PublicDemoBackendE2ETests -parallel-testing-enabled NO
```

iOS (Native)

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
cd waltid-applications/waltid-wallet-demo-ios/iosApp
open iosApp.xcodeproj
xcodebuild test -project iosApp.xcodeproj -scheme iosApp -destination "platform=iOS Simulator,name=iPhone 17" -only-testing:iosAppTests/WalletIntegrationTests -parallel-testing-enabled NO
xcodebuild test -project iosApp.xcodeproj -scheme iosApp -destination "platform=iOS Simulator,name=iPhone 17" -only-testing:iosAppUITests/PublicDemoBackendE2ETests -parallel-testing-enabled NO
```

If you get errors regarding missing packages, try this in Xcode:
File → Packages → Reset Package Caches
File → Packages → Resolve Package Versions
Close the project and reopen that iosApp.xcodeproj (not an old CocoaPods workspace under Pods/)

The public mobile integration tests run through the normal Gradle Android
instrumentation and Xcode XCTest entry points. The Android commands above run
the full connected test tasks. The tests cover the EUDI public backend and the
public OSS issuer2/verifier2 demo backend:

```text
https://issuer2.demo.walt.id/
https://verifier2.demo.walt.id/
```

Run public-backend tests serially on iOS. The tests depend on public network
services, so a transient simulator networking failure should be retried before
treating it as a product regression.

### Live review galleries

`mobile-e2e-fixtures/wallet-gallery-drivers.json` registers the basic public-demo
issuance and presentation journey for Compose Android, Compose iOS and native iOS.
The playbook's `waltid-wallet-live-gallery` runner checks this contract against the
selected clean product commit before running a gallery. Other scenarios require
their own registered capture points before they can be selected.

Gallery capture is opt-in: Android accepts `walletGalleryCapture=true` and a fresh
32-character hex `walletGalleryRunId` as instrumentation arguments; iOS accepts
`WALLET_GALLERY_CAPTURE=1` in the test runner environment. Captures follow the
existing review-state assertions and retain the journey's backend verification.
Request provenance contains SHA-256 digests rather than replayable request URLs.
Normal E2E runs do not emit these gallery attachments. Store additional captures
in ignored reports and PR user attachments; committed visual expectations remain
the deterministic reference gallery.

For signed DID presentation after a process restart, both iOS demos' `testReceiveAndPresentAgainstPublicDemoIssuer2Verifier2`
terminate and relaunch the app before previewing a signed `did:key` request and sharing the saved credential.
Android's `WalletRestartTest` runs in the self-instrumenting `androidE2eTests` module,
separately from the wallet process. One test receives a credential, force-stops and relaunches the app,
then presents the saved credential through a signed `did:key` request.
From the Identity repository root, select an emulator or device:

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew -PenableAndroidBuild=true \
  :waltid-applications:waltid-wallet-demo-compose:androidE2eTests:connectedProductionDebugAndroidTest
```

The test clears wallet app data before setup and preserves it across the restart. It checks that the
wallet process ended, the runner survived, credential IDs and signing DID/key ID stayed unchanged,
and the exact verifier session succeeded. `androidTestFixtures/` shares the demo UI helpers between
the in-process app tests and external tests. CI runs the test in the Android Compose demo lane and
publishes its standard JUnit report alongside the app tests. The native and Compose iOS lanes run
the corresponding receive-and-present tests.

Identity document provider configuration is checked on the built products rather than on the source
`.entitlements` and `Info.plist` files, because the interesting values contain `$(AppIdentifierPrefix)`
or come from `INFOPLIST_KEY_` build settings and can silently resolve to nothing. Run the same script
CI runs, from the repository root:

```bash
.github/scripts/mobile-ci/verify-ios-identity-document-provider.sh \
  --project-dir waltid-applications/waltid-wallet-demo-ios/iosApp \
  --destination "platform=iOS Simulator,name=iPhone 17" \
  --derived-data /tmp/xcode-derived \
  --app-group group.id.walt.wallet.native \
  --keychain-group-suffix id.walt.wallet.native.shared \
  --app-bundle-id id.walt.wallet.native \
  --appex-bundle-id id.walt.wallet.native.identitydocumentprovider \
  --development-team 9BB78CFW7Y \
  --build-setting OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED=YES

.github/scripts/mobile-ci/verify-ios-identity-document-provider.sh \
  --project-dir waltid-applications/waltid-wallet-demo-compose/iosApp \
  --destination "platform=iOS Simulator,name=iPhone 17" \
  --derived-data /tmp/xcode-derived-compose \
  --app-group group.id.walt.wallet.compose \
  --keychain-group-suffix id.walt.wallet.compose.shared \
  --app-bundle-id id.walt.wallet.compose \
  --appex-bundle-id id.walt.wallet.compose.identitydocumentprovider \
  --development-team 9BB78CFW7Y
```

Each run builds the demo scheme with its provider extension and asserts that the built host and
provider agree on bundle identifier nesting, App Group, default Keychain group, advertised doctypes,
extension embedding, and the provider's extension point. It also asserts that both targets resolve the
Walt team with automatic signing, in both Debug and Release. Doctypes default to mDL and EU PID and can
be overridden with repeated `--doctype` arguments.

## Enterprise mobile platform tests

For proximity regression ownership, exact discovery guards, independent-reader provenance
and optional local hardware entry points, see [Proximity test automation](proximity-test-automation.md).

Enterprise mobile platform coverage is owned by the Enterprise integration test
module in the coordinated unified-build checkout. These tests are
self-contained: the Gradle tasks start an Enterprise mobile fixture server,
provision the required issuer2/verifier2 resources, and run the actual Android
or iOS mobile wallet calls against that fixture.

Run these commands from the unified-build root, where `waltid-identity` and
`waltid-identity-enterprise` are sibling checkouts:

```bash
cd ..
./gradlew :waltid-enterprise-integration-tests:enterpriseAndroidMobileIntegrationTest --no-configuration-cache
./gradlew :waltid-enterprise-integration-tests:enterpriseIosMobileIntegrationTest --no-configuration-cache -Penterprise.ios.destination="platform=iOS Simulator,name=iPhone 17"
```

The aggregate task runs both platforms:

```bash
cd ..
./gradlew :waltid-enterprise-integration-tests:enterpriseMobilePlatformIntegrationTest --no-configuration-cache
```

Android requires a booted emulator or device with `adb` available. The Gradle
task configures the required `adb reverse` ports while the fixture is running.
iOS requires Xcode and a matching simulator destination. If no destination is
provided, the Enterprise Gradle task defaults to `platform=iOS Simulator,name=iPhone 16`.

## Encrypted wallet migration

The [wallet migration fixture](../waltid-applications/mobile-e2e-fixtures/migration/README.md) provides the controlled issuer, verifier, three credential profiles, Android wallet journey and Kotlin/Swift file handoff. The wallet-mobile device lane exercises both the SQLCipher adapter and a disk-backed host store. It checks issuer request order and consent across wallet restarts and interrupts authorization, deferred delivery and local credential saving. The [persistence release fixture](../waltid-applications/mobile-e2e-fixtures/persistence/README.md) builds the two distributions as real consumers and documents upgrade and packaging checks.

## API documentation checks

The SDK-facing Kotlin mobile modules use KDoc and Dokka for Kotlin API
reference docs. Dokka is configured to fail on warnings and undocumented public
API for these modules:

```bash
./gradlew -PenableAndroidBuild=true -PenableIosBuild=true \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:dokkaGeneratePublicationHtml \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile-core:dokkaGeneratePublicationHtml \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile-keys:dokkaGeneratePublicationHtml \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-persistence-mobile:dokkaGeneratePublicationHtml
```

The native iOS Swift facade uses DocC. Generate and validate the Swift archive
after assembling the local `WalletCore.xcframework`:

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/generate-docc.sh
```

The mobile SDK docs CI workflow runs both documentation paths.

The snippet checker compares marked examples with the Kotlin and Swift source used by the consumer tests. It checks the SDK articles locally. Pass the companion mobile-wallet guide directory to check the published receive, resume and presentation examples against the same sources. The Docs workflow pins the Identity revision those guides describe.

```bash
python3 waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/check-mobile-wallet-doc-snippets.py
python3 waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/check-mobile-wallet-doc-snippets.py \
  --integration-guides "$DOCS_CHECKOUT/src/content/2.community-stack/8.mobile-wallet"
```

## API contract checks

The Kotlin mobile SDK modules use explicit API mode. Public and protected
declarations must name their visibility and public return types, which keeps the
Android/KMP source API intentional before it reaches generated docs or Swift.

The modules that configure Kotlin `abiValidation` own committed ABI baselines in
`api/`. This includes mdoc proximity, crypto2 and its provider/interop modules,
JOSE, the standard and core mobile wallets, mobile key providers, mobile persistence, recovery and enterprise custody. Gradle's
unqualified `checkKotlinAbi` task selects every configured module, so new ABI-enabled
modules join the contract checks without adding another task to the workflow.

Check the complete Android and native contracts from the Identity root on macOS
with the Android SDK and Xcode installed:

```bash
./gradlew checkKotlinAbi -PenableAndroidBuild=true -PenableIosBuild=true
```

Ordinary `check`/`build` tasks also run ABI validation for the modules and targets
enabled in that build. The macOS SDK contract job enables Android and both iOS
targets. Its path filters select the job for ABI files and mobile SDK source
changes; pushes to main also run the job.

Checks generate current dumps in `build/` and compare them with the committed
references. A difference fails the check. Intentional source API changes and
compiler or code-generator changes require review and an explicit reference update:

```bash
./gradlew updateKotlinAbi -PenableAndroidBuild=true -PenableIosBuild=true
```

Review the generated diff and rerun `checkKotlinAbi` before committing the updated
references. Enable both platforms when updating: a build with a platform disabled
cannot regenerate that platform's API. The optional-iOS helper prevents updates
with iOS disabled and uses a temporary non-iOS projection for checks; it keeps the
canonical committed baseline intact. CI generates API documentation and performs
contract comparisons, but does not automatically accept or commit changed ABI
references.

The macOS SDK job also builds the release `WalletSDK` Swift package for iOS and compares its compiler-generated public declarations with the [Swift baseline](../waltid-libraries/protocols/waltid-wallet-sdk-ios/api/WalletSDK.ios.api). This catches Swift-only changes, including argument labels, enum cases and `async throws`. Ready PRs in this repository select the job by path. On a draft, `ci:sdk-docs` selects it. After assembling the release `WalletCore.xcframework`, run the same check from the Identity root. For an intentional interface change, rerun with `--update` and review the baseline diff. A matching interface still needs a behavior test when defaults, effects or recovery change.

```bash
waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/check-ios-public-api.sh
```

The two released Swift consumers also compare the device module from their app archive with this same baseline. The bridge job uses the shared Swift source with each product's own manifest and framework.

If a Kotlin wallet, key-provider or persistence ABI baseline changes, reviewers also need evidence that the Swift
facade was considered. This can be a Swift source/test/docs update, or an entry
in `waltid-libraries/protocols/waltid-wallet-sdk-ios/SwiftParityDecisions.md`
explaining why the KMP capability is intentionally not mirrored in Swift.

Run the local parity gate with:

```bash
scripts/check-mobile-swift-parity-decision.sh
```

The script resolves the PR base when GitHub metadata is available. For detached
or non-PR comparisons, pass an explicit base with `--base-ref origin/<base-branch>`.

## Troubleshooting

- **Android modules missing:** set `enableAndroidBuild=true` in `local.properties`, or pass `-PenableAndroidBuild=true`, then reload Gradle.
- **iOS modules missing:** set `enableIosBuild=true` in `local.properties`, or pass `-PenableIosBuild=true`, then reload Gradle.
- **Web/Wasm demo module missing:** set `enableWalletDemoComposeWeb=true` in `local.properties`, or pass `-PenableWalletDemoComposeWeb=true`, then reload Gradle.
- **Android SDK not found:** check `sdk.dir` in `local.properties`.
- **IntelliJ Android import fails:** use Android Studio for Android modules, or keep `enableAndroidBuild=false` for shared Kotlin/JVM work.
- **Enterprise mobile fixture cannot be reached from Android:** make sure an emulator or device is booted and `adb reverse` is available.
- **Enterprise mobile fixture cannot be reached from iOS:** pass a valid `-Penterprise.ios.destination` value for an installed simulator.
- **iOS device signs with a Personal Team:** select the Walt team `9BB78CFW7Y` and let automatic signing resolve it; do not alter the required entitlements to make signing succeed.
- **Provisioning profile is missing Mobile Document Provider or the App Group:** verify the corresponding App ID and its capabilities in the walt.id Apple Developer account, then refresh automatic signing.
- **Provider installs but cannot reach the wallet or its keys:** verify the built App Group and `keychain-access-groups` of both host and provider with `verify-ios-identity-document-provider.sh`; simulator success does not establish physical-device Keychain sharing.
