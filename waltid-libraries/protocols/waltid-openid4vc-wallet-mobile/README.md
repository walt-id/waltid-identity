<div align="center">
<h1>walt.id OpenID4VC Wallet Mobile</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Kotlin wallet SDK for Android and iOS.</p>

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

Android and iOS apps use this Kotlin API to open a wallet, receive credentials and share them with a verifier. The SDK delegates protocol behavior to [waltid-openid4vc-wallet](../waltid-openid4vc-wallet/README.md) and persistence to [waltid-openid4vc-wallet-persistence-mobile](../waltid-openid4vc-wallet-persistence-mobile/README.md).

Native iOS apps should consume the Swift [WalletSDK](../waltid-wallet-sdk-ios/README.md) package, which wraps this KMP module behind Swift-owned types, `async`/`await`, and DocC documentation.

For local setup and platform build flags, see the [Mobile Wallet Development Guide](../../../docs/mobile-wallet-development.md).

## Package map

Import `id.walt.wallet2.mobile.Wallet` and `id.walt.wallet2.mobile.open`. Call `Wallet.open(context)` on Android or `Wallet.open()` from Kotlin on iOS. The caller owns the returned handle. In shared code, pass the opened `Wallet` or supply a suspending open function from the platform entry point.
Pass a [WalletConfiguration](src/commonMain/kotlin/id/walt/wallet2/mobile/WalletConfiguration.kt) to customize it.

For callers of the earlier draft, replace `WalletFactory(context).open(config)` with `Wallet.open(context, config)`. Supply issuer-specific key attestation in `IssuanceConfiguration(keyAttestationProviderResolver = resolver)` when opening the wallet. Swift keeps its throwing asynchronous initializer.
The returned [Wallet](src/commonMain/kotlin/id/walt/wallet2/mobile/Wallet.kt) owns the
session and its lifecycle. Import feature types from these packages under `id.walt.wallet2.mobile`.

| Package | Public responsibilities |
| --- | --- |
| [identity](src/commonMain/kotlin/id/walt/wallet2/mobile/identity) | Signing identities, key authorization, custody and recovery |
| [credentials](src/commonMain/kotlin/id/walt/wallet2/mobile/credentials) | Stored credentials, status reads and background checks |
| [persistence](src/commonMain/kotlin/id/walt/wallet2/mobile/persistence) | Database key ownership and credential and DID store overrides |
| [issuance](src/commonMain/kotlin/id/walt/wallet2/mobile/issuance) | Offers, holder bindings, accepted credentials and attestation settings |
| [presentation](src/commonMain/kotlin/id/walt/wallet2/mobile/presentation) | Verifier requests, disclosure choices, consent and response delivery |
| [proximity](src/commonMain/kotlin/id/walt/wallet2/mobile/proximity) | Nearby transport, approval and session state |
| [proximity.trust](src/commonMain/kotlin/id/walt/wallet2/mobile/proximity/trust) | Reader trust, revocation policies and saved trust settings |
| [digitalcredentials](src/commonMain/kotlin/id/walt/wallet2/mobile/digitalcredentials) | OS registration, digital credential requests and Annex C responses |

For example, import `id.walt.wallet2.mobile.issuance.IssuanceRequest` to start issuance
and `id.walt.wallet2.mobile.presentation.PresentationSelection` to review a holder’s choices.
Some results expose shared Wallet2 types directly. The grant’s client-identification policy
uses `id.walt.wallet2.handlers.IssuanceClientIdentification`.

Configuration captures device language preferences by default on Android and iOS. Pass
an explicit empty list to skip preferred-language lookup. Key protection, issuer integrations,
verifier trust and OS credential registration each have their own settings. Opening a default
wallet requires no configuration arguments.

## Capabilities

- Create, select, back up and restore a signing key and its optional DID.
- Start and continue OpenID4VCI issuance sessions.
- List credentials stored in mobile persistence.
- Present credentials using OpenID4VP.
- Present mdocs in person through a stateful ISO/IEC 18013-5 proximity session.
- Support mobile issuance flows using OAuth 2.0 client attestation.

## Measuring release size

Build the same release host without the SDK, with the SDK linked but unused, and with source
code that calls issuance and presentation. Build each optional integration separately on top
of the receive-and-present host. Keep other dependencies, signing, device and build settings
fixed. Subtract the SDK-free host to measure what each build ships. Calling an API from host
code can keep more code in the release binary. Using the feature after installation changes
only runtime state, such as the wallet database. A host already using Kotlin or Compose can
share dependencies with the SDK.

On Android, enable R8 optimization and resource shrinking in the app's release build.
The X.509 AAR supplies the Bouncy Castle keystore rules used by Android TLS.
Kotlin serialization and SQLCipher supply their own consumer rules. The built-in wallet
stores use SQLDelight queries and Kotlin serializers and need no app-specific keep rules.
Build APKs from each release bundle for the same bundletool device spec and compare
`bundletool get-size total --apks=<file> --device-spec=<spec>`. For installed size,
compare the app's `StorageStats.appBytes` on the same device at first launch. Record
wallet data and cache separately.

For releases that support upgrades, receive a test credential with the previous minified release.
Install the new release over it with the same application ID and signing key, reopen the
wallet and present the stored credential. Clearing app data would skip the migration.

On iOS, archive each Release host and export it with app thinning for the same device.
Compare the compressed and uncompressed entries for that device in Xcode's App Thinning
Size Report. Include the containing app and its extensions. Choose the
[Swift package products](../waltid-wallet-sdk-ios/README.md#choosing-swift-package-products)
for that layout. The developer XCFramework download also includes the simulator slice.

## Signing identity and recovery

Use `wallet.signingIdentity.initialize()` for the default P-256 key without a holder DID,
or request SDK-issued creation and restoration options for explicit configuration.
Recovery providers are optional dependencies and registrations. The base SDK enables no backup.

SD-JWT VC and mdoc prefer direct key binding when the issuer offers it. Proof-bound W3C JWT
credentials and DID-only offers require an existing matching DID. To create a `did:jwk`
with a new identity and allow automatic selection, pass
`signingIdentity = SigningIdentityConfiguration(enableHolderDid = true)` to `MobileWalletConfig`.
Reopening or restoring preserves the original optional `identity.did`. Use `identity.keyId` as the key reference.

For a database created before holder DIDs became optional, use a fresh wallet ID. Keep the
original wallet if you still need its credentials. There is no database migration for this change.

The wallet chooses the binding at acceptance and keeps it across restarts. To retry a rejected
transaction code, resend the reviewed choices with the session ID and corrected code. Start a
new offer to change holders after acceptance.

For W3C credentials with different holder DIDs, enable automatic selection and omit the single
DID override. The wallet checks each registered subject DID against the credential’s bound key.

Additional keys default to no DID, including `MobileWalletCredentialHolders.NewKeys`. For a DID-bound
batch, call `wallet.createIssuanceHolderKeys(count = 2, didMethod = "key")` and pass the returned
bindings to `MobileWalletCredentialHolders.Existing`.

See the [identity lifecycle guide](docs/identity-recovery.md) for the platform matrix, configuration,
recovery limitations and standards boundaries, and the [versioned recovery format](docs/identity-recovery-format.md).
The [recovery qualification guide](docs/recovery-testing.md) describes the isolated test hosts, resumable phases and evidence boundaries.

## Key-use authorization

New wallet keys default to `BiometricCurrentSet`; callers that need unprotected
signing must explicitly select `KeyUseAuthorizationPolicy.None`. The protected
policy is P-256 only, requires a current resumed Android `FragmentActivity` for
each signing prompt, rejects device-credential fallback, and invalidates the key
when the biometric enrollment set changes. iOS biometric signing requires an `NSFaceIDUsageDescription` host-app entry. Hardware signing
requires a physical Secure Enclave device; recoverable identities use ordinary Keychain signing.

The policy is chosen only while creating a new key. Restored keys retain their
persisted policy; changing the default never weakens or recreates an existing key.

`BiometricTimedReuse(timeoutSeconds)` is available for a fixed 1–30 second,
non-sliding reuse interval. It also requires P-256, strong biometrics, and no
device-credential fallback, but intentionally permits new biometric enrollment
without binding the key to the current set. Resetting all biometrics can still make ordinary iOS
Keychain keys unavailable; see the [lifecycle limitations](docs/identity-recovery.md#platform-capabilities). Android reports `PlatformKeyStore` with
`IndependentReadback`: native KeyStore metadata can be read back and compared
with the requested interval after creation or restoration. iOS reports
`ProviderProcess` with `ProviderConfigurationOnly`: the Apple adapter retains a per-key
LocalAuthentication context for the configured interval; native Keychain metadata cannot independently
verify that interval. Android reuse may cover other eligible keys. Timed reuse is recent platform or
provider authentication, not consent for issuance, presentation, or another wallet action.

## HTTP response caching

The default iOS transport disables Foundation `URLCache` for SDK HTTP sessions,
including immediate credential responses and deferred issuance polling. This
prevents Foundation from retaining credential bodies outside wallet persistence,
even when an external issuer omits `Cache-Control: no-store`. CMP iOS and the Swift
WalletSDK use this transport by default.

Caller-supplied HTTP clients must apply the same policy. A custom Ktor Darwin client
should use `engine { configureSession { URLCache = null } }`; a custom `URLSession`
should set `configuration.urlCache = nil` before creating the session. A request
policy that ignores cached responses does not prevent storing new response bodies.

## Credential lists and detail

Use `wallet.credentialSummaries()` for list rows. Each row includes a stored ID, format, display metadata and type hints. When opening a row, call `wallet.credentialRead(id)` to load that credential and its local status. A missing ID returns `null`. Use `credentials()` or `credentialReads()` when the caller needs every full credential.

Managed storage indexes these fields when saving a credential. Kotlin custom stores can implement `WalletCredentialInventory` to supply their own projection. The default implementation derives summaries from the full rows provided by the store.

Presentation matching follows `listCredentials()` order, even if the app sorts summaries differently. Kotlin stores can implement `WalletCredentialIdIndex.orderedCredentialIds()` to return IDs in that order. Managed storage uses this lookup to load only selected records. Without it, matching several IDs can require reading full records.

Cancel screen-owned observers on dismissal. Before the owner calls `wallet.close()`, cancel any outstanding review and status work your app started and wait for it to finish. Closing releases the database driver and SDK-owned HTTP clients. The caller owns any HTTP client it supplies. Stored credentials and resumable issuance sessions survive close.

OpenID4VP and Digital Credentials preview handles belong to the wallet ID. A reopened instance in the same process can continue a pending review while its handle is valid. Discard the handle when the user dismisses the review. Deleting the wallet clears its previews, and a process restart requires a new preview.

## Credential status

Read the wallet's local status snapshot, observe updates, and explicitly refresh when the user or app requests a check. The presentation review includes the advisories for its selected credentials. See the [credential status guide](https://docs.walt.id/community-stack/mobile-wallet/security#credential-status).

Managed persistence retains minimal last-known metadata. A matching built-in trust configuration
can restore an unexpired observation as fresh after reopen. If equivalence is unavailable, it
restores as dated historical evidence. No-store observations live only in the current session.
Custom stores need the optional shared snapshot-store capability for durability.
See [credential-status profiles, trust hooks, cache rules and lifecycle](../../credentials/waltid-credential-status/README.md)
and the Swift [credential-status guide](../waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/CheckingCredentialStatus.md).

### App-owned background status checks

Use an open, authorized managed wallet to call
`setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)`. Keep its opaque
binding only in app-private preferences. When the platform delivers eligible work, call
`refreshDueStatusesForExistingWallet` with that binding and the original storage namespace.
The bounded call pages signed credentials using a grant-scoped cursor in existing SQLCipher storage.
It returns aggregate progress and a flag when it committed a new retainable notice, including
when its budget expires after a commit. Cancel it when the OS expires or stops the task.

Use `reconcileCredentialStatusMaintenance` when the app loads its automatic-check preference
or the holder changes it. Pass `resumePaused` as true only after an explicit re-enable. Use
`OFF` for explicit opt-out. Pausing or opting out retires the current binding before the host
cancels its request. Resuming creates a new binding. Wallet deletion also retires it. Custom database key providers and
credential stores use foreground refresh. The app owns the schedule and must get opt-in.

On unlock or resume, read local status first. After a same-process wake,
`invalidateCredentialStatusSnapshot()` prompts the existing observer to reread the managed
snapshot. Show the snapshot’s `pendingNotices` in the unlocked app and use
`acknowledgeCredentialStatusNotice(credentialId, version)` for the displayed notice.
The app owns OS permission, local alert delivery and navigation after unlock.
An issuer can restrict caching. A foreground session can show the restricted result. A cold pass
cannot keep a pending notice from that result after it closes.

## Receiving and presenting credentials

Open a wallet with `Wallet.open(context)`. Initialize the signing identity, preview an offer, then accept its grant. Supply the registered client when starting browser authorization. An optional issuer receipt profile belongs in the issuance configuration.

Preview a presentation URL, choose credentials and disclosures, and show the review returned by the wallet. After confirmation, submit that review. A prepared redirect or form requires host delivery.

The [compiled Kotlin journey](src/commonTest/kotlin/examples/WalletJourney.kt) covers setup, both issuance grants, reviewed sharing and closing the wallet. The [receiving](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) and [presenting](https://docs.walt.id/community-stack/mobile-wallet/present-credentials) guides explain each step.

## In-person proximity presentation

The [proximity guide](docs/proximity.md) covers platform transports, reader trust, approval, cancellation and prepared sharing.

## Persistence and encryption

The [persistence guide](docs/persistence.md) covers encrypted storage, database key ownership, custom stores and deletion.

## Android credential registry

Android registers claim paths and scalar matching values with Credential Manager.
Compound values, JSON null, data URIs and recognized base64 image payloads retain
their paths without a matching value. They can be requested by field presence,
but cannot satisfy an exact-value constraint in the platform matcher. Ordinary
scalar values retain their types and full matching values; picker display text
is limited to 128 characters. Full claim payloads remain in wallet storage and
presentation processing.

This follows AndroidX's nullable [`MdocField.fieldValue`](https://developer.android.com/reference/kotlin/androidx/credentials/registry/digitalcredentials/mdoc/MdocField)
contract for fields such as photos, and also applies to SD-JWT registry claims.
Check `digitalCredentialRegistration` or the result of
`refreshDigitalCredentialRegistration()` to detect and retry platform indexing
failures independently of wallet loading. Refreshes on one wallet serialize the credential snapshot
and its publication. Cancellation propagates without publishing a completed result. Android also
orders platform writes across process-local adapters: a submitted write retains its place until the
provider callback finishes, even if the caller cancels, because Play services may ignore cancellation.
A provider that never completes a callback blocks subsequent registry writes in that process; local
wallet reads remain independent.

## Demo apps

- [Compose Wallet Demo](../../../waltid-applications/waltid-wallet-demo-compose/README.md)
- [iOS Wallet Demo](../../../waltid-applications/waltid-wallet-demo-ios/README.md)

## API documentation

Generate the SDK facade API reference with Dokka:

```bash
./gradlew :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:dokkaGeneratePublicationHtml -PenableAndroidBuild=true -PenableIosBuild=true
```

The generated HTML is written to `build/dokka/html`.

The native Swift iOS facade has a separate DocC catalog in [WalletSDK](../waltid-wallet-sdk-ios/README.md).

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>
