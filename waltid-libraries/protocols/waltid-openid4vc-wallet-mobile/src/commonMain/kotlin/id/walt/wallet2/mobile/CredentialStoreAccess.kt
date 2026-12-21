package id.walt.wallet2.mobile

import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlinx.coroutines.CancellationException

internal class CredentialStoreAccessException(cause: Exception) :
    Exception("Could not access the wallet credential store.", cause)

internal fun Throwable.asCredentialStoreFailure(): Throwable = when (this) {
    !is Exception, is CancellationException, is KeyUseAuthorizationException, is WalletPersistenceException,
    is WalletStorageInUseException, is CredentialStoreAccessException -> this
    else -> CredentialStoreAccessException(this)
}

internal inline fun <T> accessCredentialStore(block: () -> T): T = try {
    block()
} catch (failure: Exception) {
    throw failure.asCredentialStoreFailure()
}
