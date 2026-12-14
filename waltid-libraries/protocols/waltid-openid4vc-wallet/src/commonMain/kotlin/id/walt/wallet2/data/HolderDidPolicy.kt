package id.walt.wallet2.data

/**
 * How [Wallet] selects an existing holder DID for issuance and presentation.
 * The caller sets the policy when constructing the wallet. Neither policy creates DIDs
 * or changes how the wallet resolves issuer and verifier DIDs.
 *
 * Wallet API v2 uses [WalletDefault], including for browser clients. The Android and iOS
 * SDKs select [HolderDidPolicy.OptIn].
 */
sealed interface HolderDidPolicy {
    /**
     * Default for [Wallet]. When the caller omits a DID, [Wallet.defaultDid] tries the configured
     * DID, the store default, then the static DID. Issuance can use a matching DID even when the
     * issuer also accepts direct key binding.
     */
    data object WalletDefault : HolderDidPolicy

    /**
     * Issuance prefers direct binding for SD-JWT VC and mdoc when offered. JWT-secured W3C
     * credentials that require a proof use a matching holder DID.
     * Storing or restoring a DID does not enable automatic selection.
     *
     * When a DID is required, the caller can supply one explicitly. Without `activeDid` this is
     * the only option. Supplying the callback also allows automatic selection at request time.
     * For a key-bound credential, presentation prefers its registered subject DID over the active
     * identity. A callback returning null still permits that per-credential choice.
     *
     * The wallet skips the [HolderDidPolicy.WalletDefault] fallbacks and checks the selected DID against the signing key.
     * [Wallet] equality and hashing use the policy instance.
     */
    class OptIn(internal val activeDid: (suspend () -> String?)? = null) : HolderDidPolicy {
        internal suspend fun presentationDid(store: WalletDidStore?, boundSubject: String?): String? {
            if (activeDid == null) return null
            if (boundSubject != null && store?.getDid(boundSubject) != null) return boundSubject
            return activeDid()
        }
    }
}
