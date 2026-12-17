<div align="center">
<h1>walt.id OpenID4VC Wallet Mobile</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Mobile facade for Android and iOS wallet SDK integrations.</p>

<a href="https://walt.id/community">
<img src="https://img.shields.io/badge/Join-The Community-blue.svg?style=flat" alt="Join community!" />
</a>
<a href="https://www.linkedin.com/company/walt-id/">
<img src="https://img.shields.io/badge/-LinkedIn-0072b1?style=flat&logo=linkedin" alt="Follow walt_id" />
</a>

  <h2>Status</h2>
  <p align="center">
    <img src="https://img.shields.io/badge/🟢%20Actively%20Maintained-success?style=for-the-badge&logo=check-circle" alt="Status: Actively Maintained" />
    <br/>
    <em>This project is being actively maintained by the development team at walt.id.<br />Regular updates, bug fixes, and new features are being added.</em>
  </p>
</div>

## Overview

Mobile facade for the walt.id wallet SDK. This module exposes the Android/iOS-facing wallet API used by the native demo apps while delegating protocol behavior to [waltid-openid4vc-wallet](../waltid-openid4vc-wallet/README.md) and persistence to [waltid-openid4vc-wallet-persistence-mobile](../waltid-openid4vc-wallet-persistence-mobile/README.md).

Native iOS apps should consume the Swift [WalletSDK](../waltid-wallet-sdk-ios/README.md) package, which wraps this KMP module behind Swift-owned types, `async`/`await`, and DocC documentation.

For local setup and platform build flags, see the [Mobile Wallet Development Guide](../../../docs/mobile-wallet-development.md).

## Capabilities

- Create, select, back up and restore a signing key and its optional DID.
- Start and continue OpenID4VCI issuance sessions.
- List credentials stored in mobile persistence.
- Present credentials using OpenID4VP.
- Present mdocs in person through a stateful ISO/IEC 18013-5 proximity session.
- Support mobile issuance flows using OAuth 2.0 client attestation.

## Measuring release size

Build the same release host without the SDK, with the SDK linked but unused, and with source
code that calls issuance and presentation. Build each optional integration separately on top
of the receive-and-present host. Keep other dependencies, signing, device and build settings
fixed. Subtract the SDK-free host to measure what each build ships. Calling an API from host
code can keep more code in the release binary. Using the feature after installation changes
only runtime state, such as the wallet database. A host already using Kotlin or Compose can
share dependencies with the SDK.

On Android, enable R8 optimization and resource shrinking in the app's release build.
The X.509 AAR supplies the Bouncy Castle keystore rules used by Android TLS.
Kotlin serialization and SQLCipher supply their own consumer rules. The built-in wallet
stores use SQLDelight queries and Kotlin serializers and need no app-specific keep rules.
Build APKs from each release bundle for the same bundletool device spec and compare
`bundletool get-size total --apks=<file> --device-spec=<spec>`. For installed size,
compare the app's `StorageStats.appBytes` on the same device at first launch. Record
wallet data and cache separately.

For releases that support upgrades, receive a test credential with the previous minified release.
Install the new release over it with the same application ID and signing key, reopen the
wallet and present the stored credential. Clearing app data would skip the migration.

On iOS, archive each Release host and export it with app thinning for the same device.
Compare the compressed and uncompressed entries for that device in Xcode's App Thinning
Size Report. Include the containing app and its extensions. Choose the
[Swift package products](../waltid-wallet-sdk-ios/README.md#choosing-swift-package-products)
for that layout. The developer XCFramework download also includes the simulator slice.

## Signing identity and recovery

Use `wallet.signingIdentity.initialize()` for the default P-256 key without a holder DID,
or request SDK-issued creation and restoration options for explicit configuration.
Recovery providers are optional dependencies and registrations. The base SDK enables no backup.

SD-JWT VC and mdoc prefer direct key binding when the issuer offers it. Proof-bound W3C JWT
credentials and DID-only offers require an existing matching DID. To create a `did:jwk`
with a new identity and allow automatic selection, pass
`signingIdentity = SigningIdentityConfiguration(enableHolderDid = true)` to `MobileWalletConfig`.
Reopening or restoring preserves the original optional `identity.did`. Use `identity.keyId` as the key reference.

For a database created before holder DIDs became optional, use a fresh wallet ID. Keep the
original wallet if you still need its credentials. There is no database migration for this change.

The wallet chooses the binding at acceptance and keeps it across restarts. To retry a rejected
transaction code, resend the reviewed choices with the session ID and corrected code. Start a
new offer to change holders after acceptance.

For W3C credentials with different holder DIDs, enable automatic selection and omit the single
DID override. The wallet checks each registered subject DID against the credential’s bound key.

Additional keys default to no DID, including `MobileWalletCredentialHolders.NewKeys`. For a DID-bound
batch, call `wallet.createIssuanceHolderKeys(count = 2, didMethod = "key")` and pass the returned
bindings to `MobileWalletCredentialHolders.Existing`.

See the [identity lifecycle guide](docs/identity-recovery.md) for the platform matrix, configuration,
recovery limitations and standards boundaries, and the [versioned recovery format](docs/identity-recovery-format.md).
The [recovery qualification guide](docs/recovery-testing.md) describes the isolated test hosts, resumable phases and evidence boundaries.

## Key-use authorization

New wallet keys default to `BiometricCurrentSet`; callers that need unprotected
signing must explicitly select `KeyUseAuthorizationPolicy.None`. The protected
policy is P-256 only, requires a current resumed Android `FragmentActivity` for
each signing prompt, rejects device-credential fallback, and invalidates the key
when the biometric enrollment set changes. iOS biometric signing requires an `NSFaceIDUsageDescription` host-app entry. Hardware signing
requires a physical Secure Enclave device; recoverable identities use ordinary Keychain signing.

The policy is chosen only while creating a new key. Restored keys retain their
persisted policy; changing the default never weakens or recreates an existing key.

`BiometricTimedReuse(timeoutSeconds)` is available for a fixed 1–30 second,
non-sliding reuse interval. It also requires P-256, strong biometrics, and no
device-credential fallback, but intentionally permits new biometric enrollment
without binding the key to the current set. Resetting all biometrics can still make ordinary iOS
Keychain keys unavailable; see the [lifecycle limitations](docs/identity-recovery.md#platform-capabilities). Android reports `PlatformKeyStore` with
`IndependentReadback`: native KeyStore metadata can be read back and compared
with the requested interval after creation or restoration. iOS reports
`ProviderProcess` with `ProviderConfigurationOnly`: the Apple adapter retains a per-key
LocalAuthentication context for the configured interval; native Keychain metadata cannot independently
verify that interval. Android reuse may cover other eligible keys. Timed reuse is recent platform or
provider authentication, not consent for issuance, presentation, or another wallet action.

## HTTP response caching

The default iOS transport disables Foundation `URLCache` for SDK HTTP sessions,
including immediate credential responses and deferred issuance polling. This
prevents Foundation from retaining credential bodies outside wallet persistence,
even when an external issuer omits `Cache-Control: no-store`. CMP iOS and the Swift
WalletSDK use this transport by default.

Caller-supplied HTTP clients must apply the same policy. A custom Ktor Darwin client
should use `engine { configureSession { URLCache = null } }`; a custom `URLSession`
should set `configuration.urlCache = nil` before creating the session. A request
policy that ignores cached responses does not prevent storing new response bodies.

## Credential lists and detail

Use `wallet.credentialSummaries()` for list rows. Each row includes a stored ID, format, display metadata and type hints. When opening a row, call `wallet.credentialRead(id)` to load that credential and its local status. A missing ID returns `null`. Use `credentials()` or `credentialReads()` when the caller needs every full credential.

Managed storage indexes these fields when saving a credential. Kotlin custom stores can implement `WalletCredentialInventory` to supply their own projection. The default implementation derives summaries from the full rows provided by the store.

Presentation matching follows `listCredentials()` order, even if the app sorts summaries differently. Kotlin stores can implement `WalletCredentialIdIndex.orderedCredentialIds()` to return IDs in that order. Managed storage uses this lookup to load only selected records. Without it, matching several IDs can require reading full records.

Cancel screen-owned observers on dismissal. Before the owner calls `wallet.close()`, cancel any outstanding review and status work your app started and wait for it to finish. Closing releases the database driver and SDK-owned HTTP clients. The caller owns any HTTP client it supplies. Stored credentials and resumable issuance sessions survive close.

OpenID4VP and Digital Credentials preview handles belong to the wallet ID. A reopened instance in the same process can continue a pending review while its handle is valid. Discard the handle when the user dismisses the review. Deleting the wallet clears its previews, and a process restart requires a new preview.

## Credential status

Status reads are local. Use `credentialReads()` for composed credential/status data or
`credentialStatuses` for status-only updates. Observe without rebuilding credential artwork:

```kotlin
val observation = scope.launch {
    wallet.credentialStatuses.collect { snapshot -> renderStatus(snapshot) }
}
// App-owned foreground check: reuse authenticated evidence while it is fresh.
val foreground = wallet.refreshCredentialStatuses()
// A user-requested check requires revalidation.
val manual = wallet.refreshCredentialStatuses(
    credentialIds = listOf(credentialId),
    mode = CredentialStatusRefreshMode.FORCE,
)
observation.cancelAndJoin()
wallet.close()
```

`scope`, `renderStatus` and `credentialId` belong to your app. Import
`id.walt.wallet2.status.CredentialStatusRefreshMode` and `kotlinx.coroutines.cancelAndJoin`. Inspect per-credential outcomes and use the
snapshot's shared `presentation` for wording, coverage, freshness and consent revisions.
A previous result after a failed check, no status, unchecked and unsupported are not all-clear.
Reads, matching, opening review facts and submitting never trigger issuer status checks. An app can
offer explicit refresh inside an online review: keep its selection and prior evidence, wait only for
that review's requested operation, render the result/error, then require a new deliberate submit
with the displayed revisions. Cancel the old UI interest on lock, disposal or request/wallet replacement;
do not apply its late result to a successor review. Provider/nearby hosts need no additional networking.
The app owns preferences and
foreground/manual scheduling; the SDK installs no background worker. The snapshot
`nextRefreshAt` supports an app-owned timer while active. Cancel it during lock, background and consent,
and use bounded retry spacing for a past due time.

Managed persistence retains minimal last-known metadata. A matching built-in trust configuration
can restore an unexpired observation as fresh after reopen. If equivalence is unavailable, it
restores as dated historical evidence. No-store observations live only in the current session.
Custom stores need the optional shared snapshot-store capability for durability.
See [credential-status profiles, trust hooks, cache rules and lifecycle](../../credentials/waltid-credential-status/README.md)
and the Swift [credential-status guide](../waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/CheckingCredentialStatus.md).

### App-owned background status checks

Use an open, authorized managed wallet to call
`setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)`. Keep its opaque
binding only in app-private preferences. When the platform delivers eligible work, call
`refreshDueStatusesForExistingWallet` with that binding and the original storage namespace.
The bounded call pages signed credentials using a grant-scoped cursor in existing SQLCipher storage.
It returns aggregate progress and a flag when it committed a new retainable notice, including
when its budget expires after a commit. Cancel it when the OS expires or stops the task.

Use `reconcileCredentialStatusMaintenance` when the app loads its automatic-check preference
or the holder changes it. Pass `resumePaused` as true only after an explicit re-enable. Use
`OFF` for explicit opt-out. Pausing or opting out retires the current binding before the host
cancels its request. Resuming creates a new binding. Wallet deletion also retires it. Custom database key providers and
credential stores use foreground refresh. The app owns the schedule and must get opt-in.

On unlock or resume, read local status first. After a same-process wake,
`invalidateCredentialStatusSnapshot()` prompts the existing observer to reread the managed
snapshot. Show the snapshot’s `pendingNotices` in the unlocked app and use
`acknowledgeCredentialStatusNotice(credentialId, version)` for the displayed notice.
The app owns OS permission, local alert delivery and navigation after unlock.
An issuer can restrict caching. A foreground session can show the restricted result. A cold pass
cannot keep a pending notice from that result after it closes.

## Receiving credentials

A [Wallet Provider](../../../docs/mobile-wallet-development.md#wallet-provider) can supply
wallet-instance and proof-key attestations. Set `MobileWalletConfig.walletProvider` for a
fixed destination. For onboarding, pass `walletProviderSource` to `MobileWalletFactory.create`.
The wallet retains the first successful choice, including explicit opt-out. Throw while the
choice is unresolved. A `WalletProviderConnection` reads the current session on each request.

For an issuer-specific proof key route, attach an application-supplied
`KeyAttestationProvider` using `wallet.attachKeyAttestationProvider(provider)` before
continuing issuance. The provider receives the actual proof key, issuer nonce and
advertised constraints. The wallet validates its signed answer before sending the proof.
Reattach this runtime dependency after recreating a wallet.
Native Swift consumers configure `WalletConfiguration.keyAttestationProvider`.
For multiple providers, attach a `KeyAttestationProviderResolver` with
`wallet.attachKeyAttestationProviderResolver(resolver)`. Native Swift accepts a
`KeyAttestationProviderResolver` in the same configuration property. Existing fixed
providers continue to work. Resolution receives the credential issuer from metadata,
only runs when attestation is required, and retains the selected provider and its
verification key throughout a proof collection. Returning null delegates to a configured
Wallet Provider that supports key attestation. Without one, required attestation fails.
Throw to reject an issuer even when a Wallet Provider is configured.
Issuer trust and evidence supporting the provider's claims remain separate requirements.

Start an issuance session to resolve the offer and retain the exact reviewed
session state while the application collects a separately delivered transaction
code when the issuer requires one:

```kotlin
val session = wallet.startIssuance(
    MobileWalletIssuanceRequest(offer = MobileWalletCredentialOffer.Uri(offerUrl))
)
// Or, for Digital Credentials API CREATE_CREDENTIAL handoffs:
// val session = wallet.startIssuance(
//     MobileWalletIssuanceRequest(offer = MobileWalletCredentialOffer.InlineJson(offerJson))
// )
val transactionCode = session.offer.transactionCode?.let { requirement ->
    collectTransactionCode(
        inputMode = requirement.inputMode ?: "numeric",
        expectedLength = requirement.length,
        description = requirement.descriptionText,
    )
}
val outcome = wallet.continuePreAuthorizedIssuance(session.id, transactionCode)
val credentialIds = (outcome as? WalletIssuanceOutcome.Stored)?.credentialIds
    ?: error("Issuance did not store credentials: $outcome")
```

Continuing a session posts OpenID4VCI `credential_accepted` when the issuer
advertised a notification endpoint. After an isolated fetch that left
`storeInWallet` false, call `wallet.rejectIssuedCredential(...)` to post
`credential_deleted` instead of storing the credential. Offer-level
`cancelIssuance` has no `notification_id` yet.

`MobileWalletCredentialOffer.Uri` is used for deep-link / QR offers.
`MobileWalletCredentialOffer.InlineJson` is the Credential Offer object from an
OpenID4VCI Digital Credentials create request (`openid4vci-v1`, plus historical
aliases). On Android, use
`AndroidDigitalCredentialCreateProvider` to extract that request from Credential
Manager and `AndroidDigitalCredentialRegistry.registerCreationOptions` to
advertise issuance capability separately from presentation registry replacement.

The session contains typed issuer, credential-configuration, and transaction-code
metadata for review UI. After a failed acceptance, keep Accept available for the
same offer only if `outcome.error.canRetryOffer` is true. Retry with the session ID, corrected
code, and the same reviewed selections. Use `issuanceReviewState(session.id)` to check whether
the holder can change their choices. The wallet reuses the original keys and proof bindings
once accepted. A lost token response closes the offer.

After the holder dismisses post-exchange signing, `outcome.signingApprovalRequired`
keeps the original session available for `retryIssuanceSigning(sessionId)` or
`declineIssuanceSigning(sessionId)`. Run the operation the holder chooses. If a
temporary read failure returns this flag without new target details, keep the current
review and earlier progress. Close the signing review when the decline result is
`Cancelled`.

For an authorization-code offer, call
`beginAuthorizationIssuance(session.id)` after the user accepts the reviewed
offer, open the returned browser URL, and then continue with
`continueAuthorizationIssuance`. If setup fails, handle the original error and read
`issuanceReviewState(session.id)`. An `EDITABLE` review allows corrections, `ACCEPTED` reuses
the same keys on an exact repeat, and `UNAVAILABLE` requires a fresh review.

Set `MobileWalletConfig.preferredLocales` to
the app's ordered BCP 47 language preferences; platform demos pass their
platform locale preferences.

### Explicit batches and multiple configurations

The examples above use the default holder for a single-configuration offer. Pass explicit choices
for multi-configuration offers or custom holders. For batches, check `session.batchSize` and choose
existing holders or request new keys at acceptance. A missing batch size means single issuance only;
an oversized batch fails before the token is redeemed.

```kotlin
// Preparation happens inside acceptance, using the platform key-use policy.
val accepted = listOf(
    MobileWalletCredentialSelection(
        credentialConfigurationId = session.offer.credentials.first().configurationId,
        holders = MobileWalletCredentialHolders.NewKeys(count = 2),
    )
)
val outcome = wallet.continuePreAuthorizedIssuance(session.id, transactionCode, accepted)
// For authorization-code issuance instead:
// val authorization = wallet.beginAuthorizationIssuance(session.id, accepted)
```

`Existing` selects wallet-owned keys; `NewKeys` prepares keys only during acceptance.
Use `createIssuanceHolderKeys` when copies need different platform authorization policies,
then pass the resulting bindings through `Existing`. Validation failures remove unaccepted
SDK-generated keys; accepted keys remain wallet-owned and retries reuse them after restart.
Swift exposes the same choices. See the [Wallet2 batch guide](https://docs.walt.id/community-stack/wallet2/credential-receiving/batch-issuance)
for target selection, issuer limits, partial results and polling. Mobile consumers use
`listDeferredIssuance()` and `resumeDeferredIssuance(id)` for retained progress.

Wallet deletion rejects an active wallet or signing-identity operation before any
cleanup starts. Once admitted, deletion permanently closes that instance to wallet
and identity operations and continues despite caller cancellation. Platform key
and database deletion cannot roll back: after a failure, retry `deleteWallet()` on
the same instance to finish cleanup. It skips stores already cleared before the
database driver closed, and repeated successful deletion is a no-op. Use a newly
opened wallet only after cleanup succeeds. This coordinates one writable mobile
instance; it does not add cross-process write coordination.

Retained records distinguish remote requests from received batches awaiting local save.
`REMOTE_OUTCOME_UNCERTAIN` and `STORAGE_OUTCOME_UNCERTAIN` preserve an active/interrupted
claim; they do not authorize another runtime to replay or take over. Resume a recoverable
local-save handle to save the remaining credentials without contacting the issuer again.

After changing the Swift-facing API, regenerate and check its native ABI on macOS:

```shell
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:updateKotlinAbi -PenableIosBuild=true
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:checkKotlinAbi :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:iosSimulatorArm64Test -PenableIosBuild=true
```

## Presenting credentials

Preview a presentation request before submission. The request information includes
typed verifier metadata and the response-encryption state selected by the protocol
implementation:

An invalid request with an unsafe response channel throws
`UnsafePresentationErrorResponseException`. Its `error` preserves the OpenID4VP
code and request-validation message; `responseSafetyFailure` explains why remote
reporting was blocked. The exception message includes both for demo diagnostics.
Requests with a safe response channel return `Invalid` for review and explicit
rejection. No protocol error is sent by preview.

```kotlin
when (val result = wallet.previewPresentationForClaimReview(requestUrl)) {
    is MobileWalletPresentationPreviewResult.Invalid -> showRequestError(result.message)
    is MobileWalletPresentationPreviewResult.Ready -> {
        val preview = result.preview
        val (selections, disclosures) = chooseCredentialsAndDisclosures(preview.credentialOptions)
        val review = wallet.reviewPresentation(preview.previewHandle, selections, disclosures)
        if (confirmSharing(review)) {
            wallet.submitPresentation(preview.previewHandle, selections, disclosures)
        } else {
            wallet.rejectPresentation(preview.previewHandle)
        }
    }
}
```

An unrestricted preview can read the whole wallet to find matches. With managed storage, review and submission reload selected credentials by ID and check that they still match.

The host’s chooser returns credential selections and disclosure paths for those same query and credential IDs. For SD-JWT and mdoc options with requested claims, this preview carries type hints in the option's credential JSON. Render the effective claims returned by `reviewPresentation` and submit the same choices after consent. `previewPresentation` retains its full-payload behavior. On Android, use `previewDigitalCredentialPresentationForClaimReview` and `reviewDigitalCredentialPresentation` for the corresponding Digital Credentials API flow.

Response-encryption metadata describes protection of the authorization response. It
does not establish verifier trust and does not expose verifier key material.

In the effective review returned by `reviewPresentation` or `reviewDigitalCredentialPresentation`,
a location with `isBinary` identifies an mdoc byte string. Its value in `claimsJson` is an
unpadded base64url string and has one claim location. Use the flag to display it as binary data
and use the source path for its label and selection information.
Effective mdoc review paths follow the signed CBOR structure. Display serializers can still
format the stored credential view.

### TS-12 payment consent

Configure `MobileWalletConfig.paymentCredentialIssuers` with independently trusted
issuer URLs and public JWKs, and set `preferredLocales`. An empty trust list blocks
authoritative payment review. Disclosure previews also expose additional clear-text values that the credential must transmit: `requested=false` distinguishes those immutable values from required or optional requested claims. The flag defaults to true for existing callers. SD-JWT extras come from the original signed payload, and mdoc previews retain only requested document elements. UI consumers must show extra personal information without making it selectable; credential/disclosure selection and payload generation remain SDK-owned.

After preview and selection, prepare the payment review:

```kotlin
val consent = wallet.preparePaymentConsent(
    previewHandle = handle,
    selectedCredentialOptions = selectedCredentials,
    selectedDisclosureOptions = selectedDisclosures,
)
// Render consent.payment and its unsigned-request warning; await explicit confirmation.
wallet.submitPresentation(
    previewHandle = handle,
    selectedCredentialOptions = selectedCredentials,
    selectedDisclosureOptions = selectedDisclosures,
    paymentConsentRevision = consent?.revision,
)
```

A null result means no SD-JWT TS-12 payment requires review. A
`PaymentConsentException` blocks submission; do not fall back to generic labels.
For app-reviewed Android DC API payments, use `prepareDigitalCredentialPaymentConsent`
and pass its revision to `submitDigitalCredentialPresentation`. Hosts relying on platform
confirmation instead omit the revision; this does not qualify the platform's display as
TS-12 conformant. Native SCA authorization is enforced on both paths. Discard abandoned previews.
After changing selections, prepare/display a new review. Reusing an acknowledgment
after failure or cancellation is rejected. The immediate `present` API cannot
satisfy payment consent. See [supported scope and rollout](../../../docs/ts12-sca-payment-demo.md).

### Android credential registry

Android registers claim paths and scalar matching values with Credential Manager.
Compound values, JSON null, data URIs and recognized base64 image payloads retain
their paths without a matching value. They can be requested by field presence,
but cannot satisfy an exact-value constraint in the platform matcher. Ordinary
scalar values retain their types and full matching values; picker display text
is limited to 128 characters. Full claim payloads remain in wallet storage and
presentation processing.

This follows AndroidX's nullable [`MdocField.fieldValue`](https://developer.android.com/reference/kotlin/androidx/credentials/registry/digitalcredentials/mdoc/MdocField)
contract for fields such as photos, and also applies to SD-JWT registry claims.
Check `digitalCredentialRegistration` or the result of
`refreshDigitalCredentialRegistration()` to detect and retry platform indexing
failures independently of wallet loading. Refreshes on one wallet serialize the credential snapshot
and its publication. Cancellation propagates without publishing a completed result. Android also
orders platform writes across process-local adapters: a submitted write retains its place until the
provider callback finishes, even if the caller cancels, because Play services may ignore cancellation.
A provider that never completes a callback blocks subsequent registry writes in that process; local
wallet reads remain independent.

## In-person proximity presentation

Proximity presentation is a distinct session API rather than an OpenID4VP URL
flow. Query capabilities without creating ephemeral keys or radio resources,
then create one single-use session and render its authoritative state:

<!-- doc-snippet:start kotlin-proximity-session -->
```kotlin
val configuration = ProximityConfiguration()
val capabilities = wallet.proximityPresentationCapabilities(configuration)
showUnavailableMethods(capabilities)
val session = wallet.startProximityPresentation(configuration)

try {
    session.state.collect { state ->
        when (state) {
            is ProximityState.CheckingPrerequisites -> showUnavailableMethods(state.capabilities)
            is ProximityState.EngagementReady -> showEngagements(state.engagements)
            is ProximityState.ReviewRequired -> showProximityReview(state.review)
            is ProximityState.PreparationRequired -> showPreparationReview(state.plan, state.reason)
            is ProximityState.AuthorizingHolderKey -> showHolderAuthorization(state.authorization)
            is ProximityState.Completed -> showCompletion(state.exchanges, state.declined)
            is ProximityState.NoData -> showNoData(state.exchange, state.unsatisfiedRequest)
            is ProximityState.Failed -> showProximityError(state.error)
            ProximityState.Cancelled -> showCancelled()
            is ProximityState.Preparing,
            is ProximityState.Connecting,
            is ProximityState.AwaitingRequest,
            is ProximityState.SendingResponse,
            is ProximityState.AwaitingNextRequest,
            is ProximityState.Terminating -> showProximityProgress(state)
        }
    }
} finally {
    withContext(NonCancellable) { session.close() }
}
```
<!-- doc-snippet:end kotlin-proximity-session -->

The `show*` functions are application UI callbacks. Collect in a screen-owned
coroutine and cancel it on leaving the screen; the `finally` block releases the
session even during cancellation. Import `NonCancellable` and `withContext` from
`kotlinx.coroutines`. Handle the capability snapshot before starting; remediations
and protected-key authorization remain explicit host actions. A `StateFlow` does
not complete automatically on a terminal state.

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

An approval handler can return the new session (or no session after rejection):

<!-- doc-snippet:start kotlin-proximity-preparation -->
```kotlin
return when (val result = plan.approve(submission)) {
    is ProximityPreparationResult.Prepared -> wallet.startProximityPresentation(
        configuration.copy(approval = ProximityApproval.Prepared(result.sharing))
    )
    is ProximityPreparationResult.Rejected -> {
        showProximityError(result.error)
        null
    }
}
```
<!-- doc-snippet:end kotlin-proximity-preparation -->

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
`Completed.receipt` records the most recent locally completed approved selection
and its approval timing; it neither authorizes reuse nor confirms reader verification.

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

Review approval uses only the credential and element choices in the displayed
review. The SDK revalidates credential, holder key, reader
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

Reader authentication validity does not establish reader trust. To require a
trusted reader, provision Reader CA certificates out of band and pass the shared
evaluator explicitly:

```kotlin
val readerTrust = ProximityConfiguredReaderTrustEvaluator(
    ProximityReaderTrustConfiguration(
        trustAnchors = listOf(
            ProximityReaderTrustAnchor(
                certificateDerBase64Url = readerCaDerBase64Url,
                displayName = "Example reader authority",
            )
        ),
        revocationPolicy = ProximityReaderRevocationPolicy.Check(
            applicationRevocationEvaluator
        ),
    )
)
val configuration = ProximityConfiguration(
    readerPolicy = ProximityReaderPolicy.RequireTrusted,
    readerTrustEvaluator = readerTrust,
)
```

The SDK performs certificate profile, time, and explicit-anchor path validation,
but performs no hidden network lookup and ships no reader trust list. A root sent
by the reader is only path evidence; it is never trusted unless the application
provisioned the same certificate. Optional RICAL providers use separate explicit
provider roots, signer policy, revocation, and constraint boundaries. Demo apps
can pass a named test anchor through the same configuration constructor, but
test anchors must not become production defaults.

For CRL checking, configure the shared verifier with public certificates from the
reader's issuer path and application-owned transport:

```kotlin
val applicationRevocationEvaluator = ProximityCrlRevocationEvaluator(
    issuerCertificatesDerBase64Url = listOf(readerCaDerBase64Url),
    scope = ProximityCrlScope.ValidatedPath,
    fetcher = ProximityCrlFetcher { url, maximumBytes ->
        // Apply application destination, redirect, timeout, and byte-limit policy.
        // Return Available with unpadded Base64URL DER, or Unavailable.
        applicationCrlClient.fetch(url, maximumBytes)
    },
)
```

Install this evaluator as `ProximityReaderTrustConfiguration.revocationPolicy =
ProximityReaderRevocationPolicy.Check(applicationRevocationEvaluator)`. `ValidatedPath`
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

Configuration snapshots detach collection data while retaining provider/evaluator service
references. Providers and revocation sources are queried at evaluation time. Persisted
settings decoding checks structure; import checks current CA usage and RICAL material;
session evaluation establishes current trust. `applyTo` replaces the supplied trust evaluator,
so applications needing CRL/IACA/custom policy must configure that evaluator after applying
holder-managed settings. Imports do not add network services or infer issuer roles.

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

Read one immutable settings snapshot when a new session starts and apply it with
`ProximityReaderTrustSettings.applyTo`. Settings changed during a
session therefore affect only the next session. The demo wallets expose this as
**Settings → Credential Sharing → Reader Authentication** and store only the
canonical public configuration in app-private storage.

Only one proximity session may be active per wallet. Always call `close()` when
the journey leaves the screen; closing and cancellation are idempotent and every
new session creates fresh engagement identifiers and ephemeral key material.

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

## Persistence and encryption

`MobileWalletConfig()` uses managed encrypted SQLDelight persistence by default on Android and iOS. Normal SDK users do not provide a database key: the SDK generates one per wallet database, stores it in platform-protected storage, and uses SQLCipher for the local wallet database.

Managed signing keys are device-local by default. They protect data at rest on the current device, but they are not a cross-device recovery mechanism. Use `MobileWalletDatabaseKey.Provided` when an app needs enterprise/KMS ownership or recoverable database-key material. Credential and DID store overrides are independent; signing keys always remain platform-managed. Supported mobile platforms intentionally do not fall back to plaintext wallet databases.

`MobileWalletConfig()` does not accept any OpenID4VP `transaction_data` profiles by default. Wallet apps must pass the profile types they understand through `transactionDataProfiles`; requests containing unknown transaction data types are rejected before the user can submit a presentation. Profile fields are preserved for app UI and display metadata.

When an app enables `urn:eudi:sca:payment:1`, reviewed ordinary and Digital
Credentials API submissions require a generated, non-exportable hardware signing
key with `BiometricCurrentSet` or `BiometricTimedReuse`. The SDK checks the restored
native key's protection and policy provenance before signing. Per-use keys authenticate
during signing. Timed keys require fresh native biometrics for each payment, followed
by a single-use signer that expires with the configured window and closes when the
operation ends. A successful authorized signature establishes possession and inherence;
the proof reports both methods as
`other`, without claiming a specific biometric modality or certified WSCD category.
Cancellation, expiry, missing native evidence, and unsupported key policies produce no
payment proof. This does not upgrade an existing key's policy.

The application remains responsible for transaction display, informed consent and
action lifetime. The payment scope enforces fresh approval and one proof; the native
key retains its timed policy for ordinary operations. This adapter does not supply
transaction UI, authentication batching across payments, or full SCA assurance.

The examples below build `MobileWalletConfig` values. Pass the selected config
to `MobileWalletFactory(...).create(config)` from a coroutine to create the
wallet.

Use the encrypted default when the app does not need custom persistence:

<!-- doc-snippet:start kotlin-default-persistence -->
```kotlin
val config = MobileWalletConfig(walletId = "consumer-wallet")
```
<!-- doc-snippet:end kotlin-default-persistence -->

Provide database keys while keeping SDK SQLDelight stores by implementing `DatabaseEncryptionKeyProvider`:

<!-- doc-snippet:start kotlin-provided-database-key -->
```kotlin
class KmsDatabaseKeyProvider : DatabaseEncryptionKeyProvider {
    override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
        val keyBytes = loadOrCreateKeyBytes(walletId, databaseName)
        return DatabaseEncryptionKey(keyId = "$walletId:$databaseName", material = keyBytes)
    }

    override suspend fun deleteKey(walletId: String, databaseName: String) {
        deleteKeyBytes(walletId, databaseName)
    }
}

val config = MobileWalletConfig(
    walletId = "consumer-wallet",
    persistence = MobileWalletPersistence(
        databaseKey = MobileWalletDatabaseKey.Provided(
            provider = KmsDatabaseKeyProvider()
        )
    )
)
```
<!-- doc-snippet:end kotlin-provided-database-key -->

This mode is covered by Android device and iOS simulator integration tests so
provider lookup, encrypted database reopening, and provider deletion stay wired
to the real platform drivers.

Override only credential storage while retaining the default encrypted database, database-key ownership, DID store, and platform signing-key store:

<!-- doc-snippet:start kotlin-custom-credential-store -->
```kotlin
val config = MobileWalletConfig(
    walletId = "consumer-wallet",
    persistence = MobileWalletPersistence(
        credentialStore = appCredentialStore
    )
)
```
<!-- doc-snippet:end kotlin-custom-credential-store -->

KMP consumers can override credential and DID storage while signing keys remain platform-managed:

<!-- doc-snippet:start kotlin-store-overrides -->
```kotlin
val config = MobileWalletConfig(
    walletId = "consumer-wallet",
    persistence = MobileWalletPersistence(
        credentialStore = appCredentialStore,
        didStore = appDidStore,
    )
)
```
<!-- doc-snippet:end kotlin-store-overrides -->

Call `MobileWallet.deleteWallet()` to delete local wallet material for a wallet: stored key descriptors, credentials, DIDs, platform signing keys, encrypted database files and sidecars, and the configured database key. Credential and DID custom stores receive the corresponding remove calls.

If a local development build has an old plaintext database or a database restored without its matching key, opening the wallet can fail with a typed storage error. Reset local state by calling `deleteWallet()`, uninstalling the app, or deleting the app's local wallet data. WAL-1085 does not perform plaintext-to-encrypted migration.

## Demo apps

- [Compose Wallet Demo](../../../waltid-applications/waltid-wallet-demo-compose/README.md)
- [iOS Wallet Demo](../../../waltid-applications/waltid-wallet-demo-ios/README.md)

## API documentation

Generate the SDK facade API reference with Dokka:

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:dokkaGeneratePublicationHtml -PenableAndroidBuild=true -PenableIosBuild=true
```

The generated HTML is written to `build/dokka/html`.

The native Swift iOS facade has a separate DocC catalog in [WalletSDK](../waltid-wallet-sdk-ios/README.md).

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>

### Interactive batch acceptance

The Android `EnterpriseMobileWalletIntegrationTest` uses the coordinated Enterprise
mobile fixture (`enterprise_fixture_base_url` instrumentation argument). Its batch
case creates two holder keys, recreates the wallet and presents each copy separately.
For a physical phone, forward fixture ports 33334 and 33335 over ADB and use
`http://127.0.0.1:33335` as the fixture URL.

Two additional checks require explicit instrumentation flags:

- `wallet.batch.cancel=true`: run `batchSigningCancellationStoresNoCredential` and
  cancel the second holder's biometric prompt. The result must report a crypto
  failure with no stored copies, including after wallet recreation.
- `wallet.batch.browser=true`: run
  `browserAuthorizationRetainsBatchSelectionAcrossWalletRecreation`. Allow the
  installed browser to open the test callback app if prompted. The SDK is recreated
  before browser return; both copies must then issue and present successfully.
  This uses the fixture’s controlled identity provider; real issuer PAR/PKCE and token routes
  remain in use. The test-only callback Activity is absent from production artifacts.


## Client attestation challenge interoperability

The SDK inherits [Wallet2 client attestation challenge recovery](../waltid-openid4vc-wallet/README.md#client-attestation-challenge-support) through its existing `WalletAttestationConfig`. `startIssuance`, `beginAuthorizationIssuance`, `continuePreAuthorizedIssuance` and `continueAuthorizationIssuance` require no new challenge parameters. The SDK signs the PoP with the platform instance key and restores flow-scoped freshness and preparation from the wallet's issuance store after wallet recreation. New issuance flows fetch an advertised challenge again; resuming the same flow preserves response-provided challenges. Applications should reattach the same attester configuration when reopening a wallet.

`MobileWalletAttestationChallengeTest` covers the public SDK operations for both grants and both discovery modes. The Android device and Swift enterprise integration suites add native signing, persistent storage, the real KMP bridge on iOS, and ES issuer2 validation. Their four dedicated fixture scenarios are `enterprise-mdl-challenge-endpoint`, `enterprise-mdl-challenge-response`, and each name with `-authorized` appended. Authorization tests recreate the wallet between PAR and code exchange. The fixture's trace check verifies that issuer2 produced the error and the retry used its challenge, without exposing tokens in the trace API.

The challenge fixture additionally uses ports 33336 and 33337. The coordinated enterprise Gradle task forwards them with ADB; manual device runs must forward all ports 33334–33337. iOS simulators use localhost; physical iOS devices need the configured fixture host reachable on all four ports. Native iOS execution requires macOS/Xcode.

## Relying-party registration checks

When a signed request includes `verifier_info` with `format: "registration_cert"`, the wallet checks the registrar chain, certificate validity, registered verifier identity and every requested type and attribute before matching credentials. A missing registration leaves existing behavior unchanged; requiring one is tracked in WAL-1845.

Configure registrar trust separately from verifier access-certificate trust:

```kotlin
clientIdTrust.copy(
    registrationCertificates = RegistrationCertificateTrust(
        anchors = registrarTrustStore,
        subjects = mapOf("registered-client" to "registered-semantic-identifier"),
    ),
)
```

DID and pre-registered clients require the wallet-controlled `subjects` mapping. For authenticated X.509 requests, the wallet otherwise uses `organizationIdentifier` (or `serialNumber`) from the access certificate and checks the registered name against its CN. Trust is never taken from the request itself.

A registration's `credential_ids` must reference existing queries. Every query must be covered, including optional alternatives; overlapping registrations must each authorize their declared scope. Whole-credential requests cannot bypass attribute permissions.

The default status checker supports an HTTPS IETF JWT status list signed by the registrar key. It uses the shared bounded transport and requires status zero. Applications can supply `checkStatus` for other authorized signer arrangements. Invalid registration or permissions return 400 through the API; temporary status retrieval failures return 503. Unsigned requests cannot borrow a registration certificate.

Swift callers configure `registrationTrustAnchorsPEM` and `registrationSubjects` on `WalletClientIDTrustConfiguration`. Rebuild the KMP framework and Swift wrapper together when adopting these fields.
