package id.walt.walletdemo.compose.logic

sealed interface WalletSessionState {
    data object NotBootstrapped : WalletSessionState
    data class Resetting(val failure: String? = null) : WalletSessionState
    data object Bootstrapping : WalletSessionState
    data class IdentitySetup(val setup: WalletDemoIdentitySetup) : WalletSessionState

    data class Ready(
        val did: String?,
        val keyId: String,
        val publicJwk: String,
        val signingProtection: WalletDemoSigningProtection,
        val credentials: List<WalletDemoCredential>,
        val credentialRevision: Long = 0,
    ) : WalletSessionState

    data class Failed(
        val message: String,
    ) : WalletSessionState
}
