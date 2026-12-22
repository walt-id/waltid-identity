package id.walt.wallet2.mobile

import io.ktor.http.URLBuilder

/** Offline Swift bridge peer. Signatures use software keys and simulated platform authorization. */
public class PaymentReviewTestSession {
    public var request: String = ""
        private set

    public suspend fun openWallet(): Wallet {
        val provider = SyntheticPaymentProvider.create()
        val fixture = scaWalletFixture(provider.key, provider, includeAddress = true)
        request = URLBuilder("openid4vp://authorize").apply {
            parameters["client_id"] = "redirect_uri:https://verifier.example/callback"
            parameters["response_type"] = "vp_token"
            parameters["response_mode"] = "fragment"
            parameters["nonce"] = "bridge-test"
            for (name in listOf("dcql_query", "transaction_data")) parameters[name] = fixture.request.getValue(name).toString()
        }.buildString()
        return fixture.wallet
    }
}
