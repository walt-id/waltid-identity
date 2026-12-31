<div align="center">
<h1>walt.id Compose Wallet Demo</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Compose Multiplatform demo app for wallet SDK credential issuance and presentation.</p>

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

Compose Multiplatform demo app for the mobile wallet SDK. It demonstrates OpenID4VCI credential issuance, OpenID4VP credential presentation, platform-backed keys, and SQLDelight-backed wallet persistence on Android and iOS.

For setup, IDE guidance, and mobile integration test commands, see the [Mobile Wallet Development Guide](../../docs/mobile-wallet-development.md).

On iOS, Xcode embeds the Kotlin `sharedUI` framework for the Compose UI. The app and its Identity Document Provider extension link [`WalletSDKShared`](../../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md#choosing-swift-package-products) for native provider calls.

## Local wallet loading

Both demo hosts explicitly enable system picker registration. Android includes scalar claim
values for matching and the simple picker confirmation flow. It keeps the app icon and does
not download picker artwork. The iOS host publishes eligible mdoc identifiers and types.
The SDK leaves registration off by default.

The controller retries registration from the current store on unlock and foreground refresh.
This runs separately in the host's scope so platform failures do not hold up the wallet. Lock
cancels pending loading and registration. Wallet reset and signing-key replacement wait for
their cleanup before deleting data.
Android provider entry points still await their explicit registration step.

## Navigation and visual system

Home is the stable collection destination. Scan opens a scanner-first sheet with a reversible manual-input mode and a field-adjacent Paste control; links resolve automatically to the supported issuance or presentation flow. Android can also open an available system camera. Apple uses the embedded scanner because there is no supported standalone Camera-app launch contract.

On Android, scanned or pasted FIDO QR codes open the Google Play services FIDO handler after the scanner releases the camera. The app verifies Play Services authenticity and availability before sending the QR payload, without restricting the system's credential picker to this wallet. Malformed FIDO URL syntax and unavailable, untrusted or blocked handlers leave a recoverable scanner error. The system validates the bootstrap and request contents and owns credential/passkey selection and consent; it can reject a code after handoff, and opening it does not confirm a completed exchange. On iOS, FIDO codes show guidance to use Apple Camera or Code Scanner; direct in-app system handoff remains unavailable.

Reviews and details share one navigation host. Sheet navigation uses a short directional slide and fade-through while the host resizes to fit the destination; reduced motion removes movement. Local Close, protocol Decline/Reject and result Done remain separate actions. A sent presentation keeps its accurate result visible until Done returns to Home or the external caller. In-app offer decline returns to Home. Active reviews do not expose a generic Settings detour.

Decisions use text-first controls: a filled primary action, quiet secondary choices, and destructive color for irreversible confirmation. Meaningful Scan, Paste, Close and navigation icons remain. Operation feedback occupies the footer; trust, disclosure requirements and field validation stay with their context. Scroll content ends above the footer and keyboard, with material/blur and accessibility fallbacks. See the [design system](../waltid-wallet-demo-test-fixtures/design-system.md).

## Credential issuance

The shared Android/iOS offer review lets users select credential types and request copies up to the issuer's advertised limit. Each type defaults to one copy. Additional holder keys are created only after acceptance; the same selections are forwarded to pre-authorized and browser authorization flows and reused for a supported transaction-code retry.

Receiving uses full artwork for a single credential and compact rows for multiple types. Selection and copy controls appear only when they offer a choice; existing credential-information actions remain independent of selection. Information shows advertised definitions before issuance and actual values after receipt. See the shared [credential-information contract](../waltid-wallet-demo-test-fixtures/credential-information.md).

Saved credentials remain visible after a later failure or deferred response. Pending handles are restored when reopening the mobile wallet or reconnecting the browser to the same Wallet2 server wallet, and can be resumed individually. The browser uses the public deferred list/resume endpoints and opts into presentation status and metadata with `includeDetails=true`; the default list response retains its released wire shape. Durable server recovery requires OSS SQL persistence and store-backed holder keys. Copy counts apply to each authorized record of a selected type; the issuer determines which records are available.

The receive status summarizes saved credentials and pending targets. When a target fails,
it also shows the failed and not-attempted target counts. A target can yield multiple
copies, so pending/failed counts are not credential-copy counts. Mixed deferred-resume
outcomes refresh saved credentials and retain the remaining handles.

## Sharing credentials

Check who will receive the reply. Expand the verifier to inspect the full address and
request details. A refusal or error can identify the request even when it contains no
credentials. Close the request to leave without replying. The browser marks encryption
as unknown when the server omits it.

On Android and iOS, the review groups mdoc fields with the same retention intent.
When the verifier gives no retention information, the details say so.
If the verifier also asks for a signed ID token, the review includes the exact identifier and
signing key reference or public key. Reusing that identity can link presentations. Changing
the selection or a reviewed advisory requires a fresh decision.

### Android Digital Credentials providers

The create and share activities use the same compact review content as the app. A retained request
model owns the SDK session, selection and consent preparation across activity recreation. Browser
returns are matched against the registered state and redirect before being claimed; an unrelated or
duplicate callback cannot consume another request. Process restoration does not automatically replay
an interrupted remote operation.

Android shows a wallet review after Credential Manager by default. In the demo’s developer settings,
**Skip wallet review** submits the default selection for OpenID4VP and ISO 18013-7 Annex C. The
selection can include information the picker did not display, such as a sign-in identifier.
Invalid selections, reader policy and signing requirements still apply, including fresh biometric
approval for supported payments. The demo permits anonymous or untrusted Annex C readers and
rejects invalid signatures.

If a signed or multisigned OpenID4VP request has a missing or invalid `typ` header, the wallet
can offer **Notify verifier** and **Dismiss**. Check the origin supplied by Credential Manager.
The wallet could not authenticate the request. **Notify verifier** returns only `invalid_request`
through Credential Manager. The caller can link this reply to the request. **Dismiss** cancels
the request, while **Back** returns to the picker. Neither sends a protocol response.
**Skip wallet review** never approves an error reply.

Create shows a receipt before returning to the caller. Saved credentials, pending work and failures
remain distinct; **Refresh** reads retained state, while a pending action resumes only when the SDK
reports it is safe. **Done** acknowledges the provider result. An issuance acknowledgment is not proof
that every offered credential was saved. If the host is lost after an operation starts, retained SDK
continuations are preserved for recovery in the wallet.

Provider tests combine deterministic request/lifecycle checks with a Google Play services emulator
lane. The latter exercises real activity recreation during transaction-code review and receipt display.
Use an isolated test wallet: the sharing E2E fixture provisions and replaces its own credentials.


## In-person presentation

The Android and iOS apps expose **Share nearby** from Home in a focused sheet for holder-side ISO mdoc
proximity presentation. The Wallet SDK remains the source of session, request, reader-authentication,
trust, disclosure, and terminal-state meaning; the shared Compose UI renders those facts and performs
only platform-owned permission, settings, lifecycle, screen-awake, and brightness actions.
Before creating a session, the Compose demo queries the SDK capabilities and offers an explicit action for any
runtime permission required by the selected proximity configuration. A permission that Android no
longer allows the app to request is shown as an explicit **Open app settings** action; returning from
Settings rechecks the selected configuration before session creation. Radio, power, and settings
remediation otherwise remains an explicit user action.

The sharing screen offers **Hold near the reader** and **Show QR code** for routes the SDK capability
snapshot reports as available. Opening this chooser creates no engagement or radio session. Selecting
one of the methods starts the timed engagement, including when only one method is available. On iOS,
choosing NFC opens the system presentation sheet once preparation finishes. It does not depend on the
optional short-lived presentment assertion. Switching between already prepared methods preserves the
session and payload. Once connecting starts, method controls disappear;
reader consent remains the focus, and the actual route is available under **Connection details**.
Completion shows the result and **Done**, without radio controls.

Start sharing in the wallet first on iPhone. If a reader drops the field during
its initial probe and the sheet stays open, bring the devices together again.

On Android, a reader can also start the flow by tapping an unlocked phone. If Android
asks which app to use, choose this wallet and tap again. Unlock the wallet if prompted.
Keep the verifier scan open and tap again once sharing is ready. A generic NDEF
selection can open the sharing screen. It cannot approve a request. If Android does
not route the tap to this wallet, use **Share nearby → Hold near the reader** first.

Permission setup explains the required action before opening an OS prompt. Users can skip optional
setup only when the SDK reports another complete route that can start. Returning from Settings rechecks
availability; declined permissions are not requested again automatically. QR visibility alone controls
temporary screen brightness, and the QR is hidden once connecting begins.

**Settings → Nearby sharing → Connection method** stores the connection profile. Changing it
before connection or approval replaces the open engagement and rechecks availability. The previous
QR and choices remain hidden until the new profile is ready. Connected exchanges and approved shares
keep their configuration. New presentations use the latest preference.

Automatic uses the available reader-compatible routes. Compatibility profiles narrow transfer to
Bluetooth or Wi-Fi Aware, or select provisional NFCv2 direct/handover modes. These choices stay in Settings.
Device support and permissions are checked at startup; NFCv2 retains its mandatory NFC channel.

**Approval** in Nearby sharing settings stores **Ask each time** (default) or
**Prepare sharing**, independently of the connection profile. The same choice is
available before connecting. The Prepare sharing control updates one saved preference, retained
for subsequent shares. Changing it before connection refreshes the engagement in
place; the previous QR is hidden until its replacement is ready. Changes made
during an exchange apply to the next presentation. Preparation first identifies a
named authenticated trusted reader and collects its request without sharing credentials. After the
connection closes, review the reader, purpose, retention and selected data, then
choose **Approve and get ready**. Several matching credentials require an explicit
choice. The verifier’s Driving licence preset requests the portrait, which the
wallet marks as required when requested. For names alone, omit the portrait
from the reader request. Decline ends the whole share. Missing required data
prevents approval and explains why another credential is needed.

The ready screen shows a cancellable 60-second, one-use approval and its scope.
Approval automatically reopens the previous engagement method when available.
The reader must start a fresh request; additional data, another reader or changed
purpose/retention requires another decision. While the Core NFC sheet owns the
screen, the SDK uses this review/reconnect flow even if NFC v2 has an alternate
bearer. Conventional handover permits connected review after the sheet closes. Only an actively owned NFC sheet exempts background cancellation.

Completion shows the locally shared selection and **Prepare another share** while
the recent request remains valid. Preparing again requires a new review and approval;
retry never reuses an armed approval. **Done** forgets the plan. Plans expire after
ten minutes, approvals after 60 seconds, and neither is persisted. Reader/key checks
remain in the SDK. A local receipt does not confirm the reader's verification result.

The current journey selects Bluetooth Low Energy, conventional NFC, and Wi-Fi Aware as alternative
retrieval methods. Capability and permission failures are explained during setup. Eligible Android API 33+
devices may advertise the NCS-SK-128 Wi-Fi Aware holder path after runtime permissions and radio
resources pass; iOS shows the precise unsupported result while retaining BLE/NFC fallback. The
journey displays Device Engagement as an accessible QR code and supports per-document credential and element selection,
shows reader-stated purpose and retention intent, and presents authentication scope, signature
validity, certificate-path, revocation, optional RICAL, and product-trust evidence as separate facts.
It requests fresh consent for repeated exchanges and restores temporary display changes on every exit
path. Raw engagement data is never exposed through accessibility labels.

QR rendering remains a demo-host concern rather than a Wallet SDK API. The shared Compose renderer
uses ZXing on Android and ZXing-C++ on iOS for Device Engagement only. It accepts bounded ASCII
`mdoc:` text, uses low error correction without ECI, and fails closed instead of truncating an
oversized payload. Compose iOS pins the resulting module fingerprint to the native SwiftUI renderer,
and both renderers add an exact four-module quiet zone.

This demo proves the wallet-side SDK integration. Wi-Fi Aware physical discovery/data-path/HTTP
interoperability, external reader interoperability, prolonged
reliability, and release qualification are tracked separately and must not be inferred from the demo.

The mobile settings screen exposes **Settings → Nearby sharing → Reader authentication** on Compose Android
and Compose iOS. It supports a permissive or trusted-reader-only policy, lists and removes configured
Reader CAs/RICAL providers, and imports DER, certificate-only PEM, or versioned walt.id JSON trust
bundles through the platform document picker. Every import is validated and previewed before an atomic
save to app-private storage; private keys and PKCS#12/PFX reader identities are deliberately rejected.
Each new proximity session freezes the current settings, so an active exchange cannot be reconfigured.

The ready screen prioritizes the full QR within the available space. **Prepare sharing** is a single
switch: off means review each request; on means review, approve, then reconnect. Selecting the mode
does not authorize disclosure. The same switch is available in Nearby sharing settings. Once armed,
the reader and expiry countdown stay visible, and **Approved data** opens the already reviewed
selection. Close is an accessible X in the task header. It requests cancellation only when the SDK permits it, waits for cleanup and returns to Home without another cancelled-result acknowledgement. Wallet-owned sheets fit their current content, growing to the available height and scrolling only
when needed. Connection options and detail pages resize the same sheet; Back and short outcomes shrink it again. Sheet navigation uses a 24 dp directional slide and fade-through over 300 ms, with a steady header and coordinated resizing. Back reverses the direction, RTL mirrors it, and reduced motion settles immediately. Short screens and larger text retain
scrolling for secondary controls; landscape places the QR beside the controls.

Review actions carry the identity of the displayed review. Each new review resets
holder choices and continuation. Selected permissions are offered explicitly; an optional
permission can be skipped only when the SDK reports a complete viable alternative route.
Terminal recovery creates a new single-use session.

## Signing key setup

PIN onboarding follows [WAL-1440](https://linear.app/walt-new/issue/WAL-1440/follow-up-on-wal-749): choose a four-digit PIN, then confirm it on a separate screen. Four underline positions with masked dots make the length visible. Matching confirmation saves the PIN and opens the available OS biometric prompt. Success enables biometric unlock; cancellation or failure offers Try again and Use PIN only. An unresolved choice survives restart and resumes after PIN verification. Back allows editing without committing a PIN. Choose, Confirm and Unlock share the same fixed four-digit validation; PIN verifier records are unchanged. See the [PIN interaction contract](../waltid-wallet-demo-test-fixtures/pin-onboarding.md). Signing-key setup starts with a summary of the default supported configuration. Create signing key needs one confirmation. **Signing key recovery**, **Key storage** and **Signing approval** each open a separate options page. **Done** returns to the summary without creating a key. A single supported option is shown as a fact. Customization retains a complete SDK-provided configuration, including changes required by the selected recovery/storage combination. The same summary rows show the active key in Settings, where immutable storage/signing policies are read-only and supported backup actions remain available. Only Create signing key or Restore signing key executes the selected option. The SDK revalidates the selected option before executing it.

Setup creates a signing key without a wallet DID. To keep an existing key and its associated DID, select its backup under **Signing key recovery** before creating a new key. Restoring a key does not restore credentials. A local save does not prove delivery to another device. Returning to the app refreshes the available choices.

On mobile, use **Import wallet data** during setup or **Settings → Wallet → Import and export** later. The encrypted file can move eligible credentials and history without the original signing key. Returning from import keeps available setup choices. Finish key setup before requesting a new PID or device-bound credential from its issuer. See the [transfer walkthrough](../mobile-e2e-fixtures/migration/README.md).

Android offers encrypted-cloud backup and device transfer separately. Cloud backup requires Google to report end-to-end encryption available. Device transfer is performed by a supported Android phone setup or migration flow, requires the source device and does not request a cloud copy. Hardware-required storage must pass the hardware check; Android Keystore without that requirement leaves the protection level to the platform.

On iOS, choose Without a backup under Create a new key to use Secure Enclave. Recoverable keys use Keychain or the encrypted wallet database because existing keys cannot be imported into Secure Enclave.

Settings → Signing key shows the storage policy, observed key protection, key origin, signing approval, and key backup status. The Technical details page shows the wallet DID, key ID, and public key (JWK), with copy controls. Nearby sharing groups sharing approval, connection methods, and reader authentication. Reader-trust imports are reviewed before saving; resets and removals require confirmation. On Android, the developer setting **Skip wallet review** controls the review after the system picker. On iOS, the wallet always shows the review with available credential status. Lock wallet and Reset wallet are on the Settings root. To replace a key or its signing policy, use Reset wallet and repeat setup. This removes local credentials.


The web demo uses account sign-in instead of a local PIN. Its Settings root retains Technical details, Sign out, and Reset wallet; device-only signing and sharing controls are hidden.

## Wallet Provider setup

After PIN confirmation, the fourth row of **Set up your wallet** offers **No Wallet Provider**, the deployment preset when configured, and **Add a Wallet Provider**. To add a provider, enter its display name, API origin, and `organization.tenant.service` path. Creating or restoring the signing key saves that choice per wallet and restores it for issuance links and Android Credential Manager. Resetting the wallet clears the choice and its session.

The service must support the [Wallet Units API](https://docs.walt.id/enterprise-stack/services/wallet-provider-service/wallet-units) and combined wallet-instance and key attestations (`wia_ka`). The provider assigns the wallet-unit ID. Selecting it does not activate a unit or sign you in.

For a named preset supply **all three** public values. A partial preset is unavailable. Custom entry works without build settings.

| Value | Android Gradle property | iOS launch environment or UserDefaults | Example |
| --- | --- | --- | --- |
| Display name | `walletProvider.displayName` | `WALLET_PROVIDER_DISPLAY_NAME` | Example Provider |
| API origin | `walletProvider.baseUrl` | `WALLET_PROVIDER_BASE_URL` | `https://provider.example` |
| Service | `walletProvider.servicePath` | `WALLET_PROVIDER_SERVICE_PATH` | `org.demo.wallet-provider` |

Loopback HTTP is available for local fixtures. On iOS, scheme environment variables apply only to launches that supply them. Use persistent public settings for normal launches. Changing a display name preserves the choice. Removing a preset or changing its destination requires explicit repair in **Settings → Wallet Provider**. Local credentials remain accessible. Repairing an existing signing key keeps the confirmed provider and session. During initial setup, **Edit Wallet Provider** preserves the draft session when you rename a custom provider and clears it when you change the origin or service path.

If authentication is required, obtain a short-lived session from the deployment. Enter the token without the `Bearer` prefix. Android keeps encrypted session data outside backups and protects it with Android Keystore. iOS uses device-only Keychain storage. Replace or remove the session in Settings. The next provider request reads the change. After a rejection, obtain a new offer. Never put a real session into the app build, test data or screenshots.

Use a fresh installation with storage, keys and App Groups separate from preview builds. A saved PIN alone cannot authorize issuance. If the choice is missing, confirm the destination or opt out in Settings. Explicitly clearing a session allows anonymous requests. Lost or unreadable session data stops the request until you save the session again.

The demo uses its issuer-specific test attesters for ITB and EUDI. Other issuers that require key attestation use the selected Wallet Provider. A failed attestation never switches services. See the [SDK examples](../../docs/mobile-wallet-development.md#wallet-provider) and [controlled issuance tests](../mobile-e2e-fixtures/README.md#wallet-provider).

## Automatic test key attestations

The Compose Android and iOS demos automatically select ITB/EUDI test key attestation when
issuer metadata requires it, including after wallet recreation. Ordinary issuance
uses its normal proof path. See the [shared demo attestation support](../waltid-wallet-demo-test-fixtures/key-attestation/README.md)
for the exact issuer allowlist, configuration, test reuse and assurance limits.

## Local wallet data

Android and iOS demo targets use the default managed encrypted local persistence. Wallet database files are SQLCipher-encrypted, and managed database keys live in platform-protected storage. Use **Settings → Reset wallet** for a holder-approved local reset. Uninstalling can leave Keychain items, shared data and external copies behind. See the [erasure procedure](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#close-or-erase-a-wallet) and [preview installation limits](https://docs.walt.id/community-stack/mobile-wallet/troubleshooting#install-or-upgrade).

The demo unlock PIN is stored separately as a salted PBKDF2-SHA256 verifier in app-private preferences. The PIN itself is never persisted.

The UI stays focused on the production default. Non-default persistence options, including provided database keys and custom stores, are documented and tested at the SDK layer.

## Whitelabel branding

The in-app title and Material3 colours (`primary`, `secondary`, `primaryContainer`, and their on-colours) live on `WalletDemoBranding` in `sharedUI`. Mobile hosts can pass a custom instance into `WalletDemoApp`. The web host uses the same tokens.

Launcher names stay in platform manifests: Android `app_name` in `androidApp/src/main/res/values/strings.xml`, and iOS `CFBundleDisplayName` in the app and document-provider `Info.plist` files.

### Web (built artefact)

A production or docker image reads `branding.json` next to `index.html` at runtime, so you can rebrand without rebuilding Wasm:

```json
{
  "appTitle": "walt.id Wallet",
  "primary": "#0573F0",
  "onPrimary": "#FFFFFF",
  "secondary": "#ADC6FF",
  "onSecondary": "#002E69",
  "primaryContainer": "#D8E2FF",
  "onPrimaryContainer": "#002E69"
}
```

Replace that file in the dist folder, or set the matching `WALLET_BRAND_*` environment variables on `wallet-demo-compose-web`. For local experiments, `localStorage.setItem("waltid.wallet.branding", '{ "appTitle": "Acme Wallet", "primary": "#112233" }')` overlays the same fields.

## Public demo backend defaults

Clean demo installs use the public walt.id demo profile endpoint for OpenID4VP transaction-data support:

```text
https://wallet2.demo.walt.id/transaction-data-profiles
```

Android builds can override it with `-PtransactionDataProfiles.url=...`. Compose iOS can override it with the `TRANSACTION_DATA_PROFILES_URL` launch environment variable or `UserDefaults` key.

## Target status

- Android and iOS are the supported mobile demo targets for wallet SDK issuance, presentation, platform-backed keys, and persistence.
- Web/Wasm is a custodial demo against **wallet-api2 with the `auth` feature enabled**. It uses email/password JWT auth (`POST /auth/register`, `POST /auth/emailpass`) and isolated wallet-api2 HTTP routes for receive/present. It does not run the mobile wallet SDK, platform keys, SQLDelight, DC API, BLE/NFC, in-person proximity, or PIN/biometrics.
- Production web wallet support still lives in `waltid-web-wallet` (wallet-api v1). This Compose web host is a no-install demo of the shared wallet UI.

## Web demo (wallet-api2)

The web demo uses holder DIDs independently of the mobile SDK settings. In open-source mode,
it reuses an existing DID or creates a `did:jwk` during setup. It also creates a `did:jwk` for
each new batch key. In Enterprise mode, it uses existing keys and DIDs from the linked stores.

The identity docker-compose profile serves the Compose web wallet at `http://localhost:7106` (Caddy) against
wallet-api2 on port 7006. Build the UI image locally, then start the stack:

```bash
cd docker-compose
docker compose build wallet-demo-compose-web
docker compose up
```

For a no-Docker Gradle host, enable the Wasm module and run the webpack dev server:

```bash
./gradlew :waltid-applications:waltid-wallet-demo-compose:webApp:wasmJsBrowserDevelopmentRun -PenableWalletDemoComposeWeb=true
```

The host talks to `http://localhost:7006` by default. Override the base URL with the `waltid-wallet-api2` meta tag
(docker does this from `WALLET_API2_PUBLIC_URL`) or in the browser with
`localStorage.setItem("waltid.wallet2.baseUrl", "https://your-wallet-api2")`.

wallet-api2 accepts browser requests only from its own origin and the origins in `corsAllowedOrigins` in its `web.conf`.
Docker Compose lists the web wallet. For the Gradle host, add the dev server's origin there.

Rebrand the built UI by editing `branding.json` or setting `WALLET_BRAND_APP_TITLE` / `WALLET_BRAND_PRIMARY` (and the other `WALLET_BRAND_*` colour variables) on the compose service. See [Whitelabel branding](#whitelabel-branding).

A production static bundle is:

```bash
./gradlew :waltid-applications:waltid-wallet-demo-compose:webApp:wasmJsBrowserDistribution -PenableWalletDemoComposeWeb=true
```

Register or log in with email and password. The JWT is stored in `localStorage`; the wallet id is stored in `localStorage` and a `waltid_wallet_id` cookie. After login the wallet opens unlocked (no PIN). Authorization-code issuance navigates the current tab to the issuer and returns to the same page (`redirect_uri` is the current origin).

QR scanning, Digital Credentials API, and hardware-backed keys are not available on web. Paste offer and presentation URLs instead.

## Release APK

Each GitHub release attaches a debug-signed `waltid-wallet-demo-compose-<version>.apk`, built with `assembleProductionDebug`. Because CI signs with a fresh, throwaway debug key per release, a release APK **cannot upgrade a previously installed one** — uninstall the existing app first, then install the new one. Before uninstalling, check [Local wallet data](#local-wallet-data) and preserve any test data you need.

## Common commands

Android and shared UI:

```bash
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:assembleProductionDebug
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:installProductionDebug
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:assemblePreviewDebug
./gradlew :waltid-applications:waltid-wallet-demo-compose:androidApp:installPreviewDebug
./gradlew :waltid-applications:waltid-wallet-demo-compose:sharedUI:allTests
./gradlew :waltid-applications:waltid-wallet-demo-compose:webApp:wasmJsBrowserDevelopmentRun -PenableWalletDemoComposeWeb=true
```

iOS:

```bash
cd waltid-applications/waltid-wallet-demo-compose/iosApp
open iosApp.xcodeproj
```

Backend E2E fixtures are intentionally shared:

- Android tests use `waltid-mobile-test-utils` for public EUDI, public demo, and Enterprise fixture backend operations.
- iOS UI tests use the shared Swift `TestHelpers` backend fixtures from `../mobile-e2e-fixtures/ios/TestHelpers`.
- Public demo UI tests run through the normal Android instrumentation and XCTest runners.

`BatchIssuanceE2ETest` checks default one-copy review, explicit two-copy issuance and stored
cards after Activity relaunch. From the coordinated build, run
`./gradlew :waltid-enterprise-integration-tests:enterpriseAndroidMobileIntegrationTest`.
This starts the Enterprise fixture, forwards its ports, runs the SDK and Compose batch tests,
and requires the named Compose case to pass in its JUnit report. CI runs it in the
`enterprise-mobile` phase; the generic `compose-demo` phase excludes this fixture-backed case.
For a standalone run, supply the instrumentation argument
`enterprise_fixture_base_url=http://127.0.0.1:33335` and forward ports 33334 and 33335 with
`adb -s <serial> reverse tcp:<port> tcp:<port>`. Missing fixture configuration fails the test.
Remove the forwarding after the run.
Screenshots are saved under the app's external-files `batch-evidence` directory. Use the
preview variant for a separate test wallet data directory when preserving an existing demo
installation. Activity relaunch does not prove recovery after process termination.

Compose iOS runs `iosAppUITests/BatchIssuanceE2ETests` with the test runner environment
`ENTERPRISE_MOBILE_FIXTURE_BASE_URL=http://localhost:33335`. It checks the same explicit
copy choice and credential IDs after terminating and reopening the app. The UI test uses
an isolated wallet ID and exports review/result screenshots as XCTest attachments.

## Default wallet app (Android 15+)

The demo registers a minimal NFC Host Card Emulation service with a proprietary AID in the
`payment` category so Android lists **walt.id Wallet** under
**Settings → Apps → Default apps → Wallet app** (`ROLE_WALLET`). That service declines APDUs; it
is a **demo-only Wallet-role discoverability stub**, not a payments or contactless credential
implementation, and is unrelated to Credential Manager Digital Credentials issuance/presentation.

## Digital Credentials API

Android builds register with Credential Manager for:

- **Presentation (`GET_CREDENTIAL`)** — OpenID4VP and ISO 18013-7 Annex C via `DigitalCredentialProviderActivity`. See [Android Digital Credentials providers](#android-digital-credentials-providers) for review behavior.
- **Issuance (`CREATE_CREDENTIAL`)** — OpenID4VCI (`openid4vci-v1` and historical aliases), via `DigitalCredentialCreateActivity`.

Issuance uses a translucent create Activity and a Material bottom sheet for offer review, credential inclusion, supported copy counts and transaction-code entry. Both pre-authorized and authorization-code grants forward the same explicit batch selection as in-app receiving. Authorization-code offers open the external browser and return through the dedicated `walt-wallet-create://authorize` callback, keeping browser `CLEAR_TOP` flags away from the provider request stack. `DigitalCredentialCreateAuthHandoff` correlates the callback and resumes the original create Activity (or queues wallet-side recovery after process loss). Issuers that require pre-registered redirect URIs must allow `walt-wallet-create://authorize` for provider authorization-code issuance; ordinary in-app receiving retains its existing redirect. The Credential Manager create-option picker remains system-owned; the sheet is wallet fulfillment UI after the user selects this wallet.

Wallet-owned receiving, sharing and recovery tasks use one modal sheet over Home. Scan and manual links advance through resolution, review and result in that sheet; external links open the app and use the same host after unlock/setup. The request owner keeps choices, transaction-code drafts and the reviewed presentation. Long pages expand and scroll; short entry menus fit their measured content. Busy reviews block Back, swipe and outside-tap dismissal. Closing an ordinary task returns to Home. Credential Manager fulfillment remains in separate translucent provider activities, with explicit Decline and returning to the selector kept distinct; provider result handling and authorization callbacks are unchanged.

### Manual Chrome origin-trial check

Chrome 143+ on Android can exercise create issuance with the Digital Credentials creation flag:

1. Install and open this demo once so Credential Manager registers creation options.
2. Enable `chrome://flags/#web-identity-digital-credentials-creation`.
3. Use an issuer page that calls `navigator.credentials.create({ digital: { requests: [{ protocol: "openid4vci-v1", data: <CredentialOffer> }] } })`, for example [digital-credentials.dev/dmv](https://digital-credentials.dev/dmv) (same-device or QR cross-device).
4. Select the walt.id wallet, accept the offer, and confirm the credential appears under Credentials.

iOS Identity Document providers currently cover presentation only; create/issuance is Android-first.

The optional `DigitalCredentialIssuanceE2ETest.authorizationCodeRetainsCopiesThroughBrowserReturn`
case uses the coordinated Enterprise fixture's unattended test IdP. It checks a two-copy selection
through Credential Manager, browser authorization, the provider receipt, and stored credential details.
Start the fixture and forward ports as described above, finish Chrome's first-run setup on the test
emulator, then run `connectedPreviewDebugAndroidTest` with
`-Pandroid.testInstrumentationRunnerArguments.class=id.walt.walletdemo.compose.android.DigitalCredentialIssuanceE2ETest#authorizationCodeRetainsCopiesThroughBrowserReturn`
and `-Pandroid.testInstrumentationRunnerArguments.enterprise_fixture_base_url=http://127.0.0.1:33335`.
For unattended emulator runs, build with `-PwalletSigningProtectionMode=disabled`: the provider is
launched independently and does not inherit the main Activity's test override. This case is skipped
without the fixture argument. It does not establish protected-signing or Chrome DC API caller proof;
Chrome acts as the authorization browser and the test Activity calls Credential Manager.

## Related modules

- [waltid-openid4vc-wallet-mobile](../../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/README.md)
- [waltid-mobile-test-utils](../../waltid-libraries/protocols/waltid-mobile-test-utils/README.md)

## SD-JWT SCA payment demo

See the [payment demo guide](../../docs/ts12-sca-payment-demo.md) for issuer/verifier setup, biometric key provisioning and the physical-device acceptance lane.
