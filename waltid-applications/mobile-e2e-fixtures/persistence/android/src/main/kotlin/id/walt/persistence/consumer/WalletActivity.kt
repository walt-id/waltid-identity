package id.walt.persistence.consumer

import android.app.Activity
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletFactory
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationSelection
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Standalone instrumented release host. Test operations require a user action and use only the loopback fixture. */
class WalletActivity : Activity() {
    private val scope = MainScope()
    private var opened: Wallet? = null
    private lateinit var result: TextView
    private lateinit var controls: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.setProperty("walt.ssrf.allowLoopback", "true") // This fixture only talks to its controlled localhost issuer.
        window.setDecorFitsSystemWindows(false)
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        result = TextView(this)
        controls.addView(result)
        action("Receive") { wallet ->
            check(wallet.signingIdentity.initialize() is SigningIdentityOperationResult.Active)
            val offer = fixture("/offer/pid").getString("credentialOffer")
            val session = wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(offer)))
            val outcome = (session as IssuanceSession.PreAuthorized).accept(clientId = "persistence-test")
            check(outcome is WalletIssuanceOutcome.Stored && outcome.credentialIds.size == 1)
            "Received ${wallet.credentials().size}"
        }
        action("Present") { wallet ->
            val request = fixture("/presentation/bound").getString("request")
            val preview = (wallet.previewPresentation(request) as PresentationPreviewResult.Ready).preview
            val selected = preview.credentialOptions.single()
            val review = wallet.reviewPresentation(preview.previewHandle,
                PresentationSelection(listOf(PresentationCredentialSelection(selected.queryId, selected.credential.id))))
            check(wallet.submitPresentation(review) is PresentationResult.Transmitted.Succeeded)
            "Presented"
        }
        action("Count") { wallet -> "Stored ${wallet.credentials().size}" }
        action("Erase") { wallet -> wallet.deleteLocalData(); "Erased" }
        setContentView(controls)
    }

    private fun action(label: String, operation: suspend (Wallet) -> String) {
        controls.addView(Button(this).apply {
            text = label
            setOnClickListener {
                for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = false
                scope.launch {
                    try {
                        val config = WalletConfiguration(walletId = "persistence-qa", persistence = persistence(),
                            keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
                        val wallet = opened ?: WalletFactory(this@WalletActivity).open(config).also { opened = it }
                        result.text = operation(wallet)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        result.text = "${label} failed (${failure.javaClass.simpleName})"
                    } finally {
                        android.util.Log.i("WalletPersistenceQA", result.text.toString())
                        for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = true
                    }
                }
            }
        })
    }

    private suspend fun fixture(path: String): JSONObject = withContext(Dispatchers.IO) {
        val connection = URL("http://localhost:18760$path").openConnection() as HttpURLConnection
        try {
            connection.readTimeout = 15_000
            connection.connectTimeout = 15_000
            check(connection.responseCode in 200..299)
            connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { connection.disconnect() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
