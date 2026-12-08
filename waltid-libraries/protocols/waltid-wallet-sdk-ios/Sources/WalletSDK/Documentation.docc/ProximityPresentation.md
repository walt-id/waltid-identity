# In-Person Proximity Presentation

Share mdoc credentials with a nearby reader through an ISO/IEC 18013-5 ``ProximitySession``.

## Overview

Start with [Proximity Sharing](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing).
It covers entitlements, route selection, reader trust and the Swift and Kotlin session loops.

### Resolve prerequisites

Pass the same configuration to ``Wallet/proximityPresentationCapabilities(configuration:)`` and session start.
The default uses QR engagement and Bluetooth retrieval. Check complete selected routes. An unprobed
method is unknown. A missing optional route need not block an available one. iOS lacks Wi-Fi Aware retrieval.

The host owns permission prompts and settings navigation. Present ``ProximityCapabilities/remediationActions``
in the app’s language and return the outcome without raw errors. The SDK checks that the action
is current and probes again before creating fresh engagement material.

### Handle the iOS NFC sheet

The Swift SDK installs its CardSession adapter. For physical emulation obtain Apple approval and a matching
profile. The package’s `HCE.entitlements.example` illustrates the application identifiers. Select the signed
host entitlement file explicitly. Simulator builds cannot exercise card emulation.

When NFC is ready and the holder chooses it, call ``ProximitySession/presentNfc()``. Observe the state
stream for failures. Repeated calls during emulation have no effect. The optional presentment assertion
can expire independently of emulation. The SDK does not renew it automatically.

At a background transition, check ``ProximitySession/systemPresentationActive``. Preserve the session only
during actual system presentation. An armed session, an assertion or Bluetooth handover alone is
insufficient. See Apple’s [CardSession lifecycle](https://developer.apple.com/documentation/corenfc/cardsession).

### Review and approve

Build ``ProximitySubmission`` from the current ``ProximityReview``. Show the selected values, required
contributions, retention intent and authentication coverage across all documents. Invalid input can
be corrected while the review remains available. A valid decision consumes that review once.
The SDK rechecks the credential, key, disclosure, trust, status and application policy before sending.

Device signature is the default. Choose a different ``ProximityDeviceAuthenticationPolicy`` only when the
profile allows it. The selected method is fixed before approval. Handle throwing initializers for
configuration, trust evidence and submissions, especially when importing settings or using app profiles.

### Approve before reconnecting

The system NFC sheet can prevent interactive review, including with an alternate bearer. The current
system presentation state determines whether review is possible. The last received message determines
the reported connected transport after the initial connection.

Follow [Prepare a share before reconnecting](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#prepare-a-share-before-reconnecting)
when review requires a second connection. Preparation needs one named, trusted authenticated reader
covering every document. Plans expire after ten minutes. A prepared approval belongs to one wallet
and one use. Display its 60-second countdown from `remainingSeconds`. Revoke and close on cancellation
or ordinary backgrounding. A changed request needs fresh consent. Protected keys can still require a prompt.

### Configure reader trust

Use [reader trust settings](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#configure-reader-trust)
to select acceptable sources, revocation checks and the session threshold. Bind confirmation of a
``ProximityReaderTrustImportPreview`` to the same account and settings revision when saving.
Limit aggregate storage separately from the per-file limit. Decoding checks structure. Evaluation
can contact live providers again. Block the session if required policy cannot be restored.

### Close and check delivery

Only one session can be active per wallet. Await ``ProximitySession/close()`` on exit, even after a
terminal state. Check ``ProximitySession/delivery`` for earlier handoffs, including after refusal,
cancellation or failure. Confirm uncertain exchanges with the reader before retrying.

An unmatched final request ends in `noData`. The summary preserves requested fields and retention intent.
It carries no credential values. Reader authentication was unevaluated for that request. Earlier
exchanges may already have shared data. Handle invalid authentication and revoked readers as terminal
errors when the session rejects them before review.
