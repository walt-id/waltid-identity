# Mobile Wallet Development Guide

This guide is for contributors working on the native mobile wallet SDK, demo apps, and mobile integration tests in this repository. It covers the local setup decisions that are easy to miss before opening the project in an IDE or running platform-specific builds.

For an app integration, start with the [mobile wallet guides](https://docs.walt.id/community-stack/mobile-wallet/getting-started) and the [Kotlin](https://sdk.docs.walt.id/wallet-mobile/) or [Swift](https://ios-sdk.docs.walt.id/documentation/walletsdk/) reference. Use the [local reference build](#api-documentation-checks) for unreleased changes in this checkout.

## Project map

| Goal | Start here |
|------|------------|
| Shared mobile wallet API | [waltid-openid4vc-wallet-mobile](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/README.md) |
| Native iOS Swift API | [WalletSDK](../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md) |
| Compose demo app | [waltid-wallet-demo-compose](../waltid-applications/waltid-wallet-demo-compose/README.md) |
| iOS demo app | [waltid-wallet-demo-ios](../waltid-applications/waltid-wallet-demo-ios/README.md) |
| Mobile cryptography | [Crypto2](../waltid-libraries/crypto/waltid-crypto2/README.md) and [Signum](../waltid-libraries/crypto/waltid-crypto2-signum/README.md) |

### SDK source layout

Start with [Wallet.kt](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonMain/kotlin/id/walt/wallet2/mobile/Wallet.kt) or [Wallet.swift](../waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Wallet.swift). The adjoining identity, credentials, issuance, presentation, proximity, digital credentials and persistence directories own those features. Swift's Interop directory adapts the shared core.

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

From the repository root, create the local settings file if you do not have one yet.

```bash
cp -n local.properties.example local.properties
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

### Use a source checkout

For a published dependency, follow the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk).
For native Swift, skip to [Build WalletCore](#build-walletcore). The Android and Kotlin
Multiplatform examples below build Identity from source. This checkout uses AGP 9.3.3, Kotlin 2.4.20,
Gradle 9.9.1, JDK 21 and Android SDK 37. Use [Android Studio Quail 2 (2026.1.2) or a compatible later release](https://developer.android.com/build/releases/about-agp#android_gradle_plugin_and_android_studio_compatibility)
for IDE sync with AGP 9.3. The wrapper also works without Android Studio.

Place the checkouts side by side. From the app root, compare the output of
`git -C ../waltid-identity rev-parse HEAD` with the revision linked by your guide.
Set `enableAndroidBuild=true` in **Identity’s** `local.properties` before syncing.
Both mobile targets are opt-in so JVM builds can run without mobile SDKs.
If Gradle cannot find the `:local` dependency, check the included path, revision and flag first.

Keep your existing modules. In the app’s `settings.gradle.kts`, merge the repositories
into the corresponding blocks and add the included build.

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.waltid.dev/releases")
        maven("https://maven.waltid.dev/snapshots") {
            content { includeModule("org.cose", "cose-java") }
        }
    }
}
include(":app")
includeBuild("../waltid-identity")
```

Set `android.useAndroidX=true` in the app’s `gradle.properties`. Keep AGP aligned across
the included build and the host. If Upgrade Assistant offers a newer version, upgrade
the two projects together. For a version catalog, align the existing entries in
`gradle/libs.versions.toml` and reuse them.

```toml
[versions]
agp = "9.3.3"

[plugins]
android-application = { id = "com.android.application", version.ref = "agp" }
```

In the root `build.gradle.kts`, align AGP’s built-in Kotlin compiler and declare the plugin once.

```kotlin
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
}
```

In `app/build.gradle.kts`, keep your namespace, apply the plugin and add the dependency.
AGP supplies Kotlin support. Keep the Compose compiler plugin if the app uses Compose.

```kotlin
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "example.wallet"
    compileSdk = 37
    defaultConfig {
        minSdk = 30
        targetSdk = 37
    }
    packaging.resources.merges += "META-INF/LICENSE.md"
}

dependencies {
    implementation("id.walt.protocols:waltid-openid4vc-wallet-mobile:local")
}
```

Add `android.permission.INTERNET` to `app/src/main/AndroidManifest.xml` and configure
[backup exclusions](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#configure-android-backup).
To set the flag for one invocation and confirm project substitution, run these commands from the app root.

```bash
../waltid-identity/gradlew -PenableAndroidBuild=true :app:assembleDebug
../waltid-identity/gradlew -PenableAndroidBuild=true :app:dependencyInsight --configuration debugRuntimeClasspath --dependency waltid-openid4vc-wallet-mobile
```

For a Kotlin Multiplatform library shared by Android and iOS, enable both targets in
Identity’s `local.properties`. Use the same repositories, add `include(":shared")`
and configure `shared/build.gradle.kts` on macOS with Xcode installed. The root
build above already puts the Kotlin and Android plugins on this build’s classpath.

```kotlin
plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "example.wallet.shared"
        compileSdk = 37
        minSdk = 30
    }
    iosArm64()
    iosSimulatorArm64()
    sourceSets.commonMain.dependencies {
        implementation("id.walt.protocols:waltid-openid4vc-wallet-mobile:local")
    }
}
```

Use a mobile-only source set if the library also targets desktop or web. From the app root, run
`../waltid-identity/gradlew -PenableAndroidBuild=true -PenableIosBuild=true :shared:compileAndroidMain :shared:compileKotlinIosArm64 :shared:compileKotlinIosSimulatorArm64`.

#### Build WalletCore

For a native Swift app, run the following command from the Identity root. Add
`waltid-libraries/protocols/waltid-wallet-sdk-ios` to the app as a local package in
Xcode and link [WalletSDK](#swift-facade).

```bash
./gradlew -PenableIosBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework
```

### Prepare Android signing

Opening storage needs only the application context. For a Compose app, use a
`FragmentActivity` as the host and supply the current resumed instance through the
activity callback. Reattach after recreation and clear only the departing instance.
The callback also serves foreground NFC routing. Keep references local to the host.

Before creating the default signing identity, set a secure screen lock and enroll a
strong biometric. On an emulator, set a PIN, start fingerprint enrollment in Settings,
then use **Extended Controls → Fingerprint** to simulate touches. Inspect
`wallet.signingIdentity.creationOptions()` before offering setup. Calling `initialize()`
can prompt for a proof of possession even if the wallet opened successfully.
Handle `DeviceCredentialNotSet`, `BiometricNotEnrolled` and `BiometricUnavailable`
by checking device setup. For `AuthorizationNotCompleted`, check the foreground
host, read the identity state again and wait for an explicit retry.

## Wallet provider

The Android and iOS Compose demos and native Swift demo offer **Wallet Provider** as the fourth setting after PIN confirmation. Leave **No Wallet Provider** selected for ordinary issuance, use a named deployment preset, or add a compatible provider. See [demo configuration](../waltid-applications/waltid-wallet-demo-compose/README.md#wallet-provider-setup) for the public fields on both platforms.

The demos request combined wallet-instance and key attestations (`wia_ka`). Choosing **No Wallet Provider** keeps the dedicated test key routes available. For fixed services, onboarding, proof-key routing and session replacement in both SDKs, see [Receive credentials with a Wallet Provider](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#wallet-provider).

To exercise a separate issuer that requires both attestations, see the [mobile CI journeys](../waltid-applications/mobile-e2e-fixtures/README.md#wallet-provider).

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

The optional wallet architecture pilot flags references from shared presentation code to concrete persistence stores. It also flags the credential-examples project in the persistence module's `commonMain` API or implementation dependencies. Run it from either the Identity or unified-build root with both mobile targets enabled. The suite checks that it can find the Kotlin bridge in `iosMain`.

```bash
./gradlew :wallet-architecture-tests:test -PenableWalletArchitectureTests=true -PenableAndroidBuild=true -PenableIosBuild=true
```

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

### Local memory checks

Use synthetic credentials and a fixed credential count. In one process, repeat
open, present or cancel, and dismiss at least 20 times. To check SDK teardown,
close and reopen the wallet in the consumer between iterations. Record the
revision, build, device and OS, and whether status observation and background
maintenance are enabled.

On Android, set `ANDROID_SERIAL` to the target from `adb devices -l` and enable
LeakCanary in the local debug demo:

```bash
ANDROID_SERIAL="$ANDROID_SERIAL" ./gradlew -PenableAndroidBuild=true -PwalletLeakCanary=true \
  :waltid-applications:waltid-wallet-demo-compose:androidApp:installPreviewDebug
```

Filter Logcat for `LeakCanary` and inspect the retaining path after dismissal.
The demo automatically watches Android lifecycle objects. To watch a specific
wallet or session, use `AppWatcher.objectWatcher.expectWeaklyReachable` after
closing it in the local debug consumer. [LeakCanary guide](https://square.github.io/leakcanary/getting_started/)

For footprint comparisons, use optimized builds with LeakCanary off. With the
same PID, sample `adb -s "$ANDROID_SERIAL" shell dumpsys meminfo "$APP_PID"` before
the flow, at the same points during it, and after a fixed settling interval.
Compare total PSS across runs on the same device. Use Android Studio allocation
recording or Perfetto in a separate run to attribute temporary buffers.
[Android memory tools](https://developer.android.com/tools/dumpsys#meminfo)

On iOS, use Xcode’s Debug Memory Graph after dismissal to follow retaining
references. For allocation attribution, use **Product → Profile** with
Allocations and VM Tracker, and mark generations before the flow and after
dismissal. Record peak and settled physical footprint in separate optimized
runs. [Apple memory profiling guide](https://developer.apple.com/documentation/xcode/gathering-information-about-memory-use)

To measure the SDK’s incremental footprint, build the same release host twice,
with and without the wallet SDK. Keep the UI, compiler and shrinker settings,
sampler and device fixed. Start each run in a fresh process. For each SDK run,
replay its checkpoint times in the host-only build, then wait the same interval
after the last close (1.6 seconds in the reference workload). Subtract the
host-only peak and settled readings from the corresponding SDK readings for
each pair before taking the median. On Android use total PSS and on iOS use
the Mach footprint high-water mark for peak and current footprint for settled.

Measure repeated open, list, consent, approve or cancel, and close separately
from a run that receives and stores a credential, opens its details and renders
its portrait. Record the credential format, status state, cycle count, sample
frequency and whether issuance or image decoding took place in each workload.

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
wallet process ended, the runner survived, credential IDs and signing key ID stayed unchanged,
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
  --derived-data build/qualification/xcode-derived \
  --app-group group.id.walt.wallet.native \
  --keychain-group-suffix id.walt.wallet.native.shared \
  --app-bundle-id id.walt.wallet.native \
  --appex-bundle-id id.walt.wallet.native.identitydocumentprovider \
  --development-team 9BB78CFW7Y \
  --build-setting OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED=YES

.github/scripts/mobile-ci/verify-ios-identity-document-provider.sh \
  --project-dir waltid-applications/waltid-wallet-demo-compose/iosApp \
  --destination "platform=iOS Simulator,name=iPhone 17" \
  --derived-data build/qualification/xcode-derived-compose \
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

## Swift package checks

Run host-side Swift tests from the Identity root:

```bash
swift test --package-path waltid-libraries/protocols/waltid-wallet-sdk-ios -Xswiftc -strict-concurrency=complete -Xswiftc -warnings-as-errors
```

Host Swift tests do not exercise the conditional WalletCore bridge. Run its package target on an
explicit simulator from the Identity root:

```bash
.github/scripts/mobile-ci/run-ios-wallet-sdk-tests.sh 'platform=iOS Simulator,id=<simulator-UDID>'
```

The runner builds WalletCore from the selected checkout and separately compiles the same SDK sources
with native flow/receipt fixtures under `build/bridge-fixtures`. These fixtures never enter the default
framework or published API. The runner selects that test binary with `WALLET_SDK_BRIDGE_FIXTURES=1`,
checks both framework headers, and requires the named review, approval, receipt, cancellation and
error tests in JUnit results. Missing frameworks, undiscovered tests and unexpected skips fail the run.
Source revision, binary hashes and results are recorded under `build/proximity-tests/swift-bridge.*`.

From the Swift package directory, run the checker on the built app and its embedded extension.
It follows their dependencies inside the app bundle and verifies that both reach the same framework
in the app’s `Frameworks` directory. Only one inspected image may define the Swift package’s
`WalletCore`. Xcode can name that framework `WalletSDK.framework` when another package product
depends on it.

```sh
python3 scripts/check-shared-runtime.py App.app App.app/Extensions/Provider.appex
```

For an app-hosted XCTest target that imports `WalletCore` directly, add
`-Xfrontend -disable-autolink-framework -Xfrontend WalletCore` to **Other Swift Flags**.
This makes the test use the host’s Kotlin runtime. The checker also inspects hosted test bundles in
a build for testing.

### Swift facade

`WalletSDK` is the intended public iOS API. It exposes Swift-owned models,
errors, and the `Wallet` actor so app code does not need to import or handle
generated Kotlin, Objective-C, or SKIE symbols directly.

`WalletCore` is the local binary implementation dependency behind that facade.
It is assembled from `waltid-openid4vc-wallet-mobile` with SKIE enabled for the
KMP features the facade consumes: cancellable Swift `async` calls for Kotlin
`suspend` functions, Flow-to-`AsyncSequence` support for wallet events, and
Swift-friendly enum/sealed wrappers at the bridge boundary.

The facade is currently kept as a separate SwiftPM source target instead of
bundling the hand-written Swift wrappers into `WalletCore`. That keeps the
public SDK module small for DocC, symbol graph checks, and host-side SwiftPM
tests.

### Publishing the Swift package

The package in this checkout uses a local `WalletCore` binary. Apps consuming a
published build use [the release package](https://github.com/walt-id/waltid-wallet-sdk-ios)
with an exact version. Remove the local package reference before switching to a release.

## API documentation checks

Build the combined Kotlin reference from the Identity root. Dokka links the mobile API to the shared types used in its signatures. Include both platforms to document the platform providers. Open `waltid-libraries/protocols/build/dokka/html/index.html` to inspect the same site the workflow packages. Use the individual module tasks when editing a single module's KDoc.

```bash
./gradlew :waltid-libraries:protocols:dokkaGeneratePublicationHtml -PenableAndroidBuild=true -PenableIosBuild=true
python3 docs/mobile-sdk-api/prepare-kotlin.py waltid-libraries/protocols/build/dokka/html
```

The preparation step repairs Dokka links to platform variants and renders private serializer names as text. It fails on remaining broken local links. Run it on the generated site before previewing or publishing.

The [Swift bridge sources](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/iosMain/kotlin/id/walt/wallet2/mobile/swiftinterop) are the implementation reference for maintainers. They are public in Kotlin so the matching Swift sources can call them through the generated Objective-C header. The KLIB baseline tracks these symbols and the simulator suite exercises them. The published Kotlin reference excludes this transport package. Direct `WalletCore` imports bypass the Swift adapter's failure mapping. Applications should use Kotlin `Wallet` or Swift `WalletSDK`.

The native iOS Swift facade uses DocC. Generate and validate the Swift archive
after assembling the local `WalletCore.xcframework`:

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/generate-docc.sh
```

Open the Swift package's `build/docc/WalletSDK.doccarchive` in Xcode. These outputs describe the declarations in your checkout.

Use `generate-docc.sh` for the Swift reference. A host SwiftPM build omits APIs compiled only for iOS. The script uses the same release build as the public interface check. It compares DocC pages with Swift API Digester and the symbol graph, then checks iOS availability, abstracts and rendered function parameters. The reference covers the public `WalletSDK` API and the optional Keychain recovery and Enterprise custody modules. The concrete NFC adapter is internal. DocC excludes the bridge SPI. Names in a generated interface snapshot can include SPI declarations that an ordinary Swift import cannot use.

The [mobile SDK documentation workflow](../.github/workflows/mobile-sdk-docs.yml) assembles both hosted references. Its [container and deployment configuration](mobile-sdk-api/) serves Dokka at `sdk.docs.walt.id/wallet-mobile/` and DocC at `ios-sdk.docs.walt.id/documentation/walletsdk/`.


The snippet checker compares marked examples with the Kotlin and Swift source used by the consumer tests. It checks the README examples locally. Pass the companion mobile-wallet guide directory to check the published receipt, presentation, proximity and storage examples against the same sources. The Docs workflow pins the Identity revision those guides describe.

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
JOSE, wallet-mobile, recovery and enterprise custody. Gradle's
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

If the Kotlin wallet or persistence ABI baselines change, reviewers also need evidence that the Swift
facade was considered. This can be a Swift source/test/docs update, or an entry
in `waltid-libraries/protocols/waltid-wallet-sdk-ios/SwiftParityDecisions.md`
explaining why the KMP capability is intentionally not mirrored in Swift.

Run the local parity gate with:

```bash
scripts/check-mobile-swift-parity-decision.sh
```

The script resolves the PR base when GitHub metadata is available. For detached
or non-PR comparisons, pass an explicit base with `--base-ref origin/<base-branch>`.

## Qualification and maintenance

- [Signing identity recovery](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/identity-recovery.md), [record format](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/identity-recovery-format.md), [test procedure](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/recovery-testing.md) and [qualification results](../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/recovery-qualification.md).
- [Proximity interoperability and platform test ownership](proximity-test-automation.md).
- [Payment consent and physical signing qualification](ts12-sca-payment-demo.md).

## Measuring release size

Build the same release host without the SDK, with the SDK linked but unused, and with source
code that calls issuance and presentation. Build each optional integration separately on top
of the receive-and-present host. Keep other dependencies, signing, device and build settings
fixed. Subtract the SDK-free host to measure what each build ships. Calling an API from host
code can keep more code in the release binary. Using the feature after installation changes
only runtime state, such as the wallet database. A host already using Kotlin or Compose can
share dependencies with the SDK.

On Android, enable R8 optimization and resource shrinking in the app's release build.
The X.509 AAR supplies the Bouncy Castle keystore rules used by Android TLS.
Kotlin serialization and SQLCipher supply their own consumer rules. The built-in wallet
stores use SQLDelight queries and Kotlin serializers and need no app-specific keep rules.
Build APKs from each release bundle for the same bundletool device spec and compare
`bundletool get-size total --apks=<file> --device-spec=<spec>`. For installed size,
compare the app's `StorageStats.appBytes` on the same device at first launch. Record
wallet data and cache separately.

Keep the alpha01 wallet intact. Use a fresh wallet ID for the next alpha.
The current SDK rejects the alpha01 database format. Keep preview installations, keys
and custom stores separate. Build the app and its extensions against the same SDK.
The managed database records the release format in SQLite's `application_id` and uses
SQLDelight's generated schema version for upgrades within that format.

Only test in-place upgrades between supported versions. Receive a test credential with the previous supported minified release.
Install the new release over it with the same application ID and signing key, reopen the
wallet and present the stored credential. Clearing app data would skip the migration.

On iOS, archive each Release host and export it with app thinning for the same device.
Compare the compressed and uncompressed entries for that device in Xcode's App Thinning
Size Report. Include the containing app and its extensions. Choose the
[Swift package products](../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md#choosing-swift-package-products)
for that layout. The developer XCFramework download also includes the simulator slice.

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

## Encrypted wallet migration

The [migration fixture](../waltid-applications/mobile-e2e-fixtures/migration/README.md) provides the controlled issuer, verifier, Android wallet journey and Kotlin/Swift document exchange. The device journey checks SQLCipher persistence and issuer request order across restart.
