package id.walt.trust.parser.lote

import id.walt.trust.model.TrustStatus

/** ETSI TS 119 602 V1.1.1, Tables D.1/D.3 and G.1/G.3: current mandate is established by listing. */
internal fun approvalByListing(loteType: String?, approach: String?, historyPeriod: String?): Boolean {
    if (historyPeriod != null && historyPeriod.toLongOrNull() != 0L) return false
    return when (loteType) {
        "http://uri.etsi.org/19602/LoTEType/EUPIDProvidersList" ->
            approach == "http://uri.etsi.org/19602/PIDProvidersList/StatusDetn/EU"
        "http://uri.etsi.org/19602/LoTEType/EUWRPRCProvidersList" ->
            // WRPRCrovidersList is the spelling published in Table G.1.
            approach == "http://uri.etsi.org/19602/WRPRCrovidersList/StatusDetn/EU"
        else -> false
    }
}

/** Explicit statuses remain authoritative; an unrecognized profile does not imply approval. */
internal fun loteServiceStatus(raw: String?, approvalByListing: Boolean): TrustStatus = when (raw?.substringAfterLast('/')?.lowercase()) {
    null -> if (approvalByListing) TrustStatus.GRANTED else TrustStatus.UNKNOWN
    "granted", "recognized", "accredited", "supervised", "inaccord" -> TrustStatus.GRANTED
    "deprecated" -> TrustStatus.DEPRECATED
    "suspended" -> TrustStatus.SUSPENDED
    "revoked" -> TrustStatus.REVOKED
    "withdrawn", "notinaccord" -> TrustStatus.WITHDRAWN
    "expired" -> TrustStatus.EXPIRED
    else -> TrustStatus.UNKNOWN
}
