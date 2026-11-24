<div align="center">
<h1>OpenID for Verifiable Credential Issuance (OpenID4VCI) 1.0</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Core Kotlin Multiplatform library providing OAuth2 provider implementation for OpenID4VCI 1.0</p>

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

## What This Library Contains

This library provides a complete **OAuth2 provider implementation** for **OpenID for Verifiable Credential Issuance (OpenID4VCI) 1.0**. It implements the authorization and token endpoints required for credential issuance flows, enabling Issuers to issue verifiable credentials to Wallets.

Learn more about OpenID4VCI [here](https://docs.walt.id/concepts/data-exchange-protocols/openid4vci).

The library includes:
- **OAuth2 Provider** - Complete provider implementation with authorization and token endpoints
- **Grant Type Handlers** - Support for authorization code and pre-authorized code grant types
- **Authorization Endpoint** - Handles authorization requests and generates authorization codes
- **Token Endpoint** - Issues access tokens for credential requests
- **JWT Access Tokens** - JWT-based access token generation and signing
- **Credential Key Attestations** - [JWT and standalone proof verification with multi-key credential binding](#key-attestation-limits)
- **Request Validation** - Validates authorization and token requests according to OAuth2/OpenID4VCI specs
- **Repository Interfaces** - Pluggable storage for authorization codes and pre-authorized codes
- **Session Management** - Session tracking for issuance flows

## PKCE

The OAuth provider handles PKCE internally through `PkceService`, configured by
`OAuth2ProviderConfig.pkceServiceConfig`. Both direct authorization and PAR use the same
validation. The default configuration supports S256 and permits requests without PKCE;
set `PkceServiceConfig(requirePkce = { true })` to require it. Supplied PKCE is always enforced.
The suspend callback resolves the requirement when an authorization request or a code issued
without PKCE is checked. Providers shared by multiple issuers can resolve the current issuer's
policy from request context. A policy change never disables verification of a stored challenge.
An omitted challenge method means `plain` under RFC 7636 and is rejected by the default
S256-only configuration.

Continue using `createAuthorizationRequest`, `createAuthorizationResponse`, the PAR
methods, and `createAccessTokenRequest` / `createAccessTokenResponse`. The provider binds
the challenge to the code and verifies the token request before resolving credential
authorization, signing tokens, or writing refresh tokens. PKCE failures consume the code
under the existing one-time redemption contract. Use the provider's normal response/error
writers; issuer endpoint code needs no additional PKCE verification.

Authorization-code repository implementations must persist `AuthorizationCodeRecord.pkceBinding`:
`PkceBinding.NotUsed` explicitly records an authorization without PKCE, while
`PkceBinding.Challenge` records the challenge and method. A missing binding identifies an
older record and is rejected with `invalid_grant`. Release the library and updated store
adapters together; pending authorizations from older releases must restart. No verifier is
stored with the code or copied into the persisted refresh-token request.

Use `Pkce.generateCodeVerifier()` and `Pkce.generateS256CodeChallenge(verifier)` for client
generation. Verifiers contain 43–128 ASCII unreserved characters; generated values use
cryptographically secure random bytes and unpadded base64url. The wallet's existing
`PKCEManager` API delegates to these primitives. Custom challenge methods implement
`PkceCodeChallengeMethod` and are explicitly registered in `PkceServiceConfig.methods`;
metadata must use that configuration's `supportedCodeChallengeMethods`.

RFC 7636 Appendix B example (generate a fresh verifier for every real authorization):

```text
code_verifier:         dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk
code_challenge:        E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM
code_challenge_method: S256
```

Malformed authorization parameters and missing/repeated verifiers return `invalid_request`.
Invalid or mismatched verifiers, verifiers supplied without an original challenge, and
unknown code binding state return `invalid_grant`. Verifier validation uses raw parameter
multiplicity and ASCII ranges; blank or non-ASCII input is never silently normalized.

## Main Purpose

This library serves as the foundation for building OpenID4VCI Issuer implementations. It provides a framework-agnostic OAuth2 provider that handles the authorization and token exchange flows required by the OpenID4VCI specification.

**Use this library when:**
- You're building an OpenID4VCI Issuer service and need OAuth2 provider functionality
- You need to implement authorization code or pre-authorized code grant flows
- You want a multiplatform OAuth2 provider that works on JVM, JavaScript, and iOS
- You need JWT access token generation and validation

**You typically won't use this library directly** if you're building a Wallet - instead, use wallet-specific libraries that consume issuer endpoints.

## Key Concepts

### OpenID4VCI Protocol Overview

OpenID4VCI enables Issuers to issue verifiable credentials to Wallets using OAuth2 flows. The protocol extends OAuth2 with credential-specific scopes and token handling.

**Basic Protocol Flow:**

1. **Issuer** creates a credential offer (with or without pre-authorized code)
2. **Wallet** receives the offer and initiates authorization (if required)
3. **Wallet** exchanges authorization code or pre-authorized code for access token
4. **Wallet** requests credential using access token
5. **Issuer** validates token and issues credential

### Grant Types

The library supports two main grant types for credential issuance:

#### Authorization Code Grant

The standard OAuth2 authorization code flow:
- Wallet redirects user to issuer's authorization endpoint
- User authenticates and authorizes
- Issuer returns authorization code
- Wallet exchanges code for access token
- Wallet uses access token to request credential

**Use when:** User authentication and authorization is required before issuance.

#### Pre-Authorized Code Grant

Simplified flow for pre-authorized issuance:
- Issuer generates pre-authorized code and includes it in credential offer
- Wallet exchanges pre-authorized code directly for access token
- Wallet uses access token to request credential

**Use when:** Issuer has already authorized the issuance (e.g., via out-of-band process).

### OAuth2 Provider Architecture

The library provides a flexible, framework-agnostic OAuth2 provider:

```kotlin
interface OAuth2Provider {
    // Authorization endpoint
    suspend fun createAuthorizationRequest(parameters: Map<String, List<String>>): AuthorizationRequestResult
    suspend fun createAuthorizationResponse(authorizationRequest: AuthorizationRequest, session: Session): AuthorizationResponseResult
    
    // Token endpoint
    suspend fun createAccessTokenRequest(parameters: Map<String, List<String>>, session: Session? = null): AccessTokenRequestResult
    suspend fun createAccessTokenResponse(request: AccessTokenRequest): AccessTokenResponseResult
    
    // Response formatting (framework-agnostic)
    fun writeAuthorizationResponse(...): AuthorizationResponseHttp
    fun writeAccessTokenResponse(...): AccessTokenResponseHttp
}
```

### Configuration

The provider is configured via `OAuth2ProviderConfig`:

- **Request Validators** - Parse and validate authorization/token requests
- **Endpoint Handlers** - Handle grant type-specific logic
- **Repositories** - Store authorization codes and pre-authorized codes
- **Token Issuer** - Issue and sign access tokens

### Migrating client authentication from v1.3.1

Recompile Kotlin consumers of `ClientAuthenticationConfig.toClientAuthenticationServiceConfig`.
Its JVM signature has changed. With client attestation disabled, call
`config.toClientAuthenticationServiceConfig(proofReplayRepository = null)`. With attestation
enabled, pass the issuer's shared `ProofReplayRepository`. Configuration fails if it is missing.

### DPoP replay protection

For a single-process issuer, set `dpopProofVerifier = DefaultDPoPProofVerifier()`
in `OAuth2ProviderConfig`. Reuse the provider across requests so the verifier's
in-memory repository remembers previous proofs. Client attestation is configured
independently.

When multiple replicas serve the same issuer, give each verifier a
`ProofReplayRepository` from `id.walt.openid4vci.repository.replay` backed by shared storage.
Its `recordIfUnused` operation atomically records the key in the supplied namespace
until `retainUntil` and returns `false` if a live entry already exists.

```kotlin
val provider = buildOAuth2Provider(
    config.copy(dpopProofVerifier = DefaultDPoPProofVerifier(proofReplayRepository)),
)
```

### Pushed Authorization Requests

- `pushedAuthorizationConfig = null`: PAR disabled; direct authorization allowed.
- `PushedAuthorizationConfig(repository)`: PAR optional; both flows allowed.
- `PushedAuthorizationConfig(repository, enforcePushedAuthorizationRequests = { true })`:
  PAR required; direct authorization rejected.

The enforcement lambda runs for each authorization request. The argument was previously
a Boolean: change `true` to `{ true }`, or `false` to `{ false }`. Service configuration
files still use Booleans. The default reference lifetime is 90 seconds and the prefix is
`urn:ietf:params:oauth:request_uri:`. Applications configure HTTP routes and discovery metadata.

`createPushedAuthorizationRequest(parameters, headers, parEndpointUri)` authenticates and validates
the request. Custom `OAuth2Provider` implementations must update their override to accept
`parEndpointUri: String?`. Callers can omit the headers and URI for proof-free requests.
When verifying a DPoP proof, use the trusted public PAR endpoint URI as the expected target.
`createPushedAuthorizationResponse(validatedRequest)` stores the request and returns a `request_uri`.
For custom Kotlin integrations, remove the separate `clientAuthentication` parameter from
overrides and call sites for `OAuth2Provider.createPushedAuthorizationResponse` and
`PushedAuthorizationEndpointHandler.handlePushedAuthorizationEndpointRequest`, then rebuild.
PAR still authenticates the client. The validated request carries the result in
`authorizationRequest.authenticatedClient`, which is null when the client was unauthenticated.

If you need to inspect fields on a custom request model, use
`authorizationRequest.originalRequest()`. When forwarding, pass the received
`authorizationRequest` so its validated DPoP binding stays attached.

- A custom provider that wraps another provider calls
  `underlyingProvider.createPushedAuthorizationResponse(authorizationRequest)`.
- A custom handler that wraps another handler calls
  `underlyingHandler.handlePushedAuthorizationEndpointRequest(authorizationRequest)`.
`createAuthorizationRequest()` enforces PAR policy, checks client binding and URI expiry, and revalidates the stored parameters. Extra browser authorization parameters
are ignored.

On redemption, `AuthorizationRequestValidator` receives stored parameters with endpoint-only
client credentials removed. It must reject requests disallowed by current policy. A failure
rejects redemption; success returns the original stored request, preserving its identity
and authentication information. Direct requests also run the validator.

A wallet can reopen a pending request until the advertised URI expires. `PARRepository.get`
reads it on each visit. For external login, save the accepted request and the login deadline
in the issuer session. Configure the PAR store to keep records until URI expiry plus the
maximum login duration. The in-memory store accepts this duration as `loginLifetime`.

After checking the login deadline, pass the saved request to `createAuthorizationResponse()`
on approval. On explicit denial, call `consumePushedAuthorization(request, parRepository)`
with the same store. Return its error if the claim failed, or `access_denied` if it succeeded.
Both decisions atomically consume the record. A storage failure after consumption requires a fresh PAR.

**Storage upgrade:** repositories now store `PARRecord.authorizationRequest` instead of
`requestParameters`. `DefaultPARRecord` and `DefaultAuthorizationRequest` are serializable.
The library provides no storage migration. Custom migrations must preserve the original
client binding, authentication information, and expiry. OSS rejects legacy entries on
read. ES migrations delete legacy PAR and external-login records before normal traffic
resumes; see the Enterprise API README for the upgrade steps. Affected clients must
restart authorization.

### Key Attestation Limits

`KeyAttestationConfig.maxAttestedKeys` defaults to **20 entries per attestation**, including
duplicates, for both nested `proofs.jwt` key attestations and `proofs.attestation`.
Larger arrays are rejected with `invalid_proof` before attested-key import or DID resolution.
Set a positive value to override the limit, or explicitly set `null` to disable it.
Direct `KeyAttestationVerificationOptions` callers use the same default.

This is a library resource-protection default. `batch_size` still limits the number of
proofs per request; it does not limit keys within an attestation. With both limits enabled,
up to `batch_size × maxAttestedKeys` candidate bindings can be processed before deduplication.

### JWT Access Tokens

The library includes JWT-based access token generation:
- Configurable signing keys and algorithms
- Standard JWT claims (iss, sub, aud, exp, etc.)
- Custom claims support for credential scopes

### Session Management

Sessions track the state of issuance flows:
- Authorization state
- Grant type
- Client information
- Scopes and credentials requested

## Assumptions and Dependencies

### Multiplatform Support

Works on JVM (Kotlin/Java), JavaScript, and iOS platforms (iOS requires `enableIosBuild=true` Gradle property).

### Dependencies

- **waltid-crypto** - For cryptographic operations and key management
- **Kotlinx Serialization** - For JSON serialization
- **Ktor Client** - For HTTP requests
- **Kotlinx Coroutines** - For asynchronous operations
- **Kotlinx DateTime** - For timestamp handling

### Protocol Version

This library implements **OpenID for Verifiable Credential Issuance 1.0** (final specification), building on OAuth2 2.0 and OpenID Connect.

## How to Use This Library

### Basic Usage

Build an OAuth2 provider with default handlers. Use `provider.requirePreAuthorizedCodeIssuer()`
for offer creation. An optional `preAuthorizedCodeIssuerFactory` receives the provider's
repository and settings resolver so custom issuance can use the same configuration as redemption.
Set `PreAuthorizedCodeIssueRequest.lifetimeSeconds` to select a code lifetime within the
issuer's configured bounds. At token exchange, applications may provide an immediate session's
`TokenCredentialAuthorization.accessTokenDeadline` or the separate deferred `issuanceDeadline`.
The code deadline controls redemption. Providers that create pre-authorized offers implement
`PreAuthorizedCodeProvider`. When resolving credential authorization for a pre-authorized request,
pass the offer from the same session snapshot as the requested credentials.

Pass the unchanged record instance returned by `get` or `getForRedemption` as the
`expected` argument to `compareAndSetRedemptionState`. The in-memory repository
checks object identity. Persistent repositories compare stored values or a storage version.
Read a fresh record before retrying a failed update.

Custom repositories must implement `compareAndSetRedemptionState` using a storage-side
conditional update. Match the same grant (including the original expiry, or a stronger
storage version) and the previous redemption state. Apply the state change only while
the grant is active and unexpired. Keep the record through its original expiry. The default
`consume` uses the same operation for trusted, already authenticated callers.
Read application-specific fields from `snapshot.originalRecord` and the current
attempt count and status from `snapshot.redemptionState`. Pass the snapshot itself to
`compareAndSetRedemptionState`. Custom adapters that wrap records must expose the original payload.
Implement `getForRedemption` to return unexpired active and locked grants and to exclude
redeemed grants. Returning a persisted lock lets the hosting service reconcile an interrupted
session closure using `PreAuthorizedCodeFailure.Locked` in the token failure’s `grantFailure`.

```kotlin
import id.walt.openid4vci.core.*
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.preauthorized.InMemoryPreAuthorizedCodeRepository
import id.walt.openid4vci.tokens.jwt.access.JwtAccessTokenIssuer

// Create configuration
val config = OAuth2ProviderConfig(
    authorizeRequestValidator = DefaultAuthorizeRequestValidator(),
    accessRequestValidator = DefaultAccessRequestValidator(),
    authorizeEndpointHandlers = AuthorizeEndpointHandlers(),
    tokenEndpointHandlers = TokenEndpointHandlers(),
    authorizationCodeRepository = InMemoryAuthorizationCodeRepository(),
    preAuthorizedCodeRepository = InMemoryPreAuthorizedCodeRepository(),
    accessTokenIssuer = JwtAccessTokenIssuer(signingKey, issuer)
)

// Build provider
val provider = buildOAuth2Provider(config)

// Handle authorization request
val authRequestResult = provider.createAuthorizeRequest(requestParameters)
when (val result = authRequestResult) {
    is AuthorizeRequestResult.Success -> {
        val response = provider.createAuthorizeResponse(result.request, session)
        // Format and return HTTP response
        val httpResponse = provider.writeAuthorizeResponse(result.request, response.response)
    }
    is AuthorizeRequestResult.Error -> {
        // Handle error
    }
}

// Handle token request
val tokenRequestResult = provider.createAccessRequest(requestParameters)
when (val result = tokenRequestResult) {
    is AccessRequestResult.Success -> {
        val response = provider.createAccessResponse(result.request)
        // Format and return HTTP response
        val httpResponse = provider.writeAccessResponse(result.request, response.response)
    }
    is AccessRequestResult.Error -> {
        // Handle error
    }
}
```

### Custom Repositories

Implement `save` and `get` on `AuthorizationCodeRepository`. A new grant is stored under its
hashed ID. With an expected snapshot, `save` atomically replaces that revision and updates its
expiry to `retainUntil`. Keep the complete pending code record, including PKCE and issuance and
expiry times. The shared `consume` operation spends the code once and retains the grant under
its hashed ID for replay detection. Its `codeActive` flag is true only in the stored `PENDING`
state and stays false after consumption, including while issued tokens are usable.
On a matching repeat, the token handler revokes the grant. Refresh and protected requests check
the stored grant state.

Authorization codes default to 300 seconds. To configure a custom lifetime per issuer,
supply the lifetime in seconds when building the provider.

```kotlin
authorizationCodeConfig = AuthorizationCodeConfig { currentIssuer.authorizationCodeLifetimeSeconds }
```

The provider accepts 1 to 600 seconds. HAIP and FAPI 2.0 deployments must use 60 seconds or less.
The provider requires fresh authorization for stored codes missing
`issuedAt`. An outstanding code expires at the earlier of its stored expiry and its
issuance time plus the currently configured lifetime.

### Custom Token Issuer

Implement custom access token issuance:

```kotlin
class CustomAccessTokenIssuer : AccessTokenIssuer {
    override suspend fun issue(claims: Map<String, Any?>): String {
        // Custom token issuance logic
    }
}
```

### Key Source Files

- `core/OAuth2Provider.kt` - Main provider interface
- `core/Builder.kt` - Provider builder and configuration
- `core/Config.kt` - Configuration data classes
- `granttypehandlers/` - Grant type-specific handlers
- `tokens/jwt/access/JwtAccessTokenIssuer.kt` - JWT access token issuance
- `validation/` - Request validation logic
- `repository/` - Storage interfaces and default implementations

## Related Libraries

This library is part of the walt.id OpenID4VCI ecosystem:

### Supporting Libraries

- **[waltid-credentials](../../credentials/waltid-credentials/README.md)** - Credential models and formats
- **[waltid-crypto](../../crypto/waltid-crypto/README.md)** - Cryptographic operations and key management
- **[waltid-did](../../waltid-did/README.md)** - DID resolution and management

### Implementation Services

- **[waltid-issuer-api2](../../../waltid-services/waltid-issuer-api2/README.md)** - Complete Issuer API service using this library

## Documentation

- [OpenID for Verifiable Credential Issuance 1.0 Specification](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html)
- [OAuth 2.0 Authorization Framework](https://datatracker.ietf.org/doc/html/rfc6749)
- [walt.id Documentation](https://docs.walt.id)

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>

## Batch-aware issuance API migration

Callers and custom implementations must migrate to the current API. No compatibility
overload accepting direct credential data/status arguments is provided.
`createCredentialResponse` takes `issuanceInputData: CredentialIssuanceInputProvider`
for both one credential and multiple proof-bound copies. Both the crypto1 key overload
and the `Crypto2CredentialSigningKey` overload remain supported; configured format
handlers are selected automatically.

Move per-copy data/status allocation into the provider:

```kotlin
val inputs = CredentialIssuanceInputProvider { count ->
    List(count) {
        CredentialIssuanceInput(credentialData = savedCredentialData)
    }
}
// Pass inputs as issuanceInputData to the existing key-appropriate
// createCredentialResponse overload, along with its other required arguments.
```

The provider runs after the complete proof collection has passed validation. Return
exactly one input per selected credential binding, in binding order; allocate independent
status entries there when required. Custom format handlers receive the complete
`CredentialIssuanceBatch` and must process all ordered instances. Do not select only
the first proof or allocate statuses before validation. There is no separate
single/batch mode or bridge to the legacy OpenID4VC library.

Each holder key can bind to at most one credential in a response. After proof verification,
the provider compares the RFC 7638 thumbprints of the selected public keys. If two copies
would share a key, it rejects the whole request with `invalid_proof` before accepting a
deferred transaction or calling `CredentialIssuanceInputProvider.prepare`. This check also
applies when an application supplies a custom `CredentialProofVerifier`.
See [OpenID4VCI 1.0 §8.3](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-8.3).

Custom token handlers now accept `TokenResponseOptions`. When a
`credentialAuthorizationResolver` is configured, call it after grant validation and
before signing, add its `tokenClaims()` to the signed access token, and return the
same immutable `credentialAuthorization` in `AccessTokenResponseResult.Success`.
Refresh stores persist the initial `grantedAuthorizationDetails` and retain them
through rotation; a narrower access token does not narrow the original refresh grant.
The session's established selection and each token's authorization are distinct.

### HTTP response cache headers

HTTP response models supply endpoint-appropriate cache headers by default:

```kotlin
val response = NonceResponseHttp(status = 200, payload = noncePayload)
// Forward response.status, response.payload, and response.headers to your HTTP framework.
```

Token, PAR, and credential responses default to `Cache-Control: no-store` and
`Pragma: no-cache`; nonce and attestation challenge responses default to
`Cache-Control: no-store` only. Explicit `headers` arguments replace these defaults.
Provider error writers also preserve authentication and attestation challenge headers.

For failures handled before the provider runs, route integrations can apply
`OpenId4VciResponseHeaders.NO_STORE` from `id.walt.openid4vci.responses`.
The library does not depend on a server framework.


## Deferred attestation lifetime

Deferred collection uses the WIA and KAs accepted for that transaction. Their verified
validity bounds, original clock skew, client identity, and holder-key associations are
retained privately. The shared library checks those lifetimes before signing and before
delivering a saved response, including after a restart. Original PoP, proof age, and
nonce checks are not replayed.

The provider captures WIA evidence from verified access-token authentication and
snapshots it automatically in `acceptCredentialRequest()`, together with the verified
KA evidence. Acceptance checks the captured lifetimes before returning: expired or
missing required evidence returns `credential_request_denied` without creating a
transaction. Issuers do not decode private token claims or infer WIA requirements.
The provider uses its existing client-authentication configuration resolver when a
legacy transaction has no recorded requirement; optional authentication methods do
not make WIA mandatory. Originally anonymous pre-authorized grants retain that
profile through refresh.

If a required attestation has expired, or required evidence is missing, collection
returns `credential_request_denied`. Denial is permanent for that transaction: one
expired KA denies the entire holder-key batch. Other transactions and completed
datasets retain their progress. This transaction denial does not change the offer's
operator approval decision.

Refreshing an access token preserves its original WIA evidence and never replaces a
transaction's accepted evidence. Resubmitting a Credential Request also keeps the
original acceptance. Transactions stored before evidence capture fail closed when
their required profile cannot be enforced. Standalone KAs without `exp` retain the
existing optional-expiration rule; JWT-header KAs still require `exp`. Fresh-WUA
replacement and attestation status-list enforcement are separate work (status: F6).

`createCredentialResponse` validates accepted evidence before allocation and signing.
`createDeferredCredentialResponse` validates the persisted claim for both fresh and
checkpointed credentials, prepares response encryption, and rechecks lifetime before
returning `CredentialResponseResult.Success` or `Failure`. The response writer only
formats that prepared output; it does not resolve transactions or decide denial.

The shared `DeferredIssuanceStore` persists transaction denial. Embedding services
provide a `DeferredCredentialResponseContext` with the accepted claim and store-backed
coordinator, and perform usage accounting and successful-result writes only after
response creation succeeds. Runtime response bodies are excluded from checkpoints.
