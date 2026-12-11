package examples

// doc-snippet:start kotlin-maintenance
import android.content.Context
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenanceResult
import id.walt.wallet2.mobile.credentials.refreshDueStatusesForExistingWallet

suspend fun enableChecks(wallet: Wallet): String? =
    wallet.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)?.binding

suspend fun runCheck(context: Context, savedBinding: String): CredentialStatusMaintenanceResult =
    refreshDueStatusesForExistingWallet(context.applicationContext, savedBinding)
// doc-snippet:end kotlin-maintenance
