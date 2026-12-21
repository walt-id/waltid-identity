package id.walt.certificate.x509.extension

/**
 * RFC 3739 / ETSI EN 319 412-5 qcStatements extension.
 *
 * QCStatements ::= SEQUENCE OF QCStatement
 *
 * QCStatement ::= SEQUENCE {
 *      statementId   OBJECT IDENTIFIER,
 *      statementInfo ANY DEFINED BY statementId OPTIONAL }
 *
 * Only the statement shapes actually needed by the ETSI TS 119 412-6 / 119 411-8 profiles are
 * modelled explicitly (QcCompliance, QcSSCD, QcType); [QcStatement.Other] is a fallback that
 * preserves any other statement's id (without its statementInfo) so parsing doesn't lose data.
 */
interface QcStatementsExtension : Extension {

    /** Issuer statements in certificate order. Unknown statements retain only their identifiers. */
    val statements: List<QcStatement>

    /**
     * One issuer assertion identified by an object identifier. Evaluate the certificate and applicable
     * policy before relying on it.
     */
    sealed interface QcStatement {
        /** Object identifier of this statement type. */
        val statementId: String

        /** esi4-qcStatement-1 (0.4.0.1862.1.1) - certificate is a qualified certificate. */
        data object QcCompliance : QcStatement {
            /** Object identifier of this statement type. */
            override val statementId: String = ID_QC_COMPLIANCE
        }

        /** esi4-qcStatement-4 (0.4.0.1862.1.4) - private key resides in a QSCD. */
        data object QcSSCD : QcStatement {
            /** Object identifier of this statement type. */
            override val statementId: String = ID_QC_SSCD
        }

        /**
         * esi4-qcStatement-6 (0.4.0.1862.1.6) - statementInfo is a SEQUENCE OF OBJECT IDENTIFIER
         * naming the certificate type(s), e.g. id-etsi-qct-esign/eseal/web, or the EUDI-specific
         * id-etsi-qct-pid / id-etsi-qct-wal.
         *
         * @constructor Supply the asserted certificate type OIDs.
         */
        data class QcType(
            /** Object identifiers of the qualified certificate types asserted by the issuer. */
            val typeOids: List<String>,
        ) : QcStatement {
            /** Object identifier of this statement type. */
            override val statementId: String = ID_QC_TYPE
        }

        /**
         * Any statement this model doesn't represent explicitly; statementInfo is discarded.
         *
         * @constructor Preserve the statement OID without its optional payload.
         */
        data class Other(
            /** Object identifier of this statement type. */
            override val statementId: String,
        ) : QcStatement

        /** Object identifiers for the recognized statement types. */
        companion object {
            /** Identifier of the qualified certificate compliance statement. */
            const val ID_QC_COMPLIANCE = "0.4.0.1862.1.1"
            /** Identifier of the secure signature creation device statement. */
            const val ID_QC_SSCD = "0.4.0.1862.1.4"
            /** Identifier of the qualified certificate type statement. */
            const val ID_QC_TYPE = "0.4.0.1862.1.6"
        }
    }

    /** Identifiers and container accessors for the qualified certificate statements extension. */
    companion object {

        /** Object identifier used to store and find the qualified certificate statements extension. */
        const val OID = "1.3.6.1.5.5.7.1.3"
        /** Display name for the qualified certificate statements extension. */
        const val NAME = "Qualified Certificate Statements"

        /**
         * Configures a new qualified certificate statements extension with [block], replacing any
         * previous entry for this OID.
         */
        fun MutableExtensionContainer.extensionQcStatements(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the qualified certificate statements extension, or null if absent or stored under a
         * different type.
         */
        val ExtensionContainer.extensionQcStatements: QcStatementsExtension?
            get() {
                return this.extensions[OID] as? QcStatementsExtension?
            }
    }

    /**
     * Mutable values for the qualified certificate statements extension. Finish configuration before
     * encoding the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false,
    ) : QcStatementsExtension {
        override val oid: String = OID
        /** Issuer statements in certificate order. Unknown statements retain only their identifiers. */
        override val statements: MutableList<QcStatement> = mutableListOf()

        /** Appends the issuer assertion of qualified certificate compliance. */
        fun addQcCompliance() {
            statements.add(QcStatement.QcCompliance)
        }

        /**
         * Appends the issuer assertion that the private key resides in a secure signature creation
         * device.
         */
        fun addQcSscd() {
            statements.add(QcStatement.QcSSCD)
        }

        /** Appends a single type statement containing the supplied certificate type OIDs. */
        fun addQcType(vararg typeOids: String) {
            statements.add(QcStatement.QcType(typeOids.toList()))
        }

        /**
         * Appends a statement identified only by its OID. Use the typed method when a payload is
         * required.
         */
        fun addStatement(statementId: String) {
            statements.add(QcStatement.Other(statementId))
        }
    }
}
