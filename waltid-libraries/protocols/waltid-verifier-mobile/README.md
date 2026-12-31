# Module waltid-verifier-mobile

A foreground mdoc reader that works offline by default for Android and iOS. The SDK accepts a holder QR or reads conventional NFC handover and retrieves over Bluetooth. The iOS reader prefers L2CAP when available. Both platforms support GATT. Applications own prompts, camera UI, trust provisioning and the access decision. No wallet account, server or credential database is required.

## Integration

Enable the relevant mobile Gradle target and add this module to the host's mobile dependencies. Android calls `createVerifier(activity)`. Compose iOS calls `createVerifier()`. Native Swift applications use the sibling VerifierSDK Swift package.

For an Android host in the Identity build, enable `-PenableAndroidBuild=true` and add

```kotlin
dependencies {
    implementation(project(":waltid-libraries:protocols:waltid-verifier-mobile"))
}
```

The Compose demo shows the equivalent mobile source-set dependency. Keep
Gradle's transitive dependency resolution when integrating the SDK. The
`bundleAndroidMainAar` output contains the facade and requires its runtime
dependencies. This delivery uses the local source build. No standalone Maven
release is assumed.

```kotlin
val request = ProximityVerificationConfiguration(
    documents = listOf(RequestedDocument(
        "org.iso.18013.5.1.mDL",
        listOf(RequestedElement("org.iso.18013.5.1", "age_over_18")),
    )),
    issuerRoots = listOf(trustedIacaDer),
    engagement = Engagement.QR,
)
val session = verifier.startProximityVerification(request)
try {
    val terminal = session.state.onEach { state ->
        render(state)
        when (state.phase) {
            VerificationPhase.PREREQUISITES_REQUIRED -> {
                resolvePermissionsOrRadio(state.message)
                session.retryPrerequisites()
            }
            VerificationPhase.AWAITING_ENGAGEMENT -> session.submitQr(scanHolderQr())
            else -> Unit
        }
    }.first { it.phase in setOf(VerificationPhase.COMPLETED, VerificationPhase.FAILED, VerificationPhase.CANCELLED) }
    val result = terminal.result
    val ageCheckPassed = result?.verdict == VerificationVerdict.VERIFIED &&
        result.documents.single().elements.single().ageOver == true
} finally {
    session.close()
}
```

Import the Flow operators `onEach` and `first`. The example leaves rendering, scanning and permission remediation to the host. For NFC set `engagement = Engagement.NFC` and omit the scan action. End the session if the host leaves the foreground, allowing system-owned permission and NFC sheets to finish. Close the verifier when its host is released.

Configure the Android Bluetooth scan, connect and advertise grants appropriate for the selected roles and API level, legacy discovery permissions on older Android, NFC for tap engagement and camera access for QR. On iOS provide Bluetooth and camera usage strings, request Bluetooth authorization from the host and enable Core NFC tag reading for NFC. See the Swift package guide for AID and entitlement details.

## Trust and reader identity

Provision trusted IACA DER certificates independently. Empty roots allow inspection without trusted acceptance. Check the overall verdict before trusting any fields. Required controls request fulfilment locally. Intent to retain is sent to the holder. For an mDL age request, read the typed `ageOver` answer and `signedName` for the threshold the issuer actually signed. A verified presentation can answer false. Treat values, including portraits, as sensitive and avoid logging or persistence.

The default request is unsigned. To authenticate the reader supply a leaf-first certificate chain and ES256 signer. Android can use `androidReaderIdentity(chain, privateKey)` with an Android Keystore handle. A host requiring interactive key authorization can implement the suspend signer with its own prompt. Swift uses `ReaderIdentity(chain:privateKey:)` or an async signer. The holder needs its own reader CA configuration.

## Following a presentation

After `SENDING_REQUEST`, `AWAITING_RESPONSE` means no response bytes have reached the reader. A wallet can finish its send before the reader has the entire message. The first Bluetooth fragment starts `RECEIVING_RESPONSE`. Once the complete message arrives, `DECODING_RESPONSE` covers session authentication and decoding. `VERIFYING` checks proofs and issuer trust. `CHECKING_STATUS` runs only if the optional status policy is reached for a trusted document.

Both QR and NFC use Bluetooth after engagement. The session deadline includes holder approval. After data starts, 30 seconds without a fragment is a transport timeout. A disconnect in the middle of a message fails immediately. Neither case returns a document verdict. Observers of the state flow may skip short phases.

## Verification policies

| Policy                 | Default | What it checks |
|------------------------| --- | --- |
| ` CERTIFICATE_PROFILE` | On | Signer certificate rules for the document type: ISO 18013-5 for mDLs, ETSI for EU PIDs, none for other documents |
| `DOCUMENT_VALIDITY`    | On | Validity period of the signed document |
| `ISSUER_JURISDICTION`  | On | Issuing country or state in the certificates and the document |
| `CREDENTIAL_STATUS`    | Off | Issuer status list or identifier list. Needs a network connection |

Set `policies` in the configuration to change the selection. Issuer signature, data integrity, device authentication, key authorization, configured roots and age proofs always run. Turn a policy off for interoperability testing. A policy that is off is reported as skipped and a document it would have rejected can be verified.

The result lists every policy for each presented document as passed, failed, skipped, not applicable or unavailable. An enabled policy that cannot reach a decision gives the INDETERMINATE verdict. The status request is made only after the local checks pass and the issuer reaches a configured root. The status server sees that a reader downloaded the list and its IP address, but not which document is being checked, unless the issuer gives each document its own list. `revocationChecked` is true only when the status was read for every presented document. Revocation of the signer certificate itself is not checked.

## Validation

Enable both mobile targets with `-PenableAndroidBuild=true -PenableIosBuild=true`. Run this module's `testAndroidHostTest`, `iosSimulatorArm64Test`, `checkKotlinAbi`, `dokkaGeneratePublicationHtml` and `assembleVerifierCoreReleaseXCFramework` tasks. Hardware interoperability requires a separate two-device run.
