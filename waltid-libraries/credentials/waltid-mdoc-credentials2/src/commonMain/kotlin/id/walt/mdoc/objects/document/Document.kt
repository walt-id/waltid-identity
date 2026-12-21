package id.walt.mdoc.objects.document

import id.walt.mdoc.objects.DeviceSigned
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One document in an mdoc response under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html)
 * §8.3.2.1.2.3. Check the issuer evidence and session-bound device proof separately.
 *
 * @constructor The model permits an absent device proof. Require it when validating a presentation that
 *   needs device authentication.
 */
@Serializable
data class Document(
    /** Document type claimed in the response. Match it to the issuer’s signed type. */
    @SerialName("docType")
    val docType: String,

    /** Disclosed issuer items and the signed Mobile Security Object used to verify them. */
    @SerialName("issuerSigned")
    val issuerSigned: IssuerSigned,

    /**
     * Optional device fields and session proof. A response can require proof even when it contains no
     * device fields.
     */
    @SerialName("deviceSigned")
    val deviceSigned: DeviceSigned? = null,

    /**
     * Reported failures by namespace and requested element identifier, or null when no error map was
     * supplied.
     */
    @SerialName("errors")
    val errors: Map<String, Map<String, Int>>? = null
)
