package id.walt.wallet2.mobile.credentials

import app.cash.sqldelight.db.SqlDriver
import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.LocalResolver
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import id.walt.wallet2.persistence.stores.SqlDelightStatusMaintenanceStore
import id.walt.wallet2.persistence.stores.StatusMaintenanceStorageException
import id.walt.wallet2.status.CredentialStatusRefreshOutcome
import id.walt.wallet2.status.WalletCredentialStatusService
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.TimeSource

@Serializable
internal data class StatusMaintenanceBinding(val walletId: String, val location: String, val grantId: String) {
    val databaseName: String get() = "wallet_$walletId"
}

internal class StatusMaintenanceEnrollmentStore(
    private val walletId: String,
    private val queries: WalletPersistenceQueries,
    private val location: () -> String?,
) : StatusEnrollment {
    private val storage = SqlDelightStatusMaintenanceStore(queries, walletId)

    override fun retire() = storage.retire()

    override fun get(): CredentialStatusMaintenanceEnrollment? {
        if (!isValidMaintenanceWalletId(walletId)) return null
        val resolved = location() ?: return null
        val record = storage.read()
        val preference = when {
            record == null -> CredentialStatusMaintenancePreference.OFF
            record.grantId == null -> CredentialStatusMaintenancePreference.PAUSED
            else -> CredentialStatusMaintenancePreference.ENABLED
        }
        val binding = record?.grantId?.let { Json.encodeToString(StatusMaintenanceBinding(walletId, resolved, it)) }
        return CredentialStatusMaintenanceEnrollment(preference, binding)
    }

    override fun reconcile(automaticChecks: Boolean, resumePaused: Boolean): CredentialStatusMaintenanceEnrollment? =
        queries.transactionWithResult {
            if (!automaticChecks) storage.pause()
            val enrollment = get()
            if (automaticChecks && resumePaused && enrollment?.preference == CredentialStatusMaintenancePreference.PAUSED) {
                set(CredentialStatusMaintenancePreference.ENABLED)
            } else enrollment
        }

    override fun set(preference: CredentialStatusMaintenancePreference): CredentialStatusMaintenanceEnrollment? {
        when (preference) {
            CredentialStatusMaintenancePreference.OFF -> storage.retire()
            CredentialStatusMaintenancePreference.PAUSED -> storage.pause()
            CredentialStatusMaintenancePreference.ENABLED -> {
                if (!isValidMaintenanceWalletId(walletId) || location() == null) return null
                storage.enable()
            }
        }
        return get()
    }
}

internal suspend fun runCredentialStatusMaintenance(
    binding: String,
    maxItems: Int,
    budget: Duration,
    open: (StatusMaintenanceBinding) -> SqlDriver?,
    httpClient: HttpClient? = null,
    auditKey: ((StatusMaintenanceBinding) -> ByteArray?)? = null,
): CredentialStatusMaintenanceResult {
    require(maxItems in 1..1000 && budget.isFinite() && budget.isPositive())
    val authorized = try {
        Json.decodeFromString<StatusMaintenanceBinding>(binding)
    } catch (_: SerializationException) {
        return CredentialStatusMaintenanceResult.Ineligible
    }
    if (!isValidMaintenanceWalletId(authorized.walletId) || authorized.grantId.isBlank()) {
        return CredentialStatusMaintenanceResult.Ineligible
    }
    val started = TimeSource.Monotonic.markNow()
    return try {
        withContext(Dispatchers.Default) {
            val driver = open(authorized) ?: return@withContext CredentialStatusMaintenanceResult.Ineligible
            var log: id.walt.wallet2.mobile.history.SqlWalletHistory? = null
            try {
                currentCoroutineContext().ensureActive()
                val session = SqlDelightStatusMaintenanceStore.admit(driver, authorized.walletId, authorized.grantId)
                    ?: return@withContext CredentialStatusMaintenanceResult.Ineligible
                if (auditKey != null) {
                    val key = auditKey(authorized) ?: return@withContext CredentialStatusMaintenanceResult.Deferred
                    log = id.walt.wallet2.mobile.history.SqlWalletHistory(
                        id.walt.wallet2.persistence.db.WalletPersistenceDatabase(driver).walletPersistenceQueries, authorized.walletId, key)
                }
                var checked = 0
                var unchanged = 0
                var deferred = 0
                var itemInProgress = false
                var newNotice = false
                val completed = withTimeoutOrNull(budget - started.elapsedNow()) {
                    WalletDidSupport.ensureInitialized()
                    WalletCredentialStatusService.refreshMaintenancePage(
                        session.inventory, session.scanIds(), maxItems, httpClient, ::managedCredentialStatusTrustPolicy,
                        advance = { id -> session.advance(id).also { itemInProgress = it } },
                        onItem = {
                            itemInProgress = false
                            when (it) {
                                CredentialStatusRefreshOutcome.COMPLETED -> checked++
                                CredentialStatusRefreshOutcome.DEFERRED -> deferred++
                                else -> unchanged++
                            }
                        },
                        onNoticeCommitted = { newNotice = true },
                        history = log,
                    )
                    true
                } == true
                if (!session.isAuthorized()) return@withContext CredentialStatusMaintenanceResult.Ineligible
                if (!completed && checked == 0 && unchanged == 0 && deferred == 0 && !newNotice) {
                    return@withContext CredentialStatusMaintenanceResult.Deferred
                }
                if (itemInProgress) deferred++
                CredentialStatusMaintenanceResult.Finished(checked, unchanged, deferred + session.remaining(), newNotice)
            } finally {
                log?.close()
                driver.close()
            }
        }
    } catch (_: WalletPersistenceException) {
        CredentialStatusMaintenanceResult.Deferred
    } catch (_: StatusMaintenanceStorageException) {
        CredentialStatusMaintenanceResult.Deferred
    }
}

private fun isValidMaintenanceWalletId(id: String): Boolean =
    id.isNotBlank() && id.none { it == '/' || it == '\\' || it == '\u0000' }
