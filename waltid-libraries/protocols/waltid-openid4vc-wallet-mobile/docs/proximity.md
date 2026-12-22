# In-person proximity presentation

For the shared workflow, including permission handling, review and cancellation, see [Integrate a nearby session in Kotlin or Swift](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#integrate-the-session). The details below cover Kotlin configuration, transport selection and reader trust.

### Approving before connection

`ProximityConfiguration.approval` defaults to `AskEachTime`. `PrepareBeforeSharing`
authenticates the reader and collects a request, declines that connection without
credential disclosure, then emits terminal `PreparationRequired` after transport
cleanup. Close that session and show the plan's reader, credential choices, exact
fields, declared retention, purpose and application authorizations. Require a
credential choice when several match; honour `requiredElements` (including a
requested mDL portrait). The existing wire-level portrait-denial rule remains in force.

Only after the holder deliberately approves that review, call `plan.approve(submission)`.
A `Prepared` result supplies an opaque `sharing` for a **new** configuration with
`approval = ProximityApproval.Prepared(sharing)`. Do not dispatch `Approve` to the
old connection. `Rejected` gives a display-safe error and requires another review
or reader connection. Plans are recent, in-memory requests that expire after ten
minutes; they are not authorizations or persistent reader templates.

[Start a new session after approval](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#prepare-a-share-before-reconnecting).

A prepared approval lasts 60 seconds (monotonic time) and is claimed once, before
prerequisites or radios start. It is bound to one wallet, the exact authenticated
reader leaf certificate, request/profile, selected credential contents, fields,
retention, purpose and application authorizations. Fresh reader, credential,
revocation and holder-key checks still run. A changed request falls back to
`ReviewRequired(PreparedSharingChanged)` on interactive routes, or ends with a new
`PreparationRequired` on a noninteractive route. It never expands an earlier
approval. Matching requests proceed through normal protected-key authorization;
advance consent does not bypass device authentication or guarantee that an OS
prompt can run during NFC emulation.

Preparation requires one named, authenticated, trusted reader covering all
requested documents. Unnamed, unsigned, untrusted or multiple-reader requests
cannot produce a plan; their ordinary interactive policies remain unchanged.
`NfcHostPlatformAdapter.isUserInteractionBlocked` reports the host's current modal
presentation state. The bundled iOS adapters report `true` while the Core NFC
system sheet is presenting. During that interval, even `AskEachTime` first
collects and declines a trusted request so review can happen after the sheet
closes, followed by a new connection. Conventional NFC-to-Bluetooth handover
permits interactive review after NFC closes. NFC v2 may retain its system sheet
while an alternate bearer connects or carries messages, so the SDK checks the
current host presentation state for each request.

Persist a mode preference only. Keep a plan/approval inside the active journey,
call `sharing.revoke()` and `session.close()` on cancellation or genuine backgrounding,
and exempt only the lifecycle transition owned by the active Core NFC sheet.
Every retry requires a fresh deliberate approval; repeated exchanges cannot use
one prepared approval. `remainingSeconds` is suitable for a ready-screen countdown.
`Completed.receipt` covers the final exchange only. Inspect `session.delivery` after
closing, even on decline, cancellation or failure. Earlier responses may have
left the device. Check any unconfirmed exchange with the reader before retrying.
A local receipt cannot authorize reuse or establish reader acceptance.

Kotlin and Swift proximity types use the `Proximity` prefix.
`ProximityRetrievalOptions` selects conventional retrieval bearers and defaults to BLE.

The default configuration selects QR engagement and BLE retrieval. NFC supports
conventional static/negotiated handover, conventional retrieval, and the explicit
provisional NFCv2 session variant. A retrieval plan can select Wi-Fi Aware with
`wifiAware = true`, including a Wi-Fi-only QR plan with `bluetoothLowEnergy = null`.
Android implements the mandatory shared-key path; iOS reports it unimplemented.
Runtime observations distinguish `NotChecked`, `Available`, and
`Unavailable`; selection is independent. Startability follows each selected
route's own retrieval plan, so an unavailable optional bearer cannot block a
usable route or lend an unrelated bearer to another route.

```kotlin
val nfcConfiguration = ProximityConfiguration(
    session = ProximitySessionConfiguration.ConventionalNfc(
        handover = ProximityNfcHandover.Negotiated,
        retrieval = ProximityRetrievalOptions(
            nfc = ProximityNfcRetrievalConfiguration(),
        ),
        qrFallback = ProximityRetrievalOptions(),
    ),
)
```

The session variant owns engagement and compatible retrieval together. Optional
QR fallback requires a nonempty conventional plan. Shared BLE role/policy and
conventional NFC length limits must match across routes. The provisional NFCv2
variant always includes same-channel retrieval and owns its distinct command
limit; the ISO/IEC 18013-5:2021 profile rejects that variant. Its optional hybrid
Wi-Fi bearer is selected with `wifiAware = true`; QR fallback remains a separate
nonempty conventional plan. The mandatory NCS-SK-128 cipher is enforced by the
transport and has no redundant public policy switch.

When QR and NFC both select Wi-Fi Aware, the SDK generates independent ephemeral
keys and publishers. Each service name follows the required EDeviceKeyBytes
derivation, and the selected connection carries its own key, exact engagement,
and handover into session crypto. Static NFC dual-role BLE uses the shared UUID
that its carrier format can encode; QR retains distinct role UUIDs.

Device signature is the default holder-authentication policy. Applications may
require MAC or choose an explicit pre-review preference with
`deviceAuthenticationPolicy`; the selected method is shown on each credential
option, bound into the immutable review, and never changed after consent. The
pinned EUDI profile currently requires device signature.

`session.connectedRoute` reports the winning engagement and actual connected bearer. It remains
available after the brief connecting state, including during review and after completion. Configured
or advertised methods alone do not establish which route a reader used.

Terminal errors expose display-safe `code`, `message`, and `remediationActions`. For example, NFC
access not accepted maps to application settings. Perform that host action, wait for the application
to return, close the failed session, and create a new session. `ReportRemediation` belongs only to the
active prerequisite loop. The radio-independent engine retains unexpected exception causes on its
failure result for diagnostics; raw exception text must never be rendered as presentation content.

Host applications perform permission or settings effects named by
`capabilities.remediationActions`, report the privacy-safe outcome with
`ProximityAction.ReportRemediation`, and let the SDK re-check the
platform. Approve and decline require the `reviewId` from the displayed review.
A successful decision consumes that identity once; stale, duplicate, and
cross-session actions are rejected. Invalid submissions leave the review open
for correction. Acceptance records a decision; signing or transmission can still
fail.

The session owns configuration and nested review/profile/selection values.
Changing caller collections or exported projections cannot alter accepted claims
or continuation. The accepted choice has its own retained binding, while the
preview digest still represents the request and fresh wallet/profile state.
Only the ordered session owner publishes state, so delayed observations cannot
replace a newer review or a terminal state. Error `recovery` distinguishes
prerequisite retry in an active session from starting a new session after failure.

Use `review.issuerClaimsJson` for the values shown during approval. Filter by the
selected credential, namespace and actual offered field for each request.
Show the required fields, all applicable profile contributions and the issuer
authentication and device proof that accompany the response. The SDK
revalidates credential, holder key, reader
trust, status, disclosure, and application-profile state before sending.
Multiple reader-authentication statements retain their independent
`authenticationIndex`, and holder-key authorization is reported per document
request so mixed signature/MAC responses cannot be collapsed into one prompt.

Android Wi-Fi Aware remediation distinguishes nearby-Wi-Fi permission,
target-37 local-network permission, Wi-Fi/radio state, exhausted resources, and
unsupported API/feature/cipher states. This draft implements only NCS-SK-128 and
the mandatory 2.4 GHz NAN baseline. NCS-PK-2WDH-128, optional 5 GHz advertisement,
and physical independent-reader qualification remain explicit follow-ups; this
transport adds no server-retrieval or internet path.

For the complete Kotlin and Swift setup, offline decisions and rotation, see
[Require a trusted reader and current status](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status).
Use `ProximityReview.trustedReaderName` for a single trusted recipient. If absent, show each
statement's scope, request-local `readerIndex` and trust. The authority label identifies the CA.

The SDK performs certificate profile, time, and explicit-anchor path validation,
but performs no hidden network lookup and ships no reader trust list. A root sent
by the reader is only path evidence; it is never trusted unless the application
provisioned the same certificate. Optional RICAL providers use separate explicit
provider roots, signer policy, revocation, and constraint boundaries. Demo apps
can pass a named test anchor through the same configuration constructor, but
test anchors must not become production defaults.

Install `ProximityCrlRevocationEvaluator` directly in `ProximityReaderRevocationPolicy.Check`.
A wrapper receives only raw evidence. `ValidatedPath`
checks the reader and non-anchor intermediates on the exact validated direct or RICAL
path, stopping at its selected configured anchor. Calling this scope with raw evidence
alone returns `Indeterminate`. The explicit `ReaderCertificateAndIssuingAuthorities`
policy retains additional status checking through the terminal self-signed authority;
that authority must advertise an applicable distribution point.
A current, authenticated complete CRL must cover every checked certificate;
verified revocation of either the reader or an authority prevents disclosure.
The issuer list supplies path material and does not add trust anchors.

The supported CRL profile is direct X.509 v2 with authority key identifier, CRL
number, `thisUpdate` and `nextUpdate`, and ECDSA or RSA PKCS#1 signatures using
SHA-256/384/512. CRLs are limited to 2 MiB and 10,000 entries. Delta, indirect,
partitioned, stale or unverifiable CRLs remain indeterminate. Missing evidence
never becomes `Good`. The SDK performs no implicit fetch and keeps no cache
between evaluations. The default revocation policy remains `NotChecked`; demo
trust settings do not configure a CRL client. OCSP needs a separate request and
signed-response verifier and is not implemented by this evaluator.

A configured evaluator copies collection data and retains live provider references.
Direct anchors take precedence. The first matching list controls the result even for evidence-only
policy. An inconclusive required signer check disqualifies that list. Inconclusive reader status
withholds trust and may still allow permissive review. Verified reader-path revocation blocks disclosure.

For managed wallets, constrain the permitted sources, then build `settings.trustConfiguration`
with the live reader and signer checks and any direct IACA issuer pin. Reject an empty result.
Install the evaluator and set `RequireTrusted` explicitly. `applyTo` installs only stored material.
It rejects an existing evaluator or weaker threshold unless `replaceReaderPolicy = true` discards
the existing policy. Profile requirements always apply.

Wallet applications that let holders manage this policy can persist a canonical
`ProximityReaderTrustSettings` snapshot. Use
`ProximityReaderTrustSettingsCodec.prepareImport` to validate and
preview public trust material before saving the returned settings. The importer
accepts DER or certificate-only PEM Reader CAs and versioned walt.id JSON trust
bundles containing named Reader CAs and static signed RICAL configuration. It
rejects private keys, PKCS#12/PFX files, unknown JSON fields or versions,
duplicates, non-CA or expired anchors, invalid RICAL signatures and paths, and
files larger than 1 MiB. The codec performs no persistence or network access.

The version-1 bundle shape is deliberately narrow; every encoded value is
unpadded Base64URL and unknown fields are rejected:

```json
{
  "version": 1,
  "type": "org.waltid.wallet.reader-trust",
  "readerAuthorities": [
    {
      "name": "Example Reader CA",
      "certificateDerBase64Url": "<public DER certificate>"
    }
  ],
  "ricalProviders": [
    {
      "providerId": "<RICAL provider identifier>",
      "acceptedTypes": ["<RICAL type>"],
      "providerTrustAnchorsDerBase64Url": ["<public DER certificate>"],
      "acceptedSignerCertificatePolicyOids": ["<certificate-policy OID>"],
      "establishReaderTrust": false,
      "signedRicalBase64Url": "<untagged COSE_Sign1>"
    }
  ]
}
```

Check the proposed CA and list signer root fingerprints, types and signer policy independently.
After explicit confirmation, atomically compare the account and revision with the reviewed base
before saving the proposal. Restart review on conflict. Bound aggregate storage separately.
Reopening checks structure and parseability. Import checks new material at import time. Session
evaluation checks current trust. Block new sessions after a load failure until reload or explicit reset.
End active sharing and discard approvals if removal must apply immediately. The demos expose
**Settings → Credential Sharing → Reader Authentication** and use app-private storage.

Only one proximity session may be active per wallet. Await `close()` on exit
and before restarting or switching accounts, including after a terminal state.
Each new session creates fresh engagement identifiers and ephemeral key material.

An unmatched request ends in `ProximityState.NoData` without holder
consent or key authorization. Its `exchange` identifies the final request;
earlier exchanges may already have shared approved data. Its required
`state.unsatisfiedRequest` contains the original requested documents, their zero-based indices,
namespace/element identifiers and reader-declared retention intent. It contains all requested
documents, including individually satisfiable ones, without wallet values or credential identifiers.
Reader authentication was not evaluated on this path. Holder decline and sharing failures
use their existing completion/failure states.
The summary remains available after session cleanup; the SDK does not persist a history entry.

Use
`ProximityReview.readerAuthenticationSummary` for the collapsed reader summary.
The shared SDK accounts for whole-request coverage while preserving malformed,
invalid, and revoked authentication warnings. Raw authentication entries remain
available for detailed inspection.

### NFC handover and delivery

On Android, override `AndroidMdocHostApduService.onIdleNdefSelected()` to invite the holder to open sharing. The default does nothing. Wait for unlock, check prerequisites and obtain consent. The reader must select again once sharing is ready. The Compose demo’s `DemoMdocHostApduService` uses a short-lived, process-local request.

On an eligible iPhone, start NFC sharing from the wallet. The demo entitlements support an active [CardSession](https://developer.apple.com/documentation/corenfc/cardsession). Launching the default contactless app requires separate Apple approval. If the reader briefly drops the field during an NDEF probe, the adapter can continue emulation after the router clears idle field state. In-flight commands, committed handovers and direct retrieval cannot restart this way. BLE can continue after a conventional handover when the NFC sheet closes.

Both platforms allow queued GATT notifications to drain. After a terminal reply the End write has a 30-second inactivity timeout. The transport then waits for peer disconnect or up to one more second. Observe the session until it finishes. Only the reader can confirm acceptance.
