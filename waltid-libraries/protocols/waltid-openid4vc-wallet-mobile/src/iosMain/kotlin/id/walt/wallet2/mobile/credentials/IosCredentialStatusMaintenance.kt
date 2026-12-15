package id.walt.wallet2.mobile.credentials

import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.persistence.stores.DriverFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a due-only pass for an existing managed wallet under its private foreground [binding].
 * Use the original [crossProcessAccess] App Group and Keychain settings for a shared wallet.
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
    binding: String,
    crossProcessAccess: WalletAppGroupAccess? = null,
    maxItems: Int = 25,
    budget: Duration = 20.seconds,
): CredentialStatusMaintenanceResult = run {
    var openedKey: id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey? = null
    runCredentialStatusMaintenance(binding, maxItems, budget, open = { enrolled ->
        val factory = DriverFactory(crossProcessAccess?.appGroupIdentifier)
        if (enrolled.location != factory.existingLocation()) null else {
            val key = factory.managedKeyProvider(crossProcessAccess?.keychainAccessGroup)
                .readExistingKey(enrolled.walletId, enrolled.databaseName)
            openedKey = key
            key?.let { factory.openExistingEncryptedDriver(enrolled.databaseName, enrolled.location, it, enrolled.walletId) }
        }
    }, auditKey = { openedKey?.material })
}
