# In-Person Proximity Presentation

Present mdoc credentials to a nearby reader through the Wallet SDK's
authoritative ISO/IEC 18013-5 session.

## Overview

For the shared workflow, including the state observer and holder decisions, see [Integrate a nearby session in Kotlin or Swift](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#integrate-the-session). Use ``Wallet/proximityPresentationCapabilities(configuration:)`` to check availability before opening a ``ProximitySession``.

The default configuration selects QR engagement and Bluetooth Low Energy
retrieval. Capabilities keep implementation, profile permission, runtime
observation, and selection separate for QR, NFC, BLE, and Wi-Fi Aware. An
unprobed method reports `notChecked`. Hosts derive startability from the viable
selected routes; an unavailable optional route does not block a usable route.

A session variant owns its engagement and compatible retrieval. Optional QR
fallback has its own nonempty plan; it may use different bearer choices. Shared
BLE roles/policy and conventional NFC length limits must match because the
session uses one capability probe and one conventional NFC application. The
provisional NFCv2 variant carries its own command limit and always includes
same-channel retrieval. Both conventional plans and NFCv2's optional hybrid
bearer use `wifiAware: true` to select Wi-Fi Aware. A conventional plan with
`bluetoothLowEnergy: nil, wifiAware: true` is valid. iOS reports that transport
unimplemented; Android provides the mandatory NCS-SK-128 path. There is no public
single-choice cipher policy. Concurrent QR and NFC Wi-Fi routes own independent
ephemeral keys and derived service names, and the winning key stays paired with
its exact engagement and handover:

```swift
let nfcConfiguration = try ProximityConfiguration(
    session: .nfc(.init(
        handover: .negotiatedHandover,
        retrieval: .init(nfc: .init()),
        qrFallback: .init()
    ))
)
```

When the user selects a prepared NFC engagement, call
``ProximitySession/presentNfc()`` to open the iOS system sheet. The
request waits for NFC resources without replacing the engagement or session
keys. Repeated requests during emulation have no effect. Calls outside NFC
engagement readiness are ignored, and failures arrive through the state stream.
This explicit action also works when the optional presentment assertion has
expired or cannot be acquired during its cooldown.

On iOS, the SDK installs its `CardSession` adapter automatically, but the host
app must also be approved and provisioned by Apple for HCE. The package includes
`HCE.entitlements.example` as a ready-to-copy template for the three ISO
applications used by this flow:

- `D2760000850101` — NFC Forum Type 4 Tag/NDEF engagement;
- `A0000002480400` — conventional mdoc device retrieval;
- `A0000002480401` — provisional NFC Engagement v2.

The example is deliberately not selected by any build configuration. After the
Apple capability and provisioning profile are available, copy its keys into the
host app's entitlements and select that file through the app target's Code
Signing Entitlements setting. Adding these keys without the corresponding Apple
authorization does not create a usable or validly signed HCE build. Capability
checks remain fail-closed when `CardSession` is unsupported or ineligible, and
physical card emulation cannot be exercised in the iOS Simulator.

The SDK requests Apple's optional `NFCPresentmentIntentAssertion` when the user
starts the NFC presentation. The assertion suppresses interference from the
default contactless app while it remains valid, but its documented 15-second
lifetime is not treated as CardSession availability. The SDK holds a successful
assertion without renewing it automatically and continues the explicitly started
CardSession if assertion acquisition fails or the assertion later expires.

For background handling, read ``ProximitySession/systemPresentationActive``
at the transition. It becomes true when the adapter enters `startEmulation()` and
clears when emulation ends, fails, is invalidated, or loses to another engagement.
NFC configuration, an armed card session, and the optional presentment assertion
alone do not grant an exemption. The native and Compose hosts preserve the session
only during that actual system-presentment interval; ordinary backgrounding during
QR display, review, or post-handover BLE still interrupts it. This follows Apple's
[CardSession lifecycle](https://developer.apple.com/documentation/corenfc/cardsession).

Device signature is the default holder-authentication policy. Configure
``ProximityDeviceAuthenticationPolicy/macOnly``,
``ProximityDeviceAuthenticationPolicy/preferSignature``, or
``ProximityDeviceAuthenticationPolicy/preferMAC`` explicitly when the selected
profile permits it. The SDK freezes the chosen method on each credential option
before review and never falls back after consent. The pinned EUDI profile
currently requires ``ProximityDeviceAuthenticationPolicy/signatureOnly``.

### Resolve prerequisites

Render ``ProximityCapabilities/remediationActions`` in product
language. The host app owns permission prompts and settings navigation. After
performing an effect, report its privacy-safe result without attaching platform
objects or raw error text:

```swift
let result = await requestBluetoothPermission()
let outcome: ProximityHostActionResult = result ? .completed : .failed
_ = try await session.dispatch(
    .reportRemediation(.requestBluetoothPermission, outcome)
)
```

The SDK checks that the remediation belongs to the current prerequisite state,
re-queries platform capability after a completed effect, and only then prepares
fresh engagement material.

### Review and approve

``ProximityReview`` contains display-safe reader authentication and
trust facts, document requests, retention intent, eligible credentials,
disclosure alternatives, use-case and purpose assertions, and any recognized
application authorization. These are protocol facts, not UI-derived state.

Display values from `review.issuerClaimsJSON` for the selected credential and
offered fields in each document. Include required fields, applicable profile
contributions and the accompanying issuer authentication and device proof.
Build ``ProximitySubmission`` only from the current review and dispatch
`.approve(reviewID: review.reviewID, submission: submission)` or
`.decline(reviewID: review.reviewID)`. A valid decision consumes that identity once;
invalid submissions leave the review available for correction. Acceptance records
the holder's decision, while signing and transmission may still fail.

The SDK owns accepted values and detaches host projections. It binds and revalidates credential, holder-key, reader-trust, status, disclosure,
and application-profile state before it sends a response. A stale or changed
selection returns a typed rejection and does not disclose data. Recovery distinguishes
retrying prerequisites in the active session from starting a new session after a
terminal failure.

Reader-authentication statements remain distinct by scope, document index, and
statement index. During protected-key work,
``ProximityState/authorizingHolderKey(_:)`` carries one
``ProximityHolderAuthorizationRequest`` per approved document so a mixed
signature/MAC response cannot be collapsed into a global authorization method.

### Approve before reconnecting

``ProximityApproval`` keeps approval timing separate from transport selection.
The default is `.askEachTime`. `.prepareBeforeSharing` authenticates the reader,
collects its request without credential disclosure, and ends that connection with
`.preparationRequired(plan, reason)` after transport cleanup. Show the plan's
reader, credential choices, selected fields, declared purpose/retention, and
application requirements before calling `try plan.approve(submission)` from the
holder's deliberate approval action. Honour `requiredElements`, including a
requested mDL portrait. A `.prepared(sharing)` result is used only in a new session
with `configuration.withApproval(.prepared(sharing))`.

[Start a new session after approval](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#prepare-a-share-before-reconnecting).

Plans expire after ten minutes. Prepared approvals are opaque, wallet-bound,
one-use objects with a 60-second monotonic deadline; they are never persisted.
The SDK compares the exact authenticated reader certificate, request, selected
credential contents and application conditions, and repeats normal reader, key
and credential checks. Changed requests require a new holder decision, and
retries cannot reuse the approval. Use `remainingSeconds` for the ready countdown;
revoke and close on cancellation or backgrounding, except during the actively
owned Core NFC sheet. Permission setup must not retain an armed approval when the
holder leaves the app.

While the Core NFC system sheet is presenting, the bundled iOS adapter blocks app
review. It collects an eligible request and closes before review, including in
`.askEachTime`, then requires a second connection. Conventional NFC-to-Bluetooth
handover permits connected review after the sheet closes. NFC v2 can retain that
sheet while an alternate bearer connects or carries messages; the SDK checks the
current presentation state for each request. `connectedRoute.transport` reports
the last received message bearer, or the initial connection before any message. Preparation needs one named, authenticated trusted
reader covering all requested documents; other readers require an interactive
route. Protected-key authorization remains mandatory and subject to OS prompt
availability. A completion receipt describes the final exchange. After closing,
read ``ProximitySession/delivery`` even on failure, refusal or cancellation.
Earlier handoffs remain recorded. Check any unconfirmed exchange with the
reader before retrying. Only the reader can confirm acceptance.

### Configure reader trust

Follow [Require a trusted reader and current status](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status) for the paired
Kotlin and Swift configuration, consent outcomes, offline behavior and rotation. On iOS with
WalletCore, install the built-in CRL evaluator directly as the reader status check. A forwarding
wrapper lacks the validated path. Set `.requireTrusted` as well. Without a status check, a valid
path can establish trust with unchecked status.

Show ``ProximityReview/trustedReaderName`` when available. Otherwise inspect each statement's
scope, trust and request-local signing certificate index. Keep authority names separate.

For holder-managed material, read the current account and settings revision before preparing
``ProximityReaderTrustImportPreview``. Show every proposed root fingerprint and signer policy.
After independent verification and explicit confirmation, save the encoded proposal only if the
account and revision still match in the same transaction. Otherwise start a new review.

The importer checks new material at import time and limits each file to 1 MiB. Bound aggregate
storage separately. Decode checks structure and parseability. Block sessions on recovery failure.
A new evaluator checks current trust and can call live providers repeatedly before disclosure.

For managed wallets, restrict the accepted sources and call
``ProximityReaderTrustSettings/trustConfiguration(revocationPolicy:signerRevocationPolicy:requiredIACAIssuerCertificateDER:)``
with required checks. Reject an empty result. Install the resulting policy and set the session
threshold explicitly. ``ProximityReaderTrustSettings/applying(to:replaceReaderPolicy:)`` installs
only stored material. Replacing an evaluator or weakening the threshold requires explicit permission
and discards deployment checks. The profile can still reject the threshold.

### Lifecycle

Only one proximity session can be active per wallet. Cancellation is available
in every non-terminal state where the SDK reports it as legal. Await
``ProximitySession/close()`` on exit and before restarting or switching accounts,
including after a terminal state. Closing is idempotent. A new session creates fresh
engagement identifiers and ephemeral key material.

An unmatched final request ends in `ProximityState.noData(exchange:unsatisfiedRequest:)`.
Its required summary preserves every original requested document, index, namespace, field and retention
intent. It contains no credential values or identifiers; reader authentication was not evaluated.
Construct it as `.noData(exchange: exchange, unsatisfiedRequest: request)` and destructure it
as `.noData(let exchange, let request)`. Holder decline and sharing failures use their existing
completion/failure states.
 No credential
data was sent for that request; earlier exchanges in the same session may have
shared approved data. Render `ProximityReview.readerAuthenticationSummary` for
the request summary: it accounts for document and whole-request authentication coverage.
Malformed or cryptographically invalid authentication and revoked readers are rejected
before a review is produced. Render those outcomes from the session's terminal error,
not as consent-time warnings. Individual `readerAuthentication` entries remain
available for detailed inspection of requests that reach review.

### Recoverable host input

Construct application-supplied configuration, trust decisions, profile authorizations,
and disclosure submissions with `try`. Invalid values throw `WalletError.invalidInput`
before a model can reach the bridge. A throwing trust evaluator or application-profile
implementation can propagate that error; it must not turn invalid evidence into trust.
`ProximityConfiguration()` remains the fixed, valid default. Handle construction errors
in the host UI instead of using `try!` for imported or user-supplied values.
