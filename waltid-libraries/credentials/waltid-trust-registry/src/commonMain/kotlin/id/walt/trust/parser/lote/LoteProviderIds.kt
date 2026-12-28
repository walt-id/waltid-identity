package id.walt.trust.parser.lote

import id.walt.trust.utils.HashUtils.sha256Hex

// ETSI EN 319 412-1 sections 5.1.3-4. A locally defined scheme also needs a registration authority.
private val providerRegistration = Regex("(?:PAS|IDC|PNO|TAX|TIN|EID|VAT|NTR|PSD|LEI)[A-Z]{2}-.+")

internal fun providerRegistrationId(tradeNames: List<String>): String? =
    tradeNames.filter(providerRegistration::matches).distinct().singleOrNull()

/** Annex G's country URI identifies a member state, not an individual registrar (Table G.2). */
internal fun registrarEntityId(sourceId: String, tradeNames: List<String>, entryContent: String): String {
    val registration = providerRegistrationId(tradeNames)
    val kind = if (registration != null) "registered" else "entry"
    return "$sourceId::registrar-$kind-${sha256Hex((registration ?: entryContent).encodeToByteArray())}"
}
