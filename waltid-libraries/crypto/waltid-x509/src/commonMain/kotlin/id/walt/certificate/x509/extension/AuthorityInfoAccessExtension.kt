package id.walt.certificate.x509.extension

import id.walt.certificate.x509.model.GeneralName

/**
 * AuthorityInfoAccessSyntax ::= SEQUENCE SIZE (1..MAX) OF AccessDescription
 *
 * AccessDescription ::= SEQUENCE {
 *      accessMethod          OBJECT IDENTIFIER,
 *      accessLocation        GeneralName }
 *
 * id-ad-caIssuers OBJECT IDENTIFIER ::= { id-ad 2 } -- 1.3.6.1.5.5.7.48.2
 * id-ad-ocsp      OBJECT IDENTIFIER ::= { id-ad 1 } -- 1.3.6.1.5.5.7.48.1
 */
interface AuthorityInfoAccessExtension : Extension {

    /** Access methods paired with the locations that provide them. */
    val accessDescriptions: List<AccessDescription>

    /** Service advertised by an authority information access entry. */
    enum class AccessMethod(
        /** Object identifier of the access method. */
        val oid: String,
    ) {
        /** Retrieval of certificates that can help construct an issuer path. */
        caIssuers("1.3.6.1.5.5.7.48.2"),
        /** Online Certificate Status Protocol responder. */
        ocsp("1.3.6.1.5.5.7.48.1")
    }

    /**
     * Pairs a service with one location. The certificate alone cannot authorize network access.
     *
     * @constructor Supply the service type and location advertised by the issuer.
     */
    data class AccessDescription(
        /** Service available at this location. */
        val accessMethod: AccessMethod,
        /** Advertised service address. Apply the caller’s network policy before fetching it. */
        val accessLocation: GeneralName
    )

    /** Identifiers and container accessors for the authority information access extension. */
    companion object {

        /** Object identifier used to store and find the authority information access extension. */
        const val OID = "1.3.6.1.5.5.7.1.1"
        /** Display name for the authority information access extension. */
        const val NAME = "Authority Information Access"

        /**
         * Configures a new authority information access extension with [block], replacing any previous
         * entry for this OID.
         */
        fun MutableExtensionContainer.extensionAuthorityInfoAccess(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the authority information access extension, or null if absent or stored under a
         * different type.
         */
        val ExtensionContainer.extensionAuthorityInfoAccess: AuthorityInfoAccessExtension?
            get() {
                return this.extensions[OID] as? AuthorityInfoAccessExtension?
            }
    }

    /**
     * Mutable values for the authority information access extension. Finish configuration before
     * encoding the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false,
    ) : AuthorityInfoAccessExtension {
        override val oid: String = OID
        /** Access methods paired with the locations that provide them. */
        override val accessDescriptions: MutableList<AccessDescription> = mutableListOf()

        /** Adds a URI for retrieving issuer certificates. */
        fun addCaIssuerUri(uri: String) {
            accessDescriptions.add(
                AccessDescription(AccessMethod.caIssuers, GeneralName(GeneralName.NameType.uniformResourceIdentifier, uri))
            )
        }

        /** Adds an OCSP responder URI. */
        fun addOcspResponderUri(uri: String) {
            accessDescriptions.add(
                AccessDescription(AccessMethod.ocsp, GeneralName(GeneralName.NameType.uniformResourceIdentifier, uri))
            )
        }
    }
}
