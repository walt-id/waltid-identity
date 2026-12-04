# Observe and refresh credential status

Display local status and request checks without making presentation depend on issuer availability.

## Overview

Use ``Wallet/credentialSummaries()`` for the list and ``Wallet/credential(id:)`` for one full credential with local status. ``Wallet/credentials()`` loads every full credential.
``Wallet/credentialStatusSnapshot()`` and ``Wallet/credentialStatuses`` read the same local state
without rebuilding credential artwork or making issuer requests. The stream has one latest-value
buffer and also updates when evidence becomes stale. Cancel its consuming task when the screen or
wallet owner ends; cancellation releases the native collector.

```swift
let observation = Task {
    for try await snapshot in await wallet.credentialStatuses {
        renderStatus(snapshot)
    }
}

// App-owned foreground trigger; fresh evidence can be reused.
let results = try await wallet.refreshCredentialStatuses()

// An explicit user action revalidates the selected stored credential.
let manualResults = try await wallet.refreshCredentialStatuses(ids: [credentialID], force: true)

observation.cancel()
_ = await observation.result
try await wallet.close()
```

The rendering function and credential ID above belong to your app. Refresh returns per-credential
completed, unchanged, deferred or removed outcomes; inspect each result instead of assuming that
the whole batch succeeded. Re-read the snapshot or observe the stream for evaluated presentation.
Before closing the wallet, wait for any review and status tasks your app started to finish.
Closing the wallet cancels owned status work and rejects new operations while preserving stored data.

### Display the shared meaning

Use the presentation's kind, issue, freshness, coverage, action and per-reference facts. Do not interpret protocol bits in
Swift. No status, unchecked, unsupported, unavailable, stale and partially checked are distinct from
a fresh clear observation. Failure can retain a dated previous result. A clear result does not prove
credential validity, issuer trust or verifier acceptance. The producer owns the opaque
`advisoryRevision`; Swift carries it unchanged. Protocol-owned metadata keeps Token, MSO, Bitstring
and legacy values/purposes distinct. Unknown semantic codes do not become a clear result.

Keep home-card decoration limited to an issue icon. Put the result, checked time and check action in
a standalone Credential status section with a refresh icon. The demos use Status clear only for
qualifying evidence, retain scope and original check time, and expand only additional facts.
Sharing reviews use cached observations and selected-only warnings. Opening or expanding them and
submitting do not contact issuer status services. A normal online review can offer an independent
refresh control in its summary, before the trailing disclosure chevron, matching credential details.
Refresh does not expand the facts.
Preserve selection and previous evidence; wait for that review's own operation
and render its result/error before another deliberate submit. Cancel the old UI interest on lock,
disposal or request/wallet replacement, fencing late completion. Provider and nearby reviews retain
their existing read-only capability.
The demos add one final confirmation for known or retained revoked, invalid or suspended selections,
combining it with any explicit unsigned-payment warning. Payment and nearby labels remain authoritative.

If your UI records the presented `advisoryRevision`, use
``Wallet/submitStatusReviewedPresentation(previewHandle:selectedCredentialOptions:selectedDisclosureOptions:reviewedStatus:did:runPolicies:paymentConsentRevision:)``
for ordinary reviewed submission. Bind the captured request, credential/disclosure selection, payment
revision, wallet context and selected status revisions. Dismissal grants no consent; changed inputs,
lock or disposal invalidate the pending attempt. Confirm with those captured revisions once.
A changed warning throws
``WalletError/credentialStatusReviewChanged`` before delivery. Refresh the local review and ask for
the existing consent again. A timestamp-only update does not invalidate consent. Adverse status is
advisory; existing payment, reader-trust and protocol acceptance rules still apply.

Malformed advisory JSON does not hide an otherwise readable credential. Snapshot/stream decoding
still fails explicitly. Show unavailable feedback and suppress a retained green assertion until
current status is available; retain adverse facts and their original times. Missing selected review
revisions are an unavailable binding, never a fabricated empty acknowledgement.

### Own the trigger and persistence

The SDK installs no issuer-check scheduler, WorkManager job or BGTask. The app owns foreground/manual triggers,
preferences and lifecycle cancellation. Use the optional snapshot `nextRefreshAt` to schedule the
next IfDue check while the app remains active, and cancel that timer during lock, background or consent.
Apply bounded retry spacing when a due time remains in the past. Avoid refreshing from status getters, credential matching
or system sharing sheets. A failed check retains useful previous observations rather than hiding
the credential.

Managed encrypted persistence stores minimal last-known metadata, never signed lists or history.
Matching signed credentials, references and managed trust configuration can retain unexpired
freshness across reopen. Other observations are historical. Responses with `no-store` stay in the
active session. Custom credential stores do not gain status
durability automatically. Advanced signer/reference authorization and stable policy identities are
configured in the shared core; the Swift facade does not expose arbitrary policy callbacks.


### Maintain status from an app-owned background task

From an authorized foreground wallet, enable maintenance with
``Wallet/setCredentialStatusMaintenance(_:)`` and retain its opaque binding in app-private state.
At background delivery, call ``Wallet/refreshDueStatusesForExistingWallet(binding:crossProcessAccess:maxItems:budget:)``
with the binding and the original App Group and Keychain access group, if configured. The operation
checks due records in existing managed storage and reports a flag when it commits a new retainable
adverse change, including when its budget expires after a commit. The app owns consent, scheduling and mapping
expiration to cancellation. Custom stores remain eligible for foreground refresh.

Use ``Wallet/reconcileCredentialStatusMaintenance(automaticChecks:resumePaused:)`` to reconcile the
app's automatic-check preference. Only an explicit re-enable resumes a paused opt-in. Pause or
retire the grant before cancelling the OS request. On unlock, reload the local observation before
requesting another check. Show ``CredentialStatusSnapshot/pendingNotices`` on Home and acknowledge
the displayed version with ``Wallet/acknowledgeCredentialStatusNotice(credentialID:version:)``.
A generic alert can link to Home. Check that its binding is still current before posting it.
Restricted observations can appear in a foreground session. A cold pass can leave a pending
notice only when it can retain the observation.
