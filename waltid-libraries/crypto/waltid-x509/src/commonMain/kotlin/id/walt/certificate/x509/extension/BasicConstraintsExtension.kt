package id.walt.certificate.x509.extension

/**
 * States whether the subject may act as a certification authority and limits subordinate CA depth. See
 * [RFC 5280 §4.2.1.9](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.9).
 */
interface BasicConstraintsExtension : Extension {
    /** True if the subject may act as a CA, subject to key usage and path validation. */
    val cA: Boolean
    /**
     * Maximum number of non-self-issued intermediate CA certificates below this CA. Zero permits
     * direct end entities. Null adds no limit here.
     */
    val pathLenConstraint: Int?

    /** Identifiers and container accessors for the basic constraints extension. */
    companion object {
        /** Object identifier used to store and find the basic constraints extension. */
        const val OID = "2.5.29.19"
        /** Display name for the basic constraints extension. */
        const val NAME = "Basic Constraints"

        /**
         * Configures a new basic constraints extension with [block], replacing any previous entry for
         * this OID.
         */
        fun MutableExtensionContainer.extensionBasicConstraints(block: Builder.() -> Unit) {
            val builder = Builder(oid = OID)
            builder.block()
            this.extensions[OID] = builder
        }

        /** Returns the basic constraints extension, or null if absent or stored under a different type. */
        val ExtensionContainer.extensionBasicConstraints: BasicConstraintsExtension?
            get() {
                return this.extensions[OID] as? BasicConstraintsExtension?
            }

    }

    /**
     * Mutable values for the basic constraints extension. Finish configuration before encoding the
     * certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override val oid: String,
        override var critical: Boolean = true,
        /** True if the subject may act as a CA, subject to key usage and path validation. */
        override var cA: Boolean = false,
        /**
         * Maximum number of non-self-issued intermediate CA certificates below this CA. Zero permits
         * direct end entities. Null adds no limit here.
         */
        override var pathLenConstraint: Int? = null,
    ) : BasicConstraintsExtension

}