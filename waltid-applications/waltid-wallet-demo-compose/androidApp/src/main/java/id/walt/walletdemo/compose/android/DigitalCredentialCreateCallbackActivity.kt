package id.walt.walletdemo.compose.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import id.walt.walletdemo.compose.logic.matchesWalletAuthorization

/** Isolates Chrome's CLEAR_TOP callback from the in-flight Credential Manager request stack. */
class DigitalCredentialCreateCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val delivery = uri?.let { DigitalCredentialCreateAuthHandoff.deliver(this, it) }
        val reapproved = uri != null && delivery == DigitalCredentialCreateAuthHandoff.Delivery.Unmatched &&
            matchesWalletAuthorization(this, demoWalletConfig().walletId, DigitalCredentialCreateAuthHandoff.REDIRECT_URI, uri)
        if (delivery == DigitalCredentialCreateAuthHandoff.Delivery.Orphan || reapproved) {
            // The wallet drains the original orphan, or completes its own freshly approved launch.
            startActivity(Intent(this, MainActivity::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
        finish()
    }
}
