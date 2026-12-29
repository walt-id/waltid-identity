<div align="center">
 <h1>Issuer API 2</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>OpenID4VCI 1.0 credential issuance service</p>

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

Issuer API 2 is the modern walt.id issuer service for OpenID for Verifiable Credential Issuance (OpenID4VCI) 1.0. It provides profile-based credential offers, OpenID4VCI metadata, authorization and token endpoints, credential issuance, nonce handling, session inspection, and Server-Sent Events for issuance updates.

Use this service for new issuer integrations that need OpenID4VCI 1.0 support. The original `waltid-issuer-api` remains available for draft-based and legacy flows, but is planned for deprecation.

## Production deployment

**Issuer API 2 does not authenticate or authorize management API callers.** The OpenID4VCI token and proof checks, and the external login configured in `authentication-service.conf`, apply to credential exchange. They do not protect `/issuer2/*`.

Apply the [shared deployment controls](../README.md#production-deployment) and complete these issuer-specific steps:

- **Separate management from credential exchange.** Keep `/issuer2/*` on a private ingress behind an authenticated backend or gateway. Authorize offer creation and deferred issuance operations separately from profile reads, session inspection, and event streams. Limit the wallet-facing HTTPS ingress to the metadata and OpenID4VCI routes and methods your flows need, plus unauthenticated `GET` on each configured `/crl/{name}` path when Issuer2 hosts CRLs. Keep the protocol checks on credential exchange intact. Set `baseUrl` in [`issuer-service.conf`](config/issuer-service.conf) to the wallet-reachable HTTPS URL.
- **Control what gets issued.** Replace demo profiles, metadata, and sample claims. Use trusted sources for credential claims and check recipient eligibility before creating offers. Allow only approved profiles and runtime overrides, especially for claims and signing keys. For authorization code flows, replace the test identity provider and [require PKCE](#issuer2-pkce-requirement). For pre-authorized flows, deliver short-lived offers securely and send any transaction code through a separate channel.
- **Replace and protect keys.** Provision your own credential signing keys and any keys or certificates used for token signing, credential encryption, and signed metadata. Store secrets outside source control, limit access, and plan rotation. Use a managed key backend where supported and required by your deployment.
- **Plan for session continuity.** Sessions and grant state are in memory by default. For flows that must survive a restart or span replicas, enable Redis as described in [Persistence](#persistence) and protect access to it. Use the same securely provisioned token signing key and compatible configuration across replicas. Test in-flight issuance and SSE or webhook delivery across your actual routing and restart behavior.
- **Own credential status and session data.** If your credentials use status lists, allocate entries, publish the lists, and operate revocation. Restrict webhook destinations to approved receivers and keep the [outbound fetch guard](config/network-fetch-guard.conf) restrictive. Limit retention of issuance data and keep offers, transaction codes, and claims out of routine logs.

Before launch, verify that unauthenticated callers cannot create offers or read sessions, and that an authorized backend can issue a credential to a wallet through the public routes.

## Features

- **OpenID4VCI 1.0** — Credential offer, authorization, token, nonce, credential, and notification endpoints
- **Credential profiles** — Configurable issuance profiles in `issuer2-profiles.conf`
- **Metadata endpoints** — Credential issuer, authorization server, JWT VC issuer, JWKS, and VCT metadata
- **Grant types** — Pre-authorized code and authorization code flows
- **Session tracking** — Inspect issuance sessions and stream updates via SSE
- **Pluggable persistence** — In-memory by default, Redis-backed repositories when enabled
- **KMS support** — Uses the shared crypto stack, including software keys and cloud-backed integrations

## Running

From the `waltid-identity` root:

```bash
./gradlew :waltid-services:waltid-issuer-api2:run
```

By default the service listens on `0.0.0.0:7005`.

For proximity testing with the bundled `isoMdl` profile, add the following certificate to the reader's issuer trust store.
[Demo mDL IACA certificate (PEM)](config/trust/oss-issuer2-test-iaca.pem)

## Configuration

Configuration files live in `config/`:

| File | Purpose |
|------|---------|
| `_features.conf` | Enables optional service features |
| `dev-mode.conf` | Development-mode settings, including DID Web HTTP resolver support |
| `web.conf` | Host and port configuration |
| `issuer-service.conf` | Base URL, issuer token signing key and optional CRL distribution |
| `credential-issuer-metadata.conf` | OpenID4VCI issuer and authorization server metadata |
| `issuer2-profiles.conf` | Credential profiles exposed by the management API |
| `persistence.conf` | In-memory or Redis-backed repository configuration |
| `authentication-service.conf` | External OAuth login for credential subjects in authorization code flows |

The bundled `isoMdl` profile supplies `age_in_years = 38` for UTC validity start dates from
August 25, 2026 through August 24, 2027. Update the sample age in the profile or offer
when issuing outside that range. When the profile and offer omit `msoData.validFrom`,
validity starts at the MSO signing timestamp.

An omitted `msoData.validUntil` uses the earlier of the document signer certificate's
`notAfter` and the normal one-year expiry, calculated from the 12-hour UTC signing window.
The `x5chain` leaf embedded in the issued credential supplies that limit. An explicit
profile or offer expiry can equal the limit. For literal dates and built-in timestamp
functions, `POST /issuer2/credential-offers` returns HTTP 400 if the expiry would
already exceed the limit at the earliest possible signing time. It also rejects an
offer if the earliest possible `validFrom` is at or after the latest permitted expiry,
or if a literal expiry has already passed. A fixed start must be on or after the earliest recorded
signing time. A built-in expiry template must resolve to an instant after the clock time
used to evaluate it. For example, `<timestamp-in:0s>` and `<timestamp-before:1d>` both
return HTTP 400 before a session is saved.
An mdoc offer needs a nonempty, parseable
signer certificate chain after applying the profile and any overrides. A future
signer must become active before the offer expires.
For example, setting `validFrom` to `notAfter` leaves no valid window even when
`validUntil` is omitted. At redemption, the credential and signer must both have
time remaining at the actual issuance instant, even when the MSO records a rounded
signing time. An exhausted window or an expiry beyond the signer limit yields HTTP
400 with `credential_request_denied` from `POST /openid4vci/credential`. The same
response applies before signer activation or when a fixed `validFrom` has fallen
behind the recorded signing time by redemption.
When the configured policy requires `expectedUpdate` inside the window, the shortened
end applies to that check too.

Set `KEYCLOAK_CLIENT_SECRET` to the Keycloak client secret when using
external OAuth authentication. The service and Docker Compose configuration files
read `clientSecret` from this environment variable. Without it, the secret is
empty and Keycloak authentication cannot complete. The issuer2 Kubernetes
deployments read this variable from the `client-secret` key of the
`issuer2-keycloak` Secret in their namespace.

The default `issuer-service.conf` uses `http://localhost:7005` as `baseUrl`. Update this value when deploying behind a public host or reverse proxy so generated metadata and credential offers contain externally reachable URLs.

Issuer metadata always advertises `notification_endpoint`, and successful credential responses that contain credentials include `notification_id`. `POST /openid4vci/notification` accepts `credential_accepted`, `credential_failure`, and `credential_deleted` with the same access token. The session stores a notification ID and the latest wallet event for each issued credential.

`ciTokenStoredKey` optionally carries an encoded crypto2 `StoredKey` sidecar for `ciTokenKey` and takes precedence at startup. The service validates that both values identify the same signing and verification key. If the sidecar is absent, a legacy JWK is migrated only in memory; the configuration file is never rewritten. A malformed or mismatched sidecar fails startup without falling back to `ciTokenKey`.

A `tse` `ciTokenKey` that pins `keyVersion` needs no sidecar. At startup the service builds a Vault Transit record from it: the same Vault address, mount, key name and pinned version, and that version's public key, read from Vault. The record holds no private key and no Vault token. Tokens and signed metadata are signed by Vault Transit, with the `tse` key's Vault token (AppRole and userpass are refused at startup); the service verifies tokens, `c_nonce` values and attestation challenges in process against the record's public key, so the token key needs only `read` and `sign` in Vault, not `verify`. `/openid4vci/jwks` publishes the key under its legacy `kid`. An unpinned `tse` key, including one with an explicit `"keyVersion": null`, keeps the legacy path, with no crypto2 key.

### Signed issuer metadata

`signedMetadata.signingMethod` follows the same strategy pattern as the attestation
`verificationMethod` settings, with signing-specific key requirements. The strategy models
and signing implementation are shared with enterprise issuer2 in
`id.walt.openid4vci.metadata.issuer.signing`:

| `type` | Signing material | Protected JWT header |
|--------|------------------|----------------------|
| `static-jwk` | Inline private JWK JSON object | Public `jwk` |
| `x509-chain` | Inline PKCS#8 private-key PEM and matching leaf-first PEM certificate list | `x5c` |
| `key-reference` | Signing-capable crypto2 key returned by a deployment resolver, with optional `x5cReferences` resolved by a certificate resolver | Public `jwk`, or `x5c` when a certificate chain is resolved |

When `signedMetadata` is omitted, signed Credential Issuer metadata uses the token-signing
key. Authorization Server metadata is returned without `signed_metadata`. Only the three
strategies above are accepted; there are no file-path fields or separate algorithm settings.

For a static key, supply one raw **private JWK JSON object**, including its public members
(placeholder values below):

```hocon
signedMetadata {
  signingMethod {
    type = "static-jwk"
    jwk {
      kty = "EC"
      crv = "P-256"
      x = "<base64url public x>"
      y = "<base64url public y>"
      d = "<base64url private scalar>"
      kid = "metadata-signing-key"
    }
  }
}
```

The `jwk` value is one JSON object, not a JSON string, a JWKS, or a serialized walt.id key wrapper.
The JWK's `kid` is retained if present; otherwise the RFC 7638 SHA-256 thumbprint is used.
Only public key material is emitted in the JWT header.

For certificate signing, supply PEM contents directly:

```hocon
signedMetadata {
  signingMethod {
    type = "x509-chain"
    privateKeyPem = """
-----BEGIN PRIVATE KEY-----
<PKCS#8 Base64 contents>
-----END PRIVATE KEY-----
"""
    certificateChainPem = ["""
-----BEGIN CERTIFICATE-----
<leaf certificate Base64 contents>
-----END CERTIFICATE-----
"""]
  }
}
```

Add any needed intermediate certificates as subsequent list entries, one PEM certificate per
entry, after the leaf; normally omit the trust anchor.
A leaf-only chain is allowed when the wallet can establish trust from it. These are the
signer's certificates, not the trusted-root list used by verification methods.

Private PEM must be unencrypted PKCS#8 (`BEGIN PRIVATE KEY`), with standard Base64 wrapping. Encrypted PEM,
SEC1 `EC PRIVATE KEY`, and PKCS#12 are not accepted. In JSON config, use `\n` for PEM newlines.

To reference a managed or deployment-owned signing key:

```hocon
signedMetadata {
  signingMethod {
    type = "key-reference"
    reference = "metadata-signing-key"
  }
}
```

The embedding application supplies `MetadataSigningKeyReferenceResolver` through
`Issuer2Module(..., metadataSigningKeyResolver = resolver)` or
`Issuer2Module.load(metadataSigningKeyResolver = resolver)`. The resolver returns a
`ResolvedMetadataSigningKey(key, certificateChainPem = optionalPemList)`, or null when
unavailable. The `key` must be a signing-capable crypto2 `Key`. The resolver can use a key
registry or an already-configured KMS provider; references are not interpreted as URLs or filesystem paths.
The stock standalone startup does not register a resolver automatically. Selecting
`key-reference` without one fails initialization, as does an unresolved or unusable key.

To use certificate references with a referenced private key, add `x5cReferences` to the same method:

```hocon
signedMetadata {
  signingMethod {
    type = "key-reference"
    reference = "metadata-signing-key"
    x5cReferences = ["metadata-signing-certificate"]
  }
}
```

When `x5cReferences` is configured, the embedding application also supplies a
`MetadataSigningCertificateReferenceResolver` through the `metadataSigningCertificateResolver`
argument of `Issuer2Module(...)` or `Issuer2Module.load(...)`. It returns one PEM certificate
per reference. List the leaf first, followed by references to any needed intermediates.
The resolvers define what the references mean; standalone OSS does not automatically resolve
Enterprise KMS or X.509 Store IDs.

The private key stays with the key resolver's signing provider. Certificates resolved from
`x5cReferences` take precedence over certificates returned by the key resolver. Missing
resolvers, unresolved references, empty lists, and invalid signing material fail initialization
without falling back. If `x5cReferences` is omitted or null, certificates supplied by the key
resolver are used when present; otherwise metadata retains the public-JWK header.

Resolution happens once at initialization. No private-key export is required. Without a
certificate chain the key must export public JWK material, and its thumbprint becomes the
published `kid`. With a chain, the leaf provides the public verification key, so even public
export from the signer is optional. The selected chain must match the resolved signer; an
empty list is rejected.

Algorithm selection uses the key's declared algorithm, otherwise crypto2's default for its
key type. For example, P-256 selects ES256, P-384 selects ES384, and Ed25519 selects the fully
specified Ed25519 algorithm. RSA defaults depend on key size; a private JWK may declare
`alg = "PS256"` when appropriate. Symmetric keys, unsigned algorithms, incompatible declared
algorithms, and keys lacking signing capability fail startup. A certificate's CA signature
algorithm does not select the JWT algorithm. The available key types and algorithms are
those supported by the crypto2 provider.

Startup validates signing capability with a signing/verification check. Certificate modes
also validate certificate dates, chain order and signatures, and CA constraints. If the leaf
has a Key Usage extension, it must include `digitalSignature` or `contentCommitment` (also
called `nonRepudiation`). ETSI Type A certificates use `contentCommitment` alone. A leaf
without a Key Usage extension is accepted if the other checks pass. Wallets establish trust
in the signer and apply their ecosystem's certificate policies.
The `x5c` header is a leaf-first array of standard Base64 DER certificates, without `jwk`;
its `kid` is the unpadded Base64url SHA-256 digest of the leaf public key's SPKI DER.
Certificate validity is rechecked before each metadata signature. Invalid dedicated settings
never fall back to the token key.

Inline private values make the configuration itself secret. Keep secrets out of source
control and container images; mount the configuration containing these values read-only
with restrictive permissions
(for example, `0600` files within a `0700` directory readable by the service user).
Config string representations redact signing material and validation errors omit private
values. **Restart issuer2** after replacing configuration, referenced keys, or certificates.

Dedicated metadata signers do not change token signing, credential signing, encryption,
proof requirements, or the token JWKS. The complete Credential Issuer metadata payload is preserved, with
`iss` and `sub` equal to `credential_issuer` (including `/openid4vci`) and a runtime `iat`.
`Accept: application/json` returns ordinary metadata; `Accept: application/jwt` returns the
compact JWT directly with `Content-Type: application/jwt` and `Vary: Accept`. The existing
`application/openidvci-issuer-metadata+jwt` media type remains supported.

When `signedMetadata` is configured, Authorization Server discovery returns JSON containing
a `signed_metadata` JWT, as defined by [RFC 8414 §2.1](https://www.rfc-editor.org/rfc/rfc8414.html#section-2.1).
The JWT contains all Authorization Server metadata members except `signed_metadata`, plus
`iss` equal to `issuer` and a runtime `iat`. It uses the same configured signing key and
public `jwk` or `x5c` material as Credential Issuer metadata, with `typ: JWT`.

Authorization Server metadata is signed on each discovery request when signing is configured.
Signing failures, including certificate expiry or an unavailable remote signer, return
HTTP 500 without an unsigned fallback. Wallets requiring that discovery response cannot
continue. Replace certificates before `notAfter` and restart OSS Issuer2 to load the replacement.

Wallet trust is independent of these local signing checks. No EUDI CA or trust list is
installed here. A wallet requiring trusted `x5c` certificates will not accept JWK-only mode.
After deployment is separately activated, verify the served signature and fingerprint, then
test the exact wallet version and trust policy.

### Batch issuance

The shipped `issuer-service.conf` enables batch credential issuance and advertises a
maximum of 10 proofs per Credential Request:

```hocon
batchCredentialIssuance {
  batchSize = 10
}
```

Change `batchSize` to adjust the limit, or remove the `batchCredentialIssuance` block
to disable multiple-proof requests. Single-credential issuance remains available.

Each Credential Request selects one configuration and dataset. The issuer signs a copy for each
verified holder binding. One key attestation can cover several holder keys. A wallet redeems a
multi-selection offer through separate Credential Requests.

For both offered and offerless issuance, the wallet must supply a distinct holder key for
each copy in a batch. If two copies would bind to the same public key, issuer2 returns
HTTP 400 `invalid_proof` before reserving status entries, signing, or accepting a deferred
transaction. The wallet can retry with distinct keys. An offer pinned to a single
`expectedCredentialProofKeyJwk` can issue one copy per request. Configure per-copy status
entries as well to avoid correlating copies by their status.
See [OpenID4VCI batch issuance](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0-final.html#section-3.3.2)
and [SD-JWT unlinkability considerations](https://www.rfc-editor.org/rfc/rfc9901.html#section-10.1).

Supply status through a profile's `credentialStatus` or the existing
`runtimeOverrides.credentialStatus` field, either on a single-profile offer or inside each
`credentials[]` item. A runtime value takes precedence over the profile's configured status.
The caller allocates the entries, publishes the lists, and manages status updates.

The shape of `credentialStatus` determines how issuer2 uses the supplied values:

| Shape | Meaning |
|---|---|
| A JSON object | Fixed status, embedded unchanged in every copy |
| A flat array of SD-JWT VC/mdoc status objects | Preallocated entries, consumed once per issued copy |
| A flat array of W3C status objects | Fixed status group, embedded unchanged in every copy |
| An array of arrays of W3C status objects | Preallocated groups, consumed once per issued copy |

All credentials referencing the same status entry share its status: revoking it revokes
every such credential, including copies issued by later requests. The shared reference
also makes those copies linkable. Different offered items can supply different entries,
so revoking one item's entry does not revoke items using another entry.

### Preallocated status groups

For SD-JWT VC and mdoc, supply a flat array of complete IETF Token Status List values,
one entry per copy:

```json
{
  "credentialStatus": [
    {"status_list": {"uri": "https://status.example.com/list/1", "idx": 583}},
    {"status_list": {"uri": "https://status.example.com/list/1", "idx": 9204}}
  ]
}
```

For W3C JWT VC, use nested arrays. Each inner array contains the complete status group
for one copy. It may contain both revocation and suspension entries. Issuer2 embeds the selected inner array as
that credential's standard `credentialStatus` value. SD-JWT VC and mdoc embed the selected
object as their status value. The outer per-copy array is issuer configuration and is never
embedded in an issued credential.

Configure groups on the profile for both offered and offerless issuance. Existing
runtime overrides accept the same format-specific shapes for a particular offer. Offers and
profile-derived authorization sessions snapshot the selected configuration; later
configuration changes apply to newly created sessions.

**Enable the existing Redis persistence backend before using preallocated groups.**
Normal service startup and offer validation reject preallocated configurations when
the configured backend is not Redis. No status-allocation HTTP service or
new management endpoint is required.

After proof validation, issuer2 atomically reserves one unused group for each selected
holder key. If too few groups remain, a Credential Request fails before signing with
`invalid_credential_request` and consumes no entries. Later successful
requests and other sessions, including those using different profiles, consume additional
unused groups from the same Redis consumption ledger.
If a deferred poll fails for lack of groups, issuer2 returns `credential_request_denied`
and invalidates that transaction ID.
The wallet can submit a new Credential Request for the same item with fewer proofs.
Invalid proofs consume no groups.

Consumption is internal allocation bookkeeping: issuer2 does not modify the profile
configuration or the published status list, and marking an entry used does not revoke it.

Issuer2 identifies a used entry by its normalized HTTP(S) list URI and index across
per-copy inventories sharing the same Redis store. For example, `https://status.example.com:443/list`
and `https://status.example.com/list` identify the same list. Invalid list URLs and
duplicate references within an inventory are rejected at profile load or offer creation.
List URLs must omit user information and fragments.
For per-copy mdoc status, issuer2 also writes the normalized URI into the signed credential.
Publish the Status List Token with that exact URI as its subject. For example, use
`https://status.example.com/list` as the subject when the configured URL explicitly includes port 443.
Each ownership record retains the profile ID and issuance
operation. An entry consumed through one profile is unavailable through another profile;
the same operation can recover its reservation, but another operation cannot claim it.
Changing profile IDs, reordering, removing, reintroducing, or appending configured entries
does not reset consumption. To replenish, add freshly allocated groups to the profile
configuration and restart the service. Retain the Redis data and configure Redis durability
for the deployment. Fixed shared-status configurations retain their existing behavior.

Redis stores ownership and pending operations as individual hash fields, rather than
rewriting a profile's complete history for every reservation. A whole batch and its retry
record commit in one atomic write. The ledger and expiry keys share a Redis Cluster slot,
so one batch can contain entries from different status-list URIs.

Pending retries reuse their reserved groups and prepared credential responses. Abandoned
reservations are never automatically recycled. Unused groups and private processing
checkpoints are omitted from session responses and notifications.

Immediate issuance checkpoints temporarily contain complete signed credentials before wallet
response encryption. Treat the session store and its backups as credential data. Restrict access
to issuer2 and authorized operators, encrypt Redis storage and backups, and use an encrypted
network or TLS tunnel for remote Redis traffic. The standard Redis connector uses a plain
connection. Verify that backups and restores respect the retention policy for credential data.
Immediate checkpoints are cleared on successful finalization or expire with the issuance session.
The separate records of spent status entries must survive session expiry.

Per-copy arrays and groups must be nonempty and contain only supported status objects.
SD-JWT VC and mdoc entries contain one IETF status object; W3C supports
`BitstringStatusListEntry` and `StatusList2021Entry` groups. Duplicate references, malformed indexes, mixed array
nesting, and mappings that could overwrite managed status fields are rejected. Callers
must avoid reusing allocations across independent Redis stores or outside this issuer's
per-copy consumption path; those allocations require coordination by the caller.

### Fixed status compatibility

For example, this offer uses the same SD-JWT profile twice with two different status entries:

```json
{
  "authMethod": "PRE_AUTHORIZED",
  "credentials": [
    {
      "profileId": "identityCredentialSdJwt",
      "runtimeOverrides": {
        "credentialStatus": {
          "status_list": { "idx": 94567, "uri": "https://status.example.com/list/1" }
        }
      }
    },
    {
      "profileId": "identityCredentialSdJwt",
      "runtimeOverrides": {
        "credentialStatus": {
          "status_list": { "idx": 12345, "uri": "https://status.example.com/list/1" }
        }
      }
    }
  ]
}
```

The status-list URL and indexes above are illustrative; replace them with entries managed
by your application. Request `authorization_details` to obtain each item's
`credential_identifier`, then redeem the items separately. With one proof per request,
the first item's credential references index 94567 and the second item's credential references index 12345.

## API Endpoints

### Management API

Profile and session reads and generated OpenAPI profile examples report signing keys as
`{"type":"redacted"}`.

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/issuer2/profiles` | List configured credential profiles |
| `GET` | `/issuer2/profiles/{profileId}` | Get a credential profile |
| `POST` | `/issuer2/credential-offers` | Create a credential offer |
| `GET` | `/issuer2/sessions` | List issuance sessions |
| `GET` | `/issuer2/sessions/{sessionId}` | Get an issuance session |
| `GET` | `/issuer2/sessions/{sessionId}/events` | Stream issuance session updates via SSE |

Both session GET responses can include `authorizationRequest.dpopBinding`. Update strict JSON
readers before upgrading. An unbound request carries `{"type":"unbound"}`; a bound request
also carries the public key thumbprint (`{"type":"bound","jwkThumbprint":"…"}`). Older
sessions can omit the field.

### OpenID4VCI API

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/.well-known/openid-credential-issuer/openid4vci` | Credential issuer metadata |
| `GET` | `/.well-known/oauth-authorization-server/openid4vci` | Authorization server metadata |
| `GET` | `/.well-known/jwt-vc-issuer/openid4vci` | JWT VC issuer metadata |
| `GET` | `/.well-known/vct/{type}` | SD-JWT VC type metadata |
| `GET` | `/openid4vci/jwks` | Issuer signing keys |
| `GET` | `/openid4vci/credential-offer?id={sessionId}` | Credential offer by reference |
| `GET` | `/openid4vci/authorize` | Authorization endpoint |
| `POST` | `/openid4vci/token` | Token endpoint |
| `POST` | `/openid4vci/nonce` | Nonce endpoint |
| `POST` | `/openid4vci/credential` | Credential endpoint |
| `POST` | `/openid4vci/notification` | Wallet notification endpoint |

## Issuance Lifecycle Events

Issuer sessions publish the same `KtorSessionUpdate` envelope to SSE and to an optional webhook configured on the credential offer. The `event` field progresses through the supported OpenID4VCI flow:

| Stage | Events |
|------|--------|
| Offer | `credential_offer_created`, `credential_offer_retrieved` |
| Pushed authorization | `pushed_authorization_request_succeeded`, `pushed_authorization_request_failed` |
| Authorization | `authorization_request_succeeded`, `authorization_request_failed` |
| Unclassified token request | `token_request_failed` |
| Authorization-code token request | `token_request_authorization_code_succeeded`, `token_request_authorization_code_failed` |
| Pre-authorized-code token request | `token_request_pre_authorized_code_succeeded`, `token_request_pre_authorized_code_failed` |
| Refresh-token request | `token_request_refresh_token_succeeded`, `token_request_refresh_token_failed` |
| Nonce request | `nonce_request_succeeded`, `nonce_request_failed` |
| Unresolved credential request | `credential_request_failed` |
| SD-JWT VC credential request | `credential_request_sd_jwt_vc_succeeded`, `credential_request_sd_jwt_vc_failed` |
| W3C VC credential request | `credential_request_w3c_vc_succeeded`, `credential_request_w3c_vc_failed` |
| mdoc credential request | `credential_request_mso_mdoc_succeeded`, `credential_request_mso_mdoc_failed` |
| Session lifecycle | `issuance_status_changed` |
| Wallet result | `wallet_credential_accepted`, `wallet_credential_failure`, `wallet_credential_deleted` |

A wallet notification is published on the offer webhook and the issuer SSE stream only when the stored event or description changes. It does not change the issuance status. `credential_request_*_succeeded` still means the issuer issued the credential.

Kotlin enum constants are `SCREAMING_SNAKE_CASE`; webhook and SSE payloads use the lowercase `value` strings above.

### Emission rule

Offer events report management and retrieval facts. Protocol endpoint events report one final outcome. A successful request is emitted only after its protocol response has been constructed.

An event contains the issuance session only after the request has been correlated using trusted protocol state. An unknown code, malformed request, or failure before grant resolution is published only on the issuer-level stream with its request ID and an empty session. The request ID is the Ktor call ID shared by the response `X-Request-ID` header and logging MDC; issuer2 accepts a valid incoming value or generates one when absent. The service does not decode an unverified token merely to obtain a session ID. Publishing an event preserves the protocol response. Issuer2 logs an error if it cannot enqueue the webhook. Once the write succeeds, the outbox retries delivery according to the configured policy.

Nonce request events are always issuer-level. The OpenID4VCI Nonce Endpoint is not protected by an access token and its request contains no issuance-session identifier.

The token event identifies the grant that was processed. Once a trusted issuance session and its credential configuration have been resolved, credential failures use the corresponding `credential_request_<format>_failed` event. Failures before that point use `credential_request_failed` because issuer2 cannot safely assign a format. A request produces at most one endpoint outcome event.

### Failure detail

Failure events carry the protocol error directly on the event envelope:

```json
{ "event": "token_request_pre_authorized_code_failed",
  "error": "invalid_grant",
  "error_description": "tx_code is invalid",
  "session": { "sessionId": "..." } }
```

`error` and `error_description` are the OAuth or OpenID4VCI error returned to the wallet. The event catalogue does not define a second error taxonomy such as `tx_code_validation_failed`; consumers use the specification error and description for diagnosis. For terminal credential failures and permanent pre-authorized grant lockout, the object is stored on the session and can be read from `GET /issuer2/sessions/{sessionId}`. Retryable credential proof and nonce failures publish it only on the event because the session remains usable.

### Ordering and delivery

Events raised while handling a single request are published to SSE and enqueued for webhook delivery in order. Concurrent requests on the same session may interleave. Webhook attempts can arrive out of order. Use the `Webhook-Sequence` header to recover enqueue order within a service process. `credential_offer_created` is effectively webhook-only: it is published before the session id is returned to the caller, so no SSE subscriber can exist yet.

On successful credential issuance the session is persisted as `SUCCESSFUL` before the credential success event and `issuance_status_changed` are published. A terminal credential failure is persisted as `UNSUCCESSFUL` before the credential failure event and `issuance_status_changed` are published. The status event carries `status`, `statusReason`, and `isClosed`.

A wrong `tx_code` leaves the session active while attempts remain. At the limit, issuer2 closes the session as `UNSUCCESSFUL` and stops serving the offer by reference. The token failure event precedes `issuance_status_changed` for that request. The holder needs a new offer.

Published session payloads redact issuer signing key material (`issuerKey.type = "redacted"`). Credential data may still be present; use trusted webhook receivers and avoid exposing event payloads in public logs or screenshots.

### Breaking event-name migration

This catalogue replaces the legacy mixed names. `credential_offer_resolved` becomes `credential_offer_retrieved`; token success/failure names now include the grant; credential `*_issued`, generic failure, DPoP, and proof events become the format-specific credential request outcome; `issuance_status` becomes `issuance_status_changed`. The former `*_received` and `tx_code_validation_failed` events are removed.

## Creating a Credential Offer

The original request remains supported on `POST /issuer2/credential-offers`:

```json
{
  "profileId": "openBadgeCredential",
  "authMethod": "PRE_AUTHORIZED",
  "runtimeOverrides": {
    "credentialData": {"credentialSubject": {"name": "Alice"}}
  }
}
```

To authenticate issuance webhooks, add `signing_secret` to the offer's notification override:

```json
{
  "profileId": "openBadgeCredential",
  "authMethod": "PRE_AUTHORIZED",
  "runtimeOverrides": {
    "notifications": {
      "webhook": {
        "url": "https://receiver.example/issuer2",
        "signing_secret": "replace-with-a-random-32-byte-secret"
      }
    }
  }
}
```

Issuer2 signs each outbound attempt using the [webhook receiver contract](../../waltid-libraries/web/waltid-ktor-notifications/README.md#signed-callbacks).
The secret is retained internally for retries and omitted from public session and callback payloads.

Its flat receipt includes `profileId`, `offerId`, `credentialOffer`, `authMethod`,
`issuerStateMode`, `valueMode`, `expiresAt`, and `txCodeValue`, subject to the existing
optional-field serialization settings.

For several selections, or multiple datasets under one profile, use the array contract:

```json
{
  "credentials": [
    {"profileId": "identityCredentialSdJwt", "runtimeOverrides": {"credentialData": {"given_name": "Alice"}}},
    {"profileId": "identityCredentialSdJwt", "runtimeOverrides": {"credentialData": {"given_name": "Bob"}}}
  ],
  "authMethod": "PRE_AUTHORIZED"
}
```

The array must contain at least one entry. There is no discriminator. Mixing `profileId`
and `credentials`, or putting `runtimeOverrides` at the top level of an array request,
is rejected even when the conflicting field is null. Each entry is resolved to a saved
profile snapshot. The array receipt contains only the common flat receipt fields; it
has no `profileId`, selection array, or configuration inventory, even for one entry.
The wallet resolves the returned offer to obtain its OpenID4VCI configuration IDs.

`AUTHORIZED` immediate offers default to `issuerStateMode = OMIT`, matching Enterprise. Missing
or null `issuerStateMode` omits `issuer_state` for both single and multi-credential immediate
requests, by reference or by value. Runtime overrides require an explicit
`"issuerStateMode": "INCLUDE"`; missing, null, or `OMIT` with overrides returns Bad Request.
Without `issuer_state`, authorization creates a profile-derived session rather than
recovering the original offer session. Pre-authorized offers are unchanged.

**Migration:** Send `"issuerStateMode": "INCLUDE"` to preserve the previous OSS behavior,
including recovery of the original offer session and support for runtime overrides.
Defaults for reference/value mode, expiry, and transaction codes are shared by both request forms.

Issuer2 uses the OpenID4VCI library defaults of 300 seconds for both the default and maximum
pre-authorized code lifetime and five incorrect transaction code attempts per grant. These values
are issuer settings. Override them in `issuer-service.conf`:

```hocon
preAuthorizedCode {
  defaultLifetimeSeconds = 120
  maxLifetimeSeconds = 300
  maxFailedTxCodeAttempts = 3
}
```

If the request omits `expiresInSeconds`, the issuer uses `defaultLifetimeSeconds`. A request can choose a
positive lifetime up to `maxLifetimeSeconds`. The default cannot exceed the maximum.
A pre-authorized code can be redeemed once before its deadline. Issuer2 gives the offer and initial
issuance session that same deadline. At token exchange, issuer2 bounds access tokens for
immediate pre-authorized issuance by the session deadline, including when refreshing a token.
For deferred issuance the separately configured deferred deadline starts at token issuance.

The failed attempt budget is per grant and persists until the original expiry. Deployment rate limits
can also restrict request volume across grants. Authorized offers have their own lifetime and accept
`-1` for no expiry. The authorization code issued later still has its own expiry and can be used once.

### Sessions, authorization and proof copies

Public session reads and webhook/SSE snapshots depend on original selection count:

- One original selection uses the original flat session shape. A one-entry array offer
  also uses this shape, although its create-offer receipt follows the array contract.
- Several original selections use `issuanceRequests` and `issuanceResults`, even when
  the grant selects only one of them. Original identifiers and request order are retained.
- A single proof key uses `expectedCredentialProofKeyJwk`. Multiple proof copies use
  `expectedCredentialProofKeyJwks` in response order.

`authorizedCredentialIdentifiers` records the established session selection in the
current stored model. Absent/null means unrecorded; an empty list authorizes nothing.
Each access token independently limits which selections can be issued. A refresh
narrowed from A+B to A does not revoke an earlier valid token for B or reduce the
session completion target. An initial A-only authorization completes after A.
OSS successful sessions remain open under the existing repeat-issuance policy.
Result objects have no `issuedAt` field. Notifications preserve key redaction and the
existing envelope and event counts.

Storage reads accept original flat snapshots and current request/result snapshots.
Crypto2 sidecars accept both the original single stored key and the map indexed by
selection identifier. Writes use the current representation. A migrated original
selection uses its configuration ID as its stable identifier, matching old tokens;
loading does not issue credentials or replace profile snapshots.

## Persistence

The default persistence configuration is in-memory:

```hocon
type = "memory"
```

To use Redis-backed repositories, enable `persistence` in [`_features.conf`](config/_features.conf) and set the backend in [`persistence.conf`](config/persistence.conf):

```hocon
type = "redis"
nodes = [{ host = "127.0.0.1", port = 6379 }]
```

For DPoP replay protection across replicas, configure the same issuer base URL and
Redis or Redis Cluster backend on every replica. Keep the clocks on all replicas
and Redis nodes within 15 seconds of one another. Issuer2 derives a replay key from
the verified DPoP key thumbprint and the proof's `jti`. It retains the record
for 15 seconds after the proof expires to cover that clock difference.
Use Redis `maxmemory-policy noeviction` so live replay records survive memory pressure.
A Redis or Redis Cluster replica can be missing acknowledged replay records after promotion.
If you cannot confirm that it has all acknowledged writes, return HTTP 503 at ingress for
DPoP requests and requests authenticated with client attestation (including attestation-only
refreshes) before the promoted replica serves them. Take the former primary out of service.
From its last possible proof acceptance, allow for the longer of the configured DPoP and
attestation proof lifetimes, including allowed future issuance times and clock skew. Reopen
proof-protected traffic after the last second in which any issuer replica could still accept either proof,
once the [grant recovery requirements](#authorization-code-recovery-and-rollout) are also met.
See [Redis Cluster write safety](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#write-safety).
In-memory mode keeps a bounded replay cache for the lifetime of the issuer process.
Use a fresh DPoP proof for each credential request, deferred poll, and notification
retry. A repeated proof returns `401 invalid_dpop_proof` with a DPoP challenge.
If replay storage is unavailable or full, wallets should use HTTP 503 to recognize
a temporary outage and retry with a fresh proof. On these three endpoints,
`temporarily_unavailable` in the JSON body is an Issuer2-specific diagnostic.

The issuer2 `check` and `build` tasks run the Redis repository tests in a separate test JVM.
Start Docker before running them. Testcontainers starts and stops Redis 7 for the suite.
Run the Redis suite on its own with `./gradlew :waltid-services:waltid-issuer-api2:redisTest`.

The standard `test` task runs without Docker. For a Docker-free `check` or `build`, pass
`-PskipIssuer2RedisTests=true`.

## Publishing a document signer CRL

The standard and HAIP demo mDL signers name
`https://issuer2.demo.walt.id/crl/oss-issuer2-test-iaca.crl` in their signed certificates.
The website's existing TLS certificate secures the HTTPS download. The demo IACA signs
the mDL revocation list and the mDL signer certificates.
The `eudiPidMdoc` profile uses a [dedicated synthetic PID CA](config/trust/oss-issuer2-demo-pid-ca.cer).
The PID certificate's CA-issuers URI identifies its DER certificate, and its CRL is served at
`/crl/oss-issuer2-demo-pid-ca.crl`. Renew the PID CRL with the PID CA and its own CRL number sequence.
Publishing the file can happen independently of switching those signers.
Issuer2 serves the CA's signed DER file at that path. Operators using their CA's own
distribution service can omit `crlDistribution` and put that service's URL in their
document signer certificates.

Standalone, Compose and Kubernetes use the CA PEM and signed CRL embedded in their service configs.
Each point requires the public CA certificate as a multiline PEM string in `trustedCaCertificatePem`.
The [standalone service configuration](config/issuer-service.conf) embeds the signed DER bytes in `sourceDerBase64`.
For live renewal, replace that field with `sourceFile = "config/crl/oss-issuer2-test-iaca.crl"`
and mount the signed CRL at that path relative to the issuer's working directory.
Redis readers omit both CRL sources.

Every instance verifies the CA signature, issuer, CRL number and validity at startup
and every 30 seconds by default.
Restart the instances when replacing the trusted CA PEM.
`GET /crl/{name}` returns the uncompressed, verified DER with `Content-Type: application/pkix-crl`
and a strong ETag for those bytes. HTTP 200 includes the configured CRL filename in
`Content-Disposition`. Clients can send `If-None-Match` to revalidate and receive `304`.
Unknown names return `404`. A configured name without a current verified CRL returns
`503`. A file or Redis outage leaves the cached copy available until `nextUpdate`.

| Deployment | Delivering an update |
| --- | --- |
| Standalone, memory | Update the inline `sourceDerBase64` in `config/issuer-service.conf` and restart Issuer2. With the file configuration above, atomically replace `sourceFile` for live renewal. |
| Docker Compose | The demo embeds both values in `issuer-api2/config/issuer-service.conf`. Replace `sourceDerBase64` with the renewed signed CRL and run `docker compose restart issuer-api2`. |
| Kubernetes, memory | After updating the inline CRL, build and publish a new Issuer2 image. Roll out its new tag or digest so each pod starts with the renewed CRL. |
| Redis | Enable `persistence`, set `type = "redis"` and configure one node. Configure the signed CRL on one publisher per Redis deployment. Give every instance the same route name and public CA PEM. |
| Redis Cluster | Set `type = "redis-cluster"` and list the cluster nodes in `persistence.conf`. Use the same publisher and reader configuration as Redis, with a publisher for each independent cluster. |

Both Redis modes store the signed DER in one persistent record per route and issuing CA.
Readers and publishers derive the CRL number and update time from those signed bytes. A replacement
CA can publish CRL number 1 at the same route. Renewing the CA certificate with the
same subject and public key preserves its sequence. An identical file is safe to
retry. Each new CRL from that CA needs a higher signed number and a `thisUpdate`
at least as recent as the accepted one. Use distinct CRL URLs when wallets need to
check credentials from both CAs during a rollover. Enable Redis durability so a
restarting replica can recover the last published record.

With the default local port, you can check the served CRL at
`http://localhost:7005/crl/oss-issuer2-test-iaca.crl`. Wallets using the bundled
signer certificates fetch the CRL from the demo HTTPS URL embedded in those certificates.

### First publication and renewal

1. The CA operator keeps the private IACA key, issuance database and next CRL number
   offline. Include all outstanding revocations in the signed DER CRL, along with an
   authority key identifier, CRL number, `thisUpdate` and `nextUpdate`. Use an ECDSA
   signature. Each revoked entry contains its serial number and revocation date only.
   For the demo IACA, set `nextUpdate` 90 days after `thisUpdate` and publish the
   next complete CRL before that deadline. If a certificate is revoked, issue and
   publish an updated CRL within 48 hours.
   [ISO/IEC 18013-5:2021, Annex B.2](https://law.resource.org/pub/us/cfr/ibr/inc/iec/iec.18013-5.2021.pdf#page=93)

   From the offline OpenSSL CA directory, with its issuance database and CRL number
   configured, generate the next complete CRL and export the public DER.

   ```sh
   openssl ca -config openssl.cnf -gencrl -crldays 90 -out next-crl.pem
   openssl crl -in next-crl.pem -CAfile ca.pem -verify -noout -crlnumber -lastupdate -nextupdate
   openssl crl -in next-crl.pem -outform DER -out oss-issuer2-test-iaca.crl
   ```

   When renewing the bundled demo, update `config/crl/oss-issuer2-test-iaca.crl`
   and set `sourceDerBase64` in both standalone and Compose configs to the output of
   `openssl base64 -A -in oss-issuer2-test-iaca.crl` from the same signed file.

2. Deploy the CRL route with the previous signing profiles still active, or stage the
   CRL on the demo ingress before switching the issuer. For Kubernetes, roll out the image containing
   the renewed `config/issuer-service.conf` and check that all replicas have updated.

   For a two-stage issuer deployment, mount the currently deployed signing profiles
   at `/waltid-issuer-api2/config/issuer2-profiles.conf` for the first stage.
   The release owner can switch to the new profiles after the public check.

3. Extract the first certificate from a test mdoc's `issuerAuth.x5chain` into
   `issued-leaf.pem`. From the wallet or conformance network, inspect its distribution
   point and fetch the exact URI it prints. For the bundled demo, run these checks
   from the module directory.

   ```sh
   openssl x509 -in issued-leaf.pem -noout -ext crlDistributionPoints
   curl --fail --show-error --dump-header crl.headers \
     https://issuer2.demo.walt.id/crl/oss-issuer2-test-iaca.crl -o served.crl
   openssl crl -inform DER -in served.crl -CAfile config/trust/oss-issuer2-test-iaca.pem \
     -verify -noout -crlnumber -lastupdate -nextupdate
   cmp served.crl config/crl/oss-issuer2-test-iaca.crl
   openssl crl -inform DER -in served.crl -out served-crl.pem
   openssl verify -crl_check -CRLfile served-crl.pem \
     -CAfile config/trust/oss-issuer2-test-iaca.pem issued-leaf.pem
   ```

4. Confirm the expected CRL number, current dates, MIME type and signature. Distribute
   the public IACA to mdoc verifiers and activate the replacement document signers.
   Keep prior anchors for outstanding mdocs. The SD-JWT profiles continue to issue
   under their existing anchors. Repeat the public endpoint checks on each renewal.

## Building and Testing

```bash
./gradlew :waltid-services:waltid-issuer-api2:build
./gradlew :waltid-services:waltid-issuer-api2:test
```

Build a local Docker image:

```bash
./gradlew :waltid-services:waltid-issuer-api2:jibDockerBuild
```

## Related Libraries

- **[waltid-openid4vci](../../waltid-libraries/protocols/waltid-openid4vci)** — OpenID4VCI 1.0 OAuth2 provider library
- **[waltid-crypto](../../waltid-libraries/crypto/waltid-crypto)** — Key management and signing
- **[waltid-did](../../waltid-libraries/waltid-did)** — DID creation and resolution
- **[waltid-sdjwt](../../waltid-libraries/sdjwt/waltid-sdjwt)** — SD-JWT credential support
- **[waltid-mdoc-credentials](../../waltid-libraries/credentials/waltid-mdoc-credentials)** — mdoc credential support

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more in-depth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../assets/walt-banner.png" alt="walt.id banner" />
</div>

### General and EUDI credential configurations

JWT key attestation is selected per credential configuration, independently of metadata
signing and OAuth client authentication. The shipped identity and photo-ID profiles are:

| Configuration | Profile |
| --- | --- |
| `identity_credential` | `identityCredentialSdJwt` |
| `org.iso.23220.photoid.1` | `isoPhotoId` |

`identity_credential_eudi` / `identityCredentialSdJwtEudi` and
`org.iso.23220.photoid.1_eudi` / `isoPhotoIdEudi` are not in the shipped catalog. Their
metadata definitions were removed and their profiles are commented out. Uncommenting
`keyAttestationConfig` does not restore them.

The shipped catalog does not require key attestation. `key_attestations_required` and standalone
`attestation` proof types are present in the credential metadata as comments, and
`keyAttestationConfig` and the `client-attestation` client authentication method are commented
out in `issuer-service.conf`. Uncomment a credential's attestation metadata together with
`keyAttestationConfig` to require it. `{}` requires attestation without adding storage or
user-authentication assurance constraints.
To share the signed-metadata signer with `eudiPidSdJwt`, set `defaultEudiIssuerKey`
and `defaultEudiIssuerX5chain` in `issuer2-profiles.conf` to the matching key and
certificate chain from `issuer-service.conf`'s `signedMetadata`.

The bundled `eudiPidMdoc` profile uses the demo document signer, as it does in Docker Compose.
When configuring your own PID mdoc issuer, supply the matching key and ISO document-signer chain
trusted by your relying parties in the profile's `issuerKey` and `x5Chain`.
Omit `issuerDid` for these certificate-based profiles.
The default MSO expiry is capped at the document signer certificate's exact `notAfter`.

The following shipped EUDI-related catalog entries include commented attestation examples:

| Configuration | Profile |
| --- | --- |
| `urn:eudi:pid:1` | `eudiPidSdJwt` |
| `eu.europa.ec.eudi.pid.1` | `eudiPidMdoc` |
| `eu.europa.ec.av.1` | `euAgeVerificationMdoc` |
| `urn:eu.europa.ec.eudi:cor:1` | `certificateOfResidenceSdJwt` |
| `urn:eudi:ehic:1` | `ehicSdJwt` |
| `sca_payment_card_sd_jwt` | `scaPaymentCardSdJwt` |
| `sca_payment_card_mso_mdoc` | `scaPaymentCardMdoc` |
| `emvco_dpc_mso_mdoc` | `emvcoDpcMdoc` |

These entries keep that example commented out. The payment entries are demonstration credentials;
the flag does not establish EUDI compliance. Commented-out configurations remain disabled.
Uncommented standalone `proofs.attestation` still requires `keyAttestationConfig`.

Use a shipped profile ID in the usual create-offer request, for example:

```json
{
  "profileId": "eudiPidSdJwt",
  "authMethod": "PRE_AUTHORIZED"
}
```

Profiles determine the offered configuration; selecting one profile does not change another
credential's proof policy. `keyAttestationConfig` configures trusted attestation signers for the
issuer; it does not make attestation mandatory on all configurations. Any supplied attestation
is verified, even when optional. Configure the trust appropriate for the wallet deployment
separately. These examples do not assert full EUDI compliance for every credential schema.

Restart OSS issuer2 after editing the metadata/profile configuration files. Existing offers
should be replaced with offers selecting the intended profile after a policy change.

## Issuer2 authorization-code lifetime

Omit `authorizationCodeLifetimeSeconds` from `issuer-service.conf` to use the default.
For a shorter lifetime, set e.g. `authorizationCodeLifetimeSeconds = 30` and restart the service.
The default is 300 seconds. Valid values are 1 through 600. For HAIP and FAPI 2.0 deployments, explicitly set `authorizationCodeLifetimeSeconds` to 60 or less.
At the deadline, the token endpoint returns HTTP 400
`invalid_grant` and the wallet must start a fresh authorization. Shortening the lifetime
also limits outstanding codes. Increasing it preserves their original expiry.

New authorization-code issuance sessions default to 600 seconds. On an issuer-created offer, `expiresInSeconds`
sets the lifetime of the session created for that offer. Pre-authorized offers use that session directly.

For an immediate authorization-code offer, set `"issuerStateMode": "INCLUDE"` when the offer’s
deadline must apply at redemption. The wallet returns the supplied `issuer_state` during
authorization, binding the code to the original session. Immediate offers default to `OMIT`.
Without `issuer_state`, OSS creates a new session from the credential profile.
A new profile-derived session gets 600 seconds from its own creation,
even if the offer specified `"expiresInSeconds": 30`.

The code lifetime starts at code issuance. Redemption requires both the code and the session
bound to it to be valid. For example, if an included offer session has 20 seconds left when
the issuer issues a 300-second code, the wallet has at most 20 seconds to redeem it.
Changing the session default leaves existing session deadlines intact.

**Upgrading issuers that share Redis.** Starting with the release that records `issuedAt`,
a new replica rejects outstanding codes written by an older replica because their age is unknown.
During a rolling upgrade, an older replica can also reject a code written by a new replica because
its decoder does not recognize `issuedAt`. Redemption consumes the code even if decoding or
validation fails. A wallet receiving `invalid_grant` must start a fresh authorization.
The upgrade requires no Redis configuration change, migration, or cache flush.

**Synchronize the clocks on all issuer replicas.** If the redeeming replica’s clock is behind
the code’s `issuedAt`, it consumes the fresh code and returns `invalid_grant`. The affected
wallet must start a fresh authorization, even if it can reach the replica that issued the code.

## Issuer2 PKCE requirement

In `issuer-service.conf`:

```hocon
requirePkce = false
```

The default permits authorization-code requests without PKCE. Set `requirePkce = true`
to require S256 PKCE at `/authorize` and `/par`.
Restart the service after changing its configuration. The provider rejects a missing
challenge with `invalid_request` and verifies the matching `code_verifier` before issuing tokens.
Supplied PKCE is always verified, including when the requirement is disabled.
Codes issued without PKCE cannot be redeemed after the requirement is enabled.
Pre-authorized-code and refresh-token requests are unaffected.

## Issuer2 pushed authorization requests

In `issuer-service.conf`:

```hocon
enforcePushedAuthorizationRequests = false
```

`false` (default) allows direct authorization and PAR. `true` requires PAR.
Discovery exposes the setting as `require_pushed_authorization_requests`.

When required, POST the authorization parameters to `/par`, then open `/authorize`
with `client_id` and the returned `request_uri`. References expire after 90 seconds by default.
The wallet can reopen a valid URI before completing login. Each visit has its own login state and expires at the earlier of the issuance session expiry and ten minutes after that visit. The PAR store sets its cleanup deadline when the wallet pushes the request.
The first approval or explicit denial consumes the reference across all visits.
Wallet-initiated visits reuse the same profile-derived issuance session. Custom OSS issuance-session repositories must implement `insertProfileSession` atomically to support wallet-initiated PAR.

By default, if a wallet skips required PAR, presents an expired or consumed `request_uri`,
or uses another client's reference, `/authorize` returns a local HTTP 400 OAuth error.

An operator can opt into error redirects by provisioning callbacks in `issuer-service.conf`.

```hocon
enforcePushedAuthorizationRequests = true
registeredParErrorCallbacks {
  "example-wallet" = "https://wallet.example/callback"
}
```

For these redirects, set the external provider's exact issuer and public signing keys in
`authentication-service.conf` alongside the existing OAuth client settings.

```hocon
idTokenTrust {
  issuer = "https://idp.example/realms/issuer"
  jwks = ${EXTERNAL_ID_TOKEN_PUBLIC_JWKS}
}
```

Supply the provider's public JWK Set as a JSON string from a trusted source. Use RS256
signing keys of at least 2048 bits. Include both public keys with distinct key IDs during
rotation and reload the configuration. The token must identify the configured client as
its sole audience. Missing trust settings or invalid tokens keep the error local.

An exact match for the presented client ID and callback starts external login. The issuer
stores only a terminal error for up to five minutes. It cannot issue credentials or an
authorization code from that login. After successful authentication the issuer checks
the current registration again and returns the original error with HTTP 303.

A direct request rejected for missing PAR retains its single original `state` if supplied.
A rejected PAR reference never supplies wallet state. A wrong-client visit leaves the
original PAR pending and can use only the visiting client's own registration. Missing
authentication configuration, ambiguous parameters or failed verification keep the
error local. Use absolute HTTPS URIs without user info, queries or fragments.

When upgrading replicas that share Redis, stop the old replicas from writing PARs and
drain them from authorization, callback, and session traffic. Before accepting browser
visits on upgraded replicas, wait the longest configured old `expires_in` after the
last old PAR write, plus any clock skew. Old Redis records can expire during an
accepted login because their storage TTL ends at the public URI deadline.
Wallets with outstanding PAR logins must start with a fresh `/par` request.

**Upgrade:** no migration is provided. Old raw-map PAR entries are rejected unless explicitly
migrated to valid typed records preserving client binding, authentication information,
and original expiry. Otherwise, clients must submit a new PAR request. Unmigrated
raw-map authorization sessions are closed and must restart. Old unbound login links
must also restart. Unaffected pre-authorized sessions remain usable.


## Client attestation challenges

The shipped `issuer-service.conf` comments out `client-attestation`, so the public demo
accepts authorization-code wallets without a client attestation. Uncomment that block to
require `attest_jwt_client_auth`. Anonymous pre-authorized access stays enabled.

Challenges are disabled in the shipped configurations. To enable them, add the following
inside the uncommented `client-attestation` entry in `clientAuthenticationConfig.supportedMethods`
in `issuer-service.conf`, alongside `config`, and restart the issuer:

```hocon
challenge {
  lifetimeSeconds = 300
}
```

Omitting `challenge` or setting it to `null` disables issuance, discovery and enforcement.
`challenge = {}` enables challenges with a 300-second lifetime. Custom lifetimes must be
positive. Enabled challenges use the existing token signing key and are bound to this
issuer. Authorization server metadata (including `signed_metadata` when configured)
advertises `challenge_endpoint`.

Fetch a challenge without authentication or a request body:

```sh
curl -i -X POST http://localhost:7005/openid4vci/challenge
# HTTP 200, Cache-Control: no-store
# {"attestation_challenge":"<signed-challenge>"}
```

The endpoint returns 404 when disabled. It is mounted with either the issuance or the
authorization-code route group. Include the returned value in the `challenge` claim of
the client attestation proof-of-possession JWT sent in `OAuth-Client-Attestation-PoP`.
The same challenge can be reused at PAR, TOKEN and refresh until it expires; each request
still needs a newly signed PoP with a fresh `jti`.

If PAR or TOKEN receives a missing, expired or invalid challenge, it returns HTTP 400:

```http
OAuth-Client-Attestation-Challenge: <fresh-signed-challenge>

{"error":"use_attestation_challenge"}
```

For example, retry `POST /openid4vci/par` with the same authorization parameters and a
new PoP whose `challenge` is the response header value. Likewise, retry
`POST /openid4vci/token` with the same authorization code, pre-authorized code or refresh
token and a new PoP. Challenge rejection does not consume the grant. Browser clients can
read the challenge header through CORS. Ordinary attestation errors retain their normal
OAuth errors, and explicitly configured anonymous pre-authorized requests remain allowed.

Attestation challenges are separate from credential proof `c_nonce` values from `/nonce`;
neither can substitute for the other.

## Authorization code recovery and rollout

When a wallet repeats a redeemed authorization code with its original client and proof
bindings, Issuer2 returns `400 invalid_grant` and revokes the grant for that code.
Credential requests, deferred polling and notifications using its access tokens then
return `401 invalid_token`. Refreshing the grant returns `400 invalid_grant`. If a
wallet loses the original token response, start a fresh authorization to obtain a new code.

A Redis or Redis Cluster promotion can restore an earlier pending or active grant. A wallet
can still hold a valid access or refresh token after the proof replay window closes.
Before serving traffic from a promoted node, fence the former primary and confirm that
the promoted store retained every acknowledged grant transition. If that cannot be
confirmed, keep authorization, token, credential, deferred and notification endpoints
closed for the affected issuers. On the new authoritative store, invalidate every
potentially affected grant, including pending codes. If the affected set is unknown,
clear the affected issuer’s entire `issuer2_authorization_grants:<issuer-hash>` namespace
across all primary shards. Verify the invalidation is durable on eligible promotion
targets before reopening traffic. Configure automatic promotion to enforce this check before
it routes issuer traffic to the new primary. Wallets with invalidated grants must authorize again.

The upgrade changes how Issuer2 looks up authorization codes. Choose a rollout based
on whether wallets holding an unredeemed code can restart authorization.

1. **Wallets can restart authorization.** Take all old replicas out of traffic and
   switch directly to the new version. Wallets holding an old code must start a
   fresh authorization to obtain a new code.
2. **Wallets should be able to finish their current authorization.** Pause issuance
   of new authorization codes on all old replicas. Keep their token endpoint available
   for the full configured code lifetime after the last code was issued, so wallets
   can redeem their codes before they expire. Then take the old replicas out of
   traffic and switch to the new version.

For either option, resume issuer traffic only on upgraded replicas. Neither option
requires a database migration. Tokens issued before the upgrade keep their existing
expiry and sender bindings.

## Retrying a refresh after a lost response

If the wallet loses the response to an ordinary sender-constrained refresh, retry the
token endpoint with the same refresh token while it is still valid. Sign a fresh proof
with a new `jti` for each required proof type. For DPoP, use the original DPoP key.
For client attestation, present a valid attestation for the original client-instance key
and sign a fresh attestation PoP with that key. A successful retry returns an access
token and the same refresh token with its original expiry.

An unbound bearer refresh token rotates on successful refresh. Save the replacement
when it arrives. If the issuer already rotated the token and the wallet lost the response,
the wallet needs a new grant. The first attested refresh of an unbound token also rotates
it and binds the replacement to the verified client-instance key.

If the issuer starts requiring client attestation while the wallet holds a DPoP-only
refresh token, omitting the attestation returns HTTP 401 `invalid_client` before the
issuer processes the refresh grant. If both the DPoP proof and client attestation
validate, the issuer returns HTTP 400 `invalid_grant` because the existing grant is
DPoP-only. Obtain a new grant under the issuer’s current authentication policy. A new
grant is also needed if the bound key is lost or replaced, or the refresh token has expired.

## Deferred issuance

Set `"deferred": true` on either single-profile or multi-credential offer requests.
The existing `offerId` identifies the approval decision. A backend can finalize the saved credential settings at approval. Existing offers remain immediate.

```json
{
  "profileId": "your-profile",
  "authMethod": "PRE_AUTHORIZED",
  "deferred": true
}
```

Call `POST /issuer2/credential-offers/{offerId}/deferred/complete` with an empty body to approve the saved offer, or send final runtime overrides. For a single credential, the offer ID identifies the entry.

```json
{"runtimeOverrides":{"credentialData":{"department":"Finance"}}}
```

For a multi-credential offer, target each entry by its unique profile ID. A successful call approves the entire offer, including untargeted entries.

```json
{"credentials":[
  {"profileId":"identityCredentialSdJwt","runtimeOverrides":{"credentialData":{"department":"Finance"}}},
  {"profileId":"hotelReservation","runtimeOverrides":{"credentialData":{"credentialSubject":{"department":"Finance"}}}}
]}
```

Final overrides use the OSS offer fields. Nested claim objects merge over the saved session and arrays replace the previous value. Approval can correct previously mapped ID-token claims. It rejects `subjectId`, `idTokenClaimsMapping`, unknown fields, and format-incompatible settings. All entries must resolve to one notification configuration for future events. Signing takes place on wallet collection.

OSS embeds caller-managed credential status entries. At approval with overrides, issuer2 validates the entry selected for signing. The dedicated `credentialStatus` field takes precedence over inline claims. When that field is absent, issuer2 uses `credentialData.status` for SD-JWT or `credentialData.credentialStatus` for W3C JWT credentials. mdoc takes its status from the dedicated field. For preallocated status entries, approval checks the per-copy configuration and Redis requirement. Wallet collection consumes the entries.

| HTTP status | Meaning |
| --- | --- |
| 204 | Approved, including an identical retry or a bodyless repeat. |
| 400 | Invalid final claims, key, certificate, status, or format settings, conflicting notifications, or a missing, repeated, or ambiguous target. The offer stays pending. |
| 404 | Unknown or expired offer. |
| 409 | Ordinary offer, conflicting decision, or different overrides after approval. |
| 503 | An approval dependency is temporarily unavailable. The offer stays pending. Retry the same request. |

Some SD-JWT constraints depend on data that becomes available only at collection, such as login claims or wallet binding. If collection fails because the final credential violates its schema, correct the source data or profile, create a new deferred offer, and have the wallet start issuance with that offer. Approval is final for the original offer. Its transaction cannot be transferred to the replacement offer.

Repeated profiles are supported at creation and for bodyless approval. Use `POST /issuer2/credential-offers/{offerId}/deferred/deny` to deny the whole offer.

Existing session inspection includes `deferredStatus`: `PENDING`, `READY`, or `DENIED`.
Successful collection of all selected credentials changes the session to `SUCCESSFUL`
while preserving `READY`. Denial changes it to `UNSUCCESSFUL` and preserves the denial
until the deferred deadline. The private transaction and holder-binding records are
excluded from session inspection.

The wallet sends its normal Credential Request with valid proofs. A pending offer
returns HTTP `202` with `transaction_id` and `interval` (seconds). Poll the advertised
`deferred_credential_endpoint` (`/openid4vci/deferred_credential`) with:

```json
{"transaction_id": "the-transaction-id"}
```

Every poll requires a valid access token authorizing that transaction's credentials,
plus a fresh DPoP proof bound to the deferred endpoint when the token is DPoP-bound.
Refreshed tokens work without resubmitting the original holder proof. Encrypted polls
use the same `application/jwt` request encryption and response encryption parameters
as the Credential Endpoint. Ready collection returns HTTP `200` with credentials;
pending collection returns `202`. Denial returns `credential_request_denied`; unknown,
expired, consumed, or unauthorized transactions return `invalid_transaction_id`.
Each transaction can be collected once. One offer can contain multiple transactions,
including a batch of holder proofs for a selected credential. Completing an offer
before its first Credential Request allows immediate issuance from that request.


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

An acceptance-time `credential_request_denied` emits one credential-request failure
notification for that request.
A transaction's first lifetime denial emits one credential-request failure notification;
later polls return the persisted denial without another notification. Response-encryption
errors retain the signed checkpoint so a later poll can retry delivery.

Refreshing an access token preserves its original WIA evidence and never replaces a
transaction's accepted evidence. Resubmitting a Credential Request also keeps the
original acceptance. Transactions stored before evidence capture fail closed when
their required profile cannot be enforced. Standalone KAs without `exp` retain the
existing optional-expiration rule; JWT-header KAs still require `exp`. Fresh attestation
replacement remains separate work. See [attestation status enforcement](docs/deferred-attestations.md)
for status-policy configuration and retry behavior.

Configure `issuer-service.conf` (Enterprise uses the same `deferredIssuance` object
in the issuer service configuration):

```hocon
deferredIssuance {
  pollingIntervalSeconds = 30
  lifetimeSeconds = 604800
}
```

The existing offer start deadline still applies. After the first successful token
issuance, the deferred session and refresh authorization have a fixed seven-day
deadline by default. Polling, approval, and refresh never extend it. Deferred
`AUTHORIZED` offers default an omitted `issuerStateMode` to `INCLUDE`; explicit
`OMIT` is rejected so that authorization retains the original offer association.

Use Redis for persistence across OSS restarts. Atomic claims serialize collection;
verified public holder bindings, allocated progress, and prepared credential responses
are retained for recovery. A live worker renews its processing lease; an abandoned
claim becomes recoverable after five minutes, without extending the offer deadline.

### Deferred attestation status

See [deferred attestation enforcement](docs/deferred-attestations.md) for WIA/KA status
configuration, signer trust, checkpoint freshness, retries and legacy handling.
