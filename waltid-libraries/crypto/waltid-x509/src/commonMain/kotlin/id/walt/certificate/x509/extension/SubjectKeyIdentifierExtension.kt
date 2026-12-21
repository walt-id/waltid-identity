package id.walt.certificate.x509.extension

import kotlinx.io.bytestring.ByteString

/**
 * Identifies the certified public key for certificate path building. See [RFC 5280
 * §4.2.1.2](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.2).
 */
interface SubjectKeyIdentifierExtension : Extension {

    /** Identifier for the subject public key. An issuer can refer to it in an authority key identifier. */
    val keyIdentifier: ByteString

    /** Identifiers and container accessors for the subject key identifier extension. */
    companion object {

        /** Object identifier used to store and find the subject key identifier extension. */
        const val OID = "2.5.29.14"
        /** Display name for the subject key identifier extension. */
        const val NAME= "Subject Key Identifier"

        /**
         * When building a certificate, value will be set by the Certificate Signer
         */
        fun MutableExtensionContainer.extensionSubjectKeyIdentifier(block: (Builder.() -> Unit)? = null) {
            val builder = Builder(oid = OID, keyIdentifier = ByteString())
            block?.invoke(builder)
            this.extensions[OID] = builder
        }

        /**
         * Returns the subject key identifier extension, or null if absent or stored under a different
         * type.
         */
        val ExtensionContainer.extensionSubjectKeyIdentifier: SubjectKeyIdentifierExtension?
            get() {
                return this.extensions[OID] as? SubjectKeyIdentifierExtension?
            }

    }

    /**
     * Mutable values for the subject key identifier extension. Finish configuration before encoding
     * the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override val oid: String = OID,
        override var critical: Boolean = false,
        /**
         * Identifier for the subject public key. An issuer can refer to it in an authority key
         * identifier.
         */
        override var keyIdentifier: ByteString = ByteString(),
    ) : SubjectKeyIdentifierExtension
}