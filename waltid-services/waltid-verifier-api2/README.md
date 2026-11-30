<div align="center">
<h1>walt.id Verifier API 2</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Ktor-based Verifier REST service implementing OpenID4VP 1.0 with DCQL and modern policy engine</p>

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

## What is Verifier API 2?

A Community Stack reference service for requesting and validating verifiable presentations from wallets using **OpenID for Verifiable Presentations (OpenID4VP) 1.0**. It exposes REST endpoints to create verification sessions, provide authorization requests to wallets, receive `vp_token` responses, and stream session updates.

See the [Verifier API 2 documentation](https://docs.walt.id/community-stack/verifier2/getting-started) and the [OpenID4VP 1.0 specification](https://openid.net/specs/openid-4-verifiable-presentations-1_0-final.html).

### How it differs from the original Verifier API

- **Protocol version**
  - Verifier API 2: Targets the final OpenID4VP 1.0 spec with **DCQL** (Digital Credentials Query Language).
  - Original Verifier API: Built around OpenID4VP draft flows, typically using **Presentation Definition** (PE/PEX) and draft semantics.

- **Policy engine**
  - Verifier API 2: Uses `waltid-verification-policies2` (modern, JSON-friendly, consistent `Result<JsonElement>` contract).
  - Original Verifier API: Uses `waltid-verification-policies` (legacy, aligned with earlier drafts and status flows).

- **Query format**
  - Verifier API 2: DCQL for credential requirements and combinations (`credential_sets`).
  - Original Verifier API: Presentation Definition (`input_descriptors`, `submission_requirements`).

- **Libraries used**
  - Verifier API 2: `waltid-openid4vp`, `waltid-openid4vp-verifier`, `waltid-dcql`, `waltid-digital-credentials`, `waltid-verification-policies2`, `waltid-vical`, `waltid-ktor-notifications`.
  - Original Verifier API: Draft-era OpenID4VP libs and the legacy policies library.

## Production deployment

**Verifier API 2 does not authenticate or authorize management API callers.** OpenID4VP presentation validation protects the credential exchange. It does not restrict who can create sessions, read results, or delete session data.

Apply the [shared deployment controls](../README.md#production-deployment) and complete these verifier-specific steps:

- **Separate management from wallet traffic.** Keep session creation (`POST /verification-session/create`), session info and events, deletion and personal data purge, and VICAL tools on a private ingress behind an authenticated backend or gateway. Authorize operations and scope access to sessions there. On the wallet-facing ingress, allow only the needed methods on `/verification-session/{sessionId}/request` (GET and POST) and `/verification-session/{sessionId}/response` (POST). Do not allowlist the whole `/verification-session/*` prefix.
- **Establish verifier identity.** Set `urlPrefix` in [`verifier-service.conf`](config/verifier-service.conf) to your wallet-reachable HTTPS URL, including `/verification-session`. If your trust framework requires signed request objects, configure the appropriate `clientId`, your own request signing key, and any required certificate chain. Replace demo keys and certificates.
- **Define what you accept.** Have your backend choose the DCQL queries and verification policies. Request only the claims needed for the decision. Check issuer trust, holder binding, validity and credential status as applicable to each format and trust framework. Choose session expiry and [reuse behavior](#offer-lifecycle-and-callback-correlation) deliberately.
- **Plan for retention and scaling.** By default, the service keeps sessions in a bounded, process-local store: sessions can be evicted under load and are lost on restart. Set `maxInMemorySessions` and `maxInMemoryBytes` to fit your workload and heap. If sessions must survive restarts or span replicas, use the Redis store in [Session storage](#session-storage).
- **Protect presentation data.** Set an explicit `sessionRetention`, constrain per-session overrides, and define when to purge presentations and results, including copies in webhook receivers. Limit presentation payload sizes at the gateway. Keep the [outbound fetch guard](config/network-fetch-guard.conf) restrictive, allow only approved webhook destinations, and set `vicalFetchEnabled = false` when the VICAL fetch route is unnecessary.

Before launch, verify that unauthenticated callers cannot create sessions, read results or events, or delete session data, and that a wallet can fetch a request and submit a presentation through the public routes.

## Supported credential formats

- `dc+sd-jwt` — IETF SD-JWT VCs (with selective disclosure)
- `jwt_vc_json` — W3C Verifiable Credentials as JWT
- `mso_mdoc` — ISO mdoc (e.g., mobile Driving License)

Backed by `waltid-digital-credentials` for parsing and validation.

## Key features

- Create and manage verification sessions (same-device and cross-device)
- Generate Authorization Requests with DCQL requirements
- Receive and validate `vp_token` responses across formats
- Check overall DCQL fulfillment (including `credential_sets`)
- SSE-based live session updates + optional webhooks
- OpenAPI helpers for documentation and example payloads
- VICAL helper endpoints (fetch/validate) for mdoc trust lists

## External-reader proximity verification

Enable `proximity-verifier` in `config/_features.conf` to register
`POST /verification-session/proximity/device-response`. It is off by default in OSS and Enterprise.
The route uses the session-creation authentication surface; Enterprise requires the verifier-session create permission.

The kiosk owns engagement, the reader private key, DeviceRequest/ReaderAuth, session encryption, and termination.
After decrypting SessionData, submit:

```json
{
  "flow_type": "iso_18013_5_external_reader",
  "core_flow": {
    "requestedElements": {
      "org.iso.18013.5.1.mDL": { "org.iso.18013.5.1": ["family_name"] }
    }
  },
  "deviceResponse": "<base64 decrypted DeviceResponse CBOR>",
  "deviceEngagement": "<base64 exact DeviceEngagement CBOR>",
  "eReaderKey": "<base64 exact reader public COSE_Key CBOR>",
  "handover": "qr"
}
```

For static NFC handover, use an object with `type: "nfc"` and `handoverSelect`; omit
`handoverRequest` or set it to null. Negotiated handover also supplies `handoverRequest`.
Each byte field contains standard base64 of the exact observed message.
Preserve transcript and signed inner bytes; do not reconstruct them from decoded objects.
Malformed CBOR and encrypted SessionData return 400 without creating a session. A valid outer CBOR
re-encoding cannot in general be distinguished from the original; changing signed bytes fails verification.

`core_flow` also supports `dcql_query`, `policies`, `notifications.webhook`, and ISO duration/date retention overrides.
The service-level HOCON `sessionRetention` uses Hoplite duration syntax, for example `30d`.
ISO-8601 strings such as `P30D` are not accepted in HOCON; request JSON retention durations use ISO-8601.
The verifier evaluates returned claims; it does not receive or attest to the kiosk's DeviceRequest.

Both verified and rejected presentations return 200 with a terminal public `Verification2Session`.
Decide access from `status` and `policy_results`. Each submission receives a fresh session id, including
an authenticated replay of an identical body. This endpoint requires session-creation authorization;
`reattemptable` does not deduplicate separate create-and-verify calls, and the completed session cannot receive another attempt.
The session is available through the usual info, events,
deletion, and PII-purge endpoints. Enterprise also includes it in session lists and honors
`persistSessionResult=false`, returning the result but discarding it before a later info lookup.

The session emits one terminal update: `presentation_validation_failed` for mdoc check failures,
or `credential_policy_results_available` after checks pass and policies decide the outcome.
The events stream replays the stored outcome when the kiosk subscribes after the POST.
The kiosk sends termination SessionData itself with status 20 (`SESSION_TERMINATION`).
`DeviceResponse.status` 0 means the wallet returned documents; it is not a SessionData close status.

## Offer lifecycle and callback correlation

Set `core_flow.session_usage` on cross-device session creation requests (`core.session_usage`
for same-device requests) to choose the lifecycle explicitly:

| Value | After failure or wallet error | After success |
| --- | --- | --- |
| `single_attempt` | Final | Final |
| `single_success` | Retry until expiry | Final |
| `reusable` | Retry until expiry | Reusable until expiry |

For strict final outcomes, add `"session_usage": "single_attempt"` alongside `dcql_query`.
The option takes precedence over `reattemptable`. Closed sessions reject response submissions and
request URI GET/POST fetches; their results remain available through the info endpoint until retention expires.
An invalid request rejected before an attempt is admitted does not consume the session.
This is a walt.id lifecycle policy, not an OpenID4VP protocol requirement.

When `session_usage` is omitted, existing behavior is preserved:

Set `core_flow.reattemptable` on cross-device session creation requests (`core.reattemptable`
for same-device requests):

- `true` (default): accept presentations until the session expires.
- `false`: reject further presentations and request URI GET/POST fetches after the first successful
  presentation. Failed attempts can be retried until success or expiry.

For example, add `"reattemptable": false` alongside `dcql_query` in `core_flow` for a single-success offer.
Completed results remain available for inspection until the configured retention date.
In Enterprise, keep `persistSessionResult` enabled for reusable offers; disabling it explicitly discards
finished sessions regardless of retention or reuse settings.

Each accepted presentation, including a wallet error response, gets a UUID in `session.presentationId`.
All callbacks for that attempt carry the same ID. The next accepted presentation replaces it;
previous callback payloads keep their original IDs. Request URI fetches do not generate presentation IDs.
A wallet error after a failed attempt or a reusable offer's success starts a new attempt and emits a callback.
Expired or consumed single-use offers reject errors without changing the outcome or presentation ID.
Use `target` to identify the session and `session.presentationId` to correlate its presentation callbacks.
The outer `requestId` field keeps its existing meaning.

## Assumptions and dependencies

- Runtime: JVM (Ktor server, Java 21)
- Depends on:
  - `waltid-openid4vp`, `waltid-openid4vp-verifier`, `waltid-openid4vp-verifier-openapi`
  - `waltid-dcql`, `waltid-digital-credentials`, `waltid-verification-policies2`, `waltid-vical`
  - `waltid-ktor-notifications` (SSE and optional webhooks)

## Endpoints

Base path: `/verification-session`

- `POST /verification-session/create`
  - Body: VerificationSessionSetup (includes DCQL query, response mode, options)
  - Returns: Session creation response (authorization request URL(s) for wallet)

- `GET /verification-session/{sessionId}/info`
  - Returns: Current session object

- `GET /verification-session/{sessionId}/request`
  - Returns: Authorization Request (plain JSON or signed JAR JWT string)

- `POST /verification-session/{sessionId}/response`
  - Form fields: `vp_token` (required), `state` (recommended)
  - Action: Validates presentations, updates session status, returns a JSON result

- `GET /verification-session/{sessionId}/events` (SSE)
  - Streams live session updates (`event`, `session`)

Session webhooks are sent by the service to a caller-supplied URL. `config/network-fetch-guard.conf` refuses loopback and private destinations for webhooks and for the service's other outbound requests, such as DID resolution and policy fetches, unless that deployment opts in. Link-local and cloud-metadata addresses stay refused. The other API services read the same file. The Docker Compose configs allow private networks so the services can reach each other.

VICAL utilities:
- `POST /vical/fetch` — Fetch an http(s) VICAL and return Base64. `vicalFetchEnabled` in `verifier-service.conf` defaults to true. `file` URLs and loopback, link-local, and private destinations are refused. Set it to false to remove the route. `allowPrivateNetworkVical` opts network fetches into RFC1918 and IPv6 unique-local addresses. `POST /vical/validate` accepts a Base64 VICAL and stays available when fetch is disabled.
- `POST /vical/validate` — Validate VICAL with provided verification key

See [Production deployment](#production-deployment) for the separation between management and wallet-facing routes.

## Quick start

Run locally (development):

```bash
./gradlew :waltid-services:waltid-verifier-api2:run
```

Docker images:

```bash
# Development (local Docker daemon, single-arch)
./gradlew :waltid-services:waltid-verifier-api2:jibDockerBuild
# image: waltid/verifier-api2:<version>
```

```bash
# Production (multi-arch push to your registry)
export DOCKER_USERNAME=<your-dockerhub-namespace>
export DOCKER_PASSWORD=<your-dockerhub-token>
./gradlew :waltid-services:waltid-verifier-api2:jib
# image: docker.io/<DOCKER_USERNAME>/verifier-api2:<version>
```

Note: multi-arch images require a registry push. Local tar output is single-arch only.

Create a session (example payloads available via OpenAPI helper):

```http
POST /verification-session/create
Content-Type: application/json

{ "dcqlQuery": { "credentials": [ { "id": "id1", "format": "jwt_vc_json" } ] } }
```

Fetch Authorization Request (for wallet):

```http
GET /verification-session/{sessionId}/request
```

Receive response (direct_post mode):

```http
POST /verification-session/{sessionId}/response
Content-Type: application/x-www-form-urlencoded

vp_token={...}&state=xyz
```

Subscribe to updates:

```http
GET /verification-session/{sessionId}/events
Accept: text/event-stream
```

## Configuration

`requestSigningStoredKey` optionally carries an encoded crypto2 `StoredKey` and takes precedence over the legacy `key` in `verifier-service.conf`. When both are configured, startup validates that they represent the same signing and verification key. Without the StoredKey, a legacy JWK is migrated only in memory; the source file is not rewritten. Malformed or mismatched StoredKey values fail startup without legacy fallback.

See `config/` for service, web, and feature toggles. SSE and webhook delivery can be wired via `waltid-ktor-notifications`.

### Session storage

By default, the verifier keeps sessions in memory, bounded by `maxInMemorySessions` and `maxInMemoryBytes`.
A second replica cannot see them. To share sessions between replicas, enable the `persistence` feature in
`_features.conf` and set `persistence.conf` to a single Redis node:

```hocon
type = "redis"
nodes = [{ host = "127.0.0.1", port = 6379 }]
```

Each session is a Redis hash at `verifier2_sessions:<session id>`, with a `version` field and the
serialised `session`. A compare-and-set uses `WATCH`, `MULTI` and `EXEC` and no script. So a Redis user
with read, write, keyspace, connection and transaction commands on `~verifier2_*` is enough.

The key expires with the session:

- An unused session expires at its expiry date: 10 minutes after creation, or the request's
  `expiration_duration` or `expiration_date`.
- A used session expires at its retention date: the request's `retention_duration` or `retention_date`,
  else `sessionRetention`, else 10 years. A non-finite `sessionRetention` keeps it with no TTL.

Limits:

- Type `redis-cluster` fails at startup, because a `WATCH` must run on the node that owns the key.
- SSE subscriptions (`/events`) stay on the replica that serves them. Behind a load balancer, use webhooks
  or poll `/info`.
- Unlike the in-memory store, the Redis store has no size cap. Set `sessionRetention`: without it, Redis
  keeps each used session, with its presented credentials, for 10 years. A request's `retention_date` or
  `expiration_date` can keep a session longer still.
- Use the `noeviction` memory policy, because an eviction policy can drop a session in the middle of a
  flow. A full Redis then refuses new sessions with HTTP 503.
- Without [session encryption](#session-encryption), values are stored unencrypted. A session holds the
  response-decryption private key, webhook credentials and the presented credentials. So restrict who can
  read `verifier2_*` keys and the Redis backups.
- `PersistenceConfiguration` has no TLS option, so the connection to Redis is plain TCP.
- A replica ignores a session field that it does not know, so replicas of different versions can share
  sessions during a rolling update. A replica that writes such a session back drops the unknown field.

The Redis tests carry the `redis` tag and run in `redisTest`, which `check` includes. Testcontainers starts
their Redis, so they need Docker. `-PskipVerifier2RedisTests=true` leaves them out of `check`:

```bash
./gradlew :waltid-services:waltid-verifier-api2:redisTest
```

### Session encryption

A session holds the per-session decryption key and the presented credentials. To encrypt each stored
session, enable the `session-encryption` feature beside `persistence`, and set `session-encryption.conf`:

```hocon
encryptionKey = "<64 hex characters>"          # 32 bytes. Encrypts new values, and decrypts.
encryptionKeyFallbacks = "<hex>,<hex>"         # optional. Decrypt-only keys from before a rotation.
```

Write both values as quoted HOCON strings. An unquoted list of fallback keys is a HOCON syntax error, and
the parser's error, which the service logs, quotes a key.

Each value is AES-256-GCM: a random 12-byte nonce, the ciphertext and a 16-byte tag. The additional
authenticated data is the session id's UTF-8 bytes, then the version as 8 big-endian bytes, so a value
copied to another session or version does not decrypt. The `version` field stays plaintext.

- A missing or malformed key stops the service at startup. So does the feature with persistence type `memory`.
- A value that does not decrypt reads as a corrupted session (HTTP 500). The verifier never reads it as
  plaintext.

So a session stored before you enable the feature fails until it expires, which for a used session can be
years. No endpoint removes it: `DELETE /verification-session/{id}` and its PII purge both read the session
first. Delete its `verifier2_sessions:<session id>` key in Redis instead. Before you enable the feature on a
Redis that holds sessions, delete the `verifier2_sessions:*` keys. During that rollout, old and new replicas
cannot read each other's values.

To rotate a key with no failed read, roll out three times:

1. Add the new key to `encryptionKeyFallbacks`, and roll out. Every replica can then read values under both keys.
2. Make the new key `encryptionKey`, move the old key to `encryptionKeyFallbacks`, and roll out.
3. Remove the old key after the longest session TTL, and roll out. The wait starts when the rollout of step 2
   ends, because an old replica writes under the old key until it stops.

A deployer that changes `encryptionKey` and `encryptionKeyFallbacks` in one step has a window during its
rollout in which old replicas cannot read the values that new replicas write.

The longest TTL is the retention of a used session (see [Session storage](#session-storage)). A request's
`retention_date` or `expiration_date` can lie further out, so keep the old key until the latest date that
your requests set. A non-finite `sessionRetention` stores a used session with no TTL, so no wait makes it
safe to remove the old key.

A rotation does not re-encrypt stored values. A value moves to the new key only when its session is written
again, and nothing writes a finished session again. So rotation does not answer a leaked key: anyone with
that key and a copy of Redis can still decrypt what it encrypted. After a leak, delete the sessions written
under the leaked key, then remove the key.

## Related projects

- `waltid-openid4vp` — OpenID4VP 1.0 core models
- `waltid-openid4vp-verifier` — Verifier session management and validation engine
- `waltid-dcql` — Digital Credentials Query Language
- `waltid-digital-credentials` — Unified credential parsing/validation
- `waltid-verification-policies2` — Modern verification policies

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../assets/walt-banner.png" alt="walt.id banner" />
</div>

## Encrypted Request Objects

Set `core_flow.encrypted_request: true` on a cross-device create-session request to
sign and encrypt its Request Object. This defaults to `false` and requires a signing
key and a client identifier that permits signed requests. Both returned URLs use
`request_uri_method=post`; GET retrieval and DC API encryption are rejected.

The wallet must POST `wallet_metadata` containing inline encryption `jwks`. The
`request_object_encryption_alg_values_supported` and
`request_object_encryption_enc_values_supported` lists are optional. When absent,
this implementation uses its `ECDH-ES` / `A128GCM` request-encryption profile.
Explicit lists must permit `ECDH-ES` and either `A128GCM` or `A256GCM`.
The bootstrap URL carries only `client_id`, `request_uri`, and `request_uri_method`.
Verifier capabilities stay in the fetched Request Object.
Verifier2 returns a JWE wrapping the signed JWT, echoes `wallet_nonce`, and fails
if no usable encryption key exists. Wallet2's shared backend/mobile resolver
already supplies an ephemeral key and validates the decrypted inner JWS.

Set `core_flow.encrypted_response: true` separately for encrypted presentation
responses (`direct_post.jwt`). Request encryption is recommended when
`openid.transactionData` contains personal information.

Request URI POST responses must be signed JWTs, optionally encrypted; unsigned
sessions use GET. Wallet2 requires HTTPS for POST retrieval. Local development can
explicitly permit HTTP through the `OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST`
fetcher's `url.protocols.allowHttp` configuration; production should not enable it.
