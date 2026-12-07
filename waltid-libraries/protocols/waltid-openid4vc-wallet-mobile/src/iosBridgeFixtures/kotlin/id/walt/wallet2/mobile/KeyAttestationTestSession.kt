package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.swiftinterop.WalletBridgeIssuanceConfiguration
import id.walt.wallet2.mobile.swiftinterop.toIssuanceConfiguration

/** Keeps the issuer, provider trace and durable stores while the Swift caller replaces its wallet. */
public class KeyAttestationTestSession {
    private val peer = KeyAttestationIssuer()
    public val exchanges: Int get() = peer.tokenCalls
    public val providerCalls: Int get() = peer.providerBodies.size
    public val credentialCalls: Int get() = peer.proofs.size
    public val tokenClientId: String? get() = peer.tokenClientId
    public val proofIssuer: String? get() = peer.proofIssuer
    public val unitClientId: String? get() = peer.unitClientIds.singleOrNull()

    public suspend fun openWallet(configuration: WalletBridgeIssuanceConfiguration): Wallet {
        val issuance = configuration.toIssuanceConfiguration()
        return peer.open(issuance.keyAttestationProviderResolver, requireNotNull(issuance.walletProvider))
    }
}
