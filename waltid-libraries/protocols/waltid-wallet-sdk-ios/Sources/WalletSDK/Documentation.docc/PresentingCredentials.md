# Presenting Credentials

Use ``Wallet/previewPresentationForClaimReview(request:)`` and
``Wallet/submitPresentation(previewHandle:selectedCredentialOptions:selectedDisclosureOptions:did:runPolicies:paymentConsentRevision:)``
to review and answer an OpenID4VP authorization request with credentials from
the local wallet.

## Overview

### Review and Present to a Verifier

Pass the verifier request URL. SD-JWT VC and mdoc can use the credential’s holder key directly.
For a DID-based presentation, use the same choice at review and submission. You can pass one
matching DID explicitly. For credentials with different holder DIDs, enable automatic selection
and omit the override. The wallet checks each registered subject DID against its bound key.

```swift
let previewResult = try await wallet.previewPresentationForClaimReview(request: authorizationRequestURL)

let result: PresentationResult
switch previewResult {
case .ready(let preview):
    if let verifierName = preview.request.verifierMetadata?.display?.name {
        showVerifierName(verifierName)
    }
    switch preview.request.responseEncryption {
    case .notRequired:
        showPlainResponseNotice()
    case .required(let details):
        showEncryptedResponseNotice(
            algorithm: details.keyManagementAlgorithm,
            contentEncryption: details.contentEncryptionAlgorithm,
            verifierKeyID: details.verifierKeyID,
            verifierKeyThumbprint: details.verifierKeyThumbprint
        )
    }
    let (selected, disclosures) = chooseCredentialsAndDisclosures(preview.credentialOptions)
    let review = try await wallet.reviewPresentation(
        previewHandle: preview.previewHandle, selectedCredentialOptions: selected,
        selectedDisclosureOptions: disclosures
    )
    if await confirmSharing(review) {
        result = try await wallet.submitPresentation(
            previewHandle: preview.previewHandle, selectedCredentialOptions: selected,
            selectedDisclosureOptions: disclosures
        )
    } else {
        result = try await wallet.rejectPresentation(previewHandle: preview.previewHandle)
    }
case .invalid(let error):
    showRequestError(error)
    // After user interaction, either dismiss locally or notify the verifier.
    result = try await wallet.rejectPresentation(previewHandle: error.previewHandle)
}

switch result {
case .transmitted(.succeeded(_, let redirectURL)):
    if let redirectURL {
        await openVerifierRedirect(redirectURL)
    } else {
        showPresentationComplete()
    }
case .prepared(.openURL(let url)):
    await openVerifierRedirect(url)
case .prepared(.submitForm(let html)):
    await renderAndSubmitFormPost(html)
case .transmitted(.failed):
    showPresentationFailure()
}
```

The returned ``PresentationResult`` identifies the host's next action without
combining mutually exclusive response artifacts. Keep `.prepared(.openURL)` and
`.prepared(.submitForm)` operations pending until the handoff or navigation
succeeds, and surface delivery failures so the user can retry.

### Review the Effective Claims

The app’s chooser returns credential selections and disclosure paths for those same query and credential IDs. For SD-JWT and mdoc options with requested claims, the compact preview carries type hints in the credential JSON field. ``Wallet/previewPresentation(request:)`` remains available for consumers that need the full option data.

An unrestricted preview can read the whole wallet to find matches. With managed storage, review and submission reload selected credentials by ID and check that they still match.

After selecting credentials and disclosures, call `reviewPresentation` on the retained preview handle.
The returned claims include clear-text data carried by selected ancestor disclosures. Preserve each query's
contribution and use source paths for labels/controls, received paths for its compacted presentation data.
Do not fill withheld values from the stored credential. Keep optional candidate values visibly separate.

For mdoc, a location with `isBinary` identifies a byte string represented by one unpadded base64url
value in `claimsJSON`. Use the flag to display the claim as binary data.
Effective mdoc review paths follow the signed CBOR structure. Display serializers can still
format the stored credential view.

```swift
let information = try await wallet.reviewPresentation(
    previewHandle: preview.previewHandle,
    selectedCredentialOptions: selectedCredentials,
    selectedDisclosureOptions: selectedDisclosures
)
// Display information.credentials; recompute whenever these choices change.
// Prepare any payment consent sequentially on the same preview handle.
let result = try await wallet.submitPresentation(
    previewHandle: preview.previewHandle,
    selectedCredentialOptions: selectedCredentials,
    selectedDisclosureOptions: selectedDisclosures,
    paymentConsentRevision: paymentConsent?.revision
)
```

Disable confirmation while preparing or after an error. Discard late results after selections change,
and submit the same selection snapshot that was displayed. The SDK does not bind claim review to
submission; apps own this consistency guard. Reviewing does not sign, refetch the authorization
request, or send a presentation. Payment consent keeps its independent revision checks.

### Reject a Presentation Request

Use ``Wallet/rejectPresentation(previewHandle:error:errorDescription:)`` after a preview.
For a valid request, omitting `error` sends `access_denied`. For an invalid preview,
omitting `error` sends the error classified by the wallet. Handle its continuation
exactly like a credential-bearing response:

```swift
let result = try await wallet.rejectPresentation(
    previewHandle: previewHandle
)

switch result {
case .transmitted(.succeeded(_, let redirectURL)):
    if let redirectURL {
        await openVerifierRedirect(redirectURL)
    } else {
        showRejectionComplete()
    }
case .prepared(.openURL(let url)):
    await openVerifierRedirect(url)
case .prepared(.submitForm(let html)):
    await renderAndSubmitFormPost(html)
case .transmitted(.failed):
    showRejectionFailure()
}
```

``PresentationResponseEncryption`` describes protection of the authorization
response selected for the reviewed request. Its verifier key identifier and
thumbprint are technical identity details, not evidence that the verifier is trusted.

Submission and ``Wallet/rejectPresentation(previewHandle:error:errorDescription:)``
consume the selected preview. A local dismissal should instead call
``Wallet/discardPresentationPreview(_:)``.

> Note: ``Wallet/present(request:did:runPolicies:)`` still exists for immediate
> submission after the app has already handled request review and user consent.
> Use the preview and submit APIs when displaying verifier details, credential
> choices, selective disclosures, or transaction data.
