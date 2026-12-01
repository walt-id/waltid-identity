# ``WalletSDK``

Swift-friendly iOS facade for the walt.id mobile wallet SDK.

## Overview

`WalletSDK` gives iOS apps a native Swift entry point for wallet setup,
OpenID4VCI credential issuance, local credential listing, OpenID4VP
presentation, in-person mdoc proximity presentation, and progress events.

Create a ``Wallet`` in an app process, initialize a signing identity, and
then call the async wallet operations with Foundation-native `URL` values:

```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(walletID: "consumer-wallet")
)

guard case .active = try await wallet.signingIdentity.initialize() else { return }
let session = try await wallet.startIssuance(.init(offer: credentialOfferURL))
await showOffer(session.offer)
```

<doc:MovingWalletData> covers encrypted file export, consent and resuming issuer requests.

<doc:IssuingCredentials> shows how to accept each grant and resume deferred receipt.

<doc:PresentingCredentials> shows preview, claim selection, consent, denial and delivery. Close the wallet after its tasks finish.

The public API intentionally exposes Swift actors, structs, enums, and typed
errors. Kotlin Multiplatform and bridge implementation details stay behind this
module boundary.

### Local Persistence

``WalletConfiguration`` defaults to managed encrypted persistence. The SDK
opens a SQLCipher-encrypted local wallet database and stores the per-wallet
database key in iOS Keychain. Normal Swift SDK users do not provide database
key material.

Use ``WalletPersistence`` with ``DatabaseKeySource/provided(_:)`` when an app
needs enterprise/KMS ownership or recoverable database-key material:

<!-- doc-snippet:start swift-provided-database-key -->
```swift
struct KMSDatabaseKeyProvider: DatabaseEncryptionKeyProvider {
    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
        let keyData = try await loadOrCreateKeyData(walletID: walletID, databaseName: databaseName)
        return DatabaseEncryptionKey(keyID: "\(walletID):\(databaseName)", material: keyData)
    }

    func deleteKey(walletID: String, databaseName: String) async throws {
        try await deleteKeyData(walletID: walletID, databaseName: databaseName)
    }
}

let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            databaseKeySource: .provided(KMSDatabaseKeyProvider())
        )
    )
)
```
<!-- doc-snippet:end swift-provided-database-key -->

``DatabaseEncryptionKey`` descriptions redact raw key material, but apps should still
avoid logging, serializing, or otherwise exposing the `material` bytes.

Use ``WalletPersistence/credentialStore`` or ``WalletPersistence/didStore`` when an app owns credential or DID durability. Even when an app supplies both a credential store and a DID store, opening the wallet still opens SQLCipher for signing-identity state and pending issuance. Omitted
stores use the encrypted local database. The signing identity’s `storage` records whether its key uses hardware, native storage or the encrypted database. This example assumes
app-defined store types that implement the corresponding protocols.

<!-- doc-snippet:start swift-credential-and-did-overrides -->
```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            credentialStore: AppCredentialStore(),
            didStore: AppDidStore()
        )
    )
)
```
<!-- doc-snippet:end swift-credential-and-did-overrides -->

Provided database keys and custom stores can be combined when an app owns both
database-key recovery and wallet-record durability.

Use ``Wallet/deleteLocalData()`` to reset local data for the wallet.

An active wallet or signing-identity operation rejects deletion before cleanup.
Once cleanup starts, the wallet instance is closed even if removing a platform key
or database file fails. Retry deletion on the same instance to finish cleanup;
do not continue issuance or presentation through it. Successful deletion is
idempotent. Open a new wallet only after cleanup succeeds.
This removes wallet records, platform signing keys referenced by the wallet,
encrypted database files and sidecars, and managed database keys. When using
a provided database-key provider, deletion also calls
``DatabaseEncryptionKeyProvider/deleteKey(walletID:databaseName:)``. Old
local development databases created before encrypted persistence may need this
reset; plaintext-to-encrypted migration is not performed.

## Topics

### Open and configure a wallet

- <doc:GettingStarted>
- ``Wallet``
- ``WalletConfiguration``
- ``WalletConfiguration/KeyAuthorization``
- ``WalletConfiguration/Issuance``
- ``WalletConfiguration/Presentation``

### Signing identity and keys

- <doc:IdentityRecovery>
- ``SigningIdentityManager``
- ``SigningIdentity``
- ``SigningIdentityConfiguration``
- ``IdentityRecoveryProvider``
- ``WalletKeyType``

### Stored credentials and status

- <doc:CheckingCredentialStatus>
- ``Credential``
- ``CredentialStatusRecord``
- ``WalletPersistence``
- ``DatabaseKeySource``
- ``DatabaseEncryptionKeyProvider``
- ``DatabaseEncryptionKey``
- ``WalletCredentialStore``
- ``WalletDidStore``
- ``StoredCredential``
- ``StoredDid``

### Issue credentials

- <doc:IssuingCredentials>
- ``IssuanceClientRegistration``
- ``IssuanceRequest``
- ``IssuanceSession``
- ``IssuanceOutcome``
- ``IssuanceGrantSession``
- ``CredentialReceiptAuthority``
- ``MetadataDisplay``
- ``WalletAttestationConfiguration``

### Present credentials

- <doc:PresentingCredentials>
- ``PresentationPreviewResult``
- ``PresentationSelection``
- ``PresentationReview``
- ``ReviewedPresentationClaims``
- ``PresentationResult``

### Nearby presentation

- <doc:ProximityPresentation>
- ``ProximityConfiguration``
- ``ProximityReaderTrustSettings``
- ``ProximityReaderTrustSettingsCodec``
- ``ProximityReaderTrustImportPreview``

### System credential providers

- ``DigitalCredentialCapabilities``
- ``CredentialRegistrationResult``
- ``Wallet/refreshDigitalCredentialRegistration()``
- ``WalletCrossProcessAccess``
- ``AnnexCPresentationPreview``
- ``AnnexCSubmission``
- ``DigitalCredentialResponse``

### Events, errors and lifecycle

- <doc:ObservingEventsAndErrors>
- ``WalletEvent``
- ``WalletEventPhase``
- ``WalletEventStatus``
- ``WalletError``
