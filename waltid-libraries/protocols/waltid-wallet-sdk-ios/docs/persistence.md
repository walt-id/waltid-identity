# Local persistence

The standard SDK’s `WalletConfiguration()` uses managed persistence by default. The SDK opens an encrypted SQLDelight database through SQLCipher and manages the per-wallet database key internally in iOS Keychain. Apps using the normal Swift facade do not pass database key material.

For a fully app-owned store, install the independent `waltid-wallet-sdk-ios-core` package and pass `.hostManaged(store)` in `WalletConfiguration`. Open a connection to the same protected store in each participating process. `WalletError.hostStorage` distinguishes locked, unavailable and corrupt storage. Wait for other open handles to close when erasure throws `WalletError.storageInUse`.

The managed key is device-local. It protects local wallet data at rest, but it is not a cross-device recovery mechanism. Apps that need enterprise/KMS ownership or recoverable database-key material can provide an app-owned key provider:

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

The provider shape is compiled by the SwiftPM test suite, and the underlying
KMP bridge is covered by iOS simulator integration tests so provider lookup,
encrypted database reopening, and provider deletion stay wired to the real iOS
driver.

Apps can override credential storage while retaining the default encrypted database, database-key ownership, DID store, and platform signing-key store:

<!-- doc-snippet:start swift-custom-credential-store -->
```swift
actor AppCredentialStore: WalletCredentialStore {
    private var entries: [String: StoredCredential] = [:]

    func credential(id: String) async throws -> StoredCredential? {
        entries[id]
    }

    func credentials() async throws -> [StoredCredential] {
        Array(entries.values)
    }

    func addCredential(_ credential: StoredCredential) async throws {
        entries[credential.id] = credential
    }

    func removeCredential(id: String) async throws -> Bool {
        entries.removeValue(forKey: id) != nil
    }
}

let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            credentialStore: AppCredentialStore()
        )
    )
)
```
<!-- doc-snippet:end swift-custom-credential-store -->

Even when an app supplies both a credential store and a DID store, opening the wallet still opens SQLCipher for signing-identity state and pending issuance. The app protects and migrates the records in the stores it supplies. Omitted credential and DID stores use the encrypted local database. The signing identity’s `storage` records whether its key uses hardware, native storage or the encrypted database. This example assumes `AppDidStore` implements the corresponding store protocol.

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

Provided database keys and custom stores can be combined when an app owns both database-key recovery and wallet-record durability:

<!-- doc-snippet:start swift-combined-persistence -->
```swift
let wallet = try await Wallet(
    configuration: WalletConfiguration(
        walletID: "consumer-wallet",
        persistence: WalletPersistence(
            databaseKeySource: .provided(KMSDatabaseKeyProvider()),
            credentialStore: AppCredentialStore(),
            didStore: AppDidStore()
        )
    )
)
```
<!-- doc-snippet:end swift-combined-persistence -->

Store the complete `StoredCredential` on every write, including the SDK-provided `holderKeyBindingJSON`. Return the binding verbatim on reads and listings so the wallet can verify the signing key after reopening. An older row with no binding may require reissuance before a holder-bound credential can be presented. A `WalletCredentialStore` override keeps status observations for the current session. The built-in credential store with either database key source and `.hostManaged(store)` both retain eligible observations across launches.

Call `try await wallet.deleteLocalData()` on an opened wallet to erase its managed signing keys, database files, sidecars and database key. The active credential and DID stores receive the corresponding removal requests. Close other wallets using the same storage and coordinate app and extension processes before erasure.
Swift class and actor stores retain their identity across wallet opens. Close other wallets using custom Swift value-type stores before erasure, because the wallet cannot identify storage shared behind those values. Hosts coordinating separate store objects that access the same backing service must also coordinate erasure.

If opening fails, restore the matching key and encrypted database using the host’s recovery mechanism. If the user chooses to discard the wallet, use the host’s reset procedure for its app-group container, Keychain entries and custom stores. An app reinstall can leave Keychain items or shared-container data in place.
