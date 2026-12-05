package id.walt.openid4vci.dpop

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The DPoP key selected when the wallet made its authorization request. */
@Serializable
sealed interface DPoPBinding {
    @Serializable
    @SerialName("unbound")
    data object Unbound : DPoPBinding

    @Serializable
    @SerialName("bound")
    data class Bound(val jwkThumbprint: String) : DPoPBinding
}
