# Native SwiftUI proximity verifier

This standalone app consumes the local Swift `VerifierSDK` package. The view model owns one foreground session, observes its state stream and closes both the session and verifier. The app uses CodeScanner for wallet QR capture and the SDK for NFC handover and BLE retrieval.

The app declares iOS 16 for its SwiftUI navigation. The Swift Package declares iOS 15.4. A transitive native object targets iOS 18.5, so runtime compatibility on earlier releases remains unverified. See the [SDK compatibility note](../../waltid-libraries/protocols/waltid-verifier-sdk-ios/README.md).

## Build and test

Assemble the local binary dependency from the Identity root before opening the project.

```sh
./gradlew -PenableIosBuild=true :waltid-libraries:protocols:waltid-verifier-mobile:assembleVerifierCoreReleaseXCFramework
```

Open `VerifierDemo.xcodeproj`, select a signing team with NFC Tag Reading enabled and run the VerifierDemo scheme. Use Product → Test for request, certificate, signing and interface tests. The signing test verifies the shared Compose host helper against the public key displayed for certification. Simulator results exercise a software key. Regenerate the checked-in project with `xcodegen generate` when target membership changes.

## Try a presentation

Choose Age 18+, Driving licence or EU PID, then scan the wallet QR or tap with NFC. Open the gear for Settings. Under Advanced request, edit document types, fields, required flags and retention intent. Returning home keeps those edits. Selecting a preset replaces them.

The [bundled demo issuer roots](../../docs/mobile-verifier-development.md#demo-issuer-trust) are enabled by default. They cover the OSS issuer, the Portal2 Test and Demo mDL issuers and the sandbox test CA. Use synthetic documents only. Additional PEM roots extend trust. Turn off **Use bundled test issuers** to rely exclusively on your roots, or leave the custom field empty as well to inspect presentations without trusting any issuer. The physical fixture uses only its supplied roots.

Follow the [shared demo walkthrough and device checks](../waltid-verifier-demo-compose/README.md#try-a-presentation). For ReaderAuth, have a test reader CA certify this app's displayed public key. On physical iPhones the key is generated in the Secure Enclave. A certificate issued for another app's key cannot be reused. The simulator uses Keychain storage for development and cannot qualify NFC or Bluetooth exchanges.

The app keeps results in memory. It covers the interface while the scene is inactive, including during system prompts, and clears results when backgrounded. Each camera callback targets only the session that opened the scanner. A verified presentation establishes authenticity and required disclosure under the configured roots. Inspect the values separately. Settings → Verification policies controls the certificate profile, validity, issuer country and credential status checks. Credential status reports whether the issuer has revoked the document. It is off by default and needs a network connection.

## Tracking an exchange

The timer shows the current step. Expand **Exchange timing** above the document details to see completed steps. It stays open as the result arrives and remains available after success or failure. The time until the first wallet data includes the holder’s decision and any wait for the first Bluetooth packet. Short steps can be combined when the app receives several updates at once. The app keeps these measurements in memory and clears them with the exchange.

The result or error shows the selected channel and reader role. The byte count includes framing. The transfer time runs from the first read to the assembled message or a failed read. L2CAP stream reads can span multiple radio packets. For incomplete streams, the app shows the expected frame size once the length prefix is valid. Switch off **Settings → Prefer L2CAP** to try the same request over GATT on the next exchange.

For a slow driving licence presentation, repeat the same request with the optional portrait removed under **Settings → Advanced request**. Compare Bluetooth transfer and document checks separately. Keep the devices nearby after either QR or NFC engagement. A tap sets up the connection and the response travels over Bluetooth.

## Optional synthetic two-device fixture

Only a Debug build compiled with the additional Swift condition `VERIFIER_DEVICE_TEST` accepts fixture input. Use a disposable application installation. Set `WAL_READER_PREFLIGHT=1` on a separate launch to request Bluetooth permission before opening a time-limited holder session.

Pass these environment variables through the device launch tool without printing their values.

| Variable | Content |
|---|---|
| `WAL_READER_RUN` | Fresh non-sensitive run label. Its presence selects the fixture view. |
| `WAL_READER_EXPORT_KEY` | Set to `1` with a run label to write only the run label, `keyReady` phase and reader public key PEM to the report, then return without a session |
| `WAL_READER_CHAIN` | Optional PEM chain for ReaderAuth, leaf first. Certify the exported public key with a synthetic reader CA. The private key stays on the device. |
| `WAL_READER_ROOT` | Independently obtained synthetic issuer root in PEM format |
| `WAL_READER_ENGAGEMENT` | `qr` (default) or `nfc` |
| `WAL_READER_QR` | Exact holder engagement payload for QR only |
| `WAL_READER_ROLE` | `central`, `peripheral` or `dual`, from the reader perspective |

The fixture uses the same SDK and view model as the demo, uses the supplied QR payload or live NFC handover and requests the two name fields. Read `Documents/verification.json` from the app container and require the current run label, completed phase, verified verdict, trusted issuer and an exact match to the synthetic Ada/Lovelace fixture. The exchange report excludes the QR, certificates and disclosed values. This exercises the live BLE exchange independently of camera capture. Ordinary Debug and Release builds exclude the fixture.
