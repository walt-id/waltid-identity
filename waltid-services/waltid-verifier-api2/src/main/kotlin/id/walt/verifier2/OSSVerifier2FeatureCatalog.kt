package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.DevModeConfig
import id.walt.commons.featureflag.BaseFeature
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.OptionalFeature
import id.walt.commons.featureflag.ServiceFeatureCatalog
import id.walt.verifier.openid.transactiondata.TransactionDataProfilesConfig

object OSSVerifier2FeatureCatalog : ServiceFeatureCatalog {

    val verifierService =
        BaseFeature("verifier-service", "Verifier Service Implementation", OSSVerifier2ServiceConfig::class)

    val devModeFeature = OptionalFeature("dev-mode", "Development mode", DevModeConfig::class, default = false)

    val transactionDataProfilesFeature = OptionalFeature(
        name = "transaction-data-profiles",
        description = "Transaction data type profiles for OpenID4VP",
        config = TransactionDataProfilesConfig::class,
        default = true
    )

    val sessionEncryptionFeature = OptionalFeature(
        name = "session-encryption",
        description = "Encrypts each verification session that the Redis session store writes",
        config = VerificationSessionEncryptionConfig::class,
        default = false,
        // Builds the codec at start, so that a missing or malformed key stops the service before it serves a request.
        onEnable = { ConfigManager.getConfig<VerificationSessionEncryptionConfig>().codec() },
    )

    override val baseFeatures = listOf(verifierService, CommonsFeatureCatalog.networkFetchGuardFeature)
    override val optionalFeatures: List<OptionalFeature> = listOf(
        devModeFeature,
        CommonsFeatureCatalog.proximityVerifierFeature,
        transactionDataProfilesFeature,
        sessionEncryptionFeature,
    )
}
