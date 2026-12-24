package id.walt.trust.parser.lote

import id.walt.trust.model.TrustedEntityType

internal fun mapLoteEntityType(loteType: String?): TrustedEntityType = when {
    loteType == null -> TrustedEntityType.OTHER
    "EUPIDProvidersList" in loteType -> TrustedEntityType.PID_PROVIDER
    "EUWalletProvidersList" in loteType -> TrustedEntityType.WALLET_PROVIDER
    "EUWRPACProvidersList" in loteType -> TrustedEntityType.ACCESS_CERTIFICATE_PROVIDER
    "EUWRPRCProvidersList" in loteType -> TrustedEntityType.REGISTRATION_CERTIFICATE_PROVIDER
    "EUPubEAAProvidersList" in loteType -> TrustedEntityType.ATTESTATION_PROVIDER
    else -> TrustedEntityType.OTHER
}
