package id.walt.certificate.x509.extension

/**
 * KeyUsage ::= BIT STRING {
 *            digitalSignature        (0),
 *            nonRepudiation          (1), -- recent editions of X.509 have
 *                                 -- renamed this bit to contentCommitment
 *            keyEncipherment         (2),
 *            dataEncipherment        (3),
 *            keyAgreement            (4),
 *            keyCertSign             (5),
 *            cRLSign                 (6),
 *            encipherOnly            (7),
 *            decipherOnly            (8) }
 */
interface KeyUsageExtension : Extension {

    /** Key usage bits asserted for this certificate. */
    val keyPurposeIdList: Set<KeyUsage>

    /**
     * Key usage bits defined by [RFC 5280
     * §4.2.1.3](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.3).
     */
    enum class KeyUsage {
        /**
         * Verifies signatures other than certificate or CRL signatures, for example on authentication
         * messages.
         */
        digitalSignature,
        /** Content commitment, historically called non-repudiation. */
        nonRepudiation,
        /** Encrypts key material for transport. */
        keyEncipherment,
        /** Encrypts user data directly. */
        dataEncipherment,
        /** Establishes shared key material. */
        keyAgreement,
        /** Verifies signatures on certificates. CA basic constraints must also permit issuance. */
        keyCertSign,
        /** Verifies signatures on certificate revocation lists. */
        cRLSign,
        /** Restricts key agreement to enciphering. Meaningful only with keyAgreement. */
        encipherOnly,
        /** Restricts key agreement to deciphering. Meaningful only with keyAgreement. */
        decipherOnly
    }

    /** Identifiers and container accessors for the key usage extension. */
    companion object {

        /** Object identifier used to store and find the key usage extension. */
        const val OID = "2.5.29.15"
        /** Display name for the key usage extension. */
        const val NAME = "Key Usage"

        /**
         * Configures a new key usage extension with [block], replacing any previous entry for this
         * OID.
         */
        fun MutableExtensionContainer.extensionKeyUsage(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /** Returns the key usage extension, or null if absent or stored under a different type. */
        val ExtensionContainer.extensionKeyUsage: KeyUsageExtension?
            get() {
                return this.extensions[OID] as? KeyUsageExtension?
            }

    }

    /**
     * Mutable values for the key usage extension. Finish configuration before encoding the
     * certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false,
    ) : KeyUsageExtension {
        override val oid: String = OID
        /** Key usage bits asserted for this certificate. */
        override val keyPurposeIdList: MutableSet<KeyUsage> = mutableSetOf()

        /** Sets the supplied key usage bits without clearing previously selected bits. */
        fun addKeyUsage(vararg keyUsage: KeyUsage) {
            keyPurposeIdList.addAll(keyUsage)
        }
    }
}