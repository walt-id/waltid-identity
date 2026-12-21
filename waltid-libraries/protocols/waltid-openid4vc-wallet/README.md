<div align="center">
<h1>walt.id Core Wallet Module</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Kotlin Multiplatform wallet library for OpenID4VCI 1.0 credential issuance and OpenID4VP 1.0 credential presentation</p>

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

This library provides the core wallet functionality for building identity wallets that support OpenID4VCI 1.0 (credential issuance) and OpenID4VP 1.0 (credential presentation). It is designed as a framework-agnostic, multiplatform library that can be used in mobile apps, web applications, and server-side wallet services.

## Features

### Credential Issuance (OpenID4VCI 1.0)

- **Pre-authorized code grant** — Full flow from offer to stored credential
- **Authorization code grant** — PKCE-enabled OAuth flow with user authentication
- **Deferred issuance** — Poll for credentials that are issued asynchronously
- **Proof of possession** — JWT-based key binding proofs
- **Multiple credential formats** — W3C VC, SD-JWT, mdoc/mDL
- **Issuer trust** — Optional trust-registry check of each received credential's X.509 issuer chain before anything is stored

For isolated proof signing, `signProof(SignProofRequest)` retains the single-JWT SDK contract.
Use `signProofs(SignProofsRequest)` for explicit holder collections; its `SignProofsResult.proofs`
contains the complete collection. Both entry points share the same proof validation and signing logic.
On the wire, one JWT keeps the released `{"proofJwt":"..."}` response; multiple JWTs use
`{"proofs":{"jwt":["...","..."]}}`. The plural result decoder accepts either shape.

Isolated `fetchCredentials` separates submitted proof count from expected credential keys. A JWT
proof can contain a nested `key_attestation` covering several keys; shared or overlapping
attestations contribute distinct public-key identities rather than multiplying credential copies.
Batch metadata limits the submitted proof array, including repeated proofs.

Wallet parsing establishes expected public-key evidence and does not authenticate the attestation.
The issuer remains responsible for attestation trust, signatures, lifetime, algorithms and nonces.
For storage, explicitly select available wallet-owned keys through `holderBindings` (or `keyId` for
a single key). The selection must cover every expected proof key before the credential request is
sent; missing keys or a same-size selection containing different keys are rejected without consuming
issuance. Opaque proof kids are matched against the selected public keys. Evidence does not select
or create wallet keys. Every returned proof-bound credential must match
the submitted evidence and, when storing, a selected wallet binding before any writes or storage
callbacks. Missing credentials for some expected keys are allowed, as is any response order.
Subject DIDs and `cnf.kid` references in returned credentials are resolved only when that DID was
already identified by a submitted proof's DID `kid`; issuer-selected DIDs cannot add network lookups.

This wallet profile rejects repeated holder keys and limits proof-bound immediate responses to the
distinct expected keys. These are wallet product rules: OpenID4VCI leaves credential count to the
issuer ([section 14.6](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0-final.html#section-14.6))
and recommends issuing for each attested key ([Appendix F.1](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0-final.html#appendix-F.1)).
Proofless requests retain their existing response-array behavior. Deferred responses preserve the
selected wallet bindings and existing polling behavior; this does not add deferred claim-time rules.

### Credential Presentation (OpenID4VP 1.0)

- **DCQL matching** — Digital Credentials Query Language for credential selection
- **Multiple response modes** — direct_post, direct_post.jwt
- **Format-specific presenters** — JWT VP, SD-JWT KB, mdoc DeviceResponse
- **Holder policies** — Configurable policies for presentation consent

For mobile apps, follow [Presenting Credentials](https://docs.walt.id/community-stack/mobile-wallet/present-credentials) or the [Digital Credentials API guide](https://docs.walt.id/community-stack/mobile-wallet/digital-credentials-api). Submit the wallet-issued review the holder confirmed. The mobile façade owns the selection, status and payment revision checks.

Shared server integrations can use `WalletPresentationHandler` directly. Its retained flow resolves a request once, offers matching cards, and checks the approved inputs again at submission. Use `retainPresentationReview` with `submitReviewedPresentation` for remote sharing. The corresponding platform operations are `retainDcApiPresentationReview` and `submitReviewedDcApiPresentation`.

Automatic presentation and separate claim projections leave consent to the caller. Stateless preview, proof construction and sending resolve the original request URL independently. Only use that path when the caller can bind every resolution and destination to the same approved terms.

### Wallet Architecture

- **Multi-store support** — Multiple key stores, credential stores per wallet
- **Pluggable storage** — Interface-based design for custom backends
- **In-memory stores** — Default implementations for development and testing
- **Static key/DID fallback** — Support for store-less isolated flows

## Installation

Add the dependency to your `build.gradle.kts`:

```kotlin
repositories {
    maven("https://maven.waltid.dev/releases")
}

dependencies {
    implementation("id.walt.protocols:waltid-openid4vc-wallet:<version>")
}
```

## Architecture

```
waltid-openid4vc-wallet
├── data/                    # Core data models
│   ├── Wallet.kt           # Wallet instance with stores
│   ├── StoredCredential.kt # Credential storage model
│   ├── WalletKeyStore.kt   # Key store interface
│   ├── WalletCredentialStore.kt
│   └── WalletDidStore.kt
├── handlers/                # Protocol handlers
│   ├── WalletIssuanceHandler.kt         # Stateless and preview-based issuance
│   ├── WalletIssuanceSessionService.kt  # Retained grants, callbacks and deferred work
│   └── WalletPresentationHandler.kt     # Preview, review and submission
└── stores/inmemory/         # Default in-memory implementations
```

| Responsibility | Shared implementation |
| --- | --- |
| Resolve an issuance offer and verify its issuer, grant and server when reopening it | [IssuanceSessionOffer.kt](src/commonMain/kotlin/id/walt/wallet2/handlers/IssuanceSessionOffer.kt) |
| Exchange a credential request, retry an issuer-rejected nonce and read an encrypted response | [CredentialEndpointExchange.kt](src/commonMain/kotlin/id/walt/wallet2/handlers/CredentialEndpointExchange.kt) |
| Poll a retained deferred request using its bound key and negotiated encryption | [DeferredCredentialEndpoint.kt](src/commonMain/kotlin/id/walt/wallet2/handlers/DeferredCredentialEndpoint.kt) |
| Find eligible credentials and verify the holder's selection | [Credential matching](src/commonMain/kotlin/id/walt/wallet2/handlers/PresentationCredentialMatching.kt) · [Selection validation](src/commonMain/kotlin/id/walt/wallet2/handlers/PresentationSelectionValidation.kt) |
| Determine which presentation formats the wallet and each mdoc holder key support | [PresentationFormatCapabilities.kt](src/commonMain/kotlin/id/walt/wallet2/handlers/PresentationFormatCapabilities.kt) |

## Usage

### Creating a Wallet

```kotlin
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore

val wallet = Wallet(
    id = "my-wallet",
    keyStores = listOf(InMemoryKeyStore()),
    credentialStores = listOf(InMemoryCredentialStore()),
    didStore = InMemoryDidStore()
)
```

### Receiving Credentials (OpenID4VCI 1.0)

```kotlin
import id.walt.wallet2.handlers.WalletIssuanceHandler
import id.walt.wallet2.handlers.ReceiveCredentialRequest
import io.ktor.http.Url

// Full pre-authorized code flow
val request = ReceiveCredentialRequest(
    offerUrl = Url("openid-credential-offer://?credential_offer=..."),
    txCode = "123456" // PIN if required
)

val result = WalletIssuanceHandler.receiveCredentials(wallet, request, onEvent = { event ->
    println("Issuance event: $event")
})

println("Received ${result.credentialIds.size} credential(s)")
```

`receiveCredentials` and `receiveCredentialsAuthCode` return `ReceiveCredentialsResult`, retaining
all deferred targets and partial progress. The released `receiveCredential` and
`receiveCredentialAuthCode` APIs retain `ReceiveCredentialResult` and its non-null transaction map.
When progress cannot fit that map or issuance stops partway, they throw `CredentialReceiveException`
with the complete detailed result; do not redeem the grant again. REST requests with explicit
`credentials` selections and `/authorized/batch` use the detailed result. Omitted pre-authorized
selections and `/authorized` retain the released successful response shape.

For batches, supply `WalletCredentialSelection` with one distinct stored holder key per copy:

```kotlin
val selections = listOf(WalletCredentialSelection(
    "identity", holderBindings = listOf(CredentialHolderBinding(keyId = "holder-1"), CredentialHolderBinding(keyId = "holder-2"))))
val result = WalletIssuanceHandler.receiveCredentials(wallet, request.copy(credentials = selections))
```

See the [Wallet2 batch guide](https://docs.walt.id/community-stack/wallet2/credential-receiving/batch-issuance)
for grants, dataset identifiers, partial results and continuation handling.
Storage-producing flows require wallet-owned keys; isolated proof signing can use inline keys.
Released result APIs keep their successful wire shapes and throw progress-bearing exceptions when
that contract cannot represent a result. Use the detailed APIs and `listIssuanceContinuations()`
for new consumers. Pending 1.1.0 records remain resumable with their saved key, but cannot recheck
configuration/proof constraints that the old record did not retain.

When issuer metadata requires a key attestation, attach a `KeyAttestationProvider` to the wallet before issuance. The provider receives the actual proof key's public JWK, the credential issuer, the current nonce, and any advertised storage or authentication constraints. It returns a signed `key-attestation+jwt` and exposes its public verification key. The wallet checks the signature, key binding, nonce, lifetime, and advertised constraints before placing the attestation in the JWT proof header. The provider is runtime configuration: reattach it after restoring or copying a wallet. Without a provider, a required-attestation request fails before sending the proof. The issuer must independently trust the attester; attaching a provider does not establish issuer trust or certify the key's security properties.

For issuer-specific selection, attach a `KeyAttestationProviderResolver` with `wallet.attachKeyAttestationProviderResolver(resolver)`. It resolves only when the credential requires attestation and returns a provider with a fixed verification key, or null to reject an unsupported issuer. Each proof collection retains its selected provider and verification key. The existing fixed-provider API remains available.

Validation follows [OpenID4VCI 1.0 Appendix D.1](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0-final.html#appendix-D.1): `typ` must be `key-attestation+jwt`, `iss` is not required, and the proof key may occur anywhere in `attested_keys`. The unhyphenated spelling in a TS3 example is an [acknowledged upstream typo](https://github.com/eu-digital-identity-wallet/eudi-doc-standards-and-technical-specifications/issues/605). This wallet-side validation does not establish full EUDI TS3 compliance, including its first-key signing rule, certificate trust, certification and status requirements.

#### Issuer trust

Issuer authentication at receipt is opt-in. Use `attachReceiptTrust` to pin signing keys for a protocol issuer. Use `attachIssuanceTrust` to check the signing certificate against a trust registry. If you configure both, every credential must pass both checks before storage.

For example, to require a registry decision:

```kotlin
wallet.attachIssuanceTrust(WalletIssuanceTrust(
    evaluator = HttpTrustDecisionEvaluator("https://trust.example.com/resolve/certificate-chain"),
))
```

Every credential of a response must pass before any is stored, deferred credentials included when they arrive:

1. Its signature verifies with the issuer key, and an mdoc's value digests match its MSO.
2. That key is the leaf key of an X.509 certificate chain the credential carries: the `x5c` header of a JWT, or the mdoc `x5chain`. The issuer may also name a DID, as long as the `x5c` leaf holds the DID's signing key. A signing key without such a chain, such as a DID or HTTPS-metadata key with no `x5c`, is rejected; a JWT without `x5c` is rejected before its issuer key is resolved.
3. The evaluator trusts the chain for `TrustPurpose.WALLET_ISSUANCE_ISSUER_CERT` from a fresh registry source, as one of the entity types the signed `vct` or doctype maps to. By default the EUDI PID maps to `PID_PROVIDER`: every `vct` in the `urn:eudi:pid:` namespace (`urn:eudi:pid:1` and domestic types such as `urn:eudi:pid:de:1`), the earlier SD-JWT VC type `eu.europa.ec.eudi.pid.1`, and the mdoc doctype `eu.europa.ec.eudi.pid.1`. Every other type maps to `ATTESTATION_PROVIDER`. Set `credentialTypes` (exact `vcts`, `vctNamespaces`, exact `doctypes`) and `otherCredentialTypes` to change that.

A failed issuer check rejects the response before storage. Earlier saves remain available. The wallet sends `credential_failure` when the issuer supplies a notification endpoint and ID. A rejected deferred response ends that continuation.

- `ISSUER_NOT_TRUSTED` means the credential failed an issuer check.
- `ISSUER_TRUST_UNAVAILABLE` means the trust source failed or could not give a decision.

Read the session error code or the full receive result’s `failure.reason`. Isolated operations that store credentials throw `IssuerNotTrustedException`. Check stored IDs when resuming interrupted local writes.

Reattach policies after restoring a wallet. A registry resolver runs once per response. Returning null skips only the registry check. Importing a credential or fetching without storing bypasses these receipt checks.


### Presenting Credentials (OpenID4VP 1.0)

```kotlin
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.walt.wallet2.handlers.PresentCredentialRequest
import io.ktor.http.Url

val request = PresentCredentialRequest(
    requestUrl = Url("openid4vp://?request_uri=...")
)

val result = WalletPresentationHandler.presentCredential(wallet, request) { event ->
    println("Presentation event: $event")
}

println("Presentation submitted to: ${result.redirectUri}")
```

#### Digital Credentials API preview outcomes

Platform adapters can call `WalletPresentationHandler.previewDcApiPresentationOutcome` with
a `PreviewDcApiPresentationRequest` and their `transactionDataTypeRegistry`. Use the platform's
verified origin and preserve its selected credential IDs. The call sends no response.

| Outcome | Adapter action |
|---|---|
| `Ready` | Show the preview and obtain approval before disclosure. |
| `RequestError` | For a missing nonce or invalid transaction data, offer the holder a choice. Only return the supplied response through the original platform interaction if the holder agrees. |
| `HolderInteractionRequired` | Unrestricted discovery found no required combination. Keep this local. No refusal has occurred. |

Authentication failures, restricted or incomplete discovery without a match, and wallet
failures can still throw. Never translate those exceptions into holder decisions.
Existing callers of `previewDcApiPresentation` keep its throwing behavior.

### Isolated Step-by-Step Flows

For UIs that need fine-grained control, each protocol step can be called individually:

```kotlin
// Issuance: resolve offer → show user what's being offered
val offerResult = WalletIssuanceHandler.resolveOffer(
    ResolveOfferRequest(offerUrl = Url("openid-credential-offer://..."))
)
println("Issuer: ${offerResult.credentialIssuer}")
println("Credentials: ${offerResult.offeredCredentials}")

// Presentation: match credentials → show user what will be shared
val matchResult = WalletPresentationHandler.matchCredentialsFromStore(
    wallet,
    MatchCredentialsFromStoreRequest(dcqlQuery = query)
)
println("Matched credentials: ${matchResult.matchedCredentialIds}")
```

## Wallet Data Model

### Wallet

A wallet instance composed of pluggable storage backends:


| Field              | Description                                                       |
| ------------------ | ----------------------------------------------------------------- |
| `keyStores`        | List of key stores (first match wins for lookups)                 |
| `credentialStores` | List of credential stores (first store for writes, all for reads) |
| `didStore`         | Optional DID store                                                |
| `staticKey`        | Fallback key when no key stores are configured                    |
| `staticDid`        | Last fallback under `WalletDefault`                               |
| `holderDidPolicy`  | How issuance and presentation select an existing holder DID       |

Wallet API v2 uses `HolderDidPolicy.WalletDefault`, including for web clients. When the caller
omits a DID, the wallet tries `defaultDidId`, the store default, then `staticDid`. This lookup
never creates a DID.

The Android and iOS SDKs select `HolderDidPolicy.OptIn`. SD-JWT VC and mdoc prefer direct key binding
when available. Proof-bound W3C JWT credentials and DID-only offers require a matching holder DID.
The app can supply it explicitly or enable automatic selection.


### StoredCredential

```kotlin
data class StoredCredential(
    val id: String,                    // Wallet-assigned ID
    val credential: DigitalCredential, // Parsed credential
    val label: String?,                // Display label
    val addedAt: Instant               // Storage timestamp
)
```

## Credential status

`readCredentialsWithStatus()` and `readCredentialWithStatus(id)` return composed reads without
changing stored credential constructors. `credentialStatuses().snapshot()` and `.observe()` expose
local, deadline-aware status-only state. Reads and observation perform no issuer requests.
Explicit `.refresh(references, mode)` uses stored, store-scoped references and returns partial
per-credential outcomes. Use `IF_DUE` for an app-owned foreground check and `FORCE` for manual
revalidation. The service owns cancellation, coalescing and conditional snapshot commits, not scheduling.

Managed stores persist minimal metadata under the signed-credential fingerprint and trust-policy
identity. Custom stores can implement `CredentialStatusSnapshotStore` without changing the base store
interface. Unknown or changed trust-policy identities restore historical evidence as stale.
Configure `WalletCredentialStatusService` with explicit limits/reference/signer authorization and a
stable `trustPolicyId`, then `attachCredentialStatusService` before first status access when embedding
custom policy. Closing the service releases work; `closeCredentialStatusService()` does not initialize
an unused service or delete wallet data.

Long-lived services reconcile changed managed evidence on local reads and guard checks. Retained
no-store observations keep their storage restriction after failed or conflicting refreshes; a new
cacheable observation can replace that evidence. Request-scoped hosts can use `captureReviewState()`
and `restoreReviewState()` with a stable, non-null `trustPolicyId` to retain detached evidence for an
explicit bounded review. Bind that opaque, non-serializable state to the same authorized tenant,
wallet lifecycle and store configuration. It contains no service, credential store or list body;
restore checks signed-byte identity and reconciles current managed evidence without issuer I/O.
This is transient host state, not a persistence format. The [HTTP adapter](../waltid-openid4vc-wallet-server/README.md#credential-status)
provides bounded, expiring browser contexts instead of retaining an authorized service.

Shared presentation semantics distinguish clear, adverse, stale, partial, unchecked, unsupported and
unavailable. Domain reads derive presentation from evidence and evaluation time; HTTP responses use
the separate presentation DTO and `WalletCredentialStatusSnapshotResponse`. Decoded transport values
never override local service assessment. They do not replace verifier acceptance. Status-reviewed submission paths compare
only the selected credentials' displayed semantic revisions before signing and delivery; existing
public submission paths retain their behavior. Capture the request, selection and displayed revisions
when starting a UI confirmation; do not rebuild an acknowledgement at its final button. See the [status module](../../credentials/waltid-credential-status/README.md)
for supported profiles, trust, network bounds, no-store and batch-session rules.

## Session Events

Both handlers emit events for progress tracking:

**Issuance Events:**

- `issuance_offer_resolved`
- `issuance_token_obtained`
- `issuance_proof_signed`
- `issuance_credential_received`
- `issuance_credential_stored`
- `issuance_deferred`
- `issuance_completed`

**Presentation Events:**

- `presentation_request_parsed`
- `presentation_credentials_selected`
- `presentation_response_prepared`
- `presentation_completed`
- `presentation_failed`

## Related Libraries

This library builds on top of several walt.id protocol libraries:

- **[waltid-openid4vci](../waltid-openid4vci)** — OpenID4VCI 1.0 shared types
- **[waltid-openid4vci-wallet](../waltid-openid4vci-wallet)** — OpenID4VCI wallet client
- **[waltid-openid4vp](../waltid-openid4vp)** — OpenID4VP 1.0 core types
- **[waltid-openid4vp-wallet](../waltid-openid4vp-wallet)** — OpenID4VP wallet presenter
- **[waltid-dcql](../../credentials/waltid-dcql)** — DCQL credential matching

### Companion Libraries

- **[waltid-openid4vc-wallet-persistence-server](../waltid-openid4vc-wallet-persistence-server)** — Exposed-based server stores

### Implementations

- **[waltid-openid4vc-wallet-server](../waltid-openid4vc-wallet-server)** — Ktor HTTP route handlers (Wallet API)
- **[waltid-openid4vc-wallet-mobile](../waltid-openid4vc-wallet-mobile)** — Android/iOS wallet SDK facade
- **[WalletSDK](../waltid-wallet-sdk-ios)** — Swift API for native iOS wallets

## Supported Platforms


| Platform   | Support                              |
| ---------- | ------------------------------------ |
| JVM        | Full support                         |
| Android    | Available when `enableAndroidBuild=true` |
| JavaScript | Full support                         |
| iOS        | Available when `enableIosBuild=true` |

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>


### Authorization URL contracts

`generateAuthorizationUrl(GenerateAuthorizationUrlRequest)` preserves the released single-configuration contract: it authorizes the first offered configuration, honors `useScope`, and returns a non-null `credentialConfigurationId`.

`generateBatchAuthorizationUrl(GenerateBatchAuthorizationUrlRequest)` authorizes the selected configurations (all offered configurations by default), negotiates authorization details or scopes from metadata, and returns `credentialConfigurationIds`. Both use the same metadata, PKCE and PAR implementation. The wallet-aware overload supplies signing capability and client attestation when required by PAR. REST adapters expose the batch contract at `credentials/receive/authorization-url/batch`; the original `authorization-url` endpoint retains the single contract.

**Migration for browser codes.** Start with the wallet-aware overload and S256 PKCE. Keep the
original wallet, credential issuer, selection, client, redirect URI and verifier. Check the exact
redirect, state and authorization server before accepting a code or error. A shared redirect
requires one matching `iss`. Use a dedicated registration for a server that cannot identify itself.
Use a retained session if the server choice is ambiguous. All Wallet2 launches require S256.
An explicit `usePkce = false` fails before discovery, including on walletless calls.

For native schemes, pass the registered string directly as `rawRedirectUri` on Kotlin launch
and completion requests, or use the session’s `ClientConfiguration` registration. For example,
`com.example.app:/oauth/callback?tenant=one` must retain its single slash and fixed query.
A Ktor `Url` constructed from that string already contains a host and cannot recover the
original spelling. JSON clients continue to send the exact string in `redirectUri`.

Exchange or complete through that wallet within ten minutes. Both operations share one attempt.
Restart after an upgrade without a launch record, lost state, expiry or an uncertain exchange.
A wallet without a store needs the original runtime. Independently initiated and walletless
logins must exchange directly with the original authorization server. Older readers cannot
decode `AUTHORIZATION_BINDING`. Upgrade all readers of a shared store before enabling writes.

For a DPoP token, keep the same wallet, issuer and `dpopKeyId` through fetch and polling.
Changing the default key does not move the binding. A manual proof must be signed by a
recoverable wallet key and match any PAR binding. The wallet retains a digest and sender
reference until token expiry, or for one hour when the issuer omits the lifetime.
For one more hour the wallet rejects the expired token even after cleanup, which keeps
only a digest and expiry marker. Reads do not extend that window. After the cutoff, or
if all evidence of the exchange is lost, the wallet treats the token as independent. The independent contract requires exactly one declared server and the original key.
It cannot prove the token’s origin.

`WalletIssuanceSessionService.start` retains the released `WalletIssuanceSession` and four-field offer preview. `startBatch` returns `WalletIssuanceBatchSession` with the same ID/offer and an additional `batchSize`. Both use one retained-session implementation. Batch acceptance after recreation reads the limit from the persisted issuer-metadata snapshot. The mobile SDK uses the batch result; its Swift facade continues exposing `offer.batchSize`.

`ResolveOfferResult` retains its released shape. Callers needing the batch limit use `resolveOfferDetailed` and read `resolvedIssuerMetadata.metadata.batchCredentialIssuance?.batchSize`; the metadata is already resolved. The REST `/resolve-offer/batch` response wraps the existing offer details with this limit.

For isolated pre-authorized redemption, pass the exact `authorizationServerIssuer` when known,
alongside `credentialIssuer` and `tokenEndpoint`. Wallet2 checks only that declared server, its
grant support and endpoint. Without the selector, metadata-assisted redemption must establish
unique endpoint ownership. A raw caller-managed request without discovery remains available.
A selector states the caller's choice. Only a retained offer proves what the wallet reviewed.

When issuer metadata declares authorization servers, Wallet2 adds the issuer to the
`locations` of credential details and sends it as `resource` for credential scopes.
A conflicting location fails before redemption. Raw callers without issuer discovery must
supply any required locations. If either authorization or redemption requested credential
details, the token must grant usable dataset identifiers. An omitted or conflicting dataset
grant consumes that exchange. Restart with a fresh grant. A scope-only request can return
narrower scopes or explicit datasets. Keep the granted selection through recovery.

For isolated `signProof` and `signProofs`, call `requestNonce` first when issuer metadata
advertises `nonce_endpoint`. Pass the fresh challenge as `nonce` on the signing request.
One challenge covers every proof in the batch. The DPoP nonce belongs to a different proof.
Check support before using the field with an older deployment that may ignore unknown fields.

`requestToken` and `exchangeCode` retain the released three-field `RequestTokenResult` (`accessToken`, `expiresIn`, `tokenType`). Isolated batch callers use `requestTokenDetailed` and `exchangeCodeDetailed` to retain granted `authorizationDetails` and `scope`. Both delegate to the same token exchange implementation. REST adapters expose the detailed result at `credentials/receive/request-token/batch` and `credentials/receive/exchange-code/batch`; each code is redeemed once through the chosen contract.

`ReceiveAuthorizedCredentialRequest` and `receiveCredentialAuthCode` retain the released required single configuration. Batch continuation uses `ReceiveAuthorizedCredentialsRequest` with a required, non-empty `credentials` list and `receiveCredentialsAuthCode` (or its typed streaming counterpart, `receiveCredentialsAuthCodeFlow`). REST adapters expose this at `credentials/receive/authorized/batch`; the original `authorized` endpoint accepts the released single-target body. Both normalize into the shared target executor, validating caller-supplied credential and nonce endpoints before code redemption.

### Isolated fetch result contracts

`fetchCredential` retains the released `FetchCredentialResult(rawCredentials)` success
contract. Use `fetchCredentials` for `FetchCredentialsResult`, which also carries
remote deferral and local-save progress. Both methods use the same implementation.
If the released result cannot represent pending or failed progress, the old method
throws `CredentialFetchException` containing the complete detailed result. Do not
repeat the issuer request; retain the transaction or resume the local-save handle.
The deferred retry interval is `deferredCredential.intervalSeconds`.

The OSS and Enterprise HTTP adapters keep released success bodies for requests using
only released fields. Fetch selects the detailed result when `proofs`, non-default
`holderBindings`, `credentialIdentifier` or DPoP context is supplied. Poll selects it
when `proofRequired=true`, non-default `holderBindings`, `credentialIdentifier` or
DPoP context is supplied. A legacy poll success remains `ReceiveCredentialResult`.
Legacy pending results return HTTP 409 and local-save failures HTTP 500, with full
progress; detailed requests retain HTTP 200 pending and HTTP 207 partial progress.


## Client attestation challenge support

Wallet2 uses the shared [client attestation challenge implementation](../waltid-openid4vci-wallet/README.md#client-attestation-challenges) for pre-authorized token exchange and authorization-code issuance, including PAR and the later code exchange. Existing attester configuration enables this behavior; no new REST request fields are required. Both OSS and ES Wallet2 inherit it through this library.

Freshness is scoped to an issuance flow, wallet, authorization server, client ID and instance key. Every new flow retrieves an advertised challenge before its first authenticated PAR or token request. Session-based issuance persists preparation and response freshness so reopening the same session after PAR does not refetch. Split authorization uses a separate verifier digest for challenge freshness. Completed challenge state is removed. A new challenge cannot recreate a missing browser launch. Old wallet-wide freshness records cannot suppress a new fetch. The existing protected issuance store and atomic adapters are retained without a schema migration. The attestation JWT is reused during retries; each PoP is freshly signed.

The OSS and ES `Wallet2ClientAttestationChallengeIntegrationTest` suites each cover both grants through credential storage, with endpoint discovery and with real issuer2 challenge errors. Their forwarding fixture hides unsigned `challenge_endpoint` metadata for response-only cases and injects an invalid remembered challenge after successful PAR. Issuer2 itself produces the challenge errors and validates the retried proofs. The tests check preserved grant parameters, fresh proofs, replacement challenges, and stored credentials. A local test identity provider supplies login for the real authorization-code/PKCE flow.

Freshness headers from validated authorization-server metadata responses are retained before the first proof. A restored preview cannot overwrite a newer challenge. Clearing issuance state also clears its freshness records.

The built-in in-memory, server SQL, mobile SQLDelight and ES stores atomically create shared freshness records. Concurrent updates merge only the received fields; storage conflicts retry the local update without resending the OAuth request. Custom stores can implement `AtomicWalletIssuanceSessionCreationStore` for the same coordination across runtimes. Older store interfaces remain supported with their existing coordination within one wallet runtime.

## Upgrading an issuance session store

Upgrade every process sharing the store together. Pause issuance and collection, let active
operations finish and stop all old readers and writers. Upgrade them, check the retained
deliveries and then resume. Mixed versions are unsupported. Once the new version has written
a new-format record, do not roll back to an older reader.

Wallet2 1.3.1 cannot read the `polling` marker written inside a deferred record before the wallet
contacts the issuer. This applies even with `retainResults = false`. If a reply is lost, the marker
remains and the wallet reports `REMOTE_OUTCOME_UNCERTAIN`. Preserve the delivery and reconcile
with the issuer before starting another exchange.

Readers built against 1.3.1 can also fail on `RESULT` receipts. Update and recompile exhaustive
`when` expressions over `WalletIssuanceSessionRecordKind` to handle `RESULT`.

Protect the opaque payload like other wallet records. A receipt records progress for up to
24 hours. Read it with `recentResults(sessionId)` and never use it to resume an exchange. Mobile wallets
enable retention. Direct users of `WalletIssuanceSessionState` opt in with `retainResults = true`.

If upgrading from before `CLIENT_ATTESTATION_FRESHNESS`, handle that kind too. Versions that
predate it cannot share or reopen a store while freshness records remain, even without a schema change.
