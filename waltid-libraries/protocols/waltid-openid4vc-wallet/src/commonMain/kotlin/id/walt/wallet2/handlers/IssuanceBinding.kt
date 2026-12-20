package id.walt.wallet2.handlers

import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.openid4vci.CryptographicBindingMethod
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry.SupportedFormat
import kotlinx.serialization.Serializable

/** What the wallet needs to prove possession for one offered credential. Key and attestation checks still run at acceptance. */
sealed interface IssuanceBindingRequirement {
    /** The configuration does not request a holder proof. Access-token protection is independent. */
    data object NoProof : IssuanceBindingRequirement

    /** A key alone suffices. The mobile wallet prefers this for SD-JWT VC and mdoc. */
    data object DirectKey : IssuanceBindingRequirement

    /** A DID with a verification method for the selected holder key is required. */
    @ConsistentCopyVisibility
    data class Did internal constructor(
        /** Advertised method names without the `did:` prefix, for example `key` or `jwk`. */
        val methods: Set<String>,
    ) : IssuanceBindingRequirement {
        init { require(methods.isNotEmpty()) }
    }

    /** This configuration offers no usable combination of proof and binding. Choose another configuration. */
    data object Unsupported : IssuanceBindingRequirement
}

/** How to correct a holder choice before a token request or browser handoff. */
enum class IssuanceBindingFailureReason {
    /** Supply a DID for the selected key using an advertised method. */
    MISSING_DID,
    /** Select a compatible key and, when needed, a DID that identifies that key. */
    INCOMPATIBLE_HOLDER,
    /** Choose another credential configuration. Changing the holder alone cannot help. */
    UNSUPPORTED_BINDING,
}

/** A rejected choice in the submitted selections. Keep their order until acceptance returns. */
@Serializable
@ConsistentCopyVisibility
data class IssuanceBindingFailure internal constructor(
    /** How to correct the choice. */
    val reason: IssuanceBindingFailureReason,
    /** Zero-based index in the submitted list, or zero for an implicit single selection. */
    val selectionIndex: Int,
    /** Zero-based copy within the selection, or null when the whole selection is affected. */
    val holderIndex: Int? = null,
) {
    init {
        require(selectionIndex >= 0 && (holderIndex == null || holderIndex >= 0))
        when (reason) {
            IssuanceBindingFailureReason.UNSUPPORTED_BINDING -> require(holderIndex == null)
            IssuanceBindingFailureReason.INCOMPATIBLE_HOLDER -> require(holderIndex != null)
            IssuanceBindingFailureReason.MISSING_DID -> Unit // All newly generated keys can be affected.
        }
    }
}

/** The wallet rejected the selected binding before authorization or proof generation. */
class IssuanceBindingException internal constructor(
    /** Recovery decision shared with [WalletIssuanceError.bindingFailure]. */
    val bindingFailure: IssuanceBindingFailure,
    message: String,
) : IllegalArgumentException(message)

internal fun unsupportedBinding(selectionIndex: Int): Nothing = throw IssuanceBindingException(
    IssuanceBindingFailure(IssuanceBindingFailureReason.UNSUPPORTED_BINDING, selectionIndex),
    "No supported holder proof and binding are available. Select a different credential.",
)

internal fun CredentialConfiguration.bindingRequirement(optInHolderDids: Boolean): IssuanceBindingRequirement {
    val proofs = proofTypesSupported ?: return IssuanceBindingRequirement.NoProof
    val jwt = proofs["jwt"] ?: return IssuanceBindingRequirement.Unsupported
    if (JwsAlgorithm.entries.none { it.identifier in jwt.proofSigningAlgValuesSupported }) {
        return IssuanceBindingRequirement.Unsupported
    }
    // CredentialConfiguration requires nonempty binding methods whenever it advertises proofs.
    val methods = checkNotNull(cryptographicBindingMethodsSupported)
    val needsDid = optInHolderDids && format.value in jwtSecuredW3cCredentialFormats
    if (!needsDid && methods.any { it is CryptographicBindingMethod.Jwk || it is CryptographicBindingMethod.CoseKey }) {
        return IssuanceBindingRequirement.DirectKey
    }
    val didMethods = advertisedDidMethods()
    return if (didMethods.isEmpty()) IssuanceBindingRequirement.Unsupported else IssuanceBindingRequirement.Did(didMethods)
}

private fun CredentialConfiguration.advertisedDidMethods(): Set<String> =
    cryptographicBindingMethodsSupported.orEmpty().mapNotNullTo(mutableSetOf()) {
        (it as? CryptographicBindingMethod.Did)?.method
    }

/** A direct key suffices on either platform. Preserve the shared wallet's optional DID preference. */
internal fun CredentialConfiguration.proofDidMethods(
    requirement: IssuanceBindingRequirement,
    optIn: Boolean,
    selectionIndex: Int,
): Set<String> = when (requirement) {
    IssuanceBindingRequirement.Unsupported -> unsupportedBinding(selectionIndex)
    IssuanceBindingRequirement.NoProof -> emptySet()
    is IssuanceBindingRequirement.Did -> requirement.methods
    IssuanceBindingRequirement.DirectKey -> {
        val canonical = WalletPresentationFormatRegistry.resolve(format.value)
        if (optIn && (canonical == SupportedFormat.DC_SD_JWT || canonical == SupportedFormat.MSO_MDOC)) emptySet()
        else advertisedDidMethods()
    }
}
