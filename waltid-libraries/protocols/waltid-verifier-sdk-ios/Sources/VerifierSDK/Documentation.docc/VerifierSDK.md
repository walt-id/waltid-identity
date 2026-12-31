# ``VerifierSDK``

Read and verify a nearby holder's mdoc offline.

The package targets iOS 15.4. An embedded Signum object was built with an iOS 18.5 minimum. Runtime support below 18.5 is unqualified pending a compatible dependency build and device testing.

## Configure the host

Supply NSBluetoothAlwaysUsageDescription and request Bluetooth access in the application. A QR scanner also needs NSCameraUsageDescription. For conventional NFC handover enable the Near Field Communication Tag Reading capability, include TAG in the reader-session formats entitlement, add NFCReaderUsageDescription and list D2760000850101 in com.apple.developer.nfc.readersession.iso7816.select-identifiers. Keep Bluetooth enabled for retrieval after the tap.

## Run one exchange

```swift
import VerifierSDK

let verifier = Verifier()
let request = ProximityVerificationConfiguration(
    documents: [RequestedDocument(
        docType: "org.iso.18013.5.1.mDL",
        elements: [RequestedElement(namespace: "org.iso.18013.5.1", name: "age_over_18")]
    )],
    issuerRoots: [trustedIacaDER],
    engagement: .qr
)
let session = try await verifier.startProximityVerification(configuration: request)
for await state in session.states {
    switch state.phase {
    case .prerequisitesRequired:
        await resolvePermissionsOrRadio(state.message)
        _ = await session.retryPrerequisites()
    case .awaitingEngagement:
        _ = await session.submitQr(await scanHolderQR())
    case .completed:
        if state.result?.verdict == .verified {
            // Evaluate the requested value before granting access.
        }
    default:
        break
    }
}
await session.close()
await verifier.close()
```

The host supplies its trust roots, scanner and permission handling. Select NFC instead of QR to let the SDK read the tap directly and omit the scanner action. Keep the verifier alive during the system sheet. It owns the active session through terminal delivery, including when you keep only the state stream. Close the session explicitly on dismissal or when leaving observation early. Cancellation while awaiting stream updates also stops the underlying exchange.

Only the verified verdict passes every mandatory check and enabled policy. Empty roots cannot establish issuer trust. Keep returned personal data out of logs. For signed requests provide a leaf-first DER reader chain and a matching P-256 signing key handle or an asynchronous raw ES256 signer. The holder independently determines whether it trusts this reader.

## Verification policies

| Policy | Default | What it checks |
| --- | --- | --- |
| `certificateProfile` | On | Signer certificate rules for the document type: ISO 18013-5 for mDLs, ETSI for EU PIDs, none for other documents |
| `documentValidity` | On | Validity period of the signed document |
| `issuerJurisdiction` | On | Issuing country or state in the certificates and the document |
| `credentialStatus` | Off | Issuer status list or identifier list. Needs a network connection |

Set `policies` in the configuration to change the selection. Issuer signature, data integrity, device authentication, key authorization, configured roots and age proofs always run. Turn a policy off for interoperability testing. A policy that is off is reported as skipped and a document it would have rejected can be verified.

The result lists every policy for each presented document as passed, failed, skipped, not applicable or unavailable. An enabled policy that cannot reach a decision gives the `indeterminate` verdict. The status request is made only after the local checks pass and the issuer reaches a configured root. The status server sees that a reader downloaded the list and its IP address, but not which document is being checked, unless the issuer gives each document its own list. `revocationChecked` is true only when the status was read for every presented document. Revocation of the signer certificate itself is not checked.

## Read age answers

For an mDL age request, read `VerifiedElement.ageOver` for the authenticated Boolean
and `signedName` for the issuer's actual field. For example, a signed `age_over_21`
of true can answer an `age_over_18` request. A false answer fails the requested
age check even when the document verdict is verified. A missing or refused field
has no age answer. A wallet that returns an ISO DeviceResponse error ends the
session with the `peerResponse` failure and the status in its message.
