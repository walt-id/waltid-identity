<div align="center">
<h1>walt.id OpenID4VC Wallet Swift Facade</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Swift facade for the walt.id mobile wallet SDK.</p>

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


This package is the WAL-1065 iOS consumer boundary. It exposes Swift-native
types and a `Wallet` actor while keeping Kotlin Multiplatform, SKIE, and
generated bridge symbols behind the package implementation.

## Status

- Minimum iOS version: 15.4
- Runtime platform: iOS only
- Public API style: `async`/`await`, `Sendable` values, typed `WalletError`
- Documentation: DocC catalog in `Sources/WalletSDK/Documentation.docc`
- Local binary dependency: `WalletCore.xcframework`
- Current delivery mode: local package plus locally assembled XCFramework

## Lists and detail

Use `try await wallet.credentialSummaries()` for list rows. On selection, `try await wallet.credential(id: row.id)` loads the full credential with its local status and returns `nil` if it was removed. Managed storage reads indexed fields. A custom Swift `WalletCredentialStore` provides full rows from which the SDK derives summaries.

For OpenID4VP consent, use `previewPresentationForClaimReview(request:)` and render the effective claims from `reviewPresentation`. Pass the same selections to submission after approval. See the [presentation guide](Sources/WalletSDK/Documentation.docc/PresentingCredentials.md).

## Credential status

Read `credentialStatusSnapshot()` or observe `credentialStatuses` without issuer networking.
`refreshCredentialStatuses(ids:force:)` explicitly checks stored credentials; your app owns
foreground/manual triggers and preferences. Cancel stream tasks with their UI owner and call
`close()` to release the instance without deleting wallet data. See the
[credential-status guide](Sources/WalletSDK/Documentation.docc/CheckingCredentialStatus.md) for semantics,
reviewed sharing, persistence and lifecycle examples.

## Choosing Swift package products

| App configuration | Products and Xcode settings |
| --- | --- |
| One executable | Link `WalletSDK`. For optional signing-key recovery, add `WalletSDKKeychainRecoveryStatic`. For Enterprise KMS import, add `WalletSDKEnterpriseCustodyStatic`. |
| App and credential-provider extension | Link `WalletSDKShared` in both targets and select it in their supporting packages. Choose **Embed & Sign** in the containing app and **Do Not Embed** in the extension. Add `@executable_path/../../Frameworks` to the extension’s **Runpath Search Paths**. Both targets can use `import WalletSDK`. |

The existing dynamic adapter products are `WalletSDKKeychainRecovery` and `WalletSDKEnterpriseCustody`.
Choose one linkage per adapter. Both linkages use the same unsuffixed module name and registration calls.

From the Swift package directory, run the checker on the built app and its embedded extension.
It follows their dependencies inside the app bundle and verifies that both reach the same framework
in the app’s `Frameworks` directory. Only one inspected image may define the Swift package’s
`WalletCore`. Xcode can name that framework `WalletSDK.framework` when another package product
depends on it.

```sh
python3 scripts/check-shared-runtime.py App.app App.app/Extensions/Provider.appex
```

For an app-hosted XCTest target that imports `WalletCore` directly, add
`-Xfrontend -disable-autolink-framework -Xfrontend WalletCore` to **Other Swift Flags**.
This makes the test use the host’s Kotlin runtime. The checker also inspects hosted test bundles in
a build for testing.

## Local Build

Generate the KMP core XCFramework before building an iOS consumer:

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework -PenableIosBuild=true
```

The Swift package expects the local artifact at:

```text
../waltid-openid4vc-wallet-mobile/build/XCFrameworks/release/WalletCore.xcframework
```

Then build or test the Swift facade:

```bash
swift test --package-path waltid-libraries/protocols/waltid-wallet-sdk-ios -Xswiftc -strict-concurrency=complete -Xswiftc -warnings-as-errors
```

Host Swift tests do not exercise the conditional WalletCore bridge. Run its package target on an
explicit simulator from the Identity root:

```bash
.github/scripts/mobile-ci/run-ios-wallet-sdk-tests.sh 'platform=iOS Simulator,id=<simulator-UDID>'
```

The runner builds WalletCore from the selected checkout and separately compiles the same SDK sources
with native flow/receipt fixtures under `build/bridge-fixtures`. These fixtures never enter the default
framework or published API. The runner selects that test binary with `WALLET_SDK_BRIDGE_FIXTURES=1`,
checks both framework headers, and requires the named review, approval, receipt, cancellation and
error tests in JUnit results. Missing frameworks, undiscovered tests and unexpected skips fail the run.
Source revision, binary hashes and results are recorded under `build/proximity-tests/swift-bridge.*`.

Generate and validate the Swift DocC archive:

```bash
waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/generate-docc.sh
```

The validation keeps owned public Swift symbols covered by DocC abstracts and
parameter documentation. The mobile docs workflow also checks that persistence
examples in README and DocC pages match the compiled Kotlin and Swift snippet
tests:

```bash
python3 waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/check-mobile-wallet-doc-snippets.py
```

## Usage Sketch

A [Wallet Provider](../../../docs/mobile-wallet-development.md#wallet-provider) can supply
wallet-instance and proof-key attestations. Use `WalletConfiguration.walletProvider` for a
fixed destination or `walletProviderSource` for onboarding. Return a `WalletProviderConnection`
that reads the current session on each request. Return `nil` for explicit opt-out or throw
while setup is incomplete.

For an issuer-specific proof key route, supply a
`KeyAttestationProvider` in `WalletConfiguration.keyAttestationProvider`. It supplies
a signed attestation for the actual proof key and issuer nonce, verified against its
independently configured public JWK. Supply the provider again when recreating the
wallet. This runtime integration does not establish issuer trust or substantiate
hardware, certification or user-authentication claims.

The same configuration property also accepts a `KeyAttestationProviderResolver`
for issuer-specific selection. Its `resolve(credentialIssuer:)` returns a fixed
provider or `nil` to delegate to the configured Wallet Provider if it supports key
attestation. Throw to reject an issuer. Resolution is skipped when the credential
does not require attestation. The selected provider and verification key
remain together throughout a proof collection. Existing fixed providers implement
the resolver through a default method.

```swift
import WalletSDK

let wallet = try await Wallet(
    configuration: WalletConfiguration(walletID: "consumer-wallet")
)

guard case .active = try await wallet.signingIdentity.initialize() else {
    // Show pending setup or an unavailable identity before continuing.
    return
}
let session = try await wallet.startIssuance(
    IssuanceRequest(
        offer: credentialOfferURL,
        redirectURI: URL(string: "openid://")!
    )
)
let transactionCode = session.offer.transactionCode == nil
    ? nil
    : userEnteredTransactionCode
let outcome = try await wallet.continuePreAuthorizedIssuance(
    sessionID: session.id,
    transactionCode: transactionCode
)
let rows = try await wallet.credentialSummaries()
let presentation = try await wallet.present(
    request: authorizationRequestURL
)
```

By default, initialization creates a P-256 key without a holder DID. SD-JWT VC and mdoc can
use the key directly. The wallet prefers direct binding when offered and reports a DID-only offer
that has no matching holder DID. To create a `did:jwk` for a new identity and allow automatic
selection, pass `signingIdentity: .init(enableHolderDid: true)` to `WalletConfiguration`.
Opening or restoring preserves the original optional DID. Use `keyID` as the stable key reference.

An offer awaiting acceptance uses the current setting. For older pending offers, select the DID
again if needed. To correct a rejected transaction code on a retryable offer, reuse the session
and omit `credentials`. The wallet keeps the accepted binding even after a restart.

For W3C credentials with different holder DIDs, enable automatic selection and omit the single
DID override. The wallet checks each registered subject DID against the credential’s bound key.

Additional keys also default to no DID. For a DID-bound batch, call
`try await wallet.createIssuanceHolderKeys(count: 2, didMethod: "key")` and use the returned
bindings with `.existing(bindings)`.

`session.offer` provides typed issuer, credential, and transaction-code metadata
for the app's review UI. `WalletConfiguration` uses
`Locale.preferredLanguages` by default and also accepts an explicit locale order.

Issuance uses DPoP consistently for authorization binding, token exchange, and
protected credential requests whenever the authorization server advertises
supported DPoP signing algorithms.

## Batch issuance

Pass `[IssuanceCredentialSelection]` to `continuePreAuthorizedIssuance` or
`beginAuthorizationIssuance`. Each selection contains a configuration and explicit
`IssuanceHolderBinding` entries, one per requested copy. Omission still requests one
copy; `session.offer.batchSize` only limits explicit requests. Create extra keys with
`createIssuanceHolderKeys(count:)` after user acceptance, or reuse existing wallet keys.

Failed outcomes retain stored IDs, deferred handles and target failure details. Recover
pending handles after restart with `listDeferredIssuance()` and honor their polling
intervals. See [Issuing Credentials](Sources/WalletSDK/Documentation.docc/IssuingCredentials.md)
for both grants and partial-result handling.

## In-person proximity presentation

Use the Swift-native proximity API for ISO/IEC 18013-5 device engagement and
retrieval. It is separate from the URL-based OpenID4VP methods:

<!-- doc-snippet:start swift-proximity-session -->
```swift
let configuration = ProximityConfiguration()
let capabilities = try await wallet.proximityPresentationCapabilities(
    configuration: configuration
)
showUnavailableMethods(capabilities)
let session = try await wallet.startProximityPresentation(
    configuration: configuration
)

for await state in session.states {
    switch state {
    case .checkingPrerequisites(let current):
        showUnavailableMethods(current)
    case .engagementReady(let engagements):
        showEngagements(engagements)
    case .reviewRequired(let review, _):
        showReview(review)
    case .preparationRequired(let plan, let reason):
        showPreparationReview(plan, reason: reason)
    case .completed(let exchanges, _, _):
        showCompletion(exchanges: exchanges)
    case .noData(let exchange, let request):
        showNoData(exchange: exchange, request: request)
    case .failed(let error):
        showFailure(error)
    default:
        showProgress(state)
    }
}
await session.close()
```
<!-- doc-snippet:end swift-proximity-session -->

The default selects QR engagement and BLE retrieval. The Swift facade installs
the iOS BLE and NFC platform adapters automatically. NFC runtime reporting is
limited to the public device, support, eligibility, session, and callback facts
Core NFC exposes; entitlement and provisioning are verified separately in the
approved signed build environment. Wi-Fi Aware remains unavailable until its
platform adapter is installed. Use `ProximityConfiguration.session` to select `.qr`, conventional
`.nfc`, or `.provisionalNFCV2` with its compatible retrieval plan. An optional
`qrFallback` is a separate nonempty conventional plan. Shared BLE policy and
conventional NFC length limits must match across routes. The SDK prepares only
viable selected routes. Perform a suggested permission or settings effect in app
UI and report its privacy-safe
outcome with `.reportRemediation`. The SDK alone advances protocol state.

`ProximityConfiguration.approval` selects `.askEachTime` (default) or
`.prepareBeforeSharing`. Preparation first authenticates the reader and declines
its request without credential disclosure. After the connection closes,
`.preparationRequired(plan, reason)` supplies a recent request for an explicit
review. Display `plan.review`, let the holder choose credentials/fields, and honour
`requiredElements`. Call `try plan.approve(submission)` only from the approval action;
on `.prepared(sharing)`, start a new session with
`configuration.withApproval(.prepared(sharing))`. The old connection is finished.

The shared SDK binds that approval to the exact authenticated reader, request,
selected credentials, retention/purpose and application requirements. It lasts 60
seconds, uses a monotonic deadline, and permits one connection attempt. A plan
expires after ten minutes and is not permission to disclose. Keep both objects
in memory within the journey; persist only the mode. `sharing.remainingSeconds`
supports a countdown, and `await sharing.revoke()` cancels future use. Close and
revoke on dismissal/backgrounding, preserving only actual Core NFC system presentation.
Retries require a fresh review; changed requests never inherit a broader approval.

The bundled iOS adapter cannot host interactive review during NFC-only retrieval.
It first declines and collects an eligible reader request even in `.askEachTime`,
then lets the holder review and reconnect. NFC-to-Bluetooth handover can still
review while connected. Preparation needs one named authenticated trusted reader;
other readers need an interactive route. Normal trust, credential and holder-key
checks remain mandatory, and protected-key prompts still depend on OS availability.
`.completed` may include a display-only receipt; this records local response
completion, not the reader's verification result.

When the user chooses a prepared NFC engagement, call `await session.presentNfc()` to open Core NFC's
system sheet. The request preserves the current engagement and keys, waits for the NFC resource to be
ready, and is idempotent while emulation is starting or active. The optional presentment assertion may
expire or be unavailable during its cooldown; explicit presentation does not require it. Calls outside
NFC engagement readiness are ignored. Failures and cancellation still arrive through `session.states`.

After an NFC-only response is submitted, keep the devices together until the reader shows its result,
then separate them. The adapter drains pending response fragments and keeps the NFC session active
until reader deselection, cancellation, or a platform timeout. Bluetooth handover closes NFC after
its response drains. Response submission alone does not confirm the reader's verification result.

NFC card presentation requires Apple's managed HCE capability and a matching
provisioning profile. [`HCE.entitlements.example`](HCE.entitlements.example) is
an unreferenced host-app template containing the Type 4/NDEF, conventional mdoc
retrieval, and provisional NFCv2 AIDs. Do not select or copy it into a target
until Apple has enabled the capability for that app identifier; the file alone
cannot make an HCE build eligible or validly signed. See the proximity DocC page
for the complete setup boundary.

Device signature is the default holder-authentication policy. Select
`.macOnly`, `.preferSignature`, or `.preferMAC` explicitly when the integration
profile permits it. The chosen method is frozen per credential option before
review; `.authorizingHolderKey` reports the exact method and credential for
each document request. The pinned EUDI profile currently requires
`.signatureOnly`.

Approval uses `.approve(reviewID: review.reviewID, submission: submission)`;
decline uses `.decline(reviewID: review.reviewID)`. Accepted decisions consume the
review once; delayed or duplicate UI actions cannot act on a later review.
`ProximityError.recovery` distinguishes prerequisite retry from a
fresh session after terminal failure. Runtime capability observations distinguish
`.notChecked`, `.available`, and `.unavailable` independently of selection.
Reader scopes use `.document(index:)` or `.wholeRequest`; only the valid
authentication outcome carries an evaluated trust decision.

`session.connectedRoute` retains the actual engagement and bearer through review and completion,
even if a consumer skips the brief connecting state. Terminal errors also expose `remediationActions`;
after Settings, wait for the application to become active and close the failed session before starting
a fresh one. Do not send prerequisite retry actions to a terminal session.

`ProximitySession` is an actor over the KMP source of truth. Its
state stream, typed actions, immutable review, trust facts, disclosure choices,
application-profile result, and terminal states contain no generated Kotlin,
Bluetooth, COSE, or platform objects. Call `close()` when the journey ends;
closing is idempotent and every new session rotates engagement identifiers and
ephemeral key material.

Reader authentication validity does not establish reader trust. Provision
Reader CA certificates out of band and inject the shared evaluator when the
integration requires a trusted reader:

```swift
let readerTrust = ProximityConfiguredReaderTrustEvaluator(
    configuration: ProximityReaderTrustConfiguration(
        trustAnchors: [
            ProximityReaderTrustAnchor(
                certificateDER: readerCA,
                displayName: "Example reader authority"
            )
        ],
        revocationPolicy: .check(applicationRevocationEvaluator)
    )
)
let configuration = ProximityConfiguration(
    readerPolicy: .requireTrusted,
    readerTrustEvaluator: readerTrust
)
```

The SDK validates the certificate profile, time, and path only against explicit
application anchors. It performs no hidden network lookup and ships no reader
trust list. Certificates sent by the reader are path inputs, never implicit
anchors. Optional RICAL providers have separate explicit provider roots, signer
policy, revocation, and constraint boundaries. Demo apps can inject a named
test anchor through the same configuration initializer without making it a
production default.

Use `ProximityCRLRevocationEvaluator` when the application supplies a complete-CRL transport:

```swift
let crlStatus = try ProximityCRLRevocationEvaluator(
    issuerCertificatesDER: [readerCA],
    scope: .validatedPath,
    fetcher: applicationCRLFetcher
)
// Supply crlStatus to ProximityReaderTrustConfiguration(revocationPolicy: .check(crlStatus)).
```

The `.validatedPath` scope checks certificates below the selected configured anchor on the
actual direct or RICAL-validated path. Install it through the configured trust evaluator;
standalone raw evidence returns indeterminate for this scope. The separately explicit
`.readerCertificateAndIssuingAuthorities` scope retains terminal-authority status checking.

Set `requiredIACAIssuerCertificateDER` to require an exact application-identified IACA direct
issuer on the validated path and an `issuerAlternativeName` email or URI contact in the reader
certificate. The application identifies the issuer's IACA role; this restriction does not add trust.

`ProximityCRLFetcher` receives a Foundation `URL` and byte limit and returns
`ProximityCRLFetchResult.available(der:)` or `.unavailable`. The application owns timeouts,
redirects, destination restrictions and caching. The shared verifier authenticates direct complete
v2 CRLs and checks their scope and freshness; unsupported forms or unavailable status stay
indeterminate. Issuer lookup certificates do not establish trust. Demo trust imports do not install
a CRL client, and this CRL path does not implement OCSP.

For holder-managed configuration, use `ProximityReaderTrustSettingsCodec` to
validate and preview public Reader CA or versioned walt.id trust-bundle files
before persisting the returned `ProximityReaderTrustSettings`. The importer
accepts DER and certificate-only PEM Reader CAs plus static signed RICAL bundle
entries. It rejects private keys, PKCS#12/PFX, unknown bundle semantics,
duplicates, invalid or expired trust material, and files larger than 1 MiB.
Apply one immutable snapshot to a new session with `settings.applying(to:)`;
changes made while a session is active apply only to the next session. Applying settings
replaces the trust evaluator; install application CRL/IACA/custom policy afterward. Decoding
stored data checks structure, not current trust. Service references remain live in a snapshot;
collection data is detached. Demo imports do not install a CRL network client.

An unmatched final request ends in `ProximityState.noData(exchange:unsatisfiedRequest:)`.
Its required summary preserves every original requested document, index, namespace, field and retention
intent. It contains no credential values or identifiers; reader authentication was not evaluated.
Construct it as `.noData(exchange: exchange, unsatisfiedRequest: request)` and destructure it
as `.noData(let exchange, let request)`. Holder decline and sharing failures use their existing
completion/failure states.
 No credential
data was sent for that request; earlier exchanges in the same session may have
shared approved data. Render `ProximityReview.readerAuthenticationSummary` for
the request summary: it accounts for whole-request authentication coverage while
preserving malformed, invalid, and revoked authentication warnings. Individual
`readerAuthentication` entries remain available for detailed inspection.

## Protected keys

New signing keys default to `.biometricCurrentSet`. Select `.none` explicitly
when an unprotected key is required, such as simulator-only development. Protected
keys are P-256, Secure Enclave-backed on a qualifying physical device, require
biometric authorization for every signature, and do not allow device-passcode
fallback. The host app must declare `NSFaceIDUsageDescription` in its Info.plist.
Changing the configured default never changes an existing persisted key.

Use `.biometricTimedReuse(timeoutSeconds:)` for a fixed, non-sliding 1–30 second
reuse interval. It preserves strong-biometric-only signing and intentionally does
not invalidate the key after new biometric enrollment. iOS preflight reports
`.providerProcess` enforcement with `.providerConfigurationOnly` timeout validation:
Signum receives the requested interval, but its pinned public API cannot
independently expose the effective positive timeout after restoration. Timed
reuse is recent provider authentication, not issuance, presentation, or other
wallet-action consent, and is not guaranteed to be key-local.

## Local persistence

`WalletConfiguration()` uses managed persistence by default. The SDK opens an encrypted SQLDelight database through SQLCipher and manages the per-wallet database key internally in iOS Keychain. Apps using the normal Swift facade do not pass database key material.

The managed key is device-local. It protects local wallet data at rest, but it is not a cross-device recovery mechanism. Apps that need enterprise/KMS ownership or recoverable database-key material can provide an app-owned key provider:

<!-- doc-snippet:start swift-provided-database-key -->
```swift
struct KMSDatabaseKeyProvider: WalletDatabaseKeyProvider {
    func databaseKey(walletID: String, databaseName: String) async throws -> WalletDatabaseKey {
        let keyData = try await loadOrCreateKeyData(walletID: walletID, databaseName: databaseName)
        return WalletDatabaseKey(keyID: "\(walletID):\(databaseName)", material: keyData)
    }

    func deleteDatabaseKey(walletID: String, databaseName: String) async throws {
        try await deleteKeyData(walletID: walletID, databaseName: databaseName)
    }
}

let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            databaseKey: .provided(KMSDatabaseKeyProvider())
        )
    )
)
```
<!-- doc-snippet:end swift-provided-database-key -->

The provider shape is compiled by the SwiftPM test suite, and the underlying
KMP bridge is covered by iOS simulator integration tests so provider lookup,
encrypted database reopening, and provider deletion stay wired to the real iOS
driver.

Apps can override credential storage while retaining the default encrypted database, database-key ownership, DID store, and platform signing-key store:

<!-- doc-snippet:start swift-custom-credential-store -->
```swift
actor AppCredentialStore: WalletCredentialStore {
    private var entries: [String: StoredCredential] = [:]

    func credential(id: String) async throws -> StoredCredential? {
        entries[id]
    }

    func credentials() async throws -> [StoredCredential] {
        Array(entries.values)
    }

    func addCredential(_ credential: StoredCredential) async throws {
        entries[credential.id] = credential
    }

    func removeCredential(id: String) async throws -> Bool {
        entries.removeValue(forKey: id) != nil
    }
}

let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            credentialStore: AppCredentialStore()
        )
    )
)
```
<!-- doc-snippet:end swift-custom-credential-store -->

Apps that own more wallet durability can also provide a DID store. Omitted credential and DID stores use the encrypted local database. Signing keys are always platform-managed and remain in the iOS Keychain. This example assumes `AppDidStore` implements the corresponding store protocol.

<!-- doc-snippet:start swift-full-store-overrides -->
```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            credentialStore: AppCredentialStore(),
            didStore: AppDidStore()
        )
    )
)
```
<!-- doc-snippet:end swift-full-store-overrides -->

Provided database keys and custom stores can be combined when an app owns both database-key recovery and wallet-record durability:

<!-- doc-snippet:start swift-combined-persistence -->
```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            databaseKey: .provided(KMSDatabaseKeyProvider()),
            credentialStore: AppCredentialStore(),
            didStore: AppDidStore()
        )
    )
)
```
<!-- doc-snippet:end swift-combined-persistence -->

Call `try await wallet.deleteLocalData()` to remove local material for that wallet. The active credential and DID stores receive their remove calls; the SDK removes platform-managed signing keys, encrypted database files and sidecars, plus the configured database key. Local development databases created before encrypted persistence may fail to open; reset the app by calling `deleteLocalData()`, uninstalling the app, or deleting local app data.

## Native iOS Consumer

The native iOS consumer proof lives in the existing demo app:

```text
waltid-applications/waltid-wallet-demo-ios
```

The native demo imports `WalletSDK` directly from SwiftUI. The Compose Multiplatform demo
renders its main UI through the generated Kotlin `sharedUI` framework. Its iOS credential-provider
integration uses the Swift facade, with `WalletSDKShared` linked by both the app and its
Identity Document Provider extension.

## Interop Boundary

`WalletSDK` is the intended public iOS API. It exposes Swift-owned models,
errors, and the `Wallet` actor so app code does not need to import or handle
generated Kotlin, Objective-C, or SKIE symbols directly.

`WalletCore` is the local binary implementation dependency behind that facade.
It is assembled from `waltid-openid4vc-wallet-mobile` with SKIE enabled for the
KMP features the facade consumes: cancellable Swift `async` calls for Kotlin
`suspend` functions, Flow-to-`AsyncSequence` support for wallet events, and
Swift-friendly enum/sealed wrappers at the bridge boundary.

The facade is currently kept as a separate SwiftPM source target instead of
bundling the hand-written Swift wrappers into `WalletCore`. That keeps the
public SDK module small for DocC, symbol graph checks, and host-side SwiftPM
tests. SKIE Swift code bundling remains a viable future packaging option if the
release shape should become a single binary framework that includes both the
KMP core and the Swift facade.

## Publishing Follow-up

This package currently uses a local binary target path for the spike. A customer
preview or release should switch the binary target to a URL plus checksum after
the team chooses the private artifact host and release CI workflow.

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>

## Signing identity recovery

`wallet.signingIdentity` owns creation, backup and same-key restoration.
Use `initialize()` for the default identity without recovery, or request complete SDK-issued
options for explicit protection and recovery choices. The unreleased `bootstrap` API is removed. This version requires a fresh database; no compatibility migration is provided.

The base `WalletSDK` product has no backup provider. Choose the
[recovery product for your app](#choosing-swift-package-products) and register
`KeychainIdentityRecovery(namespace:)` to opt in, or implement the replaceable
`IdentityRecoveryProvider` contract. Same-key Secure Enclave recovery is unavailable;
iOS recovery uses ordinary Keychain or encrypted database signing.

See [Identity recovery](Sources/WalletSDK/Documentation.docc/IdentityRecovery.md) and the
[platform/configuration matrix](../waltid-openid4vc-wallet-mobile/docs/identity-recovery.md).

## TS-12 payment consent

Set `WalletConfiguration.paymentCredentialIssuers` to independently trusted issuer
URLs/public JWKs. Empty configuration blocks SD-JWT payments. The shared Kotlin
core authenticates credentials, validates metadata and resolves the review in a
complete preferred language. The Swift facade exposes the same typed result:

```swift
let consent = try await wallet.preparePaymentConsent(
    previewHandle: handle,
    selectedCredentialOptions: selectedCredentials,
    selectedDisclosureOptions: selectedDisclosures
)
// Render consent and its unsigned-request warning; await explicit confirmation.
let result = try await wallet.submitPresentation(
    previewHandle: handle,
    selectedCredentialOptions: selectedCredentials,
    selectedDisclosureOptions: selectedDisclosures,
    paymentConsentRevision: consent?.revision
)
```

A nil result means no SD-JWT TS-12 review is required. Handle
`WalletError.paymentConsent(reason, message:)` as a blocked review; never replace
missing issuer labels with a generic payment confirmation. Reprepare after a
selection change, and discard abandoned previews. A failed URL submission requires
a new preview and confirmation. The direct `present` shortcut cannot authorize
these payments. See [supported scope and rollout](../../../docs/ts12-sca-payment-demo.md).

Each field also exposes its payload-relative `path`. Use known semantic paths to select display
types; localized labels and timestamp-looking identifiers must not determine parsing. The demos
render `date_time`, `execution_date`, `recurrence.start_date` and `recurrence.end_date` using
the same device-local timestamp components as credential instants. Keep `value` unchanged for
technical inspection; localized output never replaces the transaction bytes used for signing.


### Client attestation challenges

The Swift facade uses the shared Wallet2 client attestation challenge implementation through the real KMP bridge. Existing `WalletAttestationConfiguration` is sufficient for both pre-authorized and authorization-code issuance, including PAR. Challenge state is part of the persisted issuance session; recreate the wallet with its attester configuration before resuming. There are no Swift challenge-specific arguments. The enterprise integration test `testClientAttestationChallengesForBothGrantsAcrossWalletRecreation` exercises native signing and both endpoint-discovery and response-only negotiation against ES issuer2. See the [mobile fixture instructions](../waltid-openid4vc-wallet-mobile/README.md#client-attestation-challenge-interoperability) for ports and scenarios.

Swift facade parity: `putIfAbsent` and its SQLDelight query provide atomic creation inside the KMP issuance store. The existing Swift issuance methods use this capability through the bridge, so the Swift facade needs no additional method or configuration.
