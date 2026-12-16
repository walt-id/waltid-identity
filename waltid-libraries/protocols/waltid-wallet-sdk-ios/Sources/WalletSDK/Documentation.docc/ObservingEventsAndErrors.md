# Observing Events and Errors

Wallet operations expose native Swift progress and failure signals through
``Wallet/events`` and ``WalletError``.

## Overview

### Observe Progress

``Wallet/events`` is an `AsyncStream` of live ``WalletEvent`` values across the wallet.
Events have no operation ID. A new observer receives no history and a slow one can miss
events. Use operation results for outcomes and read stored records again after interruption.
Observe from a task owned by the app and cancel it when the UI stops showing progress.

```swift
let eventsTask = Task {
    for await event in await wallet.events {
        await updateProgress(
            phase: event.phase,
            status: event.status
        )
    }
}
```

Use ``WalletEventPhase`` and ``WalletEventStatus`` for high-level UI state, and
the event’s `rawValue` when the app needs lower-level event detail.

### Handle Failures

Select a localized message by error case. Keep support records to the operation and a
category your app assigns. Offer URLs can grant access to credentials. Exception text, HTTP
headers and bodies, session identifiers and host callback errors can all contain private data.
Keep HTTP logging and Ktor client trace logging off for real offers. A transport trace
can include request URLs even when the wallet disables its HTTP logger.

```swift
do {
    let session = try await wallet.startIssuance(.init(offer: credentialOfferURL))
    await showOffer(session.offer)
} catch is CancellationError {
    // Let the caller stop this task without showing an ordinary failure.
    throw CancellationError()
} catch WalletError.timeout, WalletError.network {
    recordSupportEvent(operation: "startIssuance", category: "connection")
    showWalletError(String(localized: "Check your connection and open the offer again."))
} catch WalletError.remoteResponse {
    recordSupportEvent(operation: "startIssuance", category: "remoteResponse")
    showWalletError(String(localized: "The service could not open this offer. Check with the issuer."))
} catch WalletError.invalidInput {
    recordSupportEvent(operation: "startIssuance", category: "invalidInput")
    showWalletError(String(localized: "Check the offer link with the issuer."))
} catch {
    recordSupportEvent(operation: "startIssuance", category: "unavailable")
    showWalletError(String(localized: "Could not open this credential offer. Try again later."))
}
```

The example retries only offer discovery. A connection error after acceptance can leave
the outcome unknown. Check the original receipt before repeating a request. When reopening
a review, retry a failed storage read later. An `issuanceOutcomeUncertain` error means
the offer is already in use or the earlier attempt has no confirmed outcome.

If you catch ``WalletError/walletClosed``, stop using that handle for ordinary operations.
Retry an unfinished close or deletion on the same handle. Once cleanup finishes, open a
new wallet to continue. With ``WalletError/storageInUse(_:)``, the conflicting operation
must finish before you retry.

For `WalletError.presentationValidation(code:message:responseSafetyFailure:)`, the
protocol code and validation message explain the request failure. The separate
`responseSafetyFailure` explains why the wallet withheld the error response from the verifier.
A changed presentation or credential-status review needs fresh holder review.

When protected issuance returns ``IssuanceErrorCode/walletUnitRevoked``, show any saved
credentials and outstanding deliveries. The provider has deactivated this wallet on this
device. Direct the holder to the provider for setup help. Requesting another offer cannot
reactivate the wallet unit.

### Handle interruption

Cancelling a task during an offer fetch or decode throws `CancellationError`. At that point
there is no retained offer or redeemed grant. To decline an offer you already hold, call
``Wallet/cancelIssuance(sessionID:)`` and inspect the returned ``IssuanceOutcome``.
A refused key authorization has its own reason or signing recovery outcome.

An interruption after acceptance can leave work committed. Before retrying, reconcile stored
credentials and outstanding continuations. A returned failed or deferred outcome can also
carry earlier deliveries. Persist its saved identifiers and remaining references.

When the wallet owner finishes, cancel and await its observers and operations. If the owner
itself was cancelled, await cleanup in a fresh task.

```swift
eventsTask.cancel()
await eventsTask.value
// Await any other wallet work before closing.
try await Task { try await wallet.close() }.value
```
