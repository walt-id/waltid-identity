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

Start with the [mobile wallet guides](https://docs.walt.id/community-stack/mobile-wallet/getting-started) and the [Kotlin API reference](https://sdk.docs.walt.id/wallet-mobile/). For native Swift apps, use the [Swift WalletSDK](../waltid-wallet-sdk-ios/README.md). The commands below build from this checkout.

## Holder keys and existing wallets

The SDK creates a P-256 signing key without a DID by default. Set `enableHolderDid` in
`SigningIdentityConfiguration` to create a `did:jwk` for new identities and enable automatic
selection. Additional keys need a separate `didMethod` to register a DID. A proof-bound W3C JWT
credential needs a matching DID. For offers with several configurations, pass the reviewed
choices explicitly. On retry, repeat those choices to reuse the accepted keys.

Use a fresh wallet ID for this development SDK. Alpha01 databases require a DID and cannot
be opened here. Keep the existing installation and backups separate. Recovery only lists
current-format records, and credentials may need to be reissued.

## Add the SDK

Build from the Identity checkout with the Android SDK for Android (minimum API 30), or with macOS and Xcode for iOS. Enable the targets you use with `-PenableAndroidBuild=true` or `-PenableIosBuild=true`. Add the dependency to the Android module or the source set shared by your Android and iOS targets.

```kotlin
implementation(project(":waltid-libraries:protocols:waltid-openid4vc-wallet-mobile"))
```

For encrypted transfer between installations, see [Backup and recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery). The holder can restore eligible signed values and request replacements from trusted issuers. Signing keys stay on the original device.

## Open a wallet

Start with fresh storage for the first public release. The SDK cannot upgrade preview wallets. Keep the original installation and its keys if you need that data. Keep the new wallet's app storage, custom keys and stores separate. On iOS, use a separate App Group for shared storage and update the app and extension together.

This first read lists credential cards (an empty list for a new wallet). Call it from a coroutine.

<!-- doc-snippet:start kotlin-open-wallet -->
```kotlin
import android.content.Context
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.mobile.open
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

suspend fun storedCards(context: Context): List<CredentialSummary> {
    val wallet = Wallet.open(context)
    try {
        return wallet.credentialSummaries()
    } finally {
        withContext(NonCancellable) { wallet.close() }
    }
}
```
<!-- doc-snippet:end kotlin-open-wallet -->

For signing, [configure the wallet and its identity](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk). Follow the [issuance](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) and [presentation](https://docs.walt.id/community-stack/mobile-wallet/present-credentials) guides alongside the [compiled Kotlin example](src/commonTest/kotlin/examples/WalletJourney.kt). It covers browser callbacks, consent and cleanup.

If your issuer needs [Wallet Provider attestation](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#wallet-provider), use the [provider example](src/androidHostTest/kotlin/examples/WalletProviderExample.kt). The wallet remembers the first successful provider choice until close and reads the current session on each request. An issuer-specific proof-key policy can delegate to that provider, use another trusted attester or reject issuance.

For in-person mdoc exchange, see the [paired examples](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#integrate-the-session) and [transport notes](docs/proximity.md).

## Storage

Use the [keys and storage guide](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage) for custom stores, database keys, backup exclusions and erasure. The SDK owns the encrypted database even when the app supplies its credential and DID stores. When changing the [internal schema](src/commonMain/sqldelight/id/walt/wallet2/persistence/db/WalletPersistence.sq) or platform drivers, check opening, reopening and erasing a wallet with each key source on both platforms.

## Transaction history

The open wallet records its own operations. Use [transaction history](https://docs.walt.id/community-stack/mobile-wallet/transaction-history) to review a decision offline or prepare a signed report. The app asks the holder before sharing the report or erasing an entry.

The wallet records token status list downloads. W3C status list refreshes (`application/vc+jwt`) do not create history entries.

## Contributing

[Build, test and qualify the SDK](../../../docs/mobile-wallet-development.md). The [Compose demo](../../../waltid-applications/waltid-wallet-demo-compose/README.md) shows the Kotlin API in an app.

[Apache License 2.0](../../../LICENSE)

## Relying-party registration checks

When a signed request includes `verifier_info` with `format: "registration_cert"`, the wallet checks the registrar chain, certificate validity, registered verifier identity and every requested type and attribute before matching credentials. A missing registration leaves existing behavior unchanged; requiring one is tracked in WAL-1845.

Configure registrar trust separately from verifier access-certificate trust:

```kotlin
clientIdTrust.copy(
    registrationCertificates = RegistrationCertificateTrust(
        anchors = registrarTrustStore,
        subjects = mapOf("registered-client" to "registered-semantic-identifier"),
    ),
)
```

DID and pre-registered clients require the wallet-controlled `subjects` mapping. For authenticated X.509 requests, the wallet otherwise uses `organizationIdentifier` (or `serialNumber`) from the access certificate and checks the registered name against its CN. Trust is never taken from the request itself.

A registration's `credential_ids` must reference existing queries. Every query must be covered, including optional alternatives; overlapping registrations must each authorize their declared scope. Whole-credential requests cannot bypass attribute permissions.

The default status checker supports an HTTPS IETF JWT status list signed by the registrar key. It uses the shared bounded transport and requires status zero. Applications can supply `checkStatus` for other authorized signer arrangements. Invalid registration or permissions return 400 through the API; temporary status retrieval failures return 503. Unsigned requests cannot borrow a registration certificate.

Swift callers configure `registrationTrustAnchorsPEM` and `registrationSubjects` on `WalletClientIDTrustConfiguration`. Rebuild the KMP framework and Swift wrapper together when adopting these fields.
