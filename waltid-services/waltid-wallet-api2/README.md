<div align="center">
<h1>walt.id Wallet API 2</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>The next-generation walt.id Wallet, rebuilt from scratch on a clean KMP-compatible core for OpenID4VCI 1.0 and OpenID4VP 1.0.</p>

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

`waltid-wallet-api2` is a self-contained Ktor-based REST service that lets holders receive, store, and present Verifiable Credentials. It implements the full OpenID4VCI 1.0 issuance protocol and OpenID4VP 1.0 presentation protocol with DCQL, and exposes a straightforward HTTP API for key management, DID management, and credential lifecycle operations.

**Key differences from waltid-wallet-api (v1):**
- Built on the new `waltid-openid4vc-wallet` library (multiplatform core).
- Clean separation: all route logic lives in `waltid-openid4vc-wallet-server`, and is similar to Enterprise to allow for easy later upgrading.
- Pluggable stores: the standalone sample and Docker Compose enable SQLite via `wallet2-persistence`. Wallet and account data are in memory when persistence is disabled.
- Auth is opt-in: enable the `auth` feature for account registration, JWT-based login, and wallet ownership enforcement.

---

For runnable examples of all four Issuer2 offer contracts, both grants, explicit copies and
deferred resumption, see [Issuer2 offers through Wallet2](examples/issuer2-batch.md).

## Production deployment

Wallet API v2 ships with email/password authentication, JWT sessions, and wallet ownership checks. Docker Compose enables `auth` with a demo signing key; the standalone sample leaves `auth` disabled. If using built-in accounts, enable `auth`, provision a JWT signing key through your secret manager, and set a short `tokenExpiry`. The built-in logout does not invalidate issued JWTs; add server-side revocation if you need immediate invalidation.

Apply the [shared deployment controls](../README.md#production-deployment) and complete these wallet-specific steps:

- **Protect wallet data and keys.** Keep `wallet2-persistence` enabled. Use a durable volume for SQLite on a single node, or a protected PostgreSQL database for multiple replicas. Encrypt storage and backups, restrict database access, and test restores of keys, credentials, DIDs, and ownership links together with accounts. Software private keys can be stored in the wallet database. If non-exportable keys are required, integrate a compatible managed key backend for wallet keys; the JWT signing configuration is separate.
- **Control signup and sensitive operations.** Decide whether to expose `/auth/register`. Apply rate limits and abuse protection to registration, login, and costly wallet operations. Provide account recovery and deletion procedures. If you use your own authentication layer, enforce wallet ownership there and keep global named-store routes private.
- **Configure trust and outbound access.** Set `publicBaseUrl` in [`wallet-service.conf`](config/wallet-service.conf) to the deployed HTTPS URL. In `clientIdTrust`, configure the verifier trust anchors or registered clients your ecosystem uses and remove demo trust material. To accept credentials only from issuers your trust registry lists, set `issuanceTrust.trustRegistry`; it is off by default. With it on, a credential is stored only when its signing key is the leaf key of an X.509 chain it carries (`x5c`, or the mdoc `x5chain`) and the registry trusts that chain for the role its credential type requires. An issuer that names a DID passes when the `x5c` leaf holds the DID's key; without such a chain its credentials are rejected. The wallet follows URLs in offers and presentation requests, so keep the [outbound fetch guard](config/network-fetch-guard.conf) restrictive. Review the origins and redirects used by your wallet frontend.
- **Protect holders' data.** Have your frontend show what will be shared and get the holder's approval before sending a presentation. Keep credentials, private key material, and login tokens out of logs and traces. Define how to export or delete wallet data and how long backups retain it.

Before launch, test account isolation and a complete receive-and-present flow, including access to the same wallet and credentials after a restart or restore.

With `auth` and `wallet2-persistence` enabled, Wallet2 stores account IDs, email identifiers, and password hashes in the same database as wallet ownership. Startup adds the account tables to an existing database and keeps each wallet linked to its original account ID. Older versions held logins only in memory, so the database contains no email or password hash to restore them. Registering the same email creates a new account ID, and the original wallets stay linked to the original ID.

### Hosted demo reset

The public demo at `wallet2.demo.walt.id` uses a [weekly SQLite reset](k8s/demo-reset/README.md).
Use synthetic data only. The reset is separate from the application deployment and is not
installed by Docker Compose, Helm or the development manifests.

## Request validation

Wallet routes resolve exact wallet and resource IDs and enforce ownership when authentication is enabled. Unknown keys and DIDs return 404, including when setting a default. IDs are not treated as patterns or templates.

`POST /wallet` accepts an omitted body or `{}` for a default wallet. A supplied malformed body returns 400 and creates no wallet. For DID imports, send `document` as a string containing a JSON object. The response returns the parsed object. Invalid JSON and non-object values return 400 without storing a replacement document. Request models and the credential, key and protocol handlers validate their respective inputs on the server.

JSON error messages may contain the rejected value. Browser clients must render messages as text rather than inserting them as HTML or templates.

## Features

| Area                             | Capability                                                                                                           |
|----------------------------------|----------------------------------------------------------------------------------------------------------------------|
| **Wallet lifecycle**             | Create / get info / list / delete wallets; wallets have independent key, credential, and DID stores                  |
| **Key management**               | Generate (Ed25519, secp256r1, secp256k1, RSA), import from JWK, list, get, delete                                    |
| **DID management**               | Create (`did:key`, `did:jwk`, `did:web`, …), import, list, get, delete                                               |
| **OID4VCI 1.0 - full flow**      | Single `POST /credentials/receive` call: resolve offer → token → proof-of-possession → credential                    |
| **OID4VCI 1.0 - isolated steps** | `resolve-offer`, `request-token`, `sign-proof`, `fetch-credential`, `reject`, `authorization-url`, `exchange-code`, `deferred` |
| **OID4VP 1.0 / DCQL**            | `POST /credentials/present` (full flow); isolated `resolve-request`, `match-credentials-from-store`                  |
| **Credential store**             | Import raw credentials, list (metadata), get, delete; formats: SD-JWT VC, JWT VC JSON, mdoc                          |
| **Named stores**                 | Create independently-named key/credential/DID stores, reference them when creating wallets                           |
| **Shared stores**                | Multiple wallets can share a single named credential store                                                           |
| **Static-key wallet**            | Wallet configured with an embedded key JWK - no key-store required                                                   |
| **Auth (optional)**              | Account register/login (email+password), JWT sessions, wallet ownership enforcement, multi-account isolation         |
| **Persistence (optional)**       | SQLite (default) or Postgres via Exposed; in-memory when disabled                                                    |
| **OpenAPI / Swagger**            | Full OpenAPI 3 spec at `/swagger/index.html`                                                                         |

---

## Quick start

### 1. Build from source

```bash
# From the repository root
./gradlew :waltid-services:waltid-wallet-api2:run
```

The service starts on **port 7005** by default (configured in `config/web.conf`).

```bash
# Verify it's running
curl http://localhost:7005/wallet
# → []
```

### 2. Build a runnable fat-JAR

```bash
./gradlew :waltid-services:waltid-wallet-api2:buildFatJar
```

```bash
java -jar waltid-services/waltid-wallet-api2/build/libs/waltid-wallet-api2-all.jar
```

---

## Docker

### Build the image

The project uses the **Ktor Gradle Docker plugin** (`io.ktor.plugin`) with `jib` under the hood. Two Gradle tasks build the Docker image:

```bash
# Build a tarball of the image (does not require a running Docker daemon)
./gradlew :waltid-services:waltid-wallet-api2:buildImage

# Build and load directly into the local Docker daemon  ← recommended for local use
./gradlew :waltid-services:waltid-wallet-api2:publishImageToLocalRegistry
```

The resulting image is tagged `waltid/wallet-api2:<version>` and `waltid/wallet-api2:latest`.

```bash
docker images | grep wallet-api2
# waltid/wallet-api2   latest   ...   457MB
```

### Run with Docker

The service needs its `config/` directory mounted because it contains the required `wallet-service.conf` (the `publicBaseUrl`) and feature-flag configuration:

```bash
docker run --rm \
  -p 7005:7005 \
  -v "$(pwd)/waltid-services/waltid-wallet-api2/config:/waltid-wallet-api2/config" \
  waltid/wallet-api2:latest
```

> **Port note:** `web.conf` sets `webPort = 7005`. The Ktor plugin's Docker port mapping is 4000→4000 (used for `runDocker`); when running manually with `docker run` use `-p 7005:7005` to match `web.conf`.

#### With SQLite persistence

The default `config/_features.conf` already enables `wallet2-persistence`. Mount a data directory so the SQLite file survives container restarts:

```bash
mkdir -p wallet2-data

docker run --rm \
  -p 7005:7005 \
  -v "$(pwd)/waltid-services/waltid-wallet-api2/config:/waltid-wallet-api2/config" \
  -v "$(pwd)/wallet2-data:/waltid-wallet-api2/data" \
  waltid/wallet-api2:latest
```

#### With Postgres

Place a custom `wallet2-persistence.conf` in your mounted config directory. Set `WALLET2_DB_USERNAME` and `WALLET2_DB_PASSWORD` in the environment that launches Docker.

```hocon
jdbcUrl = "jdbc:postgresql://db:5432/wallet2"
driverClassName = "org.postgresql.Driver"
username = "${WALLET2_DB_USERNAME}"
password = "${WALLET2_DB_PASSWORD}"
```

```bash
docker run --rm \
  -p 7005:7005 \
  -v "$(pwd)/my-config:/waltid-wallet-api2/config" \
  -e WALLET2_DB_USERNAME -e WALLET2_DB_PASSWORD \
  --network my-net \
  waltid/wallet-api2:latest
```

#### With auth enabled

Auth is disabled by default. The shipped `config/auth.conf` contains a P-256 JWK template with
placeholder key values. Replace `x`, `y` and `d` with your own private JWK before adding `auth` to
`enabledFeatures` in `_features.conf`. Keep the signing key private and shared across service replicas.

Alternatively, configure a crypto2 `StoredKey` in `auth.conf`:

```hocon
# config/_features.conf
enabledFeatures = [
    auth
    wallet2-persistence
]

# config/auth.conf
signingStoredKey = """{"kind":"software","version":1,"id":"...","spec":{...},"usages":["SIGN","VERIFY"],"material":{...}}"""
tokenExpiry = "PT24H"
```

`signingStoredKey` is an encoded crypto2 `StoredKey` and is a complete configuration on its own. It is
the only way to run auth off a managed (KMS/HSM) key: pass a `CryptoRuntime` carrying the matching
`ManagedKeyProvider` to `configureWallet2Auth`, since the default runtime only has software providers.
The JWS algorithm is derived from the `StoredKey`.

The legacy alternative is a waltid-crypto JWK:

```hocon
signingKey = { type = "jwk", jwk = { kty = "EC", crv = "P-256", x = "...", y = "...", d = "..." } }
```

It is migrated to crypto2 in memory at startup and `auth.conf` is never rewritten. Setting both is the
migration configuration: they must describe the same signing and verification key, `signingStoredKey`
takes precedence, and malformed or mismatched values fail startup without legacy fallback. At least one
of the two is required.

---

## Usage examples

All examples assume the service is running on `localhost:7005`.

### Wallet lifecycle

```bash
# Create a wallet (auto-creates one in-memory key, credential, and DID store)
curl -s -X POST http://localhost:7005/wallet \
  -H "Content-Type: application/json" -d '{}'
# → {"walletId":"9bbbc42d-..."}

WALLET_ID="9bbbc42d-..."

# List all wallets
curl http://localhost:7005/wallet
# → ["9bbbc42d-..."]

# Get wallet info (shows attached store counts)
curl http://localhost:7005/wallet/$WALLET_ID
# → {"walletId":"...","keyStoreCount":1,"credentialStoreCount":1,"hasDidStore":true,...}

# Delete a wallet
curl -X DELETE http://localhost:7005/wallet/$WALLET_ID
```

### Key management

```bash
# Generate an Ed25519 key
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/keys/generate \
  -H "Content-Type: application/json" -d '{"keyType":"Ed25519"}'
# → {"keyId":"v_CW0x...","keyType":"Ed25519"}

KEY_ID="v_CW0x..."

# Generate a P-256 key
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/keys/generate \
  -H "Content-Type: application/json" -d '{"keyType":"secp256r1"}'

# Import a key from waltid JWK format {"type":"jwk","jwk":{...}}
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/keys/import \
  -H "Content-Type: application/json" \
  -d '{"key":{"type":"jwk","jwk":{"kty":"OKP","crv":"Ed25519","x":"...","d":"..."}}}'

# List keys
curl http://localhost:7005/wallet/$WALLET_ID/keys

# Delete a key
curl -X DELETE http://localhost:7005/wallet/$WALLET_ID/keys/$KEY_ID
```

### DID management

```bash
# Create a did:key from an existing key
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/dids/create \
  -H "Content-Type: application/json" \
  -d "{\"method\":\"key\",\"keyId\":\"$KEY_ID\"}"
# → {"did":"did:key:z6Mk...","document":{...}}

# Create a did:jwk
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/dids/create \
  -H "Content-Type: application/json" \
  -d '{"method":"jwk"}'

# List DIDs
curl http://localhost:7005/wallet/$WALLET_ID/dids
```

### Receive credentials (OID4VCI 1.0)

#### Full flow - one call

```bash
# offerUrl from a QR code / deep link
OFFER_URL="openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example.com%2Foffer%2Fabc"

curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive \
  -H "Content-Type: application/json" \
  -d "{\"offerUrl\":\"$OFFER_URL\"}"
# → {"credentialIds":["3f2a..."],"deferredTransactionIds":{}}
```

Or supply the offer JSON directly (no network fetch):

```bash
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive \
  -H "Content-Type: application/json" \
  -d '{
    "offerJson": {
      "credential_issuer": "https://issuer.example.com",
      "credential_configuration_ids": ["pid_sd_jwt"],
      "grants": {
        "urn:ietf:params:oauth:grant-type:pre-authorized_code": {
          "pre-authorized_code": "abc123"
        }
      }
    }
  }'
```

#### Step-by-step (isolated steps)

```bash
# Step 1: Resolve the offer - returns grant/endpoints plus issuer display and offered-credential metadata
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/resolve-offer \
  -H "Content-Type: application/json" \
  -d "{\"offerUrl\":\"$OFFER_URL\"}"

# Step 2: Request an access token
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/request-token \
  -H "Content-Type: application/json" \
  -d '{
    "tokenEndpoint": "https://issuer.example.com/token",
    "credentialIssuer": "https://issuer.example.com",
    "preAuthorizedCode": "abc123"
  }'

ACCESS_TOKEN="..."

# Step 3 (only when nonceEndpoint is advertised): obtain a fresh proof nonce
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/request-nonce \
  -H "Content-Type: application/json" \
  -d '{"credentialIssuer":"https://issuer.example.com"}'

C_NONCE="..."

# Step 4: Sign a proof of possession; omit nonce when request-nonce returned null
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/sign-proof \
  -H "Content-Type: application/json" \
  -d "{\"issuerUrl\":\"https://issuer.example.com\",\"nonce\":\"$C_NONCE\",\"keyId\":\"$KEY_ID\"}"

PROOF_JWT="..."

# Step 5: Fetch the credential
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/fetch-credential \
  -H "Content-Type: application/json" \
  -d "{
    \"credentialEndpoint\": \"https://issuer.example.com/credential\",
    \"accessToken\": \"$ACCESS_TOKEN\",
    \"credentialConfigurationId\": \"pid_sd_jwt\",
    \"proofJwt\": \"$PROOF_JWT\"
  }"

# Optional: reject a credential fetched with storeInWallet=false
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/reject \
  -H "Content-Type: application/json" \
  -d "{
    \"notificationId\": \"$NOTIFICATION_ID\",
    \"accessToken\": \"$ACCESS_TOKEN\",
    \"credentialIssuerBaseUrl\": \"https://issuer.example.com\"
  }"
```

#### Auth-code grant (isolated)

```bash
# Generate a redirect with S256 PKCE on the wallet that will complete the exchange
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/authorization-url \
  -H "Content-Type: application/json" \
  -d "{\"offerUrl\":\"$OFFER_URL\",\"usePkce\":true}"
# → {"authorizationUrl":"https://issuer.example.com/authorize?...","codeVerifier":"...","state":"...","credentialIssuerBaseUrl":"https://issuer.example.com"}

# Open authorizationUrl. Verify the exact redirect, state and expected server.
# Require one matching iss on a shared redirect. Complete on this wallet within ten minutes.
# If you started login independently, exchange directly with the original server.

# Step 2: Exchange the authorization code for an access token
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/exchange-code \
  -H "Content-Type: application/json" \
  -d '{
    "credentialIssuerBaseUrl": "https://issuer.example.com",
    "code": "<code-from-redirect>",
    "codeVerifier": "<pkce-verifier>",
    "redirectUri": "openid://"
  }'
# → {"accessToken":"..."}

# Step 3 (only when nonceEndpoint is advertised): obtain a fresh proof nonce
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/receive/request-nonce \
  -H "Content-Type: application/json" \
  -d '{"credentialIssuer":"https://issuer.example.com"}'
# → {"nonce":"..."}; when no endpoint is advertised, proof JWTs omit the nonce claim
```

### Present credentials (OID4VP 1.0 / DCQL)

```bash
REQUEST_URL="openid4vp://authorize?client_id=verifier&request_uri=..."
HOLDER_DID="did:key:z6Mk..."

# Full flow - one call
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/present \
  -H "Content-Type: application/json" \
  -d "{\"requestUrl\":\"$REQUEST_URL\",\"did\":\"$HOLDER_DID\"}"
```

#### Credential matching before presentation

```bash
# Find which stored credentials match a DCQL query (useful for wallet picker UIs)
curl -s -X POST http://localhost:7005/wallet/$WALLET_ID/credentials/present/match-credentials-from-store \
  -H "Content-Type: application/json" \
  -d '{
    "dcqlQuery": {
      "credentials": [{
        "id": "pid",
        "format": "dc+sd-jwt",
        "meta": {"vct_values": ["eu.europa.ec.eudi.pid.1"]},
        "claims": [{"path": ["given_name"]}, {"path": ["family_name"]}]
      }]
    }
  }'
# → {"matchedQueryIds":["pid"],"matchCount":1,"matchedCredentialIds":{"pid":["3f2a..."]}}
```

### Named stores (multi-wallet)

```bash
# Create a shared credential store
curl -s -X POST http://localhost:7005/stores/credentials/shared-store

# Create two wallets that share it
WALLET_A=$(curl -s -X POST http://localhost:7005/wallet \
  -H "Content-Type: application/json" \
  -d '{"credentialStoreIds":["shared-store"]}' | python3 -c "import sys,json; print(json.load(sys.stdin)['walletId'])")

WALLET_B=$(curl -s -X POST http://localhost:7005/wallet \
  -H "Content-Type: application/json" \
  -d '{"credentialStoreIds":["shared-store"]}' | python3 -c "import sys,json; print(json.load(sys.stdin)['walletId'])")

# Credentials imported via wallet-A are visible from wallet-B (shared store)
```

### Authentication (when `auth` feature is enabled)

Registration requires a valid email address and a non-blank password of at least 8 characters.
Invalid registration input returns `400 Bad Request` before an account is created.

```bash
# Register
curl -s -X POST http://localhost:7005/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"alice@example.com","password":"hunter2!"}'

# Login
TOKEN=$(curl -s -X POST http://localhost:7005/auth/emailpass \
  -H "Content-Type: application/json" \
  -d '{"email":"alice@example.com","password":"hunter2!"}' \
  | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")

# All wallet routes require the token when auth is enabled
curl -H "Authorization: Bearer $TOKEN" http://localhost:7005/wallet

# Wallets created while authenticated are owned by the account
curl -s -X POST http://localhost:7005/wallet \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{}'
```

---

## Configuration

All configuration files live in `config/` and are loaded automatically at startup. Mount the directory when running in Docker.

| File                       | Purpose                                                       |
|----------------------------|---------------------------------------------------------------|
| `_features.conf`           | Feature flags: `auth`, `wallet2-persistence`, `dev-mode`      |
| `dev-mode.conf`            | Development-mode settings, including DID Web HTTP resolver support |
| `wallet-service.conf`      | `publicBaseUrl` - the external URL of this service (required) |
| `wallet2-persistence.conf` | JDBC URL + driver for SQLite or Postgres                      |
| `web.conf`                 | `webHost` + `webPort` (default `0.0.0.0:7005`)                |

### Feature flags

```hocon
# config/_features.conf
enabledFeatures = [
    # auth                  - enable account register/login + wallet ownership
    wallet2-persistence     # enable SQL persistence (SQLite default)
    # dev-mode              # load dev-mode.conf overrides
]
```

### Minimal required config

```hocon
# config/wallet-service.conf
publicBaseUrl = "https://wallet.example.com"
```

---

## Architecture

```
waltid-wallet-api2 (this service)
    ├── Main.kt                        - entry point, feature flag wiring
    ├── OSSWallet2Service.kt           - pluggable WalletResolver + named store registry
    ├── config/                        - HOCON configuration files
    └── depends on:
        ├── waltid-openid4vc-wallet-server  - all HTTP route handlers (compatible with Enterprise for easy later upgrading)
        │   └── Wallet2RouteHandler         - /wallet, /keys, /dids, /credentials, ...
        ├── waltid-openid4vc-wallet         - core logic: WalletIssuanceHandler, WalletPresentationHandler
        └── waltid-openid4vc-wallet-persistence  - Exposed-based SQLite/Postgres stores
```

The route handlers and core logic live in the **library** layer, not in this service - both the OSS service and the Enterprise stack point at the same libraries. Adding the `waltid.ktordocker` Gradle plugin is all that's needed to get Docker build/push support.

---

## API reference

Full interactive OpenAPI docs are available at **`http://localhost:7005/swagger/index.html`** when the service is running.

Key endpoint groups:

| Group                     | Base path                                                                |
|---------------------------|--------------------------------------------------------------------------|
| Wallet Management         | `GET/POST /wallet`, `GET/DELETE /wallet/{walletId}`                      |
| Key Management            | `/wallet/{walletId}/keys/...`                                            |
| DID Management            | `/wallet/{walletId}/dids/...`                                            |
| Credentials               | `/wallet/{walletId}/credentials/...`                                     |
| Issuance (OID4VCI 1.0)    | `/wallet/{walletId}/credentials/receive/...`                             |
| Presentation (OID4VP 1.0) | `/wallet/{walletId}/credentials/present/...`                             |
| Named Stores              | `GET/POST /stores/{keys,credentials,dids}/...`                           |
| Auth (optional)           | `/auth/register`, `/auth/emailpass`, `/auth/logout`, `/auth/account/...` |

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../assets/walt-banner.png" alt="walt.id banner" />
</div>

## Registration certificate trust

Set `clientIdTrust.registrationCertificates.trustAnchors` to registrar PEM certificates and `subjects` to authenticated client ID -> registered semantic identifier mappings in `wallet-service.conf`. Registrar trust is separate from `x509TrustAnchors`. A supplied registration is checked before credential selection; requests without one retain their current behavior. See the [wallet protocol guide](../../waltid-libraries/protocols/waltid-openid4vp-wallet/README.md#relying-party-registration-checks) for identity binding, scopes and status handling.
