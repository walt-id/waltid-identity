package examples

import id.walt.wallet2.mobile.identity.SigningIdentityFailure
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.identity.SigningIdentityPendingAction

// doc-snippet:start kotlin-account
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.identity.SigningIdentityState

suspend fun AccountScreen.showIdentity(wallet: Wallet) {
    val identity = wallet.signingIdentity
    when (val state = identity.state()) {
        SigningIdentityState.Absent -> offerSetupOrRecovery(identity)
        is SigningIdentityState.Active -> handleResult(identity.initialize())
        is SigningIdentityState.Pending -> reviewPending(state.identityId, state.action)
        is SigningIdentityState.Unavailable -> checkAccessOrRepair(state.identityId, state.reason)
    }
}
// doc-snippet:end kotlin-account

interface AccountScreen {
    suspend fun offerSetupOrRecovery(identity: SigningIdentityManager)
    fun handleResult(result: SigningIdentityOperationResult)
    fun reviewPending(id: String, action: SigningIdentityPendingAction)
    fun checkAccessOrRepair(id: String?, reason: SigningIdentityFailure)
}
