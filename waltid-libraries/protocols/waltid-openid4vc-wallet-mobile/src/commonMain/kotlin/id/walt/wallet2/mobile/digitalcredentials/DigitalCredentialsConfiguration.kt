package id.walt.wallet2.mobile.digitalcredentials

import id.walt.wallet2.mobile.proximity.ProximityReaderTrustEvaluator

/**
 * Who may receive an Annex C response after holder consent. The platform origin and mdoc reader
 * identity are distinct. Both policies reject bad signatures, revocation and evaluator failures.
 */
public sealed class AnnexCReaderPolicy {
    /** Evaluator for verified signatures, shared with proximity. Null establishes no reader trust. */
    public abstract val evaluator: ProximityReaderTrustEvaluator?

    /**
     * Require verified signatures and a trusted decision covering the whole request before signing.
     * On deferred platforms this check can finish only after Share.
     *
     * @constructor Use the deployment's trust anchors and revocation policy.
     */
    public class RequireTrusted(override val evaluator: ProximityReaderTrustEvaluator) : AnnexCReaderPolicy()

    /**
     * Allow an anonymous reader or a valid signature without established trust. Explain this at consent.
     *
     * @constructor Supply [evaluator] to identify trusted readers or check revocation.
     */
    public class AllowUntrusted(override val evaluator: ProximityReaderTrustEvaluator? = null) : AnnexCReaderPolicy()
}

/** Destination selected when opening a wallet for system picker registration. */
public sealed interface CredentialRegistrationTarget {
    /**
     * Use the built-in adapter. Android registers claim paths with type labels and the app icon.
     * iOS saves mdoc identifiers and types in the configured App Group. Neither fetches artwork.
     */
    public data object Platform : CredentialRegistrationTarget
}

/**
 * OS digital credential integration. Registration and shared storage are independent.
 *
 * @constructor Omit [registry] to leave registration off. Shared access requires two nonblank group IDs.
 */
public data class DigitalCredentialsConfiguration(
    /**
     * Opt in with [CredentialRegistrationTarget.Platform] or an explicit [CredentialRegistry].
     * A custom adapter receives decoded fields, display text and artwork candidates, which can identify
     * the holder. Omitting this setting does not remove earlier entries. Use the wallet's withdrawal operation.
     */
    public val registry: CredentialRegistrationTarget? = null,
    /** Set an explicit reader policy to present via ISO 18013-7 Annex C. Null disables this protocol. */
    public val annexCReaderPolicy: AnnexCReaderPolicy? = null,
    /** Shared container and Keychain access for a provider extension. */
    public val crossProcessAccess: WalletAppGroupAccess? = null,
    /**
     * Host callback after an automatic update on identity activation, credential changes or wallet deletion,
     * even on failure. For explicit refresh or withdrawal use the returned result.
     * Ordinary callback failures are ignored. Cancellation can propagate after the wallet change has committed.
     */
    public val onRegistrationChanged: suspend () -> Unit = {},
) {
    internal fun resolveRegistry(platform: () -> CredentialRegistry): CredentialRegistry =
        when (registry) {
            null -> DisabledCredentialRegistry(platform)
            CredentialRegistrationTarget.Platform -> platform()
            is CredentialRegistry -> registry
        }

    init {
        crossProcessAccess?.let {
            require(it.appGroupIdentifier.isNotBlank() && it.keychainAccessGroup.isNotBlank()) {
                "App Group and Keychain access group must both be nonblank"
            }
        }
    }
}
