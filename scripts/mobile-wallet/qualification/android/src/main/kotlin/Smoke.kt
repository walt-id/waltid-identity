package example.wallet

import android.app.Activity
import android.os.Bundle
import android.util.Log
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.handlers.IssuanceRetry
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.*
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.issuance.*
import id.walt.wallet2.mobile.presentation.*
import kotlinx.coroutines.runBlocking
import java.net.URL
import java.net.URLEncoder

private const val origin = "http://127.0.0.1:39348"

private fun peer(path: String, data: String? = null): String {
    val connection = URL("$origin/$path").openConnection()
    connection.connectTimeout = 10_000
    connection.readTimeout = 10_000
    if (data != null) {
        connection.doOutput = true
        connection.outputStream.use { it.write(data.toByteArray()) }
    }
    return connection.getInputStream().bufferedReader().use { it.readText() }
}

// One command per process. Only opaque handles and the synthetic browser return survive in the host.
class Smoke : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val step = intent.getStringExtra("step") ?: return finish()
        val account = intent.getStringExtra("account") ?: return finish()
        Thread {
            try {
                runBlocking { runStep(account, step) }
                Log.i("WalletAlpha", "PASS $account $step")
            } catch (e: Throwable) {
                Log.e("WalletAlpha", "FAIL $account $step ${e.javaClass.simpleName} ${e.stackTrace.firstOrNull()}")
            } finally {
                runOnUiThread { finish() }
            }
        }.start()
    }

    private suspend fun runStep(account: String, step: String) {
        // Only for the disposable emulator and synthetic loopback peer.
        System.setProperty("walt.ssrf.allowLoopback", "true")
        val config = WalletConfiguration(
            walletId = account,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            issuance = IssuanceConfiguration(developmentHttpOrigins = setOf(origin)),
        )
        val prefs = getSharedPreferences(account, MODE_PRIVATE)
        val wallet = Wallet.open(applicationContext, config, interactionContextProvider = { null })
        try {
            if (step in listOf("offer", "partial", "authorize")) {
                val options = wallet.signingIdentity.creationOptions() as SigningIdentityCreationOptions.Available
                check(wallet.signingIdentity.create(options.recommended) is SigningIdentityOperationResult.Active)
                val uri = URLEncoder.encode("$origin/offer/$step", "UTF-8")
                val offer = CredentialOfferInput.Uri("openid-credential-offer://?credential_offer_uri=$uri")
                val session = wallet.startIssuance(IssuanceRequest(offer))
                val edit = prefs.edit().putString("session", session.id.value)
                if (step == "authorize") {
                    val pending = (session as IssuanceSession.AuthorizationCode).beginAuthorization(
                        IssuanceClientRegistration("android-alpha-consumer", "example.wallet:/return")
                    )
                    edit.putString("auth", pending.id.value)
                    edit.putString("callback", peer("authorize", pending.request.url))
                } else {
                    check(session is IssuanceSession.PreAuthorized)
                }
                check(edit.commit())
                return
            }

            val key = IssuanceSessionId(prefs.getString("session", null)!!)
            when (step) {
                "complete" -> {
                    val auth = IssuanceAuthorizationId(prefs.getString("auth", null)!!)
                    val result = wallet.completeAuthorization(auth, prefs.getString("callback", null)!!)
                    check(result is WalletIssuanceOutcome.Stored)
                }
                "wrong", "accept", "lose" -> {
                    val session = wallet.resumeIssuance(key) as IssuanceSession.PreAuthorized
                    val result = session.accept(transactionCode = if (step == "wrong") "0000" else "1234")
                    when (step) {
                        "wrong" -> {
                            check(result is WalletIssuanceOutcome.Failed && result.retry == IssuanceRetry.OFFER)
                            check(result.storedCredentialIds.isEmpty())
                        }
                        "accept" -> check(result is WalletIssuanceOutcome.Stored)
                        "lose" -> {
                            check(result is WalletIssuanceOutcome.Failed && result.retry == null)
                            check(result.error.code == WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
                            check(prefs.edit().putString("saved", result.storedCredentialIds.single()).commit())
                        }
                    }
                }
                else -> {
                    val id = wallet.credentialSummaries().single().id
                    check(wallet.recentIssuanceResults(key).single().storedCredentialIds == listOf(id))
                    if (step == "reconcile") {
                        check(id == prefs.getString("saved", null) && wallet.resumeIssuance(key) == null)
                        check(peer("reconciled") == "ok")
                    } else {
                        wallet.present(id, step)
                    }
                }
            }
        } finally {
            wallet.close()
        }
    }

    private suspend fun Wallet.present(id: String, step: String) {
        val preview = (previewPresentation(peer("request")) as PresentationPreviewResult.Ready).preview
        check(preview.request.responseUri == "demo:/return?account=a%2Fb")
        check(preview.request.requestAuthentication is PresentationRequestAuthentication.Unauthenticated)
        check(preview.credentialOptions.single().credential.id == id)
        if (step == "dismiss") {
            discardPresentationPreview(preview.previewHandle)
            return
        }
        val result = if (step == "refuse") {
            rejectPresentation(preview.previewHandle)
        } else {
            check(step == "share")
            val selection = PresentationSelection(listOf(PresentationCredentialSelection("pid", id)))
            val review = reviewPresentation(preview.previewHandle, selection)
            val claims = review.claims.credentials.single().claimsJson
            check("Synthetic" in claims && "Not requested" !in claims)
            submitPresentation(review)
        }
        check(peer(step, (result as PresentationResult.OpenUrl).url) == "ok")
    }
}
