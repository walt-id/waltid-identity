package id.walt.ades.x509

import id.walt.ades.asn1.Der
import id.walt.ades.asn1.DerElement
import id.walt.ades.asn1.Oids
import id.walt.ades.crypto.AdesCrypto
import id.walt.ades.crypto.AdesDigestAlgorithm
import id.walt.ades.crypto.AdesSignatureAlgorithm
import kotlin.time.Instant

enum class RevocationReason(val code: Int) {
    UNSPECIFIED(0), KEY_COMPROMISE(1), CA_COMPROMISE(2), AFFILIATION_CHANGED(3), SUPERSEDED(4),
    CESSATION_OF_OPERATION(5), CERTIFICATE_HOLD(6), REMOVE_FROM_CRL(8), PRIVILEGE_WITHDRAWN(9), AA_COMPROMISE(10);

    companion object {
        fun of(code: Int?) = entries.firstOrNull { it.code == code } ?: UNSPECIFIED
    }
}

class RevokedEntry(val serialNumber: ByteArray, val revocationDate: Instant, val reason: RevocationReason)

/**
 * X.509 CRL (RFC 5280 section 5).
 * AdES retains this historical evidence view: waltid-x509's complete-CRL verifier requires nextUpdate,
 * AKI and a CRL number and validates current freshness, which cannot replace EN 319 102-1 past/POE processing.
 */
class X509Crl(encoded: ByteArray) {
    val encoded: ByteArray = encoded.copyOf()
    private val root = Der.parse(this.encoded).expectSequence()
    private val tbs = root.child(0).expectSequence()
    private val offset = if (tbs.child(0).isUniversal(Der.INTEGER)) 1 else 0

    val issuer: DistinguishedName = DistinguishedName.of(tbs.child(offset + 1))
    val thisUpdate: Instant = tbs.child(offset + 2).asTime()
    val nextUpdate: Instant? = tbs.children.getOrNull(offset + 3)
        ?.takeIf { it.isUniversal(Der.UTC_TIME) || it.isUniversal(Der.GENERALIZED_TIME) }?.asTime()

    private val afterTimes = offset + 3 + (if (nextUpdate != null) 1 else 0)

    val revoked: List<RevokedEntry> = tbs.children.getOrNull(afterTimes)?.takeIf { it.isUniversal(Der.SEQUENCE) }?.children?.map { entry ->
        val reason = entry.children.getOrNull(2)?.children
            ?.firstOrNull { it.child(0).asOid() == Oids.EXT_CRL_REASON }
            ?.let { Der.parse(it.children.last().asOctetString()).asInt() }
        RevokedEntry(entry.child(0).asIntegerBytes(), entry.child(1).asTime(), RevocationReason.of(reason))
    } ?: emptyList()

    private val extensions: List<DerElement> = tbs.contextChild(0)?.explicitInner()?.children ?: emptyList()

    val crlNumber: Long? = extensions.firstOrNull { it.child(0).asOid() == Oids.EXT_CRL_NUMBER }
        ?.let { runCatching { Der.parse(it.children.last().asOctetString()).asLong() }.getOrNull() }

    /** X.509 expiredCertsOnCRL: earliest certificate expiry retained by this CRL issuer. */
    val expiredCertificatesRetainedSince: Instant? get() = extensions.firstOrNull { it.child(0).asOid() == "2.5.29.60" }
        ?.let { Der.parse(it.children.last().asOctetString()).asTime() }

    val isDelta: Boolean = extensions.any { it.child(0).asOid() == Oids.EXT_DELTA_CRL_INDICATOR }

    val authorityKeyIdentifier: ByteArray? = extensions.firstOrNull { it.child(0).asOid() == Oids.EXT_AUTHORITY_KEY_ID }
        ?.let { Der.parse(it.children.last().asOctetString()).contextChild(0)?.content }

    /** RFC 5280 6.3.3: a scoped CRL cannot establish good standing outside its covered certificate class/reasons. */
    fun covers(certificate: X509Certificate, sourceUrl: String? = null): Boolean {
        val known = setOf(Oids.EXT_CRL_NUMBER, Oids.EXT_AUTHORITY_KEY_ID, "2.5.29.28", "2.5.29.60")
        if (extensions.any { it.children.size == 3 && it.child(1).asBoolean() && it.child(0).asOid() !in known }) return false
        val scope = extensions.firstOrNull { it.child(0).asOid() == "2.5.29.28" }
            ?.let { Der.parse(it.children.last().asOctetString()).expectSequence() }
        // Relative/non-URI distribution-point names, partial reasons, indirect and attribute-certificate CRLs need additional processing.
        if (scope != null && (scope.children.any { !it.isContext(0) && !it.isContext(1) && !it.isContext(2) } ||
                scope.children.map { it.tagNumber }.distinct().size != scope.children.size)) return false
        val names = scope?.contextChild(0)?.let { point ->
            val fullName = point.children.singleOrNull()?.takeIf { it.isContext(0) } ?: return false
            if (fullName.children.any { it.isContext(6) && it.constructed }) return false
            fullName.children.filter { it.isContext(6) }.takeIf { it.isNotEmpty() } ?: return false
        }
        if (certificate.crlDistributionPointReasonsFor(sourceUrl, names)?.containsAll((1..8).toList()) == false) return false
        if (scope == null) return true
        fun flag(index: Int): Boolean = scope.contextChild(index)?.let {
            require(it.content.size == 1 && it.content[0] in listOf(0.toByte(), 0xff.toByte())) { "Malformed issuing-distribution-point flag" }
            it.content[0] != 0.toByte()
        } ?: false
        val users = flag(1)
        val cas = flag(2)
        return !(users && cas) && (!users || !certificate.isCa) && (!cas || certificate.isCa)
    }

    fun entryFor(certificate: X509Certificate): RevokedEntry? =
        revoked.firstOrNull { it.serialNumber.contentEquals(certificate.serialNumber) }

    suspend fun verifySignature(issuerCertificate: X509Certificate): Boolean {
        // Shared waltid-x509 key-usage interpretation also governs historical evidence.
        if (!issuerCertificate.isCa || issuerCertificate.keyUsage?.contains(KeyUsageBit.CRL_SIGN) == false) return false
        val alg = runCatching { AdesSignatureAlgorithm.fromAlgorithmIdentifier(root.child(1)) }.getOrNull() ?: return false
        return AdesCrypto.verify(issuerCertificate.publicKey, alg, tbs.encoded, root.child(2).asBitStringBytes(), derEcdsa = true)
    }

    suspend fun digest(algorithm: AdesDigestAlgorithm = AdesDigestAlgorithm.SHA256) = algorithm.digest(encoded)

    override fun equals(other: Any?) = other is X509Crl && encoded.contentEquals(other.encoded)
    override fun hashCode() = encoded.contentHashCode()
    override fun toString() = "X509Crl(issuer=$issuer, thisUpdate=$thisUpdate, entries=${revoked.size})"
}
