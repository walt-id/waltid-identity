package id.walt.ades.validation

import id.walt.ades.transport.AdesTransport
import id.walt.ades.x509.OcspResponse
import id.walt.ades.x509.X509Certificate
import id.walt.ades.x509.X509Crl
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Collects the certificates and revocation data required to validate a set of certificates (signing certificate,
 * counter-signers, TSA certificates of previous time-stamps, ...), including the material needed for OCSP
 * responders and CRL issuers. Used for augmentation to B-LT / before each new archive time-stamp.
 */
class ValidationDataCollector(
    val transport: AdesTransport?,
    val trustAnchors: List<X509Certificate> = emptyList(),
    /** Embedded revocation data issued within this window is reused instead of being fetched again. */
    private val reuseWindow: Duration = 15.minutes,
    /** Include the self-signed root / trust anchor certificate in the collected certificates. */
    private val includeRoot: Boolean = true,
) {
    class Result(val required: ValidationData, val missing: List<String>) {
        /** Long-term writers must embed complete validation material before claiming LT or adding an archive. */
        fun requireComplete(): ValidationData {
            check(missing.isEmpty()) { "Incomplete validation data: ${missing.joinToString("; ")}" }
            return required
        }
    }

    suspend fun collect(targets: Collection<X509Certificate>, available: ValidationData): Result {
        val pool = available.copy()
        val resolver = ValidationDataResolver(pool, transport, trustAnchors, requireOfflineCrlCoverage = true)
        val required = ValidationData()
        val missing = mutableListOf<String>()
        val visited = HashSet<Pair<X509Certificate, X509Certificate>>()
        val now = Clock.System.now()

        for (cert in targets.distinct()) {
            val chain = resolver.buildChains(cert).firstOrNull() ?: resolver.bestEffortChain(cert)
            chain.forEach { c ->
                val isRoot = resolver.isTrustAnchor(c) || c.isIssuedBy(c)
                if (!isRoot || includeRoot) required.add(c)
                pool.add(c)
            }
            if (!resolver.isTrustAnchor(chain.last()) && !chain.last().isIssuedBy(chain.last())) missing += "issuer of ${chain.last().subject} not found"

            for ((subject, issuer) in chain.zipWithNext()) {
                if (subject.isOcspNoCheckResponder || !visited.add(subject to issuer)) continue
                val evidence = resolver.collectEvidence(subject, issuer, now, now - reuseWindow)
                when (val source = evidence?.status?.source) {
                    is OcspResponse -> {
                        required.add(source)
                        evidence.responder?.let(required::add)
                        evidence.responderCrl?.let(required::add)
                        source.certificates.forEach(pool::add)
                    }
                    is X509Crl -> required.add(source)
                    else -> missing += "no revocation data for ${subject.subject}"
                }
            }
        }
        return Result(required, missing.distinct())
    }
}
