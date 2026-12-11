package id.walt.mdoc.objects.mso

import id.walt.cose.CoseKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Device authentication key and data permissions in the signed MSO under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §9.1.2.4.
 *
 * @constructor Supply the device public key. Omit authorizations when the device only authenticates the
 *   session.
 */
@Serializable
data class DeviceKeyInfo(
    /** Public COSE key for checking device authentication. Exclude private key material. */
    @SerialName("deviceKey")
    val deviceKey: CoseKey,

    /**
     * Issuer permission to attest device-signed elements. Absence grants no such elements and still allows
     * session authentication.
     */
    @SerialName("keyAuthorizations")
    val keyAuthorizations: KeyAuthorization? = null,

    /**
     * Optional key metadata. Positive identifiers are reserved for future use and negative ones for
     * proprietary use. This model supports text values only.
     */
    @SerialName("keyInfo")
    val keyInfo: Map<Int, String>? = null
)
