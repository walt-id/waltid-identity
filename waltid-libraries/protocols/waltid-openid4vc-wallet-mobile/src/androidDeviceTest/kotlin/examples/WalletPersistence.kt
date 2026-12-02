package examples

import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.data.WalletCredentialStore

// doc-snippet:start kotlin-wallet-persistence
import android.content.Context
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.HostWalletStore
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider

suspend fun openWithDatabaseKey(context: Context, provider: DatabaseEncryptionKeyProvider) =
    Wallet.open(context, WalletConfiguration(walletId = "member",
        persistence = WalletPersistence(DatabaseKeySource.Provided(provider))))

suspend fun openWithHostStore(context: Context, store: HostWalletStore) =
    Wallet.open(context, WalletConfiguration(walletId = "member",
        persistence = WalletPersistence.hostManaged(store)))
// doc-snippet:end kotlin-wallet-persistence

// doc-snippet:start kotlin-credential-override
suspend fun openWithCredentialOverride(
    context: Context,
    keyProvider: DatabaseEncryptionKeyProvider,
    credentialStore: WalletCredentialStore,
    resumedActivity: () -> FragmentActivity?,
): Wallet {
    val config = WalletConfiguration(
        walletId = "consumer-wallet",
        persistence = WalletPersistence(
            databaseKeySource = DatabaseKeySource.Provided(keyProvider),
            credentialStore = credentialStore,
        ),
    )
    return Wallet.open(context, config, interactionContextProvider = resumedActivity)
}
// doc-snippet:end kotlin-credential-override
