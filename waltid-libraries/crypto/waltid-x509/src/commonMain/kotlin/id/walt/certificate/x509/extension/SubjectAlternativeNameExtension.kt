package id.walt.certificate.x509.extension

import id.walt.certificate.x509.model.GeneralName

/**
 * Additional names bound to the subject by the issuer. Verify the certificate and apply the relevant
 * name matching policy before relying on them. See [RFC 5280
 * §4.2.1.6](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.6).
 */
interface SubjectAlternativeNameExtension : Extension {

    /** Additional subject identities and their GeneralName forms. */
    val alternativeNames: List<GeneralName>

    /** Identifiers and container accessors for the subject alternative name extension. */
    companion object {
        /** Object identifier used to store and find the subject alternative name extension. */
        const val OID = "2.5.29.17"
        /** Display name for the subject alternative name extension. */
        const val NAME = "Subject Alternative Name"

        /**
         * Configures a new subject alternative name extension with [block], replacing any previous
         * entry for this OID.
         */
        fun MutableExtensionContainer.extensionSan(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the subject alternative name extension, or null if absent or stored under a
         * different type.
         */
        val ExtensionContainer.extensionSan: SubjectAlternativeNameExtension?
            get() {
                val ext = this.extensions[OID]
                return ext as? SubjectAlternativeNameExtension?
            }
    }

    /**
     * Mutable values for the subject alternative name extension. Finish configuration before encoding
     * the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    class Builder(
        override val critical: Boolean = false,
    ) : SubjectAlternativeNameExtension {
        override val oid: String = OID
        /** Additional subject identities and their GeneralName forms. */
        override val alternativeNames: MutableList<GeneralName> = mutableListOf()

        /** Appends a DNS name. */
        fun addDnsName(dnsName: String) {
            alternativeNames.add(GeneralName(GeneralName.NameType.dNSName, dnsName))
        }

        /** Appends a uniform resource identifier. */
        fun addUri(uri: String) {
            alternativeNames.add(GeneralName(GeneralName.NameType.uniformResourceIdentifier, uri))
        }

        /** Appends an Internet email address as an rfc822Name. */
        fun addEmail(email: String) {
            alternativeNames.add(GeneralName(GeneralName.NameType.rfc822Name, email))
        }

        /** Appends a textual IP address for encoding as an address, distinct from a DNS name. */
        fun addIpAddress(ipAddress: String) {
            alternativeNames.add(GeneralName(GeneralName.NameType.IPAddress, ipAddress))
        }
    }
}