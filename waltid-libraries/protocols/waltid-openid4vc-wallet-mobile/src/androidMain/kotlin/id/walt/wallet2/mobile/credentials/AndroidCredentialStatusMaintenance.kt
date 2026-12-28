package id.walt.wallet2.mobile.credentials

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.UserManager
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a due-only pass for an existing managed wallet under its private foreground [binding].
 * Use the credential-protected application [context]. Locked or device-protected access defers work.
 * [maxItems] bounds attempts (1 through 1000), including unreadable rows. Fresh rows can be
 * scanned without spending it. [budget] must be positive and finite. It is cooperative and cannot
 * interrupt synchronous open or close. Cancellation can follow a commit and yield no counts.
 *
 * The app owns scheduling and expiration. Compare the delivered grant with the current one before
 * retiring a schedule or posting a generic alert. Reconcile local status on unlock even after interruption.
 * See [background checks](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status#schedule-background-status-checks).
 *
 * @throws IllegalArgumentException if an admitted pass has invalid work limits.
 */
public suspend fun refreshDueStatusesForExistingWallet(
    context: Context,
    binding: String,
    maxItems: Int = 25,
    budget: Duration = 20.seconds,
): CredentialStatusMaintenanceResult {
    val application = context.applicationContext
    if (context.isDeviceProtectedStorage || !application.getSystemService(UserManager::class.java).isUserUnlocked) {
        return CredentialStatusMaintenanceResult.Deferred
    }
    return try {
        var openedKey: id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey? = null
        runCredentialStatusMaintenance(binding, maxItems, budget, open = { enrolled ->
            val key = AndroidDatabaseEncryptionKeyProvider(application)
                .readExistingKey(enrolled.walletId, enrolled.databaseName)
            openedKey = key
            key?.let { DriverFactory(application).openExistingEncryptedDriver(enrolled.databaseName, enrolled.location, it, enrolled.walletId) }
        }, auditKey = { openedKey?.material })
    } catch (_: SQLiteException) {
        CredentialStatusMaintenanceResult.Deferred
    }
}
