package id.walt.wallet2.mobile.credentials

import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The managed-database background worker cannot open a host store after process death. */
public suspend fun refreshDueStatusesForExistingWallet(
    binding: String,
    crossProcessAccess: WalletAppGroupAccess? = null,
    maxItems: Int = 25,
    budget: Duration = 20.seconds,
): CredentialStatusMaintenanceResult {
    require(maxItems in 1..1000 && budget.isFinite() && budget.isPositive())
    return CredentialStatusMaintenanceResult.Ineligible
}
