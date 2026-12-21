package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustImportPreview
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustSettings
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustSettingsCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** App-private persistence boundary for the canonical Reader Authentication settings JSON. */
interface DemoReaderTrustSettingsStore {
    fun load(): ProximityReaderTrustSettings
    fun save(settings: ProximityReaderTrustSettings)
}

class InMemoryDemoReaderTrustSettingsStore(
    initial: ProximityReaderTrustSettings = ProximityReaderTrustSettings(),
) : DemoReaderTrustSettingsStore {
    private var stored = initial

    override fun load(): ProximityReaderTrustSettings = stored

    override fun save(settings: ProximityReaderTrustSettings) {
        stored = settings
    }
}

internal class PersistentDemoReaderTrustSettingsStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
) : DemoReaderTrustSettingsStore {
    override fun load(): ProximityReaderTrustSettings = read()?.let(
        ProximityReaderTrustSettingsCodec::decode
    ) ?: ProximityReaderTrustSettings()

    override fun save(settings: ProximityReaderTrustSettings) {
        write(ProximityReaderTrustSettingsCodec.encode(settings))
    }
}

enum class ReaderSettingsLoad { Loading, Ready, RecoveryRequired }

data class DemoReaderTrustSettingsUiState(
    val settings: ProximityReaderTrustSettings,
    val importInProgress: Boolean = false,
    val load: ReaderSettingsLoad = ReaderSettingsLoad.Ready,
    val pendingImport: ProximityReaderTrustImportPreview? = null,
    val error: String? = null,
) {
    val loading get() = load == ReaderSettingsLoad.Loading
    val needsRecovery get() = load == ReaderSettingsLoad.RecoveryRequired
}

// The demo has one app-local settings record. Serialize read/compare/write across its controllers.
private val writes = Mutex()
private class StaleReaderSettings : IllegalStateException("Reader settings changed. Reload and review again.")

/** Coordinates review-before-save Reader Authentication settings without owning protocol logic. */
class DemoReaderTrustSettingsController(
    private val store: DemoReaderTrustSettingsStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val mutableState = MutableStateFlow(DemoReaderTrustSettingsUiState(ProximityReaderTrustSettings(), load = ReaderSettingsLoad.Loading))
    private var importJob: Job? = null
    private var pendingWrites = 0
    private var loadJob = load()
    val state: StateFlow<DemoReaderTrustSettingsUiState> = mutableState.asStateFlow()

    private fun load() = scope.launch(dispatcher) {
        try {
            val settings = withContext(workerDispatcher) { store.load() }
            mutableState.value = DemoReaderTrustSettingsUiState(settings)
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(load = ReaderSettingsLoad.RecoveryRequired) }
            throw cancelled
        } catch (_: Exception) {
            mutableState.update { it.copy(load = ReaderSettingsLoad.RecoveryRequired,
                error = "Stored Reader Authentication settings could not be loaded.") }
        }
    }

    fun reload() {
        if (!mutableState.value.needsRecovery || pendingWrites > 0) return
        mutableState.update { it.copy(load = ReaderSettingsLoad.Loading, error = null) }
        loadJob = load()
    }

    /** Only new sessions read this snapshot. A dismissed error does not restore access. */
    fun sessionSnapshot(): ProximityReaderTrustSettings {
        val current = mutableState.value
        check(current.load == ReaderSettingsLoad.Ready && pendingWrites == 0) {
            "Check Reader authentication in Settings before starting nearby sharing."
        }
        return current.settings
    }

    fun setReaderPolicy(policy: ProximityReaderPolicy) {
        persist { it.copy(readerPolicy = policy) }
    }

    fun prepareImport(sourceName: String, bytes: ByteArray) {
        val current = mutableState.value
        if (pendingWrites > 0 || current.importInProgress || current.load != ReaderSettingsLoad.Ready) return
        mutableState.update { it.copy(importInProgress = true, pendingImport = null, error = null) }
        val ownedBytes = bytes.copyOf()
        val existing = current.settings
        importJob = scope.launch(dispatcher) {
            try {
                val preview = withContext(workerDispatcher) { ProximityReaderTrustSettingsCodec.prepareImport(
                    sourceName = sourceName,
                    bytes = ownedBytes,
                    existing = existing,
                ) }
                currentCoroutineContext().ensureActive()
                mutableState.update {
                    it.copy(importInProgress = false, pendingImport = preview, error = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.update {
                    it.copy(
                        importInProgress = false,
                        pendingImport = null,
                        error = error.message ?: "Reader trust material could not be imported",
                    )
                }
            }
        }
    }

    fun confirmImport() {
        val preview = mutableState.value.pendingImport ?: return
        persist { preview.resultingSettings }
    }

    fun cancelImport() {
        importJob?.cancel()
        importJob = null
        mutableState.update { it.copy(importInProgress = pendingWrites > 0, pendingImport = null, error = null) }
    }

    fun removeReaderAuthority(certificateDerBase64Url: String) {
        persist { settings -> settings.copy(trustAnchors = settings.trustAnchors.filterNot {
            it.certificateDerBase64Url == certificateDerBase64Url
        }) }
    }

    fun removeRicalProvider(providerId: String) {
        persist { settings -> settings.copy(ricalProviders = settings.ricalProviders.filterNot { it.providerId == providerId }) }
    }

    fun reset() {
        cancelImport()
        persist(reset = true) { ProximityReaderTrustSettings() }
    }

    fun dismissError() {
        mutableState.update { it.copy(error = null) }
    }

    fun reportImportError(message: String) {
        mutableState.update {
            it.copy(importInProgress = false, pendingImport = null, error = message)
        }
    }

    private fun persist(reset: Boolean = false, update: (ProximityReaderTrustSettings) -> ProximityReaderTrustSettings) {
        if (!reset && mutableState.value.needsRecovery) return
        cancelImport()
        pendingWrites += 1
        mutableState.update { it.copy(importInProgress = true) }
        scope.launch(dispatcher) {
            try {
                loadJob.join()
                writes.withLock {
                    // Once a save begins, publish its outcome even if the owning route closes.
                    withContext(NonCancellable) {
                        val current = mutableState.value
                        if (!reset && current.needsRecovery) return@withContext
                        val settings = update(current.settings)
                        withContext(workerDispatcher) {
                            if (!reset) {
                                val stored = try {
                                    store.load()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    throw StaleReaderSettings()
                                }
                                if (stored != current.settings) throw StaleReaderSettings()
                            }
                            store.save(settings)
                        }
                        mutableState.update {
                            it.copy(settings = settings, load = ReaderSettingsLoad.Ready, pendingImport = null, error = null)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: StaleReaderSettings) {
                mutableState.update { it.copy(load = ReaderSettingsLoad.RecoveryRequired, error = error.message) }
            } catch (error: Exception) {
                mutableState.update { it.copy(error = error.message ?: "Reader Authentication settings could not be saved") }
            } finally {
                pendingWrites -= 1
                mutableState.update { it.copy(importInProgress = pendingWrites > 0) }
            }
        }
    }

}

internal const val READER_TRUST_SETTINGS_KEY =
    "id.walt.walletdemo.sharing.readerTrustSettings"
