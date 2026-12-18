package id.walt.issuer2.service

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage as CertificateKeyUsage
import id.walt.credentials.issuance.CredentialDataMergeUtils.isTemplate
import id.walt.mdoc.issuance.MdocDataMapping
import id.walt.credentials.issuance.InstantClock
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.issuer2.domain.CredentialStatusConfiguration
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.models.DeferredOfferCompletion
import id.walt.issuer2.models.decodeCompletionOverrides
import id.walt.issuer2.repository.IssuanceSessionCrypto2Keys
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.service.openid4vci.restoreSessionIssuerCrypto2Key
import id.walt.mdoc.encoding.PortraitCaptureDateMapping
import id.walt.mdoc.encoding.mapPortraitCaptureDate
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.deferred.DeferredDecisionException
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialSigningKey
import id.walt.mdoc.issuance.MsoDataMapping
import id.walt.mdoc.issuance.MdocValidityPolicy
import id.walt.issuer2.utils.JsonObjectPathMapper
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.credentials.issuance.MdlAgeValidation
import id.walt.mdoc.issuance.MdlBirthYear
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.openid4vci.metadata.issuer.SigningAlgId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.time.Clock

internal class DeferredOfferCompletionService(
    private val sessions: IssuanceSessionService,
    private val metadata: MetadataService,
    private val profiles: CredentialProfileService,
) {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    suspend fun complete(id: String, completion: DeferredOfferCompletion) = sessions.complete(id, completion) { session ->
        val patches = completion.resolve(session.issuanceRequests)
        val entries = session.issuanceRequests.map { saved ->
            val configId = saved.credentialConfigurationId
            try {
                val configuration = requireNotNull(metadata.getCredentialConfiguration(configId)) { "Unknown credential configuration" }
                val overrides = patches[saved.credentialIdentifier]?.decodeCompletionOverrides(configuration.format)
                val patched = saved.withOverrides(overrides)
                val canUseLoginClaims = session.authenticationMethod == AuthenticationMethod.AUTHORIZED
                val destinations = if (canUseLoginClaims) patched.idTokenClaimsMapping.orEmpty().values else emptyList()
                val inferred = if (profiles.isMdl(configId) && overrides?.credentialData != null) {
                    MdlAgeValidation.birthYearOrigin(patched.credentialData, overrides.credentialData, patched.mapping, destinations)
                } else saved.mdlBirthYear
                val origin = inferred as? MdlBirthYear.Explicit ?: saved.mdlBirthYear as? MdlBirthYear.Explicit ?: inferred
                val merged = patched.copy(
                    credentialStatus = profiles.prepareCredentialStatus(configId, patched.credentialStatus, patched.mapping),
                    mdlBirthYear = origin,
                    credentialData = if (origin == MdlBirthYear.Inherited) {
                        MdlAgeValidation.reconcileInheritedBirthYear(patched.credentialData, patched.mapping, destinations)
                    } else patched.credentialData,
                )
                val request = if (merged.crypto2IssuerStoredKey == null)
                    merged.copy(crypto2IssuerStoredKey = IssuanceSessionCrypto2Keys.migrateLegacyKey(merged))
                else merged

                profiles.validateMdlAge(configId, request.credentialData, request.mapping, request.idTokenClaimsMapping,
                    request.msoData, canUseLoginClaims, (origin as? MdlBirthYear.Explicit)?.value)
                request.idTokenClaimsMapping?.let { mapping ->
                    JsonObjectPathMapper.validateJsonObjectContainsPaths(
                        profiles.claimsDestination(configId, request.credentialData, mapping), mapping.values.toList(),
                    )
                }
                validateCompletionClaims(
                    saved, request, configuration, metadata,
                    pendingLoginDestinations = if (session.authorizationClaims == null) destinations else emptyList(),
                    explicitClaims = overrides?.credentialData,
                )
                validateConfiguration(request, configuration, overrides?.msoData?.validUntil != null || overrides?.x5Chain != null)
                val accepted = session.deferredState?.transactions.orEmpty().values.map { it.accepted }
                    .filter { it.credentialIdentifier == saved.credentialIdentifier }
                val status = request.credentialStatus
                if (CredentialStatusConfiguration.isPreallocated(status)) {
                    val groups = requireNotNull(status).jsonArray
                    require(accepted.all { it.bindings.size <= groups.size }) {
                        "Preallocated credential status requires a group for each accepted binding"
                    }
                }
                overrides?.expectedCredentialProofKeyJwk?.let { jwk ->
                    val key = JWKKey.importJWK(jwk.toString()).getOrThrow()
                    require(!key.hasPrivateKey) { "Expected credential proof key must be public" }
                    accepted.forEach { credential ->
                        require(validateExpectedCredentialProofKeys(credential.bindings.map { it.publicJwk }, request) == null) {
                            "Expected credential proof key conflicts with an accepted wallet binding"
                        }
                    }
                }
                val notifications = overrides?.notifications ?: session.notifications
                notifications?.webhook?.let {
                    val url = java.net.URI(it.url)
                    require(url.scheme in setOf("https", "http") && !url.host.isNullOrBlank()) { "Invalid webhook URL" }
                }
                request to notifications
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed key or schema decoder can include its input in the exception.
                e.deferredApprovalDependencyFailure()?.let { throw it }
                throw DeferredDecisionException(400, "Invalid final configuration for '$configId'")
            }
        }
        val notifications = entries.map { it.second }.distinct()
        require(notifications.size == 1) { "All credentials must use the same notification configuration" }
        session.copy(issuanceRequests = entries.map { it.first }, notifications = notifications.single())
    }

    private suspend fun validateConfiguration(request: IssuanceRequest, configuration: CredentialConfiguration, enforceSignerExpiry: Boolean) {
        require(request.issuerDid?.isNotBlank() != false)
        val legacyKey = KeyManager.resolveSerializedKey(request.issuerKey)
        val signingKey = restoreSessionIssuerCrypto2Key(request, runtime)
        if (signingKey != null) {
            require(signingKey.capabilities.signer != null) { "issuerKey must support signing" }
            Crypto2CredentialSigningKey.select(signingKey, configuration)
        } else {
            require(legacyKey.hasPrivateKey) { "issuerKey must support signing" }
            val algorithms = configuration.credentialSigningAlgValuesSupported
            if (configuration.format == CredentialFormat.MSO_MDOC) {
                require(legacyKey.keyType.jwsAlg == "ES256" && (algorithms == null || SigningAlgId.CoseValue(-7) in algorithms))
            } else require(algorithms == null || SigningAlgId.Jose(legacyKey.keyType.jwsAlg) in algorithms)
        }
        val certificates = request.x5Chain?.map(X509CertificateUtil::parseCertificatePem)
        if (certificates != null) {
            require(certificates.isNotEmpty())
            validateSigningCertificates(certificates)
            val leafKey = certificates.first().restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime)
            require(Jwk.sha256Thumbprint(leafKey.exportPublicJwk()) == legacyKey.getPublicKey().getThumbprint()) {
                "x5Chain leaf does not match issuerKey"
            }
        }
        (request.credentialData["display"] as? JsonArray)?.let { Json.decodeFromJsonElement<List<CredentialDisplay>>(it) }
        when (configuration.format) {
            CredentialFormat.JWT_VC, CredentialFormat.JWT_VC_JSON -> {
                val issuerUrl = java.net.URI(metadata.issuerBaseUrl())
                require(request.issuerDid != null || certificates != null ||
                    (issuerUrl.scheme.equals("https", ignoreCase = true) && issuerUrl.host != null)
                ) {
                    "W3C credentials require issuerDid, x5Chain, or an HTTPS issuer URL"
                }
            }
            CredentialFormat.SD_JWT_VC -> Unit
            CredentialFormat.MSO_MDOC -> {
                require(certificates != null && !configuration.doctype.isNullOrBlank())
                validateMdocSettings(request, certificates.first().data.validity, enforceSignerExpiry)
            }
            else -> throw IllegalArgumentException("Unsupported credential format")
        }
    }

    private suspend fun validateMdocSettings(request: IssuanceRequest, signerValidity: X509Certificate.Validity, enforceSignerExpiry: Boolean) {
        require(request.credentialData.isNotEmpty() && request.credentialData.values.all { it is JsonObject }) {
            "mso_mdoc credentialData must contain namespace objects"
        }
        require(request.credentialData.keys.containsAll(request.mDocNameSpacesDataMappingConfig.orEmpty().keys)) {
            "mDocNameSpacesDataMappingConfig references an unknown namespace"
        }
        val namespaceMapping = request.mapping?.let { MdocDataMapping.namespaceMapping(it, request.credentialData) }
        request.credentialData.forEach { (namespace, fields) ->
            val mappedFields = namespaceMapping?.get(namespace) as? JsonObject
            fields.jsonObject.forEach { (name, value) ->
                // Collection evaluates data functions with the wallet binding and issuance clock.
                if (name !in mappedFields.orEmpty() &&
                    mapPortraitCaptureDate(namespace, name, value) == PortraitCaptureDateMapping.NotApplicable) {
                    request.mDocNameSpacesDataMappingConfig?.get(namespace)?.entriesConfigMap?.get(name)?.executeMapping(value)
                }
            }
        }
        val now = Clock.System.now()
        request.msoData?.expectedUpdate?.let { value ->
            if (!JsonPrimitive(value).isTemplate()) {
                MsoDataMapping.parseInstant(JsonPrimitive(value), "expectedUpdate")
            }
        }
        MsoDataMapping.validateOfferValidity(request.msoData, signerValidity, InstantClock(now), MdocValidityPolicy(roundTimestampFunctions = true), enforceSignerExpiry)
    }

    private suspend fun validateSigningCertificates(certificates: List<X509Certificate>) {
        val now = Clock.System.now()
        require(certificates.all { now in it.data.validity.notBefore..it.data.validity.notAfter }) { "x5Chain is outside its validity period" }
        require(certificates.distinct().size == certificates.size) { "x5Chain contains a repeated certificate" }
        require(certificates.first().data.extensionKeyUsage?.keyPurposeIdList?.contains(CertificateKeyUsage.digitalSignature) != false) {
            "x5Chain leaf certificate must permit signing"
        }
        val services = X509CertificateUtil.services
        var subordinateCas = 0
        certificates.zipWithNext().forEach { (child, issuer) ->
            require(child.data.issuerDnRaw == issuer.data.subjectDnRaw && issuer.data.extensionBasicConstraints?.cA == true &&
                issuer.data.extensionKeyUsage?.keyPurposeIdList?.contains(CertificateKeyUsage.keyCertSign) != false &&
                services.signatureValidator.validateCertificateSignature(services.cryptoRuntime, issuer.data.subjectPublicKeyInfo, child)) {
                "x5Chain must contain the issuing certificates in leaf-first order"
            }
            issuer.data.extensionBasicConstraints?.pathLenConstraint?.let { limit ->
                require(subordinateCas <= limit) { "x5Chain exceeds the path length constraint of ${issuer.data.subjectDn}" }
            }
            // Only non-self-issued intermediate CAs count towards a parent's path length.
            if (issuer.data.subjectDnRaw != issuer.data.issuerDnRaw) subordinateCas++
        }
    }
}
