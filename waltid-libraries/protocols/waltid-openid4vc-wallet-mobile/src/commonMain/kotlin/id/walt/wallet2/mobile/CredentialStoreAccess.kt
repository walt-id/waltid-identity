package id.walt.wallet2.mobile

import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.persistence.HostWalletStorageException
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import id.walt.wallet2.status.CredentialStatusInventory
import id.walt.wallet2.status.CredentialStatusNoticeStore
import id.walt.wallet2.status.CredentialStatusSnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

internal class CredentialStoreAccessException(cause: Exception) :
    Exception("Could not access the wallet credential store.", cause)

private fun Throwable.asCredentialStoreFailure(): Throwable = when (this) {
    !is Exception, is CancellationException, is KeyUseAuthorizationException, is WalletPersistenceException,
    is WalletStorageInUseException, is HostWalletStorageException, is CredentialStoreAccessException -> this
    else -> CredentialStoreAccessException(this)
}

internal inline fun <T> accessCredentialStore(block: () -> T): T = try {
    block()
} catch (failure: Exception) {
    throw failure.asCredentialStoreFailure()
}

/** Shares one credential-store boundary with presentation, registration, issuance and local wallet operations. */
internal fun WalletCredentialStore.reportingAccessFailures(): WalletCredentialStore {
    val source = this
    val guarded = object : WalletCredentialStore {
        override suspend fun getCredential(id: String) = accessCredentialStore { source.getCredential(id) }
        override suspend fun addCredential(entry: StoredCredential) = accessCredentialStore { source.addCredential(entry) }
        override suspend fun removeCredential(id: String) = accessCredentialStore { source.removeCredential(id) }
        override suspend fun credentialsPage(afterId: String?, limit: Int): List<StoredCredential> {
            require(limit in 1..512)
            return accessCredentialStore { source.credentialsPage(afterId, limit) }
        }
        override suspend fun listCredentialsAsList() = accessCredentialStore { source.listCredentialsAsList() }
        override suspend fun listCredentials(): Flow<StoredCredential> =
            accessCredentialStore { source.listCredentials() }.catch { throw it.asCredentialStoreFailure() }
    }
    // Status capabilities belong to the original provider, including its guarded transactions.
    return when (source) {
        is CredentialStatusInventory -> object : WalletCredentialStore by guarded, CredentialStatusInventory by source {}
        is CredentialStatusNoticeStore -> object : WalletCredentialStore by guarded, CredentialStatusNoticeStore by source {}
        is CredentialStatusSnapshotStore -> object : WalletCredentialStore by guarded, CredentialStatusSnapshotStore by source {}
        else -> guarded
    }
}
