# Compose proximity verifier

The Android and iOS hosts use the same Compose screens and Kotlin verifier SDK. No wallet account or backend is required. Use synthetic documents on a second physical device.

## Platform requirements

The demo targets Android 11 (API 30) and later, and declares iOS 17.2 for its Compose host. The iOS deployment setting does not establish runtime compatibility on that OS. A transitive native object targets iOS 18.5. See the [Swift SDK compatibility note](../../waltid-libraries/protocols/waltid-verifier-sdk-ios/README.md) before targeting older devices. Use physical devices for Bluetooth, NFC and Secure Enclave checks.

## Run

From the Identity root with the Android SDK configured, run

```sh
./gradlew -PenableAndroidBuild=true \
  :waltid-applications:waltid-verifier-demo-compose:sharedUI:testAndroidHostTest \
  :waltid-applications:waltid-verifier-demo-compose:androidApp:installDebug
```

For iOS, open `iosApp/ComposeVerifier.xcodeproj` and select a signing team with NFC Tag Reading enabled. The build phase invokes Gradle for the matching device or simulator framework. The project includes the shared demo signing helper from the adjacent native verifier demo. If target membership changes, regenerate with `xcodegen generate` in `iosApp`.

## Try a presentation

1. Select **Age 18+** for a single mDL Boolean, **Driving licence** for names and an optional portrait, or **EU PID** for names from an mdoc with document type and namespace `eu.europa.ec.eudi.pid.1`. An SD-JWT PID cannot satisfy an mdoc request. Open **Settings → Advanced request** to edit the document type, namespace, required fields and retention declarations to match the synthetic wallet credential. Choose **Add document** to request additional document types in the same exchange. Each type must be unique. Choosing another template replaces all edits.
2. Open the gear for **Settings**. **Use bundled test issuers** starts enabled in this demo. The [demo trust bundle](../../docs/mobile-verifier-development.md#demo-issuer-trust) includes the OSS issuer, Portal2 Test and Demo mDL roots and the sandbox test CA. Use these only with synthetic documents. Paste independently obtained IACA certificates into **Custom issuer roots (PEM)** to add issuers. Turn the switch off to use only your own roots. Without any roots a presentation cannot pass issuer trust. The SDK itself requires the caller to supply its trust anchors.
3. Leave signing off for an anonymous request. For a signed request, enable signing and copy the displayed public key. Have your test reader CA issue a reader certificate for that P-256 key. Paste the PEM chain, leaf first. Configure the matching reader CA on the holder if testing trusted reader identity. The private key stays in Android Keystore or the iOS Secure Enclave. The Compose iOS host signs the SDK payload through Security and converts the DER signature to fixed-width ES256 using CryptoKit. The simulator uses a Keychain key.
4. Enable a reader BLE role compatible with the holder, or leave both enabled. Allow nearby devices on Android 12+, location for scanning on Android 11 and Bluetooth on iOS. For QR, grant camera access or enter the exact wallet QR payload manually. Both routes retrieve over BLE.
   For NFC, leave both roles enabled and start **Tap wallet with NFC** with the phones apart. Tap the unlocked Android phone. If Android shows a chooser, separate the phones, choose walt.id and tap again. Unlock the wallet if prompted. Keep the verifier scan open and tap again when sharing is ready. Separate at the checkmark and review the request on the wallet. To avoid the chooser or use an older wallet, open **Share nearby → Hold near the reader** before the first tap. Restart both sessions if handover was interrupted after selection.
5. Review and approve on the wallet. Inspect the verdict, trust, device authentication, disclosed values and missing elements. A verified presentation can contain **false** for the age claim. Check the actual value before making a decision. Settings → Verification policies controls the certificate profile, validity, issuer country and credential status checks. Credential status reports whether the issuer has revoked the document. It is off by default and needs a network connection.
6. Clear the result before the next exchange. Backgrounding cancels the exchange and clears its result. Request settings live in memory. The reader signing key persists for reuse.

## Device checks

Repeat the following with each supported walt.id and EUDI wallet on Android and iOS. Record both app revisions, device models, OS, engagement mode, actual BLE role, authentication, verdict and unsupported combinations separately. Do not record QR payloads or personal data.

- Scan QR and use static and negotiated NFC handover. Exercise central-only, peripheral-only and dual-role selection.
- Compare a trusted root, an unrelated root and missing roots. Try a signed request and inspect reader identity on the holder.
- Decline, omit an optional field, omit a required field and check the displayed outcomes.
- Deny permissions, interrupt Bluetooth, cancel during review and start a fresh exchange.
- Check portrait display, large text, dark mode and screen-reader labels.

Simulator builds and request tests do not qualify radio interoperability. No physical compatibility claims are made here.
