package id.walt.certificate.x509.model

/**
 * An [X.509 GeneralName](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.6) represented by its
 * name form and text. Check the target encoder’s supported forms before issuing.
 *
 * @constructor Pair a name form with its textual value.
 */
data class GeneralName(
    /** Name form that determines how to interpret and encode the value. */
    val type: NameType,
    /** Text for this name form, such as a DNS name, URI or textual IP address. */
    val value: String
) {

    /** ASN.1 GeneralName alternatives. Encoders can support a subset. */
    enum class NameType {
        /** DNS domain name. */
        dNSName,
        /** Uniform resource identifier including the scheme. */
        uniformResourceIdentifier,
        /** IP address encoded as address octets in a certificate. */
        IPAddress,
        /** Registered object identifier. */
        registeredID,
        /** X.500 distinguished name. */
        directoryName,
        /** Internet email mailbox. */
        rfc822Name,
        /** Electronic data interchange party name. */
        ediPartyName,
        /** X.400 messaging address. */
        x400Address,
        /** An application-specific name identified by an object identifier. */
        otherName
    }
}