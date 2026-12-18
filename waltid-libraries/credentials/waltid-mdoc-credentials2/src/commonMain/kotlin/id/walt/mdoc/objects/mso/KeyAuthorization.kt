package id.walt.mdoc.objects.mso

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Issuer permissions for device-signed elements under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §9.1.2.4. The reader must check each returned
 * device element against these grants.
 *
 * @constructor Grant a namespace as a whole or list individual elements within it. The caller must keep
 *   those namespace sets disjoint.
 */
@Serializable
data class KeyAuthorization(
    /** Namespaces in which the device key may authenticate every element. Null grants no whole namespace. */
    @SerialName("nameSpaces")
    val namespaces: List<String>? = null,

    /**
     * Specific element names the device key may authenticate, grouped by namespace. Null grants no
     * individual elements.
     */
    @SerialName("dataElements")
    val dataElements: Map<String, List<String>>? = null
)
