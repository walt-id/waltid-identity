# Optional local proximity tests

This harness provides an isolated Android test APK, an iOS test host and a local
controller for a pinned Multipaz Android reader. **The harness has compile and
hardware-free guard evidence only. No physical configuration is qualified by its
addition.** Existing physical runs remain separately authorized; adding this
entry point does not resume a paused run.

The reader uses Multipaz Android `0.100.0`, revision
`7c0988bee3384d13a0732e0c33336ae0faf3b863`. Its NFC retrieval SELECT is corrected
to the selected standard, as documented in the
[peer provenance](../../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/androidHostTest/kotlin/id/walt/wallet2/mobile/peer/README.md).
This is a modified independent reader, not an unmodified Multipaz interoperability
claim. No peer dependency is added to published runtime artifacts.

## Supported entry points

| Configuration | Holder | Reader | Assertion and operator action |
| --- | --- | --- | --- |
| `ble-gatt-central`, `ble-gatt-peripheral` | Android API 30+ / iOS 26+ | Android API 30+ | Exact fields, issuer/device authentication, configured trust and actual GATT bearer; accept disposable-host OS prompts |
| `ble-l2cap-central`, `ble-l2cap-peripheral` | Android API 30+ / iOS 26+ | Android API 30+ | Same oracles, with actual L2CAP selection and PSM; fallback to GATT fails |
| `nfc-direct-disconnect` | Android API 30+ | Android API 30+ with NFC reader | Fragmented response, review-time field loss and stale-approval rejection; position the phones for each round |
| `nfc-ble-continuation` | Android API 30+ / eligible signed iOS 26+ host | Android API 30+ with NFC reader and BLE | BLE request/response after the reader disables its NFC field; position the phones and accept any supported NFC sheet |

The role suffix names the **holder's** BLE role. Each invocation performs one
successful exchange, a disconnect while review is pending with no received data,
then a fresh successful exchange. It checks exact two-field disclosure, signatures,
digests, configured issuer trust and rejection under a different root. Test credentials
are synthetic Ada/Lovelace documents with fresh in-memory keys. No wallet account or
ordinary application storage is used.

iOS direct NFC and prepared-sharing/lifecycle/permission procedures need a separate
named-host procedure. Browser reader discovery has no controllable reader in this
entry point. Wi-Fi Aware retrieval remains blocked without an independent peer.
Protected keys, camera quality and human accessibility checks remain separate.
These cases must not be reported as passed or skipped by selecting a nearby configuration.

## Run after selecting disposable hosts

Commit or isolate the source first; the controller requires a clean exact revision.
Android requires `adb`, the configured SDK and two explicitly selected physical
serials. The iOS variant requires Xcode, `xcodebuildmcp`, `xcresultparser`, a signing
team and a distinct bundle ID ending in `.proximityphysical`. The controller builds
the host, checks its actual signed identity and, for NFC, its signed HCE entitlement
and AID prefixes before installing/running the selected hosts.

```sh
python3 scripts/proximity-physical/run.py \
  --opt-in physical-local --holder-platform android \
  --holder-id SELECTED_HOLDER_SERIAL --reader-id SELECTED_READER_SERIAL \
  --configuration ble-gatt-peripheral

python3 scripts/proximity-physical/run.py \
  --opt-in physical-local --holder-platform ios \
  --holder-id SELECTED_IPHONE_UDID --reader-id SELECTED_READER_SERIAL \
  --configuration ble-gatt-peripheral \
  --ios-bundle YOUR_BUNDLE.proximityphysical --ios-team YOUR_TEAM \
  --controller-address YOUR_MAC_PRIVATE_LAN_IPV4
```

For iOS NFC continuation, supply `--ios-entitlements PATH_TO_APPROVED_HOST_ENTITLEMENTS`.
Signing identity alone does not establish runtime HCE eligibility. The real
CardSession and Bluetooth checks still run in the host; unsupported access fails.
The Mac and iPhone must share the selected private LAN. A random per-run token
protects the temporary HTTP controller; its endpoint is bound to the supplied
address, carries only synthetic fixture/control material, and closes on cleanup.

The controller installs only `id.walt.proximity.physical` on selected Android phones,
grants that disposable APK's declared permissions and stops that package afterward.
It does not uninstall apps or change ordinary wallet/reader configuration. It removes
only this run's UUID control directory. The iOS host is stopped using the PID reported
by its authenticated start event. Cleanup failure fails the run and identifies that
further cleanup is required; a missing PID cannot justify stopping an unrelated app.

## Discovery and evidence

Default Gradle sources contain no physical classes. Opt-in
`-PenableProximityPhysicalTests=true` adds the Android test-only sources and changes
the test application ID; normal CI/emulator scripts also exclude the runtime-retained
`id.walt.mobile.test.PhysicalDeviceTest` annotation. Physical framework compilation
uses `-PenableWalletSdkPhysicalFixtures=true` and writes to a separate output directory.
Both Gradle flags reject CI environment variables. The iOS project under
`waltid-wallet-sdk-ios/PhysicalTests` has its own scheme and test plan and is outside
package/default demo discovery. Its runtime preflight rejects simulators and missing
local selectors. A precondition failure is never a successful early return.

Hardware-free controller and policy tests:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s .github/scripts/mobile-ci -p 'test_*.py'
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/proximity-physical -p 'test_*.py'
```

Per-run output is `build/proximity-physical/<UUID>/result.json` unless `--output` is
specified. The shared report retains exact source, peer revision, fixture, OS versions,
APK hash, signed-host identity when applicable, observed routes/bearers, test verdicts
and phase timings. The `private` subdirectory holds build/test diagnostics and raw
test results; do not publish it as a sanitized report. Shared evidence omits serials,
UDIDs, QR payloads, certificates, process IDs and the controller token. Timing is
controller observation time, not a comparison of device clocks or a measurement of
operator action latency. Unsupported/missing peers, failed builds, absent test IDs,
skips, timeouts and cleanup failures cannot produce a passing report.

## Native VerifierSDK against a disposable Android holder

The separate `mobile_reader.py` driver runs a single local exchange against the
SwiftUI demo. By default it injects the exact holder QR payload and synthetic
public anchor through the launch environment. With an NFC-enabled reader build,
select `--engagement nfc-static` or `--engagement nfc-negotiated` and bring the
phones together when prompted. These modes acquire engagement over the actual
NFC channel. All modes exercise BLE discovery, transport, holder authentication
and verification. Camera scanning, third-party wallets and manual consent
require separate checks. The disposable holder approves
only the two synthetic name fields after the controller observes its review.

Build the isolated holder from the Identity root.

```sh
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleAndroidDeviceTest \
  -PenableProximityPhysicalTests=true -PenableAndroidBuild=true -PenableIosBuild=false
```

Build the VerifierCore release XCFramework and install the native verifier demo
on the selected iPhone in Debug with `VERIFIER_DEVICE_TEST` added to the active
Swift compilation conditions. Allow Bluetooth access and keep both phones
unlocked. The driver installs or updates the disposable Android test APK and
relaunches the test reader. Select the intended devices explicitly.

```sh
python3 scripts/proximity-physical/mobile_reader.py --opt-in physical-local \
  --android SELECTED_ANDROID_SERIAL --iphone SELECTED_IPHONE_ID --holder-role peripheral
```

Repeat with `--holder-role central` and with `--wrong-root`. A pass requires
the matching run's exact synthetic disclosures, expected trust and verdict,
device authentication and a completed holder test. The report under
`build/reports/physical-reader` is local. Keep instrumentation output private.
Record the installed reader build and device versions separately before using
the result as qualification evidence. The independent Multipaz driver retains
its own three-round checks.

For an actual tap, add `--engagement nfc-static` or
`--engagement nfc-negotiated`. Enable NFC on Android and use a signed iPhone
build with NFC Tag Reading. Keep the phones apart until the Core NFC sheet
appears. Hold the top of the iPhone against the Android NFC antenna until
handover finishes. Bluetooth must remain available. The QR path injects the
holder payload and does not exercise camera permissions or decoding images.

The controller reuses an identical installed test APK and checks that Android
can resolve its activity and, for taps, its HCE service. If the holder never
reaches review, inspect the last holder event and matching reader phase in the
private report. A transport failure or missing observation cannot establish a
verification verdict. Retry with a new run and keep the failed record.

For ReaderAuth, install Python's `cryptography` package and add `--signed`.
The debug fixture exports its public P-256 key. The controller creates a
temporary test CA in memory and issues a one-hour reader certificate for
that key. The iPhone signs using the demo's Secure Enclave key. The Android
fixture verifies the signature and must report `ValidButUntrusted` because
it has no independently configured reader CA. This is independent of the
reader's issuer trust verdict. Unsigned runs must report `Absent`.
