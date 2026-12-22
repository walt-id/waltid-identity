<div align="center">
<h1>OpenID4VP Verifier Implementation</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Complete server-side implementation of the Verifier role for OpenID4VP 1.0</p>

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

A complete server-side implementation of the **Verifier** role as defined in **OpenID for Verifiable Presentations (OpenID4VP) 1.0**. This library provides all the necessary tools to request, receive, and validate verifiable presentations from a Holder's Wallet.

Learn more about OpenID4VP [here](https://docs.walt.id/concepts/data-exchange-protocols/openid4vp).

**This library handles:**
- Creating and managing verification sessions
- Generating authorization requests with DCQL queries
- Validating presentations across multiple credential formats (SD-JWT VC, W3C VC, mDL/mDoc ISO/IEC 18013 / 23220 family)
- Checking DCQL fulfillment and credential set requirements
- Session state management and lifecycle

## Main Purpose

This library enables you to build Verifier applications that request and verify digital credentials from Wallets. It's designed to be a flexible backend component that integrates into your Verifier application.

**Use this library when:**
- Building a service that needs to verify user credentials
- Implementing OpenID4VP 1.0 verifier functionality
- Creating verification flows for age verification, identity proofing, or access control
- Building kiosk or web applications that request credentials

## Key Concepts

### Verification Session

A `Verification2Session` represents a single verification flow from creation to completion. It contains:
- Session ID and status
- Authorization request with DCQL query
- Validation results and presented credentials
- Expiration and retention dates

### DCQL Query

The Digital Credentials Query Language (DCQL) query specifies what credentials you need. It defines:
- Credential formats (e.g., `jwt_vc_json`, `dc+sd-jwt`, `mso_mdoc`)
- Required claims with JSON paths
- Claim value filters
- Credential sets (combinations of credentials)

See [waltid-dcql](../../credentials/waltid-dcql/README.md) for complete DCQL documentation.

### Response Modes

The library supports multiple response delivery modes:
- **Same-Device Flow**: User interacts with your application and Wallet on the same device (redirect-based)
- **Cross-Device Flow**: User interacts with your application on one device and Wallet on another (QR code + `direct_post`)

### Presentation Validation

The library validates presentations in multiple formats:
- **SD-JWT VC** (`dc+sd-jwt`) - Including selective disclosure verification
- **W3C VC** (`jwt_vc_json`) - JWT-signed Verifiable Credentials
- **mdoc** (`mso_mdoc`) - ISO/IEC 18013-7 mobile documents with full chain validation

## Assumptions and Dependencies

### Multiplatform Support

Works on JVM (Kotlin/Java), JavaScript, and iOS platforms (iOS requires `enableIosBuild=true` Gradle property).

### Dependencies

- **waltid-openid4vp** - Core OpenID4VP models
- **waltid-dcql** - DCQL query models and fulfillment checking
- **waltid-digital-credentials** - Credential format validators and parsers
- **waltid-verification-policies2** - Verification policies for credential validation

### Storage Requirements

You must provide session storage (database, cache, or in-memory). The library manages session state but doesn't persist it.

## How to Use This Library

### Integration Workflow

Here's a step-by-step guide to integrating the verifier library into your application.

#### Step 1: Create a Verification Session

Create a `Verification2Session` when you need to request credentials. Define your requirements using DCQL.

```kotlin
import id.walt.verifier2.Verifier2Manager
import id.walt.dcql.models.*

// 1. Define your credential requirements using DCQL
val dcqlQuery = DcqlQuery(
    credentials = listOf(
        CredentialQuery(
            id = "eu-pid", // An ID to reference this query
            format = CredentialFormat.DC_SD_JWT,
            claims = listOf(
                ClaimsQuery(path = listOf("given_name")),
                ClaimsQuery(path = listOf("family_name")),
                ClaimsQuery(path = listOf("birthdate"))
            )
        )
    )
)

// 2. Set up the session
val setup = CrossDeviceFlow(core = GeneralFlowConfig(dcqlQuery = dcqlQuery))

// 3. Create the session
val newSession = Verifier2Manager.createVerificationSession(
    setup = setup,
    clientId = "did:key:z6MkrpCPDs58tC97bSotN5wMv2fAFsAm5is8x8Wc7m7yTj1y", // Your Verifier's identifier
    uriPrefix = "https://verifier.example.com/api/v2/verification" // Base URL for your endpoints
)

// 4. Store the session (e.g., in a database or cache)
sessionCache.put(newSession.id, newSession)

// 5. Get URLs for the Wallet
val response = newSession.toSessionCreationResponse()
val authorizationRequestUrl = response.fullAuthorizationRequestUrl // For same-device
val bootstrapUrl = response.bootstrapAuthorizationRequestUrl // For cross-device (render as QR code)
```

#### Step 2: Expose Request Endpoints

Your application must expose HTTP endpoints for the Wallet to interact with.

**Authorization Request Endpoint** (`/api/v2/verification/{sessionId}/request`):
```kotlin
// Example using Ktor
get("/api/v2/verification/{sessionId}/request") {
    val sessionId = call.parameters["sessionId"]!!
    val session = sessionCache.get(sessionId) // Retrieve from your storage
    call.respondText(session.authorizationRequest.toJwt())
}
```

**Response Endpoint** (`/api/v2/verification/{sessionId}/response`):
The wallet posts a presentation or an authorization error here.

#### Step 3: Handle Presentation Submission

When the Wallet POSTs the presentation, the verifier parses the `vp_token`, runs the configured VP policies for each presentation format, checks DCQL fulfillment, and finally applies the configured VC policies. The built-in direct-post flow in this library delegates that work to `Verifier2VPDirectPostHandler` and `PresentationVerificationEngine`.

Verifier2 defaults to `vc_policies: ["signature", "credential-status"]`. Status checking detects IETF Token Status Lists (including mdoc status lists) and supported W3C `credentialStatus` entries, accepting status value `0`. All declared entries must pass; unsupported, malformed, unavailable, or invalidly signed status lists fail verification. Credentials with no status information remain acceptable and report `policy_available: false`. Supplying `vc_policies` replaces these defaults, so keep both policies when customizing them. Explicit status arguments remain supported; omitted `discriminator` selects detection and omitted `value` defaults to `0`.

For `jwt_vc_json`, the default `jwt_vc_json/holder-binding` policy checks every embedded credential against the verified VP signer. An explicit holder confirmation key must match the signing key; otherwise the credential subject must match the signer's DID. Missing or unsupported holder confirmation fails. DCQL `require_cryptographic_holder_binding: true` (the default) enforces this check even when custom VP policies replace the defaults. Intentionally unbound credentials require both an explicit DCQL opt-out and a policy list without holder binding.

For a Ktor integration, see how the [Verifier API response route](../../../waltid-services/waltid-verifier-api2/src/main/kotlin/id/walt/verifier2/OSSVerifier2Service.kt)
loads the session and supplies persistence callbacks to `respondHandleDirectPostResponse`.
This handler processes both presentations and wallet errors.

### Key Components

| Component | Description | Usage |
|-----------|-------------|-------|
| `Verifier2Manager` | Main entry point for creating verification sessions | `Verifier2Manager.createVerificationSession()` |
| `Verification2Session` | State object for a verification flow | Store and retrieve by session ID |
| `Verifier2VPDirectPostHandler` | Parses direct-post responses and drives verifier session processing | `handleDirectPost()` |
| `PresentationVerificationEngine` | Parses presentations, runs VP policies, checks DCQL, and validates credentials | `executeAllVerification()` |
| `DcqlFulfillmentChecker` | Checks if presentations satisfy DCQL requirements | `checkOverallDcqlFulfillment()` |

### Supported Credential Formats

- **SD-JWT VC** (`dc+sd-jwt`) - With selective disclosure verification
- **W3C VC** (`jwt_vc_json`) - JWT-signed Verifiable Credentials
- **mdoc** (`mso_mdoc`) - ISO mobile documents with certificate chain validation

### Error Handling

For `direct_post.jwt`, `handleDirectPost` decrypts the form's `response` value before checking
the returned state. An error such as `access_denied` records a failed attempt with
`SessionFailure.WalletErrorResponse` and emits `wallet_error_response_received`. The verifier
acknowledges the error without running presentation policies. A missing or mismatched requested
state leaves the session available under its existing usage rules.

The verifier also accepts a plain error when the wallet cannot encrypt, as allowed by
[OpenID4VP 1.0 §8.3.1](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-8.3.1).
Presentations still require encryption in this mode. Upgrade receiving services before enabling
encrypted wallet refusals. Older receivers can misclassify these as malformed presentations.

The library provides `Verifier2Response` error types for common failures:
- `MALFORMED_VP_TOKEN` - Invalid `vp_token` format
- `MISSING_STATE_PARAMETER` - Missing `state` in response
- `INVALID_STATE_PARAMETER` - `state` doesn't match session
- `PRESENTATION_VALIDATION_FAILED` - Presentation validation failed
- `REQUIRED_CREDENTIALS_NOT_PROVIDED` - DCQL fulfillment check failed

## mdoc verification configuration

The default `mso_mdoc` presentation policies check issuer authentication, MSO validity,
disclosed-item digests, device authentication, device-key authorization and transaction data.
Supplying `policies.vp_policies` replaces the defaults for every format, including omitted format lists.
Keep all required policies for every format you accept. For mdoc, retain
`mso_mdoc/issuer_auth` and `mso_mdoc/mso` alongside the integrity and device checks.
The generic credential `expiration` and `not-before` policies do not replace MSO validity checks.
Keep the configured IACA/VICAL or trusted-list policy as well: signature verification alone does
not establish issuer trust.

Verification establishes the authenticity of returned values. Applications must also check the
values needed for their decision. For example, a genuine `age_over_18: false` is a valid boolean,
but does not satisfy an over-18 access rule. Configure the `schema` credential policy to enforce
claim types for the document schemas you accept. Append an entry such as this to the existing
`policies.vc_policies` list, retaining its trust and other checks:

```json
{
  "policy": "schema",
  "schema": {
    "type": "object",
    "required": ["org.iso.23220.1"],
    "properties": {
      "org.iso.23220.1": {
        "type": "object",
        "required": ["age_over_18"],
        "properties": {"age_over_18": {"type": "boolean"}}
      }
    }
  }
}
```

For one-attempt transactions, set `core_flow.session_usage` to `single_attempt`. This consumes the
session on the first admitted presentation or wallet error. `single_success` permits failed attempts
until the first success; `reusable` permits further presentations until expiry. Request-URI fetches
are not presentations and may be repeated while the session remains available.

Set `core_flow.encrypted_response` to `true` when application-layer response encryption is required.
Unencrypted `direct_post` is a supported OpenID4VP mode; transport security and intermediary body
logging remain deployment concerns.

An OpenID4VP mdoc presentation must contain one successful major-version-1 DeviceResponse with exactly
one document. Multiple presentations use the DCQL query's `multiple` option. Missing requested
claims and unrequested selectively disclosable mdoc elements are rejected. The same credential may
carry claims requested under another selected query, as allowed by OpenID4VP 1.0 section 6.4.
Each selected query authorizes one satisfied `claim_sets` option. Rejected extra disclosures are
excluded from stored results and notifications. Compatible `1.x` minor versions are accepted.
Device-key authorizations restrict `DeviceSigned` elements, not the issuer's own signed elements.
DCQL mdoc claim matching currently reads issuer-signed elements. General device-signed claim queries
are not supported; requested device-signed transaction-binding fields are checked separately.

External-reader proximity submissions enforce configured DCQL claim constraints, but the kiosk owns
the DeviceRequest; OpenID4VP extra-disclosure restrictions do not apply to that flow. Both flows
reject duplicate CBOR map keys before decoding.

## Related Libraries

- **[waltid-openid4vp](../waltid-openid4vp/README.md)** - Core OpenID4VP models and types
- **[waltid-openid4vp-clientidprefix](../waltid-openid4vp-clientidprefix/README.md)** - Client ID prefix parsing and validation
- **[waltid-openid4vp-verifier-openapi](../waltid-openid4vp-verifier-openapi/README.md)** - OpenAPI schema generation utilities
- **[waltid-dcql](../../credentials/waltid-dcql/README.md)** - Digital Credentials Query Language models and fulfillment checking
- **[waltid-digital-credentials](../../credentials/waltid-digital-credentials/README.md)** - Credential format validators and parsers
- **[waltid-verification-policies2](../../credentials/waltid-verification-policies2/README.md)** - Verification policies for credential validation

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>

### Failed same-device sessions

Failed same-device sessions expose diagnostic summaries through info, session lists, webhooks and SSE: the failure category, failed policy names, and policy pass/fail outcomes. A response code is not required for these summaries. Raw presentation data, credential claims, policy payloads, raw exception messages and wallet-provided descriptions remain hidden. Successful same-device completion still requires the browser's callback response code. Stored operator details and cross-device views are unchanged.

## Registration-certificate pre-check

When `core_flow.verifier_info` includes a `registration_cert`, session creation checks the
DCQL query against its registered credential permissions before signing or storing the request.
Both OSS and Enterprise use this check. No registration certificate means no additional check.

Use this item in `core_flow.verifier_info`:

```json
{"format": "registration_cert", "data": "{registrationJwtBase64url}"}
```

A generic `jwt` item does not enable this permission check. ETSI TS 119 472-2 RO-14 excludes
`credential_ids` from the registration item; scoped certificates below are general OpenID4VP behavior.

The certificate can be a compact `rc-wrp+jwt` or its Base64url encoding. Its structure and
signature must be valid. Every requested credential type and claim alternative must be
registered, including optional alternatives. `credential_ids` scopes each certificate to
existing DCQL query IDs; the certificates together must cover all queries. `requestedElements`
uses the equivalent mdoc query for the same check.

A rejected request returns HTTP 400 with the service's JSON error fields, including
`id: "RegistrationPreflightException"`, `code: "400"`, `message` and `errorId`.
No verification session is stored. For example:

```json
{"id": "RegistrationPreflightException", "code": "400", "message": "Credential query exceeds the registration certificate's permissions", "errorId": "{errorId}"}
```

Enterprise checks the request after service defaults are merged. Reusing an existing open session ID
returns its original session without replacing its query; use a fresh ID for a different request.
The pre-check is an operator configuration check;
the wallet still authenticates the verifier and validates registrar trust, identity,
validity and status before disclosure.
