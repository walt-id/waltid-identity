# Mobile proximity verifier

The reader runs locally and keeps one exchange in memory. Use a holder on a
second device. The reader scans the holder's QR or taps it for conventional
NFC handover, then retrieves over BLE GATT.

| Integration | Start here |
|---|---|
| Kotlin on Android or Compose on iOS | [Mobile SDK](../waltid-libraries/protocols/waltid-verifier-mobile/README.md) |
| Native iOS | [Swift package](../waltid-libraries/protocols/waltid-verifier-sdk-ios/README.md) |
| Reference apps | [Compose](../waltid-applications/waltid-verifier-demo-compose/README.md) and [SwiftUI](../waltid-applications/waltid-verifier-demo-ios/README.md) |
| Custom connected bearer | [Shared reader engine](../waltid-libraries/credentials/waltid-mdoc-proximity/README.md#reading-a-presentation) |
| Hardware qualification | [Local two-device driver](../scripts/proximity-physical/README.md#native-verifiersdk-against-a-disposable-android-holder) |

## Integration decisions

Provision the trusted issuer roots independently of the holder. Each root
must be a CA certificate with certificate-signing usage. The reader checks
its validity even when the holder sends only the document signer. Request only
the elements required for the transaction. Set retention intent accurately.
An optional reader signing identity lets the holder authenticate the request.
Its certificate chain and the roots used to verify the issuer serve different
purposes. Revocation remains unchecked.

Handle all terminal states. A completed exchange can contain an invalid,
untrusted, incomplete or declined result. Only consider accepting a verified
presentation. Then check each requested value, its source and the application's
own policy. For example, a verified age assertion can be false. Clear disclosed
data on dismissal. Avoid recording QR payloads, keys, claims and portraits in
analytics or diagnostic logs.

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
Keep the phones apart until the iPhone reader sheet appears, then separate
them when it closes.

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

## Physical release checklist

Each cell below needs an independent record for every supported engagement.
A blank cell is an open qualification item. Record unavailable capabilities
and the reason explicitly.

| Reader | walt.id Android | walt.id iOS | EUDI Android | EUDI iOS |
|---|---|---|---|---|
| Compose Android | | | | |
| Compose iOS | | | | |
| SwiftUI iOS | Camera QR, untrusted | | Camera QR, no matching document | |

The two camera observations were reported by the tester using the same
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

Direct NFC retrieval, L2CAP, Wi-Fi Aware, provisional NFCv2, server verification
and managed trust-list distribution fall outside this reader profile.
