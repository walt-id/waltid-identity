<div align="center">
<h1>walt.id iOS Wallet Demo</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Native iOS demo app for wallet SDK credential issuance and presentation.</p>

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

Native iOS demo app for the mobile wallet SDK. The SwiftUI app and its Identity Document Provider extension link [`WalletSDKShared`](../../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md#choosing-swift-package-products) and import `WalletSDK`. The app demonstrates OpenID4VCI credential issuance, OpenID4VP credential presentation, iOS Keychain / Secure Enclave-backed keys, and SQLDelight-backed wallet persistence.

For setup, IDE guidance, and mobile integration test commands, see the [Mobile Wallet Development Guide](../../docs/mobile-wallet-development.md).

## Navigation and visual system

Home is the stable collection destination. Scan opens a scanner-first sheet with a reversible manual-input mode and a field-adjacent Paste control; links resolve automatically to the supported issuance or presentation flow. Android can also open an available system camera. Apple uses the embedded scanner because there is no supported standalone Camera-app launch contract.

Receiving, sharing and pending issuance recovery stay in a modal sheet over Home, including externally opened links. Scanner resolution advances within the same sheet. Unlock and signing-key setup remain at the root while an incoming request waits; no full-screen promotion or Open in app action is needed. Sheets fit the active page's measured content, expanding and scrolling when it exceeds the available height. Close returns to Home without answering a verifier. The system-owned identity-document provider extension retains its request context and fulfillment contract.

Reviews and details share one navigation host with native iOS push and swipe-back motion, including the system's reduced-motion behavior. The sheet adjusts its height after native navigation finishes so the incoming content and pinned actions resize together. Local Close, protocol Decline/Reject and result Done remain separate actions. A sent presentation keeps its accurate result visible until Done returns to Home or the external caller. In-app offer decline returns to Home. Active reviews do not expose a generic Settings detour.

Decisions use text-first controls: a filled primary action, quiet secondary choices, and destructive color for irreversible confirmation. Meaningful Scan, Paste, Close and navigation icons remain. Operation feedback occupies the footer; trust, disclosure requirements and field validation stay with their context. Scroll content ends above the footer and keyboard, with material/blur and accessibility fallbacks. See the [design system](../waltid-wallet-demo-test-fixtures/design-system.md).

## Wallet Provider setup

After PIN confirmation, open **Wallet Provider** on the signing-key summary. Leave it off, select a named preset or enter a compatible provider. The [public settings and service requirements](../waltid-wallet-demo-compose/README.md#wallet-provider-setup) are the same for both iOS demos. Use the three `WALLET_PROVIDER_*` settings in the launch environment or UserDefaults. A scheme-only preset can disappear on a normal launch.

Obtain any required session from the deployment and enter it separately. The app keeps it in its own device-only Keychain service. Replace or remove it in **Settings → Wallet Provider**. If a preset changes destination, confirm the route again. Reset clears the selection and session. Use a fresh installation with separate app and shared storage. Preview wallets cannot be upgraded.

The [Swift SDK](../../docs/mobile-wallet-development.md#choose-during-onboarding) resolves the choice after local signing-key discovery. The iOS document presentation extension does not need the session. See the [controlled issuance test](../mobile-e2e-fixtures/README.md#wallet-provider).

## Credential issuance

Receiving uses full artwork for a single credential and compact rows for multiple types. Selection and copy controls appear only when they offer a choice; existing credential-information actions remain independent of selection. Information shows advertised definitions before issuance and actual values after receipt. See the shared [credential-information contract](../waltid-wallet-demo-test-fixtures/credential-information.md).

Offer review lets users select credential configurations and explicitly request copies up to the issuer's advertised limit. Every configuration defaults to one copy. Additional holder keys are created only after acceptance, and the same choices are passed to pre-authorized and browser authorization flows. The Wallet SDK retains each credential's holder-key association for presentation.

Saved credentials remain visible when other targets are deferred or fail. Deferred handles are restored when reopening the wallet and can be polled individually from Receive. After a dismissed signing prompt, **Approve signing** resumes the remaining selection on the same session.

The receive status summarizes saved credentials and pending targets. When a target fails,
it also shows the failed and not-attempted target counts. A target can yield multiple
copies, so pending/failed counts are not credential-copy counts. Mixed deferred-resume
outcomes refresh saved credentials and retain the remaining handles.


## In-person presentation

Home offers **Share nearby** in a focused sheet for holder-side ISO mdoc
proximity presentation. The native SwiftUI view model consumes the Wallet SDK session directly and
does not reconstruct protocol state, reader trust, request meaning, or disclosure rules.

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

Permission setup explains the required action before opening an OS prompt. Users can skip optional
setup only when the SDK reports another complete route that can start. Returning from Settings rechecks
availability; declined permissions are not requested again automatically. QR visibility alone controls
temporary screen brightness, and the QR is hidden once connecting begins.

**Settings → Nearby sharing** stores the connection profile. Changing it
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

The journey offers QR and NFC engagement with available retrieval methods, then presents
authentication scope, signature validity, certificate-path,
revocation, optional RICAL, and product-trust evidence as separate facts. It exposes reader-stated
purpose and retention intent, supports per-document credential and element selection, and obtains
fresh consent for repeated exchanges. Bluetooth authorization, app settings, lifecycle, screen-awake,
and temporary brightness behavior stay in the iOS host and are restored on exit.

The ready screen prioritizes the full QR within the available space. **Prepare sharing** is a single
switch: off means review each request; on means review, approve, then reconnect. Selecting the mode
does not authorize disclosure. The same switch is available in Nearby sharing settings. Once armed,
the reader and expiry countdown stay visible, and **Approved data** opens the already reviewed
selection. Close is an accessible X in the task header. It requests cancellation only when the SDK permits it, waits for cleanup and returns to Home without another cancelled-result acknowledgement. Wallet-owned sheets fit their current content, growing to the available height and scrolling only
when needed. Connection options and detail pages resize the same sheet; Back and short outcomes shrink it again. Short screens and larger text retain
scrolling for secondary controls; landscape places the QR beside the controls.

QR rendering remains a private demo-package concern rather than a Wallet SDK API. The native app
uses the pinned ZXing-C++ dependency for Device Engagement only. It accepts bounded ASCII `mdoc:`
text, uses low error correction without ECI, and fails closed instead of truncating an oversized
payload. A package-private Objective-C++ adapter exposes the no-ECI writer mode that the pinned Swift
wrapper lacks; it adds neither another QR implementation nor a public module. Compose iOS and native
SwiftUI pin the same proximity module fingerprint and render an exact four-module quiet zone using
whole physical-pixel modules.

This demo proves the wallet-side SDK integration. External reader interoperability, prolonged
reliability, and release qualification are tracked separately and must not be inferred from the demo.

**Settings → Credential Sharing → Reader Authentication** exposes the reader policy and holder-owned
Reader CA/RICAL configuration. Imports use the native document picker and accept DER,
certificate-only PEM, or versioned walt.id JSON trust bundles. The app previews validated public trust
material before saving it in the wallet App Group, rejects private keys and PKCS#12/PFX reader
identities, and applies one immutable settings snapshot to each new proximity session.

Review actions carry the identity of the displayed review. Each new review resets
holder choices and continuation. Selected permissions are offered explicitly; an optional
permission can be skipped only when the SDK reports a complete viable alternative route.
Terminal recovery creates a new single-use session.

## Signing key setup

PIN onboarding follows [WAL-1440](https://linear.app/walt-new/issue/WAL-1440/follow-up-on-wal-749): choose a four-digit PIN, then confirm it on a separate screen. Four underline positions with masked dots make the length visible. Matching confirmation saves the PIN and opens the available OS biometric prompt. Success enables biometric unlock; cancellation or failure offers Try again and Use PIN only. An unresolved choice survives restart and resumes after PIN verification. Back allows editing without committing a PIN. Choose, Confirm and Unlock share the same fixed four-digit validation; PIN verifier records are unchanged. See the [PIN interaction contract](../waltid-wallet-demo-test-fixtures/pin-onboarding.md). Signing-key setup starts with a summary of the default supported configuration. Create signing key needs one confirmation. **Signing key recovery**, **Key storage** and **Signing approval** each open a separate options page. **Done** returns to the summary without creating a key. A single supported option is shown as a fact. Customization retains a complete SDK-provided configuration, including changes required by the selected recovery/storage combination. The same summary rows show the active key in Settings, where immutable storage/signing policies are read-only and supported backup actions remain available. Only Create signing key or Restore signing key executes the selected option. The SDK revalidates the selected option before executing it.

Setup creates a signing key without a wallet DID. To keep an existing key and its associated DID, select its backup under **Signing key recovery** before creating a new key. Restoring a key does not restore credentials. A local save does not prove delivery to another device. Returning to the app refreshes the available choices.

On mobile, use **Import wallet data** during setup or **Settings → Wallet → Import and export** later. The encrypted file can move eligible credentials and history without the original signing key. Returning from import keeps available setup choices. Finish key setup before requesting a new PID or device-bound credential from its issuer. See the [transfer walkthrough](../mobile-e2e-fixtures/migration/README.md).

On iOS, choose Without a backup under Create a new key to use Secure Enclave. Recoverable keys use Keychain or the encrypted wallet database because existing keys cannot be imported into Secure Enclave.

Settings → Signing key shows the storage policy, observed key protection, key origin, signing approval, and key backup status. The Technical details page shows the wallet DID, key ID, and public key (JWK), with copy controls. Nearby sharing groups sharing approval, connection methods, and reader authentication. Reader-trust imports are reviewed before saving; resets and removals require confirmation. The wallet always shows its review with available credential status for system requests. Lock wallet and Reset wallet are on the Settings root. To replace a key or its signing policy, use Reset wallet and repeat setup. This removes local credentials.


## Automatic test key attestations

The native iOS demo automatically selects ITB/EUDI test key attestation when
issuer metadata requires it, including after wallet recreation. Ordinary issuance
uses its normal proof path. See the [shared demo attestation support](../waltid-wallet-demo-test-fixtures/key-attestation/README.md)
for the exact issuer allowlist, configuration, test reuse and assurance limits.

## Local wallet data

The demo uses the default managed encrypted local persistence. Wallet database files are SQLCipher-encrypted, and managed database keys live in iOS Keychain. Use **Settings → Reset wallet** for a holder-approved local reset. Uninstalling can leave Keychain items, shared data and external copies behind. See the [erasure procedure](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#close-or-erase-a-wallet) and [preview installation limits](https://docs.walt.id/community-stack/mobile-wallet/troubleshooting#install-or-upgrade).

The UI stays focused on the production default. Non-default persistence options, including provided database keys and custom credential stores, are documented and covered by SDK and demo integration tests.

## Whitelabel branding

Edit `WalletDemoBranding.default` in `waltid-wallet-demo-shared-ios` to change the in-app wallet title and brand colours (`primary`, `secondary`, `primaryContainer`, and their on-colours). The app root can also inject a custom value with `.environment(\.walletDemoBranding, ...)`.

The home-screen name stays in `CFBundleDisplayName` in the app and document-provider `Info.plist` files.

## Public demo backend defaults

Clean demo installs use the public walt.id demo profile endpoint for OpenID4VP transaction-data support:

```text
https://wallet2.demo.walt.id/transaction-data-profiles
```

Override it with the `TRANSACTION_DATA_PROFILES_URL` launch environment variable or `UserDefaults` key.


## Common commands

```bash
cd waltid-applications/waltid-wallet-demo-ios/iosApp
open iosApp.xcodeproj
```

Mobile integration tests run through XCTest and the self-contained Enterprise
fixture Gradle tasks documented in the mobile guide.

`iosAppUITests/BatchIssuanceE2ETests` exercises explicit two-copy issuance and a full app
restart against `enterpriseMobileFixtureServer`. Set the test runner environment
`ENTERPRISE_MOBILE_FIXTURE_BASE_URL=http://localhost:33335` and use a coordinated fixture
that advertises batch support. The test handles Apple's first identity-document registration
prompt and retains review/result screenshots as XCTest attachments. Without the fixture URL,
it skips; simulator success does not establish physical-device signing behavior.

The Enterprise SDK test `testBatchHolderBindingsPresentEachCopyAfterWalletRecreation`
creates two distinct holder keys through the public Swift API, reopens the wallet, and
submits each stored credential separately to the fixture verifier without overriding its key.

## Related modules

- [WalletSDK](../../waltid-libraries/protocols/waltid-wallet-sdk-ios/README.md)
- [waltid-openid4vc-wallet-mobile](../../waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/README.md)
- [waltid-crypto](../../waltid-libraries/crypto/waltid-crypto/README.md)

The Enterprise SDK suite also has an operator-gated physical signing-cancellation
check, `testBatchSigningCancellationStoresNoCredential`. Set
`WALLET_BATCH_SIGNING_CANCELLATION=1` and cancel the second holder's system passcode
prompt. It asserts a cryptographic failure and no stored copies after wallet recreation.
This check skips without the explicit flag. For a LAN fixture, enable the app's iOS
Local Network permission; configure the fixture host as described in the Enterprise
integration README.
