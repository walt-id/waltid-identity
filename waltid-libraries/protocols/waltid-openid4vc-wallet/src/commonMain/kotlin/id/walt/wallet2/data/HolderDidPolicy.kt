package id.walt.wallet2.data

/** How a wallet chooses a holder identity when issuing or presenting credentials. */
sealed interface HolderDidPolicy {
    /** Keep the server wallet defaults. Look up the configured DID, then the store default, then the static DID. */
    data object WalletDefault : HolderDidPolicy

    /**
     * Mobile wallets can store and restore DIDs without automatically using them. Issuance
     * prefers direct key binding when offered and keeps the chosen binding once the app accepts.
     *
     * When a DID is required, the caller can supply one explicitly. Without [activeDid] this is
     * the only option. Supplying the callback also allows automatic selection at request time.
     * For a key-bound credential, presentation prefers its registered subject DID over the active
     * identity. A callback returning null still permits that per-credential choice.
     *
     * The wallet checks the selected DID against the signing key. It never creates a DID or
     * falls back to the first stored DID to satisfy a request.
     */
    class OptIn(internal val activeDid: (suspend () -> String?)? = null) : HolderDidPolicy {
        internal suspend fun presentationDid(store: WalletDidStore?, boundSubject: String?): String? {
            if (activeDid == null) return null
            if (boundSubject != null && store?.getDid(boundSubject) != null) return boundSubject
            return activeDid()
        }
    }
}
