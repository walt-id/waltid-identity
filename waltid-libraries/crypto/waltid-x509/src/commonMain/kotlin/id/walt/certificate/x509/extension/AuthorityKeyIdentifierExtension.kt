package id.walt.certificate.x509.extension

import id.walt.certificate.x509.model.GeneralName
import kotlinx.io.bytestring.ByteString

/**
 * Identifies the certificate issuer’s signing key. Use it to find candidate issuers during path
 * building. See [RFC 5280 §4.2.1.1](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.1).
 */
interface AuthorityKeyIdentifierExtension : Extension {

    /**
     * Identifier of the authority’s signing key. Match it against a candidate issuer’s subject key
     * identifier.
     */
    val keyIdentifier: ByteString?
    /** Issuer names of the authority certificate, paired with its serial number when present. */
    val authorityCertIssuer: List<GeneralName>?
    /** Raw serial number of the authority certificate, paired with its issuer names. */
    val authorityCertSerialNumberRaw: ByteString?

    /** Identifiers and container accessors for the authority key identifier extension. */
    companion object {

        /** Object identifier used to store and find the authority key identifier extension. */
        const val OID = "2.5.29.35"
        /** Display name for the authority key identifier extension. */
        const val NAME = "Authority Key Identifier"

        /**
         * Configures a new authority key identifier extension with [block], replacing any previous
         * entry for this OID.
         */
        fun MutableExtensionContainer.extensionAuthorityKeyIdentifier(block: (Builder.() -> Unit)? = null) {
            val builder =
                Builder(keyIdentifier = ByteString(), authorityCertIssuer = null, authorityCertSerialNumberRaw = null)
            block?.invoke(builder)
            this.extensions[OID] = builder
        }

        /**
         * Returns the authority key identifier extension, or null if absent or stored under a
         * different type.
         */
        val ExtensionContainer.extensionAuthorityKeyIdentifier: AuthorityKeyIdentifierExtension?
            get() {
                return this.extensions[OID] as? AuthorityKeyIdentifierExtension?
            }

    }

    /**
     * Mutable values for the authority key identifier extension. Finish configuration before encoding
     * the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false,
        /**
         * Identifier of the authority’s signing key. Match it against a candidate issuer’s subject key
         * identifier.
         */
        override var keyIdentifier: ByteString = ByteString(),
        /** Issuer names of the authority certificate, paired with its serial number when present. */
        override var authorityCertIssuer: List<GeneralName>?,
        /** Raw serial number of the authority certificate, paired with its issuer names. */
        override var authorityCertSerialNumberRaw: ByteString?
    ) : AuthorityKeyIdentifierExtension {
        override val oid: String = OID
    }
}