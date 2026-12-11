# Issuing Credentials

Start an OpenID4VCI issuance session, collect a transaction code when the
issuer requires one, and continue the session to persist issued credentials in
the wallet.

## Overview

### Choose a Wallet Provider

Use ``WalletConfiguration/walletProvider`` for a fixed service. When onboarding determines
the destination, use ``WalletConfiguration/walletProviderSource`` instead. Local signing-key
discovery can run first. The wallet keeps the first successful decision for its lifetime.
Return `nil` for explicit opt-out. Throw if the user still needs to complete setup.

A ``WalletProviderConnection`` reads the current session for each provider request.
Read it from protected storage scoped to the wallet and service. Returning `nil` omits
authentication. Throw on storage failure. When activation is needed, the provider assigns
the wallet-unit ID.

### Configure Required Key Attestations

For an issuer-specific route when metadata advertises `key_attestations_required`, supply a
``KeyAttestationProvider`` through ``WalletConfiguration/keyAttestationProvider``
before creating the wallet. The provider receives the selected public proof key,
current nonce and issuer constraints. Its signed response is checked against the
provider's independently configured verification key before being added to the proof.

Supply this runtime dependency again when recreating a wallet. A missing or invalid
required attestation fails issuance. Issuer trust and evidence supporting the
provider's assurance claims must be established separately.

For issuer-specific selection, the same property accepts a
``KeyAttestationProviderResolver``. Its resolver returns a provider with a fixed
verification key. Returning `nil` delegates to the configured Wallet Provider if it supports
key attestation. Throw to reject the issuer. The wallet only resolves when attestation is
required, then retains that provider throughout the proof collection.
Existing fixed providers use the default resolver implementation.

### Start and Continue an Issuance Session

Pass the offer URL from a QR scan, deep link, universal link, or another app
handoff into the wallet actor. Starting the session resolves the offer before
issuance, so the application can show localized issuer and credential metadata
and determine whether it must collect a separately delivered transaction code.

```swift
let session = try await wallet.startIssuance(
    IssuanceRequest(
        offer: credentialOfferURL,
        redirectURI: URL(string: "wallet.example:/callback")!
    )
)
let outcome: IssuanceOutcome
switch session.offer.grant {
case .preAuthorizedCode:
    let transactionCode: String?
    if let requirement = session.offer.transactionCode {
        transactionCode = await collectTransactionCode(
            inputMode: requirement.inputMode,
            expectedLength: requirement.length,
            description: requirement.descriptionText
        )
    } else {
        transactionCode = nil
    }
    outcome = try await wallet.continuePreAuthorizedIssuance(
        sessionID: session.id,
        transactionCode: transactionCode
    )
case .authorizationCode:
    let authorization = try await wallet.beginAuthorizationIssuance(sessionID: session.id)
    await openBrowser(authorization.url)
    let callbackURI = await receiveAuthorizationCallback()
    outcome = try await wallet.continueAuthorizationIssuance(
        sessionID: session.id,
        callbackURI: callbackURI
    )
}

guard case let .stored(_, credentialIDs) = outcome else {
    // Handle deferred, cancelled, or failed issuance as appropriate for the app.
    return
}
```

Issuance uses DPoP consistently for authorization binding, token exchange, and
protected credential requests whenever the authorization server advertises
supported DPoP signing algorithms.

The returned identifiers can be used to refresh local UI or to load credential
metadata through ``Wallet/credentials()``.

```swift
let credentials = try await wallet.credentials()
let issuedCredentials = credentials.filter { credentialIDs.contains($0.id) }
```

> Tip: Collect ``Wallet/events`` while issuance is running if the UI needs
> progress updates for issuer communication, credential storage, or completion.

If the user closes the review without accepting it, call
``Wallet/cancelIssuance(sessionID:)``. Offer-level cancel happens before the
credential response, so there is no `notification_id` yet. Authorization-code issuance creates its
browser URL only after ``Wallet/beginAuthorizationIssuance(sessionID:credentials:)`` is
called following acceptance.

Continuing a session posts OpenID4VCI `credential_accepted` when the issuer
advertised a notification endpoint. After an isolated fetch that left
`storeInWallet` false, call
``Wallet/rejectIssuedCredential(notificationID:accessToken:credentialIssuerBaseURL:notificationEndpoint:eventDescription:)``
to post `credential_deleted` instead of storing the credential.


### Select Configurations and Copies

For a single-configuration offer, you can omit selections to use the default holder. Pass the
reviewed selections when the offer contains multiple configurations or when the holder chooses
custom keys or copy counts. The issuer's
``IssuanceOfferPreview/batchSize`` is a maximum, not a requested count. Different
configurations or issuer-granted datasets use separate requests; explicit holder
bindings request copies of one target. The core matches each received credential to
its holder key, independently of response order. Each copy requires a distinct stored
holder key; different IDs for the same public key are rejected before grant redemption.

After review, request new keys inside acceptance or select existing wallet keys:

```swift
guard let configuration = session.offer.credentials.first,
      (session.offer.batchSize ?? 1) >= 2 else { return }
let selections = [try IssuanceCredentialSelection(
    configurationID: configuration.configurationID,
    holders: .newKeys(count: 2)
)]
let result = try await wallet.continuePreAuthorizedIssuance(
    sessionID: session.id,
    transactionCode: transactionCode,
    credentials: selections
)
```

Use `.existing(bindings)` to select existing keys. Newly prepared keys are removed
when preparation or validation fails before acceptance. Once accepted, they remain
wallet-owned through persistence errors and uncertain issuer outcomes. Retries reuse
the accepted bindings, including after restart; changing holders or copy counts then
requires a new session. Preview never generates keys.

For authorization-code issuance, send the reviewed choices to
``Wallet/beginAuthorizationIssuance(sessionID:credentials:)``. If setup fails, display the original error and
check ``Wallet/issuanceReviewState(sessionID:)``. An editable review allows corrections. An accepted
review requires the same selections on retry, including after reopening. An unavailable review
requires a new session. The session preserves the accepted bindings through the browser callback
and deferred polling.
``IssuanceCredentialSelection/credentialIdentifier`` may select an identifier already
granted by the issuer. Do not invent dataset identifiers or infer them from offer order.

### Keep Partial and Deferred Progress

A failed operation can still contain stored credentials and accepted deferred targets.
``IssuanceFailure/targetFailure`` identifies the stopped target, processing stage and
unattempted targets. Keep Accept available for the same offer only when
``IssuanceFailure/canRetryOffer`` is true. Pass the session ID, corrected code, and
the same reviewed selections. If selection failed before acceptance, the holder can still
correct it. Losing the token response closes the offer
and leaves the issuer's outcome unknown.

```swift
switch result {
case let .stored(_, ids):
    showStoredCredentials(ids)
case let .deferred(_, storedIDs, pending):
    showStoredCredentials(storedIDs)
    showDeferredCredentials(pending)
case let .failed(_, failure, storedIDs, pending):
    showStoredCredentials(storedIDs)
    showDeferredCredentials(pending)
    showIssuanceError(failure)
case .cancelled:
    dismissIssuance()
}
```

When ``IssuanceFailure/signingApprovalRequired`` is true, show the remaining targets and
earlier deliveries. If the holder approves, call ``Wallet/retryIssuanceSigning(sessionID:)``
with the original session ID. If the retry returns this flag without new target details,
keep the current review and earlier progress. If the holder declines, call
``Wallet/declineIssuanceSigning(sessionID:)`` and close the review once the wallet returns
`.cancelled`. This preserves earlier deliveries. A completed deferred poll reports its own stored IDs.

After recreating the wallet, recover pending work with ``Wallet/listDeferredIssuance()``.
Wait at least ``DeferredCredential/intervalSeconds`` before polling with
``Wallet/resumeDeferredIssuance(deferredCredentialID:)``. A still-pending outcome retains
the handle and updates the interval. The wallet persists the earliest permitted poll time
across restarts. An early resume returns a deferred outcome with the rounded-up remaining
wait, without contacting the issuer. A received batch awaiting local storage has no polling
interval and can be resumed immediately. Transient failures retain recoverable handles;
terminal denial consumes them. Listing handles exposes no access token or private key.


``IssuanceErrorCode/remoteOutcomeUncertain`` and ``IssuanceErrorCode/storageOutcomeUncertain``
retain ownership; neither permits automatic retry or takeover by another runtime. Preserve
handles and stored IDs. A recoverable local-save handle resumes only missing saves and
never repeats the issuer request. Its configuration ID may be nil for isolated calls.
