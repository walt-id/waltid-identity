package id.walt.certificate.x509.extension

/**
 * certificatePolicies ::= SEQUENCE SIZE (1..MAX) OF PolicyInformation
 *
 * PolicyInformation ::= SEQUENCE {
 *      policyIdentifier   CertPolicyId,
 *      policyQualifiers   SEQUENCE SIZE (1..MAX) OF PolicyQualifierInfo OPTIONAL }
 *
 * CertPolicyId ::= OBJECT IDENTIFIER
 *
 * Only the policy identifier OIDs are modelled - policy qualifiers (CPS pointers, user notices)
 * are not required by any profile this extension currently backs.
 */
interface CertificatePoliciesExtension : Extension {

    /** Certificate policy object identifiers in extension order. */
    val policyOids: List<String>

    /** Identifiers and container accessors for the certificate policies extension. */
    companion object {

        /** Object identifier used to store and find the certificate policies extension. */
        const val OID = "2.5.29.32"
        /** Display name for the certificate policies extension. */
        const val NAME = "Certificate Policies"

        /**
         * Configures a new certificate policies extension with [block], replacing any previous entry
         * for this OID.
         */
        fun MutableExtensionContainer.extensionCertificatePolicies(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the certificate policies extension, or null if absent or stored under a different
         * type.
         */
        val ExtensionContainer.extensionCertificatePolicies: CertificatePoliciesExtension?
            get() {
                return this.extensions[OID] as? CertificatePoliciesExtension?
            }
    }

    /**
     * Mutable values for the certificate policies extension. Finish configuration before encoding the
     * certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false,
    ) : CertificatePoliciesExtension {
        override val oid: String = OID
        /** Certificate policy object identifiers in extension order. */
        override val policyOids: MutableList<String> = mutableListOf()

        /** Appends a certificate policy object identifier. */
        fun addPolicy(oid: String) {
            policyOids.add(oid)
        }
    }
}
