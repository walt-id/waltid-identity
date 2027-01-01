<div align="center">
 <h1>Credential Issuance & Verification Portal</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Web application for interactive Verifiable Credential issuance and verification flows</p>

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

This portal integrates two core walt.id services to provide an interactive credential lifecycle demo:

- **Issuer API2** (`NUXT_PUBLIC_ISSUER_BASE`): Issues verifiable credentials to wallets (OpenID4VCI)
- **Verifier API2** (`NUXT_PUBLIC_VERIFIER_BASE`): Requests and verifies credentials from wallets (OpenID4VP)
- **Wallet** (`NUXT_PUBLIC_WALLET_URL`): End-user wallet for receiving and presenting credentials

The portal acts as a frontend that orchestrates these services to demonstrate credential issuance and verification flows, with real-time event streaming via SSE.

## Main Purpose

This portal enables users to:

- **Issue Credentials**: Create credential offers using custom JSON payloads and send them to wallets via OpenID4VCI (QR / deep link or Digital Credentials API)
- **Select a profile** from the selected wallet’s issuer and inspect its read-only definition.
- **Verify Credentials**: Request credential presentations from wallets using OpenID4VP (including Digital Credentials API flows)
- **Load examples** for the selected issuer or verifier.
- **Read the Docs**: Jump to the relevant Issuer/Verifier API docs from each tab
- **Monitor Events**: Watch real-time protocol events stream in as wallets interact with the portal
- **Test Flows**: Test end-to-end credential issuance and verification workflows

## Try It Out

**Live Demo**: Visit [portal2.demo.walt.id](https://portal2.demo.walt.id) to see it in action.

**Quickstart Guide**: Follow our [5-minute quickstart guide](https://docs.walt.id/community-stack/home/quickstart-5-min) for a walkthrough of the credential flows.

## Key Concepts

### Credential Issuance Flow

1. **Edit the offer** by choosing a credential type and offer options. Advanced mode also lets you edit the offer JSON.
2. **Create Offer**: Portal calls the Issuer API to generate a credential offer
3. **Deliver to wallet** using one of:
   - **QR / deep link**: A QR code is displayed for the wallet to scan (enter PIN if required)
   - **Digital Credentials API**: The portal enriches the offer with issuer/AS metadata and calls `navigator.credentials.create` with protocol `openid4vci-v1` to engage a wallet (Chrome may show a proximity QR).
4. **Monitor Events**: Real-time SSE events show each issuer step (`requested_token`, `generated_mdoc`, `issuance_status`, etc.)
5. **Wallet Receives**: User accepts the credential in their wallet

#### Digital Credentials API issuance requirements

Chrome 155 and later support issuance from a secure context (HTTPS or localhost). Use a compatible Android wallet on the same device or scan Chrome’s cross-device QR code with an Android device. The browser hands the offer to the wallet, which completes issuance with the issuer. [Chrome issuance guide](https://developer.chrome.com/blog/digital-credentials-api-issuance)

In Simple view, selecting Digital Credentials API fixes **Quantity** at **Single** and **Collection** at **Instant**. Returning to QR / deep link restores the previous issuance choices. The EUDI Reference Wallet receives issuance offers by QR / deep link and uses DC API for presentation. [EUDI wallet DC API protocols](https://github.com/eu-digital-identity-wallet/eudi-lib-android-wallet-core/blob/main/DIGITAL_CREDENTIAL_API.md#supported-protocols)

#### When the browser rejects a handoff

[Google confirmed a Play services issue](https://issues.chromium.org/issues/581467761#comment4) that can cause Chrome to reject a cross-device handoff after issuance succeeds. Portal2 logs the browser callback separately and keeps listening for issuer events. Check the wallet separately to confirm storage.

For Community issuers, Portal2 also checks the same session every two seconds for up to 30 seconds.

- A final issuer status takes precedence. If polling finishes first, the result log includes the available status reason and protocol error.
- If the outcome is still unknown, **Check issuance again** repeats the lookup without creating another offer.
- If the browser clock is past the offer deadline, Portal2 stops automatic polling and keeps listening for issuer events. Each click on **Check issuance again** fetches the session once, even if the event stream is unavailable.

### Credential Verification Flow

1. **Edit Payload**: Select a Swagger example or write a custom JSON verification request
2. **Create Session**: Portal calls the Verifier API to generate an authorization request
3. **Scan QR Code** or complete a **Digital Credentials API** verification session
4. **Monitor Events**: Real-time SSE events show each step of the presentation exchange
5. **View Results**: Verified claims are extracted and displayed after a successful presentation

## Usage

### Environment Configuration

Create a `.env` file to connect to dependency services:

```text
NUXT_PUBLIC_ISSUER_BASE=http://localhost:7005
# Optional server-only issuer address. When set, Portal2 returns /issuer-api
# URLs for browser metadata, session checks and event streams.
# NUXT_ISSUER_PROXY_TARGET=http://caddy:7005
NUXT_PUBLIC_VERIFIER_BASE=http://localhost:7004
NUXT_PUBLIC_WALLET_URL=http://localhost:7101
NUXT_VERIFIER_PROXY_TARGET=

NUXT_PID_GERMAN_KEY_JWK=
NUXT_PID_GERMAN_X5C=
NUXT_PID_GERMAN_CLIENT_ID=
NUXT_PID_GERMAN_VERIFIER_INFO=
NUXT_PID_FRANCE_KEY_JWK=
NUXT_PID_FRANCE_X5C=
NUXT_PID_FRANCE_CLIENT_ID=
NUXT_PID_EUDI_REF_KEY_JWK=
NUXT_PID_EUDI_REF_X5C=
NUXT_PID_EUDI_REF_CLIENT_ID=
```

Portal2 calls the issuer and verifier management routes from the browser. Add its origin to `corsAllowedOrigins` in the `web.conf` of both services, for example `["*", "http://localhost:3000"]`. Docker Compose already does this.

For signed PID wallet requests in Simple and Advanced mode, Portal2 loads the verifier signing material server-side from the `NUXT_PID_*` variables:

- `NUXT_PID_*_KEY_JWK`: raw JWK or `{ "type": "jwk", "jwk": ... }`
- `NUXT_PID_*_X5C`: JSON array of certificates, or a single certificate
- `NUXT_PID_*_CLIENT_ID`: wallet-specific client ID
- `NUXT_PID_GERMAN_VERIFIER_INFO`: JSON array of verifier metadata

Supply those values through the server environment using a local `.env` during development or a Kubernetes secret for deployments. If `NUXT_VERIFIER_PROXY_TARGET` is unset, the create route uses `NUXT_PUBLIC_VERIFIER_BASE` when it is an absolute URL.

The header wallet selector chooses which issuer and verifier policy the portal uses. **walt.id** uses the community issuer and an unsigned verification request. **EUDI Reference Wallet**, **France Identité**, **d-you**, and **Valera** use separate Enterprise issuer services. Credential cards are loaded from that issuer’s metadata. Offer creation, issuance events, and verification creation go through portal2. The browser sends a wallet id and does not receive issuer keys, verifier keys, or the Enterprise API token.

In Advanced mode, **walt.id** loads Community profiles from `/issuer2/profiles`, profile details and Swagger examples. For Enterprise wallets, both modes use the selected issuer’s `credential_configurations_supported` entries. Provision each issuance profile under its configuration ID. Advanced mode keeps signing material on the issuer and lets you edit offer options such as authorization and expiry. Deferred offers require support from both the wallet and issuer. Switching wallets clears the offer draft. France Identité supports verification only.

```text
NUXT_ES_BASE_URL=
NUXT_ES_EMAIL=
NUXT_ES_PASSWORD=
NUXT_ES_EUDI_REF_ISSUER_TARGET=
NUXT_ES_FRANCE_IDENTITE_ISSUER_TARGET=
NUXT_ES_DYOU_ISSUER_TARGET=
NUXT_ES_VALERA_ISSUER_TARGET=
```

`NUXT_ES_EMAIL` and `NUXT_ES_PASSWORD` stay on the portal2 server. It signs in at `{NUXT_ES_BASE_URL}/auth/account/emailpass` and sends the returned session token as `Authorization: Bearer`. Leave the Enterprise values empty until `scripts/provision-enterprise-demo.sh` has created the issuer services. That script reads `ES_ADMIN_TOKEN` and does not print it. On the public demo, organization creation is disabled, so the script creates a dedicated tenant in `ES_ORGANIZATION` (default `waltid`).

Hosted portal2 reads the same names from the `portal2-enterprise-secret` Kubernetes secret. `NUXT_ES_VALERA_ISSUER_TARGET` is optional for deployment. Until it is set, selecting Valera for issuance reports that its issuer is not configured. Manual branch deploys create that secret from `PORTAL2_ENTERPRISE_ENV_TEST`, a dotenv document that is not committed. Test and demo deployments use the secret already present in the cluster, alongside `portal2-pid-secret`.

### German sandbox interoperability

For d-you, Portal2 offers the PID credential types for verification only. The German sandbox requires a PID-provider entitlement that the demo issuer does not have. Other advertised credentials can still be issued. Default d-you PID-only requests authenticate the German sandbox PID provider list using its independently published list-signing certificate. Verifier2 uses the provider’s issuance and revocation services to authorize separate status-list signing CAs, while retaining signature and credential-status checks for both mdoc and SD-JWT PID. Explicit credential policies remain configurable. Update the pinned public certificate when the sandbox list signer rotates. For d-you PID-only presentation requests that contain an mdoc PID, Portal2 omits `mso_mdoc/certificate_profile` because the sandbox signing certificate currently lacks mandatory ETSI PID profile extensions. The other default VP checks and the configured credential policies remain in effect. Restore the certificate-profile check once the sandbox supplies a compliant certificate.

### Valera interoperability

Valera uses its own issuer for the mdoc and SD-JWT PID. Both include the nationality, expiry date, issuing authority and issuing country, which Valera requires. The setup script keeps the signer of an existing Valera `pid-mdoc` profile when it has both an `issuerKeyId` and an `x5Chain`. Otherwise it reuses the signer of the EUDI Reference `pid-mdoc` profile. If neither is complete, it skips the Valera issuer. Configure the EUDI Reference signer, then rerun the script. Verification reuses the `NUXT_PID_EUDI_REF_*` values. For Valera PID-only presentation requests that contain an mdoc PID, Portal2 omits `mso_mdoc/certificate_profile` because the EUDI test CA certificate that signs the demo PID has no `qcStatements` extension and only an HTTPS CRL distribution point, where the ETSI PID profile requires HTTP or LDAP. The other default checks remain in effect. Restore the check once the issuer uses a compliant certificate.

Batch, deferred and DC API flows are not offered because they have not been tested with Valera.

### Batch and deferred issuance in Simple view

Select a credential card and choose **Issue**. **Quantity** defaults to **Single**. For QR / deep link delivery, choose **Batch** when the issuer advertises a batch size greater than one and the credential and wallet support holder-bound copies. The offer contains one credential configuration. The wallet requests a copy for each distinct holder key in a single Credential Request.

For the walt.id Wallet, choose a suggested count, open the web wallet and confirm or adjust it during review. When scanning a QR code, choose the count in the wallet if it offers that choice. EUDI Reference Wallet and d-you apply their own key policies. The Enterprise demo provisioning script configures batch support on both issuers.

For QR / deep link delivery, **Collection** defaults to **Deferred** for a supported wallet when the issuer advertises a deferred endpoint. Otherwise it defaults to **Instant**. Choose **Instant** to issue immediately. For **Deferred**, keep the portal result open, claim the offer in the wallet, then select **Approve issuance**. The wallet can collect after its polling interval. Either timing works with a single credential or a batch.

### Development

1. **Install dependencies**:

```bash
npm install
```

2. **Run development server**:

```bash
npm run dev
```

The application will be available at `http://localhost:3000`.

### Production Build

Build the application for production:

```bash
npm install
npm run build
npm start
```

### Docker

Build and run using Docker:

```bash
docker build -t waltid/portal2 -f waltid-applications/waltid-web-portal2/Dockerfile .
docker run -p 3000:3000 -i -t waltid/portal2
```

**Note**: When using Docker, ensure environment variables are set via `-e` flags or an `.env` file.

## Join the community

- Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
- Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
- Find more in-depth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../assets/walt-banner.png" alt="walt.id banner" />
</div>
