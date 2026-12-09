package example.wallet

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.mobile.*
import id.walt.wallet2.mobile.identity.*
import kotlinx.coroutines.runBlocking

/** Exercise the optimized consumer itself, including key creation and reopening its database. */
class Smoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) = start()

    override fun onStart() = runBlocking {
        val config = WalletConfiguration(
            walletId = "smoke",
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        val wallet = Wallet.open(targetContext, config, interactionContextProvider = { null })
        val created = try {
            val options = wallet.signingIdentity.creationOptions() as SigningIdentityCreationOptions.Available
            (wallet.signingIdentity.create(options.recommended) as SigningIdentityOperationResult.Active).identity
        } finally {
            wallet.close()
        }
        val reopened = Wallet.open(targetContext, config, interactionContextProvider = { null })
        try {
            check((reopened.signingIdentity.state() as SigningIdentityState.Active).identity == created)
        } finally {
            reopened.close()
        }
        finish(Activity.RESULT_OK, Bundle())
    }
}
