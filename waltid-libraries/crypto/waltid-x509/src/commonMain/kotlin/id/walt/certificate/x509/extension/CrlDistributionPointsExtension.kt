package id.walt.certificate.x509.extension

import id.walt.certificate.x509.model.GeneralName

/**
 * Locations, issuers and reason coverage for certificate revocation lists. See [RFC 5280
 * §4.2.1.13](https://www.rfc-editor.org/rfc/rfc5280#section-4.2.1.13).
 */
interface CrlDistributionPointsExtension : Extension {

    /** Advertised CRL sources and the scope of each source. */
    val distributionPoints: List<DistributionPoint>

    /** Revocation reason covered by a distribution point. */
    enum class ReasonFlag {
        /** The end entity’s private key was compromised. */
        keyCompromise,
        /** The certification authority’s private key was compromised. */
        cACompromise,
        /** The subject’s affiliation or identifying information changed. */
        affiliationChanged,
        /** A replacement certificate supersedes this one. */
        superseded,
        /** The subject no longer uses the certificate for its original purpose. */
        cessationOfOperation,
        /** The issuer temporarily suspended the certificate. */
        certificateHold,
        /** The issuer withdrew a privilege granted to the subject. */
        privilegeWithdrawn,
        /** The attribute authority’s private key was compromised. */
        aACompromise
    }

    /**
     * Identifies a CRL source. Use either full names or a relative name. Supply a distribution point
     * name or the CRL issuer.
     *
     * @constructor Supply a location or issuer and optionally limit the covered reasons.
     */
    data class DistributionPoint(
        /** Alternative full names for the same distribution point, if specified. */
        val distributionPointFullName: Collection<GeneralName>?,
        /** Name relative to the CRL issuer, when used instead of full names. */
        val distributionPointNameRelativeToCrlIssuer: String?,
        /** Covered revocation reasons. Null places no reason restriction on this point. */
        val reason: Set<ReasonFlag>?,
        /** Names of the CRL issuer. Omit when the certificate issuer also issues the CRL. */
        val cRLIssuer: Collection<GeneralName>?
    )

    /** Identifiers and container accessors for the CRL distribution points extension. */
    companion object {
        /** Object identifier used to store and find the CRL distribution points extension. */
        const val OID = "2.5.29.31"
        /** Display name for the CRL distribution points extension. */
        const val NAME = "CRL Distribution Points"


        /**
         * Configures a new CRL distribution points extension with [block], replacing any previous
         * entry for this OID.
         */
        fun MutableExtensionContainer.extensionCrlDistributionPoints(block: Builder.() -> Unit) {
            val builder = Builder()
            builder.block()
            this.extensions[OID] = builder
        }

        /**
         * Returns the CRL distribution points extension, or null if absent or stored under a different
         * type.
         */
        val ExtensionContainer.extensionCrlDistributionPoints: CrlDistributionPointsExtension?
            get() {
                return this.extensions[OID] as? CrlDistributionPointsExtension?
            }
    }

    /**
     * Mutable values for the CRL distribution points extension. Finish configuration before encoding
     * the certificate.
     *
     * @constructor Set the extension values and criticality for certificate encoding.
     */
    data class Builder(
        override var critical: Boolean = false
    ) : CrlDistributionPointsExtension {
        override val oid: String = OID
        /** Advertised CRL sources and the scope of each source. */
        override val distributionPoints: MutableList<DistributionPoint> = mutableListOf()

        /** Adds one distribution point with a single URI and optional reason and issuer restrictions. */
        fun addUriDistributionPoint(
            distributionPointUri: String,
            reason: Set<ReasonFlag>? = null,
            crlIssuer: List<GeneralName>? = null
        ) =
            addUriDistributionPoint(
                listOf(distributionPointUri),
                reason,
                crlIssuer
            )

        /**
         * Adds one distribution point with alternative URIs and optional reason and issuer
         * restrictions.
         */
        fun addUriDistributionPoint(
            distributionPointUris: Collection<String>,
            reason: Set<ReasonFlag>? = null,
            crlIssuer: List<GeneralName>? = null
        ) =
            addDistributionPointFullName(
                distributionPointUris.map {
                    GeneralName(
                        GeneralName.NameType.uniformResourceIdentifier,
                        it
                    )
                },
                reason,
                crlIssuer
            )

        /** Adds one point with alternative full names and optional reason and issuer restrictions. */
        fun addDistributionPointFullName(
            distributionPointNames: Collection<GeneralName>,
            reason: Set<ReasonFlag>? = null,
            crlIssuer: List<GeneralName>? = null
        ) {
            addDistributionPoint(
                DistributionPoint(
                    distributionPointFullName = distributionPointNames.toList(),
                    distributionPointNameRelativeToCrlIssuer = null,
                    reason = reason,
                    cRLIssuer = crlIssuer
                )
            )
        }

        /**
         * Adds one point named relative to the CRL issuer. Use a single issuer name for an indirect
         * CRL.
         */
        fun addDistributionPointRelativeName(
            nameRelativeToCrlIssuer: String,
            reason: Set<ReasonFlag>? = null,
            crlIssuer: Collection<GeneralName>? = null
        ) {
            addDistributionPoint(
                DistributionPoint(
                    distributionPointFullName = null,
                    distributionPointNameRelativeToCrlIssuer = nameRelativeToCrlIssuer,
                    reason = reason,
                    cRLIssuer = crlIssuer
                )
            )
        }

        /** Appends the supplied distribution point with its reason and issuer restrictions. */
        fun addDistributionPoint(distributionPoint: DistributionPoint) {
            distributionPoint.cRLIssuer?.also {
                require(it.all { gn -> gn.type == GeneralName.NameType.directoryName }) {
                    "crlIssuer must be a directory"
                }
            }
            distributionPoints.add(distributionPoint)
        }
    }
}