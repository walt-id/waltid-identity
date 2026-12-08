package id.walt.wallet2.mobile.digitalcredentials

import id.walt.crypto.utils.ShaUtils
import id.walt.wallet2.data.Wallet
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes publication of the current wallet contents to the platform registry. */
internal class CredentialRegistration(
    private val wallet: Wallet,
    private val credentialRegistry: CredentialRegistry,
    private val preferredLocales: List<String>,
    private val registrationProjection: RegistryProjection,
    private val onRegistrationChanged: suspend () -> Unit,
) {
    @Volatile
    private var enabled = credentialRegistry !is DisabledCredentialRegistry

    val capabilities: DigitalCredentialCapabilities
        get() = if (enabled) credentialRegistry.capabilities else UnavailableCredentialRegistry.capabilities

    val state: StateFlow<CredentialRegistrationResult?> get() = observations

    suspend fun refresh(): CredentialRegistrationResult = registrationMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (!enabled) return@withLock CredentialRegistrationResult.Unavailable("Digital credential registration is disabled")
        val records = try {
            wallet.registryRecords(preferredLocales, registrationProjection)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            lastRegistrationResult.value = CredentialRegistrationResult.Unavailable("The platform could not register the stored credentials.")
            throw failure
        }
        currentCoroutineContext().ensureActive()
        val presentationResult = recordResult {
            credentialRegistry.replace(registryId = digitalCredentialRegistryId(), records = records)
        }
        currentCoroutineContext().ensureActive()
        runCatching {
            credentialRegistry.registerCreationOptions()
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
        }
        currentCoroutineContext().ensureActive()
        presentationResult
    }

    suspend fun withdraw(): CredentialRegistrationResult {
        currentCoroutineContext().ensureActive()
        // Stop queued refreshes even if the caller is cancelled while waiting for an earlier write.
        enabled = false
        return registrationMutex.withLock {
            currentCoroutineContext().ensureActive()
            recordResult("The platform could not remove the credential registration.") { credentialRegistry.withdraw(digitalCredentialRegistryId()) }
        }
    }

    private suspend fun recordResult(
        failureMessage: String = "The platform could not register the stored credentials.",
        attempt: suspend () -> CredentialRegistrationResult,
    ): CredentialRegistrationResult {
        val result = try {
            attempt()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            CredentialRegistrationResult.Unavailable(failureMessage)
        }
        lastRegistrationResult.value = result
        return result
    }

    /**
     * Synchronizes the platform registry after the wallet store has already changed.
     *
     * The store has committed. [state] describes presentation replacement. Creation-option registration
     * is attempted independently, and the host is notified even after a presentation failure.
     */
    suspend fun afterMutation() {
        runCatching { refresh() }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            // The failed snapshot was reported while holding registrationMutex.
        }
        if (enabled) notifyHost()
    }

    // The stores may already be closed. Only the wallet ID is needed for withdrawal.
    suspend fun afterDeletion() {
        if (!enabled) return
        withdraw()
        notifyHost()
    }

    private suspend fun notifyHost() {
        runCatching { onRegistrationChanged() }.onFailure { failure ->
            if (failure is CancellationException) throw failure
        }
    }

    private val registrationMutex = Mutex()
    private val lastRegistrationResult = MutableStateFlow<CredentialRegistrationResult?>(null)
    private val observations = lastRegistrationResult.asStateFlow()

    private fun digitalCredentialRegistryId(): String =
        "waltid-${ShaUtils.calculateSha256Base64Url(wallet.id).take(24)}"
}
