package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.WalletDeferredIssuanceReference
import id.walt.wallet2.mobile.Wallet

/**
 * Wallet-local reference for polling a deferred credential or retrying a pending local save.
 *
 * @constructor Restore a nonblank reference saved with its wallet. Only retained work can be resumed.
 */
public data class DeferredIssuanceId(
    /**
     * Private reference for [Wallet.resumeDeferredIssuance] in the same account. Recover pending IDs with
     * [Wallet.listDeferredIssuance] after reopening.
     */
    public val value: String,
) {
    init { require(value.isNotBlank()) { "Deferred issuance ID must contain a value" } }

    /** Omits the durable reference from diagnostics. */
    public override fun toString(): String = "DeferredIssuanceId(redacted)"
}

/** Typed resume reference shared by a deferred outcome and the retained wallet listing. */
public val WalletDeferredIssuanceReference.deferredId: DeferredIssuanceId get() = DeferredIssuanceId(id)
