# Mobile proximity verifier

The reader runs locally and keeps one exchange in memory. Use a holder on a
second device. The reader scans the holder's QR or taps it for conventional
NFC handover, then retrieves over Bluetooth. The iOS reader prefers L2CAP when
available and supports GATT fallback. The Android reader uses GATT.

The [wallet changes](https://github.com/walt-id/waltid-identity/pull/2663)
own Android tap routing and response delivery on both platforms. The reader
owns scan retries before selection and teardown after the holder's response.
For iPhone holder behaviour, see the [Swift wallet integration](../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md).

| Integration | Start here |
|---|---|
| Kotlin on Android or Compose on iOS | [Mobile SDK](../waltid-libraries/protocols/waltid-verifier-mobile/README.md) |
| Native iOS | [Swift package](../waltid-libraries/protocols/waltid-verifier-sdk-ios/README.md) |
| Reference apps | [Compose](../waltid-applications/waltid-verifier-demo-compose/README.md) and [SwiftUI](../waltid-applications/waltid-verifier-demo-ios/README.md) |
| Custom connected bearer | [Shared reader engine](../waltid-libraries/credentials/waltid-mdoc-proximity/README.md#reading-a-presentation) |
| Hardware qualification | [Local two-device driver](../scripts/proximity-physical/README.md#native-verifiersdk-against-a-disposable-android-holder) |

## Distributing the demo apps

Use synthetic credentials. The bundled test roots are enabled in these demos.
Distribution uses the wallet release gates. Opening a pull request does not
publish builds or notify testers.

| Trigger | Destination |
|---|---|
| Successful main CI gate | Signed Android preview (`id.walt.verifierdemo.compose.test`) to Firebase `testing` |
| Release promotion | Signed Android production demo (`id.walt.verifierdemo.compose`) on the GitHub release and the identical APK in Firebase `general` |
| Release promotion | Compose and native iOS archives to their separate TestFlight records |

For a deliberate upload from a trusted revision, select `app=verifier` in
[Distribute Android Firebase](../.github/workflows/distribute-android-firebase.yml)
or [Distribute iOS TestFlight](../.github/workflows/distribute-ios-testflight.yml).
Android also needs a variant. The optional groups override accepts Firebase
aliases and can notify testers. On iOS supply a numeric marketing version.
Use `verifier-compose` or `verifier-native` for a single app. Existing manual
defaults select the wallet. Promotion skips verifier apps on older releases.

Android signs outside Gradle using the dedicated demo PKCS#12 alias `verifier`.
Preserve the signing key across releases. Restore `VERIFIER_ANDROID_KEYSTORE`
(base64) and `VERIFIER_ANDROID_STORE_PASSWORD` together when moving CI.
The distribution key differs from local debug signing. Remove a conflicting
debug install before installing the signed demo, which clears local settings.
Preview installs alongside production. Firebase delivery uses the existing
project service account and adds no Firebase runtime dependency.

For iOS, renew the App Store distribution profiles with NFC Tag Reading and
the same certificate as the wallet. Store the base64 profiles in
`IOS_PROFILE_VERIFIER_COMPOSE_APP` and `IOS_PROFILE_VERIFIER_NATIVE_APP`.
The bundle IDs end in `.compose` and `.native` under `id.walt.verifierdemo`.
Neither app has a document provider extension. The native app uses the release
VerifierCore XCFramework. Compose links its Kotlin framework directly.

Android defaults to Unix seconds for the version code. TestFlight defaults to
UTC days since 1 January 2026, hours and minutes. For a retry in the same time
interval, wait or supply a larger unused version code. Add internal testers to
each app's automatic distribution group.

With `TESTFLIGHT_AUTO_DISTRIBUTE=true`, promotion assigns each uploaded verifier
to its configured external group and submits eligible builds for beta review.
The [external testing guide](../.github/scripts/mobile-ci/IOS-CI.md#external-testflight-groups)
lists the app-specific link variables and recovery steps. For an existing build,
run **TestFlight external testing** with `verifier-compose` or `verifier-native`
and its exact dotted build number. Leave `distribute` unchecked to inspect it.
Apple controls approval. Resolve compliance and any remaining **Start Testing**
action in App Store Connect. These workflows never submit for App Store release.

## Integration decisions

Provision the trusted issuer roots independently of the holder. Each root
must be a CA certificate with certificate-signing usage. The reader checks
its validity even when the holder sends only the document signer. Request only
the elements required for the transaction. Set retention intent accurately.
An optional reader signing identity lets the holder authenticate the request.
Its certificate chain and the roots used to verify the issuer serve different
purposes. Revocation is checked only when the credential status policy is on.
The signer certificate itself is not checked for revocation.

Handle all terminal states. A completed exchange can contain an invalid,
untrusted, incomplete or declined result. Only consider accepting a verified
presentation. Then check each requested value, its source and the application's
own policy. For example, a verified age assertion can be false. Clear disclosed
data on dismissal. Avoid recording QR payloads, keys, claims and portraits in
analytics or diagnostic logs.

## Demo issuer trust

Both reference apps start with five public test IACAs enabled. Use synthetic
documents only. Select a request on Home and scan a wallet QR or tap a wallet.
Open Settings to change trust, configure signing and BLE roles or edit the
request. Custom PEM roots extend the enabled set. Turn off bundled trust to
use only custom roots. With both sources empty, an authentic presentation
cannot receive a trusted verdict.

| Public root | Source and scope | SHA-256 of DER |
|---|---|---|
| OSS Issuer2 Test IACA 2026 | [Local issuer fixture](../waltid-services/waltid-issuer-api2/config/trust/oss-issuer2-test-iaca.pem) | `4ca419b5acd2b72ff79e0aaf12b2833b55a8632f49680dca90432b84fbf25df1` |
| OSS Issuer2 Demo mDL IACA | [Deployed community issuer](../waltid-services/waltid-openid4vp-conformance-runners/src/test/resources/certs/issuer2-demo-mdl-root-ca.pem) | `31aa01bd86b0abccb3465de8c6dbdcdeff07e3044b1a1a7f0f6273823cb11caa` |
| Portal2 Test mDL IACA | [Test mDL issuer](../waltid-applications/waltid-verifier-demo-ios/Shared/portal2-demo-iacas.pem) | `fa0634129e0b4f41d4e71452765169368691c94e343a6f9818b5583c59b84428` |
| Portal2 Demo mDL IACA | [Demo mDL issuer](../waltid-applications/waltid-verifier-demo-ios/Shared/portal2-demo-iacas.pem) | `914f89f7f3d7951843d22cb85bdae54ee1c4327f8cf5123b477350cad57234d0` |
| Sandbox test CA | [Synthetic demo documents](../waltid-applications/waltid-verifier-demo-ios/Shared/sandbox-test-ca.pem) | `97dbfc11224e70e880b8b2a7f6e81ff1e7d9977706c8018a019c105a34a330d3` |

On 7 December 2026 the public `isoMdl` and `eudiPidMdoc` profiles of both
Portal2 community deployments advertised a signer chaining to the second
root. The two Portal2 roots come from the respective sandbox mDL provisioning.
Other deployments and older credentials may need a different IACA. Obtain
it independently from the issuer. Never import a root solely because a
holder supplied it. Access certificates and reader identities serve other
purposes.

The SDK has no built-in issuer trust. On rotation, verify each new public CA
and its signer independently, update the bundled certificates and fingerprint
test, then rebuild both demos. The apps make no network request for trust.

## Launcher artwork

The mint shield distinguishes the verifier from the blue wallet icon. The
SwiftUI variant keeps the wallet demo's Native label. Android uses the
[adaptive foreground](../waltid-applications/waltid-verifier-demo-compose/androidApp/src/main/res/drawable/verifier_mark.xml)
for both standard and themed icons. After changing the artwork, run
`python3 scripts/render-verifier-icons.py` from the repository root on macOS
with librsvg installed. Commit both generated iOS catalog images.

## Local checks

From the Identity root, configure the platform SDKs as described in the
[mobile development guide](mobile-wallet-development.md). Run the applicable
commands separately to distinguish protocol, adapter and packaging failures.

```sh
./gradlew :waltid-libraries:credentials:waltid-mdoc-proximity:jvmTest
./gradlew -PenableAndroidBuild=true \
  :waltid-libraries:credentials:waltid-mdoc-proximity-mobile:testAndroidHostTest \
  :waltid-libraries:protocols:waltid-verifier-mobile:testAndroidHostTest \
  :waltid-applications:waltid-verifier-demo-compose:sharedUI:testAndroidHostTest \
  :waltid-applications:waltid-verifier-demo-compose:androidApp:assembleDebug
./gradlew -PenableIosBuild=true \
  :waltid-libraries:credentials:waltid-mdoc-proximity:iosSimulatorArm64Test \
  :waltid-libraries:credentials:waltid-mdoc-proximity-mobile:iosSimulatorArm64Test \
  :waltid-libraries:protocols:waltid-verifier-mobile:iosSimulatorArm64Test \
  :waltid-libraries:protocols:waltid-verifier-mobile:assembleVerifierCoreReleaseXCFramework
./gradlew -PenableAndroidBuild=true -PenableIosBuild=true \
  :waltid-libraries:credentials:waltid-mdoc-proximity-mobile:checkKotlinAbi \
  :waltid-libraries:protocols:waltid-verifier-mobile:checkKotlinAbi
```

Run the Swift package tests against the assembled framework. Build both Xcode
hosts, including an NFC-enabled signed build for tap testing. Verify that leaving
the foreground or dismissing a session cancels pending work and allows a fresh
exchange. Check permission remediation, large text, dark mode, screen-reader
labels, portrait rendering and failure messages with synthetic data.

## Initial local validation on 7 December 2026

Local validation started against `5d61fa05fc`. After updating to
`11425d8643`, the shared protocol, mobile transport, verifier facade,
Android demo, ABI, Dokka, release XCFramework, Swift consumer and DocC
checks passed again. The counts below describe the initial implementation
before review fixes and additional regression tests. They do not represent
remote CI or formal ISO qualification.

| Check | Local result |
|---|---|
| Shared protocol | 165 JVM and 164 iOS simulator tests passed |
| Mobile transport | 223 Android host and 165 iOS simulator tests passed |
| Verifier facade | 5 Android host and 6 iOS simulator tests passed |
| Existing external-reader contract | 12 JVM tests passed |
| Kotlin ABI | Transport and verifier checks passed |
| Swift package | Release device and simulator slices assembled, 3 consumer tests and DocC passed |
| Demos | 5 Compose Android host tests, 5 native Swift unit tests and 1 native UI test passed. Compose iOS launched in the simulator |
| Physical controller | 8 Python checks passed, including the optional signing fixture |

The [Swift package linkage notes](../waltid-libraries/protocols/waltid-verifier-sdk-ios/README.md#deployment-and-combined-linkage)
explain the iOS 18.5 dependency warning and limits of the combined WalletSDK
link test. Runtime support down to the declared 15.4 target remains open.

## Physical SDK exchanges on 7 December 2026

The SwiftUI debug fixture on iPhone 17 Pro Max (iPhone18,2, iOS 27.2.1)
read the production wallet SDK in a disposable Android holder on NIC-LX1
(Android 15, API 35). Each run used a fresh session,
synthetic consent and DeviceSignature. Both requested issuer fields matched
and the holder completed in the successful runs below. The selected role was
constrained at both ends. Requests were unsigned unless marked signed.

| Engagement | Reader GATT role | Configured root | Observed verdict |
|---|---|---|---|
| Injected holder QR | Central | Fixture IACA | Verified |
| Injected holder QR | Peripheral | Fixture IACA | Verified |
| Injected holder QR | Central | Unrelated IACA | Untrusted |
| Static NFC tap | Central | Fixture IACA | Verified |
| Negotiated NFC tap, diagnostic holder | Central | Fixture IACA | Verified |
| Injected holder QR, signed request | Peripheral | Fixture IACA | Verified |
| Negotiated NFC tap, updated builds | Peripheral | Fixture IACA | Verified |

The signed run used the updated builds below. The iPhone signed with its
Secure Enclave key. The Android holder verified ReaderAuth and reported
`ValidButUntrusted` for the disposable reader CA. This exercises signature
validation. Positive reader CA trust remains a separate qualification case.

Negotiated NFC needed retries. The initial reader-peripheral attempt reported a
transport failure. The reader-central retry was still awaiting engagement when
the holder failed. Neither reached consent. A fresh reader-central exchange
completed with temporary APDU instruction, length and status diagnostics.
These diagnostics are absent from the production sources. Further attempts
as reader peripheral timed out before consent. Apple Wallet appeared during
one attempt. A fresh reader-peripheral exchange on the updated builds passed
without diagnostic instrumentation. The earlier failures remain unexplained.
Keep the phones apart until the iPhone reader sheet appears. Separate them
as soon as the checkmark appears. The consent and response travel over BLE.

These local builds include changes on top of Identity `5d61fa05fc`. They
predate the review changes to issuer CA constraints, ambiguous CBOR rejection
and lifecycle handling. The disposable holder now issues explicit IACA
certificates. Repeat the matrix on the release candidate. The
following SHA-256 hashes identify the tested binaries.

| Binary | SHA-256 |
|---|---|
| Android test APK for QR | `4bac734e33d48b2d6752fab544b7d7779ecebb54d575f4200ab6a16432fb2896` |
| Android test APK with NFC service descriptions | `9b12886fcb3d88baf4321d8c09b363a39ce00f089de2a04e1e4ab225b5fd0127` |
| Android diagnostic APK | `7a688b2de121ffea55478cb186ef47670400ac1d8eda3045ba6f95a151003819` |
| SwiftUI debug executable | `4f869cdabbd22ab0937892b6a78669a14f78be8c2e6329b05d0b7a3597fa2f96` |
| SwiftUI debug code library | `548950d44e243eebe82af21f6c0ce6b1b28241a746aa04b44746a7cb8e906184` |
| Updated Android test APK | `68e3737ced4a71b325ce0cc8ab90c852775e1c6ff3060f0e9a38a5d902a78691` |
| Updated SwiftUI executable | `b3df5ad53f658db5a8e49bb256527999ed91d84d8b2b1919774a20f3bcef2352` |
| Updated SwiftUI debug code library | `d56072917fefea6db69baf484903f1d7e5fd6abf423c7ff8e36e9f0414452a19` |

The fixture bypasses the QR camera and automates consent. Installed wallet
applications, release builds and formal conformance require
separate evidence.

## Tapping the installed Android wallet with the Compose iPhone verifier

To bypass Android’s app chooser, open **Share nearby → Hold near the
reader** before tapping. A second NFC field after handover can bring up Android's
app chooser and interrupt consent on older wallet builds. Restart sharing on
both devices if that happens. The updated holder keeps its foreground route
through consent and rejects further commands. For negotiated NFC, enable both
reader roles. The reader offers its own GATT service first so removing a QR
fallback service on the holder cannot invalidate that endpoint. QR and static
handover still prefer reader central. If iOS reports that NFC is busy, separate
the devices and dismiss any other NFC sheet before retrying.

On 7 December the Compose iPhone verifier and Android wallet also
exercised the installed-app flow. The tester reported that camera QR worked.
During an unsuccessful negotiated tap all 12 NFC commands succeeded before
iOS reported a changed GATT service. On a later attempt the reader waited for
the holder, but Android showed an app chooser and interrupted consent. The
temporary diagnostics recorded command status and connection events without
presentation contents. They are absent from the updated builds.

The successful local retry used the Android Compose wallet 0.1.0 (1000) and the iOS
Compose verifier on the same phones. The Android APK SHA-256 is
`9116fccd6039083a3955b7f66ac26c87fc522bc7f157dcec7f954d2711e44d91`.
The iOS debug library SHA-256 is
`e925410ee8df4826b249a564e90fa52adf6719c1eb782f9587a776f0be0508d4`.
The tester reported that the NFC exchange worked with both reader roles
enabled for the requested retry. The exact displayed verdict, selected BLE
role, signing settings and device proof were not independently recorded.
This is one installed-wallet interoperability observation. Repeat both
roles separately for release qualification.

### QR delivery and reader-initiated taps on 8 December 2026

On the same phones the Android wallet reported submission while the iPhone
remained on Waiting for holder. Android began disconnecting within a millisecond
of the last notification callback. That callback can precede delivery. The
holder now keeps GATT available until disconnect or a one-second deadline.
The tester reported working driving licence QR after updating just the wallet.
The exact verdict and end-to-end latency were not recorded.

Both verifier apps observe session events. There is no result polling interval.
The reader can close immediately when the holder includes termination with
its response. If the reader sends termination it still allows the write to drain.
This change removes up to one second of cleanup in the former case. It does
not bound transfer, cryptographic verification or rendering time.

With the updated Android demo, start **Tap wallet with NFC** on the reader.
Tap the unlocked Android phone, choose walt.id if prompted and follow the
system prompt to tap again. Unlock the wallet when needed. Keep the scan
open and repeat the tap when sharing is ready. Separate at the checkmark.
Android routing and launch restrictions can require starting sharing manually.

A generic NDEF selection can request the sharing screen. The app only accepts
the latest in-process request, for up to one minute, after wallet unlock and
trust loading. Normal permissions and disclosure approval still apply. A
reader may retry before successful NDEF selection within its original deadline.
After selection, an interrupted handover requires a fresh exchange.

The tester then confirmed that starting from the unlocked Android home screen
opened sharing automatically, kept the Compose iPhone scan active and reached
a verdict. Driving licence QR also worked and felt faster. No exact timing,
verdict label or BLE role was captured. These observations cover local Compose
builds on the phones above. They do not qualify SwiftUI or distributed builds.

| Tested component | SHA-256 |
|---|---|
| Android wallet APK | `f3f05aca580f3ed8725d828e6078e3ca9a8055c8d35cd4c7772181398bba5d53` |
| Compose iPhone debug library | `1cb51807523b5d5a4248fe0d39cabf88ba76f04c270ee8a8f2f29b0a073a4e4f` |

Later changes tightened pending tap handling, covered Android reader field loss
during connect and removed a duplicate wait in the iOS holder. Repeat the
physical checks on the release candidate.

## Physical release checklist

Each cell below needs an independent record for every supported engagement.
A blank cell is an open qualification item. Record unavailable capabilities
and the reason explicitly.

| Reader | walt.id Android | walt.id iOS | EUDI Android | EUDI iOS |
|---|---|---|---|---|
| Compose Android | Camera QR verified | Camera QR verified from Compose and SwiftUI | Light-mode QR reached consent, PID signer rejected | |
| Compose iOS | Camera QR and negotiated NFC verified. Tester also completed a tap from the Android home screen | | Light-mode QR reached consent, PID signer rejected | |
| SwiftUI iOS | Camera QR and negotiated NFC verified | | Light-mode QR reached consent, PID signer rejected | |

In an earlier SwiftUI camera check, the tester used the same
phones and native demo 0.1 (1). The walt.id Compose wallet 0.1.0 (1000)
returned a presentation whose issuer the reader did not trust. EUDI
2026.09.42 (42) displayed an unknown relying party and unavailable requested
document. No EUDI presentation was verified. The precise roots, selected BLE
roles and device proofs for these manual runs were not recorded.

Record source and binary revisions, wallet version, devices, OS, engagement,
selected BLE role, request authentication, device proof, trust configuration,
expected fields and actual verdict. Exercise both roles, static and negotiated
handover, optional omission, mandatory omission, refusal, wrong root, disconnect
during review and successful retry. Inspect the signed reader identity on the
holder. Distinguish injected QR from a real camera scan and a synthetic SDK host
from an installed wallet. Keep evidence private and redact all session data.

Direct NFC retrieval, Wi-Fi Aware, provisional NFCv2, server verification
and managed trust-list distribution fall outside this reader profile.

### Subsequent physical review

Peter tested build `10aa348712c7a` with synthetic credentials. Both iOS readers verified
a walt.id Android mDL over QR and negotiated NFC. The Android reader verified both
iOS wallets over QR, including an offline SwiftUI wallet presentation. The selected
roles were recorded for a subset of runs. [Device matrix and build details](https://github.com/walt-id/waltid-identity/pull/2649#pullrequestreview-6228497160)

EUDI Android Wallet Demo 2026.12.44 presented a PID after consent using a matching
request and a light-mode QR. The walt.id readers rejected its signer certificate.
A diagnostic run with the additional document-signing EKU accepted still reported
noncritical EKU, a missing issuer alternative name and a critical basic constraints
extension with CA false under the implemented ISO signer profile. Providing a test
CA establishes an anchor only after the independent signer checks pass.

EUDI PID provider sign/seal certificates have their own profile under ETSI TS 119
412-6 clause 4, which builds on EN 319 412-2. The verifier now selects the ISO or ETSI
profile by document type, and the certificate profile policy can be turned off for
interoperability testing. PID profile qualification remains open pending a conforming
PID and an independently provisioned Luxembourg test CA on Android and both iOS
readers. [ETSI TS 119 412-6](https://www.etsi.org/deliver/etsi_ts/119400_119499/11941206/01.01.01_60/ts_11941206v010101p.pdf#page=9)
