<div align="center">
 <h1>Kotlin Multiplatform VC Verification Policies library (v2)</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Composable verification policies for digital credentials</p>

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

Kotlin Multiplatform library that provides reusable verification policies for Digital Credentials (W3C VC, IETF SD-JWT WC, mDL/mdoc ISO 18013-5). It builds on top of the [walt.id generic Digital Credential interface](../waltid-digital-credentials) and powers high-level services such as the [walt.id Verifier APIs](../../services/waltid-verifier-api2).

The main difference between this library and the legacy [`waltid-verification-policies`](../waltid-verification-policies) library is the focus on multiplatform, and the usage of the new `DigitalCredential` interface from `waltid-digital-credentials`. This allows the policies to be more stable and easier to use across different credential formats.

This library focuses on credential-level verification policies, complementing the presentation-level policies in [`waltid-verification-policies2-vp`](../waltid-verification-policies2-vp).

## Table of contents
- [Features](#features)
- [Supported platforms](#supported-platforms)
- [Installation](#installation)
- [Usage](#usage)
- [Policy Configuration Levels](#policy-configuration-levels)
- [Available policies](#available-policies)
- [Development](#development)
- [Contributing](#contributing)
- [License](#license)

## Features
- Composable verification policies with a consistent `Result<JsonElement>` contract.
- Out-of-the-box signature, lifecycle, issuer, schema, regex, webhook, and VICAL validation.
- Ready for server-side and client-side Kotlin/JS consumers with optional iOS targets.

## Supported platforms

This module targets JVM and JavaScript by default. iOS targets can be enabled by setting the Gradle property `enableIosBuild=true` (see the root build).

```
kotlin {
    jvm()
    js(IR) { nodejs() }
    // iosArm64() / iosSimulatorArm64() when enableIosBuild=true
}
```

## Installation

Make sure your project has access to the walt.id Maven repositories:

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.waltid.dev/releases")
    maven("https://maven.waltid.dev/snapshots") // optional for snapshot versions
}
```

Add the dependency to your Gradle module (Kotlin DSL):

```kotlin
dependencies {
    implementation("id.walt.credentials:waltid-verification-policies2:<version>")
}
```

A TypeScript definition file is generated when the JS target is built, and npm artefacts can be published via `./gradlew :waltid-libraries:credentials:waltid-verification-policies2:npmPublish` when the `NPM_TOKEN` is configured.

## Usage

### Verifying a credential programmatically

```kotlin
import id.walt.credentials.CredentialParser
import id.walt.policies2.policies.CredentialSignaturePolicy

suspend fun verifySignature(rawCredential: String) {
    val credential = CredentialParser.parseOnly(rawCredential)
    val policy = CredentialSignaturePolicy()

    val result = policy.verify(credential)
    result.onFailure { error ->
        throw IllegalStateException("Signature validation failed", error)
    }
    println("Verified with issuer key: ${result.getOrThrow()}")
}
```

All policies share the same signature: they accept a `DigitalCredential` and return a `Result<JsonElement>` that contains a policy-specific payload on success or an exception on failure.

### Defining policies via JSON

`PolicyList` makes policies configurable at runtime. In JSON form you can mix simple string identifiers with fully configured policy objects. Only policies without mandatory arguments can be referenced by their id (currently `signature`, `expiration`, and `not-before`).

```json
{
  "vc_policies": [
    "signature",
    "expiration",
    {
      "policy": "allowed-issuer",
      "allowed_issuer": [
        "https://issuer.demo.walt.id"
      ]
    },
    {
      "policy": "regex",
      "path": "$.credentialSubject.email",
      "regex": "^.+@example\\.com$"
    },
    {
      "policy": "vical",
      "vical": "<base64 encoded VICAL file>",
      "enableDocumentTypeValidation": false,
      "enableTrustedChainRoot": false,
      "enableSystemTrustAnchors": false,
      "enableRevocation": false
    }
  ],
  "specific_vc_policies": {
    "identity_credential": [
      {
        "policy": "schema",
        "schema": {
          "type": "object",
          "required": [
            "credentialSubject"
          ]
        }
      }
    ]
  }
}
```

In Kotlin you can deserialize the JSON into `PolicyList` or the higher-level `Verification2Session.DefinedVerificationPolicies` to drive policy execution.

### Policy Configuration Levels

Policies can be configured at multiple levels:
- **VP-level (`vp_policies`)**: Applied to Verifiable Presentations (presentation signature, audience, nonce)
- **Global VC-level (`vc_policies`)**: Applied to all credentials (signature, expiration, issuer checks)
- **Specific VC-level (`specific_vc_policies`)**: Applied to credentials matching specific query IDs (credential-type-specific validation)

### Collecting results

`PolicyResult` and `PolicyResults` capture the outcome of each policy and expose an `overallSuccess` helper that checks all VC policy groups. Persist the results to reconstruct verification decisions or to return structured responses from APIs.

### Validating DCQL claim paths

When working with DCQL presentations, you can re-check that revealed claims satisfy the original query:

## Available policies

### `signature`
Verifies the cryptographic signature of a credential. For DID issuers, JWT and SD-JWT credential signing keys must be authorized by `assertionMethod`, either by reference or as embedded verification methods. Authentication-only keys and DID documents without assertion methods are rejected.

**Use case:** Ensure credential authenticity and integrity.

**Example:**
```json
{
  "policy": "signature"
}
```

---

### `expiration`
Checks if a credential has expired based on its `notAfter` claim.

**Use case:** Ensure credentials are still valid and haven't expired.

**Example:**
```json
{
  "policy": "expiration"
}
```

---

### `not-before`
Validates that a credential is not being used before its `notBefore` or `issuedAt` date.

**Use case:** Prevent premature use of credentials that have future validity dates.

**Example:**
```json
{
  "policy": "not-before"
}
```

---

### `allowed-issuer`
Validates that the parsed credential issuer is in an allowed list, including an issuer present only in the outer JWT `iss`. A missing issuer fails the policy.

**Use case:** Restrict credentials to trusted issuers only.

**Example:**
```json
{
  "policy": "allowed-issuer",
  "allowed_issuer": "did:example:issuer123"
}
```

**Multiple issuers:**
```json
{
  "policy": "allowed-issuer",
  "allowed_issuer": ["did:example:issuer1", "did:example:issuer2"]
}
```

---

### `schema`
Validates credential data against a JSON Schema.

**Use case:** Ensure credential structure and data types match expected schema.

**Example:**
```json
{
  "policy": "schema",
  "schema": {
    "type": "object",
    "properties": {
      "credentialSubject": {
        "type": "object",
        "properties": {
          "name": { "type": "string" }
        }
      }
    }
  },
  "defaultType": null
}
```

---

### `regex`
Validates credential data at a specific path using a regular expression.

**Use case:** Pattern matching for specific credential fields (e.g., email format, ID numbers).

**Example:**
```json
{
  "policy": "regex",
  "path": "$.credentialSubject.email",
  "regex": "^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$",
  "regex_options": ["IGNORE_CASE"],
  "allowNull": false
}
```

---

### `credential-status`
Checks credential status using W3C or IETF status list formats.

**Use case:** Verify credential hasn't been revoked or suspended.

The explicit W3C policies accept `credentialStatus` as an object or a nonempty array of up to
64 entries. Use `w3c` for one purpose or `w3c-list` for one or more Bitstring Status List purposes.
When the claim is present, every requested purpose must appear. A single rule applies to every
entry with that purpose. If you supply several rules for the same purpose, provide one per
matching entry in declaration order. Custom purpose identifiers are case-sensitive. Every match
must pass its configured type and value checks. Bitstring Status List entries can include a
`statusReference` URL or an array of URLs. The verifier does not fetch these informational links.

**Example (W3C StatusList2021):**
```json
{
  "policy": "credential-status",
  "argument": {
    "discriminator": "w3c",
    "value": 0,
    "purpose": "revocation",
    "type": "StatusList2021"
  }
}
```

**Example (IETF):**
```json
{
  "policy": "credential-status",
  "argument": {
    "discriminator": "ietf",
    "value": 0
  }
}
```

The policy rejects a status list unless its signature verifies and its signer is authorized for the
referenced credential. Without a custom status-list signer authorizer, the signer must use the same
DID or `https` issuer, the same embedded certificate key, or a certificate issued by the credential's
CA with `id-kp-oauthStatusSigning`. An IETF Status List Token must also carry the `statuslist+jwt` type, or for a CWT the
`application/statuslist+cwt` type or CoAP content-format 279. It needs a numeric `iat` and a `sub`
equal to the referenced URI, and must not be expired.

**Example (Multiple BitstringStatusList entries):**
```json
{
  "policy": "credential-status",
  "argument": {
    "discriminator": "w3c-list",
    "list": [
      {
        "value": 0,
        "purpose": "revocation",
        "type": "BitstringStatusList"
      },
      {
        "value": 0,
        "purpose": "suspension",
        "type": "BitstringStatusList"
      }
    ]
  }
}
```

---

### `revoked-status-list`
Checks every `revocation` entry for a clear value (`0`). The policy infers Bitstring Status List or
StatusList2021 from each entry in the object or array. It skips an absent `credentialStatus` and
rejects a present claim with no revocation entry. Use `credential-status` to check suspension too.

**Example:**
```json
{
  "policy": "revoked-status-list"
}
```

---

### `vical`
Validates mdoc credentials using VICAL (Verifiable Issuer Certificate Authority List) data.

**Use case:** Verify mdoc authenticity and certificate chain using trusted VICAL data.

**Example:**
```json
{
  "policy": "vical",
  "vical": "base64EncodedVicalData",
  "enableDocumentTypeValidation": false,
  "enableTrustedChainRoot": false,
  "enableSystemTrustAnchors": false,
  "enableRevocation": false
}
```

---

### `etsi-trust-list`
Validates credential issuer certificates against an ETSI Trust List (TSL/LoTE).

**Use case:** Verify that credential issuers are trusted according to EU/ETSI trust frameworks. Particularly useful for PID providers, wallet providers, and attestation providers in eIDAS 2.0 contexts.

**Resolution Modes (in order of precedence):**

1. **Remote Service** (`trustRegistryUrl`): Query a hosted trust-registry service
2. **Inline Trust Lists** (`trustLists`): Load and resolve within the request (JVM only)
3. **Enterprise Service**: When neither is provided and running in enterprise stack, uses the linked TrustRegistryEnterpriseService

**How it works:**
1. Extracts the full certificate chain from the credential's x5c header (COSE for mDoc, JWT header for SD-JWT/W3C VC) and verifies the credential signature with the leaf key first (the mDoc IssuerAuth with its x5chain leaf, the JWS with the resolved issuer key), so an mDoc whose IssuerAuth does not verify fails before any lookup
2. Iterates through the chain (leaf → root) and resolves trust for each certificate
3. If any certificate in the chain is found trusted, the credential passes

**Example 1: Remote Service**
```json
{
  "policy": "etsi-trust-list",
  "trustRegistryUrl": "http://localhost:7005",
  "expectedEntityType": "PID_PROVIDER"
}
```

**Example 2: Inline Trust Lists (OSS - no service needed)**
```json
{
  "policy": "etsi-trust-list",
  "trustLists": [
    "https://www.signatur.rtr.at/vertrauensliste.xml",
    "https://ewc-consortium.github.io/ewc-trust-list/EWC-TL"
  ],
  "expectedEntityType": "WALLET_PROVIDER",
  "validateSignatures": false
}
```

**Example 3: Enterprise (linked service - minimal config)**
```json
{
  "policy": "etsi-trust-list",
  "expectedEntityType": "PID_PROVIDER"
}
```

**Configuration options:**
| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `trustRegistryUrl` | string | null | Base URL of a hosted trust-registry service |
| `trustLists` | string[] | null | List of trust list URLs or raw content to load inline |
| `expectedEntityType` | string | null | Filter: require specific entity type (`PID_PROVIDER`, `WALLET_PROVIDER`, `ATTESTATION_PROVIDER`, etc.) |
| `expectedServiceType` | string | null | Filter: require specific service type |
| `allowStaleSource` | boolean | false | If true, accept credentials from stale (but not expired) trust sources |
| `requireAuthenticated` | boolean | false | Require a valid signature from an independently trusted signer |
| `validateSignatures` | boolean | true | Validate XMLDSig signatures when loading inline trust lists |
| `trustedSourceSignerCertificates` | string[] | `[]` | PEM or Base64-DER certificates authorized to sign a source |

**Supported credential types:**
- mDoc credentials with COSE signatures and x5c chain
- SD-JWT credentials with x5c in JWT header  
- W3C JWT VCs with x5c in JWT header

**Success result:**
```json
{
  "trusted": true,
  "decision": "TRUSTED",
  "matchedEntity": {
    "entityId": "example-iaca",
    "entityType": "PID_PROVIDER",
    "legalName": "Example IACA",
    "country": "DE"
  },
  "matchedService": {
    "serviceId": "mdl-issuing",
    "serviceType": "MDL_ISSUER",
    "status": "GRANTED"
  },
  "sourceFreshness": "FRESH",
  "authenticity": "AUTHENTICATED"
}
```

**Authenticity values:**
- `AUTHENTICATED` — Signature valid and signer independently trusted
- `INTEGRITY_VERIFIED` — Signature valid; signer authorization not established
- `UNVERIFIED` — Unsigned source or verification explicitly disabled
- `FAILED` — Signature validation failed

---

### `webhook`
Calls an external HTTP endpoint to verify the credential.

**Use case:** Delegate verification to external systems or custom validation logic.

**Example:**
```json
{
  "policy": "webhook",
  "url": "https://api.example.com/verify",
  "basicauth_username": "user",
  "basicauth_password": "pass",
  "bearerauth_token": null
}
```

**Bearer token authentication:**
```json
{
  "policy": "webhook",
  "url": "https://api.example.com/verify",
  "bearerauth_token": "your-token-here"
}
```

### VICAL policy tips

`VicalPolicy` validates mdoc credentials against a VICAL trust list:

- Pass the VICAL file as a Base64-encoded string.
- Optional flags allow you to enforce document type matching, trust anchor handling, and revocation logic.
- Only mdoc credentials signed with COSE and carrying an `x5c` chain are supported at the moment.

## Development

- Build the module: `./gradlew :waltid-libraries:credentials:waltid-verification-policies2:build`
- Run the multiplatform tests: `./gradlew :waltid-libraries:credentials:waltid-verification-policies2:check`
- JVM-only tests (including VICAL tests): `./gradlew :waltid-libraries:credentials:waltid-verification-policies2:jvmTest`

The tests rely on example credentials from `waltid-digital-credentials-examples`. Some JVM tests initialise minimal DID services; make sure the required dependencies are available when adding new test cases.

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)


## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>
