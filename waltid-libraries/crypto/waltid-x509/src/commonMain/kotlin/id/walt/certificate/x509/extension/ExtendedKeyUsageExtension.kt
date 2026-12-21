package id.walt.certificate.x509.extension

/**
 * Application purposes for the certified key. If key usage is also present, both restrictions apply.
 * See [RFC 5280 §4.2.1.12](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.12).
 */
interface ExtendedKeyUsageExtension : Extension {

    /** Purpose OIDs, including identifiers without a named mapping. */
    val keyPurposeIdList: Set<String>

    /**
     * Recognized purposes. Unrecognized identifiers map to unknown. Read keyPurposeIdList to preserve
     * the original OIDs.
     */
    val keyPurposeList: Set<KeyUsage>
        get() = keyPurposeIdList.map { getKeyUsageById(it) }.toSet()

    /** Named purposes mapped to extended key usage OIDs. */
    enum class KeyUsage(
        /** Key purpose object identifier, or an empty string for the unknown sentinel. */
        val id: String,
    ) {
        /** Allows any extended purpose. A relying application can still require an explicit purpose. */
        anyExtendedKeyUsage("2.5.29.37.0"),
        /** TLS server authentication. */
        serverAuth("1.3.6.1.5.5.7.3.1"),
        /** TLS client authentication. */
        clientAuth("1.3.6.1.5.5.7.3.2"),
        /** Signing executable code. */
        codeSigning("1.3.6.1.5.5.7.3.3"),
        /** Protecting email messages. */
        emailProtection("1.3.6.1.5.5.7.3.4"),
        /** Legacy IPsec end system authentication. */
        ipsecEndSystem("1.3.6.1.5.5.7.3.5"),
        /** Legacy IPsec tunnel authentication. */
        ipsecTunnel("1.3.6.1.5.5.7.3.6"),
        /** Legacy IPsec user authentication. */
        ipsecUser("1.3.6.1.5.5.7.3.7"),
        /** Signing trusted timestamps. */
        timeStamping("1.3.6.1.5.5.7.3.8"),
        /** Signing OCSP responses. */
        OCSPSigning("1.3.6.1.5.5.7.3.9"),
        /** Signing data validation and certification server responses. */
        dvcs("1.3.6.1.5.5.7.3.10"),
        /** Secure BGP certificate authority server authentication. */
        sbgpCertAAServerAuth("1.3.6.1.5.5.7.3.11"),
        /** Responding to Server-Based Certificate Validation Protocol requests. */
        scvpResponder("1.3.6.1.5.5.7.3.12"),
        /** Extensible Authentication Protocol over PPP. */
        eapOverPPP("1.3.6.1.5.5.7.3.13"),
        /** Extensible Authentication Protocol over a LAN. */
        eapOverLAN("1.3.6.1.5.5.7.3.14"),
        /** Server role in the Server-Based Certificate Validation Protocol. */
        scvpServer("1.3.6.1.5.5.7.3.15"),
        /** Client role in the Server-Based Certificate Validation Protocol. */
        scvpClient("1.3.6.1.5.5.7.3.16"),
        /** IPsec Internet Key Exchange authentication. */
        ipsecIKE("1.3.6.1.5.5.7.3.17"),
        /** CAPWAP access controller authentication. */
        capwapAC("1.3.6.1.5.5.7.3.18"),
        /** CAPWAP wireless termination point authentication. */
        capwapWTP("1.3.6.1.5.5.7.3.19"),
        /** Certification authority role in Certificate Management over CMS. */
        cmcCA("1.3.6.1.5.5.7.3.27"),
        /** Registration authority role in Certificate Management over CMS. */
        cmcRA("1.3.6.1.5.5.7.3.28"),
        /** Certificate management key generation authority. */
        cmKGA("1.3.6.1.5.5.7.3.32"),
        /** Microsoft smart card logon. */
        smartcardlogon("1.3.6.1.4.1.311.20.2.2"),
        /** MAC address identifier. */
        macAddress("1.3.6.1.1.1.1.22"),
        /** Legacy Microsoft server gated cryptography. */
        msSGC("1.3.6.1.4.1.311.10.3.3"),
        /** Legacy Netscape server gated cryptography. */
        nsSGC("2.16.840.1.113730.4.1"),
        /** ISO 18013-5 mobile driving licence document signing. */
        mdlDS("1.0.18013.5.1.2"),
        mdocDS("1.0.23220.4.1.2"),
        /** Unrecognized purpose. Keep the original OID when re-encoding. */
        unknown("")
    }

    /** Identifiers and container accessors for the extended key usage extension. */
    companion object {

        /** Object identifier used to store and find the extended key usage extension. */
        const val OID = "2.5.29.37"
        /** Display name for the extended key usage extension. */
        const val NAME = "Extended Key Usage"

        /**
         * Configures a new extended key usage extension with [block], replacing any previous entry for
         * this OID.
         */
        fun MutableExtensionContainer.extensionExtendedKeyUsage(block: Builder.() -> Unit) {
            val builder = Builder(oid = OID)
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the extended key usage extension, or null if absent or stored under a different
         * type.
         */
        val ExtensionContainer.extensionExtendedKeyUsage: ExtendedKeyUsageExtension?
            get() {
                return this.extensions[OID] as? ExtendedKeyUsageExtension?
            }

        private val keyUsageById = KeyUsage.entries.associateBy { it.id }

        /**
         * Looks up a purpose by its dotted object identifier. Returns KeyUsage.unknown for an
         * unrecognized identifier.
         */
        fun getKeyUsageById(id: String): KeyUsage =
            keyUsageById[id] ?: KeyUsage.unknown

    }

    /**
     * Mutable values for the extended key usage extension. Finish configuration before encoding the
     * certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override val oid: String = OID,
        override var critical: Boolean = false
    ) : ExtendedKeyUsageExtension {
        /** Purpose OIDs, including identifiers without a named mapping. */
        override val keyPurposeIdList: MutableSet<String> = mutableSetOf()

        /** Adds the OIDs of the supplied purposes. Pass recognized purposes only. */
        fun addKeyUsage(vararg keyUsage: KeyUsage) {
            keyPurposeIdList.addAll(keyUsage.map { it.id })
        }

        /** Adds the supplied dotted purpose OIDs, including application-specific purposes. */
        fun addKeyUsage(vararg keyUsageOids: String) {
            keyPurposeIdList.addAll(keyUsageOids.map { it })
        }

    }
}