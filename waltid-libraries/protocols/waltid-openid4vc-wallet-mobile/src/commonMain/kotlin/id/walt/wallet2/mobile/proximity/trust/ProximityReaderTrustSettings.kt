package id.walt.wallet2.mobile.proximity.trust

import id.walt.certificate.x509.PemUtil
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.validation.X509SingleCertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateBasicConstraintsIsCaValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidityValidator
import id.walt.mdoc.proximity.SignedRical
import id.walt.mdoc.proximity.X509RicalSignatureValidator
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.UnconfiguredProximityReaderTrustEvaluator
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Persisted Reader CA trust material selected by the holder.
 *
 * @constructor Store a nonblank certificate value and display name. Provision the Reader CA through a trusted
 * channel.
 */
public data class ProximityStoredReaderTrustAnchor(
    /** DER certificate encoded as unpadded Base64URL. */
    public val certificateDerBase64Url: String,
    /** Holder-visible name for the authority. */
    public val displayName: String,
) {
    init {
        require(displayName.isNotBlank()) { "Reader authority display name must not be blank" }
        require(certificateDerBase64Url.isNotBlank()) { "Reader authority certificate must not be blank" }
    }
}

/**
 * Persistable static RICAL provider. Construction checks required fields. It does not authenticate the list.
 *
 * @constructor Keep the signed list with its accepted types, signer roots, policy OIDs and explicit choice of
 * whether it may establish reader trust.
 */
public data class ProximityStoredRicalProvider(
    /** Stable application-owned identifier for this provider. */
    public val providerId: String,
    /** RICAL list types this provider is allowed to supply. */
    public val acceptedTypes: Set<String>,
    /** DER provider trust anchors encoded as unpadded Base64URL values. */
    public val providerTrustAnchorsDerBase64Url: List<String>,
    /** Certificate-policy OIDs accepted for the RICAL signer. */
    public val acceptedSignerCertificatePolicyOids: Set<String>,
    /** Whether a valid list from this provider may establish reader trust. */
    public val establishReaderTrust: Boolean,
    /** Exact untagged COSE_Sign1 bytes encoded as unpadded Base64URL. */
    public val signedRicalBase64Url: String,
) {
    init {
        require(providerId.isNotBlank()) { "RICAL provider identifier must not be blank" }
        require(acceptedTypes.isNotEmpty() && acceptedTypes.none(String::isBlank))
        require(providerTrustAnchorsDerBase64Url.isNotEmpty())
        require(
            acceptedSignerCertificatePolicyOids.isNotEmpty() &&
                    acceptedSignerCertificatePolicyOids.none(String::isBlank)
        )
        require(signedRicalBase64Url.isNotBlank())
    }
}

/**
 * Holder-owned Reader Authentication settings. Treat caller-supplied collections as immutable.
 * The import preview and configured evaluator each retain their own copies.
 *
 * @constructor By default anonymous or untrusted readers can reach review and no authorities are configured.
 * Anchor certificates and provider IDs must be unique.
 */
public data class ProximityReaderTrustSettings(
    /** Reader policy applied after the configured trust evidence is evaluated. */
    public val readerPolicy: ProximityReaderPolicy =
        ProximityReaderPolicy.AllowAnonymousOrUntrusted,
    /** Stored Reader CA inputs for new sessions. Path validity is evaluated for each request. */
    public val trustAnchors: List<ProximityStoredReaderTrustAnchor> = emptyList(),
    /** Stored static lists. The app owns refresh and rollback protection. */
    public val ricalProviders: List<ProximityStoredRicalProvider> = emptyList(),
) {
    init {
        require(trustAnchors.distinctBy { it.certificateDerBase64Url }.size == trustAnchors.size) {
            "Reader CA trust anchors must be unique"
        }
        require(ricalProviders.distinctBy { it.providerId }.size == ricalProviders.size) {
            "RICAL provider identifiers must be unique"
        }
    }

    /**
     * Uses only the stored threshold, direct anchors and static lists for a new session. No status
     * checks or issuer pin are installed. Empty settings leave every reader untrusted.
     *
     * @param replaceReaderPolicy Explicitly discard the existing evaluator and threshold, including
     * any deployment checks. For a managed wallet build one policy using [trustConfiguration] instead.
     * @throws IllegalArgumentException if this would replace an evaluator or weaken the threshold
     * without permission, if the profile forbids the policy, or if stored material is malformed.
     */
    public fun applyTo(
        configuration: ProximityConfiguration,
        replaceReaderPolicy: Boolean = false,
    ): ProximityConfiguration {
        val hasEvaluator = configuration.readerTrustEvaluator !== UnconfiguredProximityReaderTrustEvaluator
        val weakensPolicy = configuration.readerPolicy == ProximityReaderPolicy.RequireTrusted &&
            readerPolicy != ProximityReaderPolicy.RequireTrusted
        require(replaceReaderPolicy || (!hasEvaluator && !weakensPolicy)) {
            "Applying these settings would replace deployment reader policy"
        }
        return configuration.copy(
            readerPolicy = readerPolicy,
            readerTrustEvaluator = trustConfiguration()?.let(::ProximityConfiguredReaderTrustEvaluator)
                ?: UnconfiguredProximityReaderTrustEvaluator,
        )
    }

    /**
     * Builds a policy from the selected material, or returns null when there are no sources.
     * Install it in [ProximityConfiguredReaderTrustEvaluator] and set the required session threshold
     * explicitly. A managed app must first restrict the sources to those its deployment permits.
     *
     * @param revocationPolicy Check the matched reader path, whether direct or list-derived.
     * @param signerRevocationPolicy Check the signer of each static list separately.
     * @param requiredIacaIssuerCertificateDerBase64Url Optional exact direct issuer and contact restriction.
     * @throws IllegalArgumentException if the stored sources cannot form a configuration.
     */
    public fun trustConfiguration(
        revocationPolicy: ProximityReaderRevocationPolicy = ProximityReaderRevocationPolicy.NotChecked,
        signerRevocationPolicy: ProximityRicalSignerRevocationPolicy = ProximityRicalSignerRevocationPolicy.NotChecked,
        requiredIacaIssuerCertificateDerBase64Url: String? = null,
    ): ProximityReaderTrustConfiguration? =
        if (trustAnchors.isEmpty() && ricalProviders.isEmpty()) null else
            ProximityReaderTrustConfiguration(
                revocationPolicy = revocationPolicy,
                requiredIacaIssuerCertificateDerBase64Url = requiredIacaIssuerCertificateDerBase64Url,
                trustAnchors = trustAnchors.map {
                    ProximityReaderTrustAnchor(
                        certificateDerBase64Url = it.certificateDerBase64Url,
                        displayName = it.displayName,
                    )
                },
                ricalProviders = ricalProviders.map { stored ->
                    ProximityRicalConfiguration(
                        providerId = stored.providerId,
                        acceptedTypes = stored.acceptedTypes,
                        providerTrustAnchors = stored.providerTrustAnchorsDerBase64Url.map {
                            ProximityRicalProviderTrustAnchor(it)
                        },
                        acceptedSignerCertificatePolicyOids =
                            stored.acceptedSignerCertificatePolicyOids,
                        signerRevocationPolicy = signerRevocationPolicy,
                        establishReaderTrust = stored.establishReaderTrust,
                        provider = ProximityRicalProvider {
                            ProximityRicalProviderResult.Available(
                                stored.signedRicalBase64Url
                            )
                        },
                    )
                },
            )

}

/** Kind of public reader-trust material represented by an import preview. */
public enum class ProximityReaderTrustImportKind {
    /** One or more public Reader CA certificates. */
    ReaderCa,

    /** A versioned walt.id reader-trust bundle. */
    TrustBundle,
}

/**
 * Display-safe preview of an imported Reader CA.
 *
 * @constructor Include the certificate identity, fingerprint and validity period for review before adding the
 * authority.
 */
public data class ProximityReaderTrustAnchorPreview(
    /** Holder-visible authority name proposed for persistence. */
    public val displayName: String,
    /** Display-safe certificate subject. */
    public val subject: String,
    /** Display-safe certificate issuer. */
    public val issuer: String,
    /** Colon-separated SHA-256 certificate fingerprint. */
    public val sha256Fingerprint: String,
    /** Beginning of the certificate validity interval. */
    public val validFrom: Instant,
    /** End of the certificate validity interval. */
    public val validUntil: Instant,
    /** Certificate type. Import checks current validity and CA basic constraints only. */
    public val profile: String = "X.509 CA certificate",
)

/**
 * Proposed static RICAL provider. Its roots come from the same file. Verify them independently.
 *
 * @constructor Identify the provider and validity information. Show whether its matching authorities can
 * establish reader trust.
 */
public data class ProximityRicalPreview(
    /** Stable provider identifier from the imported bundle. */
    public val providerId: String,
    /** Holder-visible provider name. */
    public val providerName: String,
    /** Signed list type matched against the bundle's proposed accepted types. */
    public val type: String,
    /** Time at which the signed list was issued. */
    public val issuedAt: Instant,
    /** Optional time at which the provider expects a newer list. */
    public val nextUpdate: Instant?,
    /** Optional end of the signed list validity interval. */
    public val validUntil: Instant?,
    /** Whether this provider is configured to establish reader trust. */
    public val establishesReaderTrust: Boolean,
    /** SHA-256 fingerprints of every proposed provider root, in file order. Compare through a trusted channel. */
    public val providerRootFingerprints: List<String>,
    /** Proposed signer certificate-policy OIDs. Verify them against the deployment policy. */
    public val acceptedSignerCertificatePolicyOids: Set<String>,
    /** All list types this configuration permits, including [type][ProximityRicalPreview.type]. */
    public val acceptedTypes: Set<String>,
)

/**
 * Import review which must be explicitly confirmed before its settings are persisted.
 *
 * @constructor Show the proposed authorities and policy effect before applying or saving [resultingSettings][ProximityReaderTrustImportPreview.resultingSettings].
 */
public class ProximityReaderTrustImportPreview(
    /** Kind of imported public trust material. */
    public val kind: ProximityReaderTrustImportKind,
    /** Original display-safe file name supplied by the platform picker. */
    public val sourceName: String,
    readerAuthorities: List<ProximityReaderTrustAnchorPreview>,
    ricalProviders: List<ProximityRicalPreview>,
    resultingSettings: ProximityReaderTrustSettings,
) {
    private val authorities = readerAuthorities.toList()
    private val providers = ricalProviders.map { it.snapshot() }
    private val proposed = resultingSettings.snapshot()

    /** Reader CAs added by this import. Compare every fingerprint independently. */
    public val readerAuthorities: List<ProximityReaderTrustAnchorPreview> get() = authorities.toList()

    /** Proposed list providers, including all signer roots and policy choices. */
    public val ricalProviders: List<ProximityRicalPreview> get() = providers.map { it.snapshot() }

    /**
     * Detached copy of the complete proposal. After consent, atomically check that the account and
     * settings revision still match the reviewed base before saving. Otherwise start a fresh review.
     */
    public val resultingSettings: ProximityReaderTrustSettings get() = proposed.snapshot()

    /** Effect of the proposed stored threshold. A deployment may impose further checks. */
    public val policyEffect: String
        get() = when (proposed.readerPolicy) {
            ProximityReaderPolicy.AllowAnonymousOrUntrusted ->
                "Untrusted readers may still reach holder consent"

            ProximityReaderPolicy.RequireTrusted ->
                "Only readers trusted by the configured material may reach holder consent"
        }
}

private fun ProximityRicalPreview.snapshot() = copy(
    providerRootFingerprints = providerRootFingerprints.toList(),
    acceptedSignerCertificatePolicyOids = acceptedSignerCertificatePolicyOids.toSet(),
    acceptedTypes = acceptedTypes.toSet(),
)

private fun ProximityReaderTrustSettings.snapshot() = copy(
    trustAnchors = trustAnchors.toList(),
    ricalProviders = ricalProviders.map { provider ->
        provider.copy(
            acceptedTypes = provider.acceptedTypes.toSet(),
            providerTrustAnchorsDerBase64Url = provider.providerTrustAnchorsDerBase64Url.toList(),
            acceptedSignerCertificatePolicyOids = provider.acceptedSignerCertificatePolicyOids.toSet(),
        )
    },
)

/** Strict codec and importer for holder-owned Reader Authentication settings. */
public object ProximityReaderTrustSettingsCodec {
    /** Maximum bytes in one imported file. Bound aggregate stored data separately in the app. */
    public const val MaximumImportBytes: Int = 1_048_576

    /** Serializes fields as versioned JSON without checking certificate validity, authenticating lists or writing storage. */
    public fun encode(settings: ProximityReaderTrustSettings): String =
        json.encodeToString(settings.toPersisted())

    /**
     * Checks the version, required policy, structure and parseability of stored certificates and lists.
     * Expired material can reopen. Evaluation checks current trust. Bound the aggregate size before
     * decoding and block sharing on failure until recovery or an explicit reset.
     *
     * @throws IllegalArgumentException when the representation is malformed or unsupported.
     */
    @Throws(IllegalArgumentException::class)
    public fun decode(encoded: String): ProximityReaderTrustSettings = try {
        json.decodeFromString<PersistedSettings>(encoded).toPublic().also(::validateStoredShape)
    } catch (error: IllegalArgumentException) {
        throw error
    } catch (error: Exception) {
        throw IllegalArgumentException("Invalid reader trust settings", error)
    }

    /**
     * Checks one DER or PEM CA file or versioned JSON bundle, up to [MaximumImportBytes]. New CAs must
     * be current with CA basic constraints. New lists must match their proposed provider roots,
     * signature, type, signer profile and dates, including next update. Unsupported constraints fail.
     * Existing material is carried forward. No network, status check or persistence occurs.
     *
     * @throws IllegalArgumentException for unsupported, duplicate or invalid material.
     * @throws CancellationException if the operation is cancelled.
     */
    @Throws(IllegalArgumentException::class, CancellationException::class)
    public suspend fun prepareImport(
        sourceName: String,
        bytes: ByteArray,
        existing: ProximityReaderTrustSettings,
        clock: Clock = Clock.System
    ): ProximityReaderTrustImportPreview = try {
        require(sourceName.isNotBlank()) { "The imported file must have a name" }
        require(bytes.isNotEmpty()) { "The imported file is empty" }
        require(bytes.size <= MaximumImportBytes) { "The imported file exceeds 1 MiB" }
        val lowercaseName = sourceName.lowercase()
        require(!lowercaseName.endsWith(".p12") && !lowercaseName.endsWith(".pfx")) {
            "PKCS#12/PFX files are not accepted; import public trust material only"
        }
        val base = existing.snapshot()
        val text = bytes.decodeToString()
        require(!text.contains("PRIVATE KEY", ignoreCase = true)) {
            "Private keys are not accepted; import public trust material only"
        }
        if (text.trimStart().startsWith("{")) {
            prepareBundleImport(sourceName, text, base, clock)
        } else {
            prepareCertificateImport(sourceName, bytes, text, base, clock)
        }
    } catch (error: IllegalArgumentException) {
        throw error
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw IllegalArgumentException("Reader trust material could not be imported", error)
    }

    private val json = Json {
        ignoreUnknownKeys = false
        explicitNulls = false
        encodeDefaults = true
    }

    private suspend fun prepareCertificateImport(
        sourceName: String,
        bytes: ByteArray,
        text: String,
        existing: ProximityReaderTrustSettings,
        clock: Clock
    ): ProximityReaderTrustImportPreview {
        val certificates =
            if (text.contains("-----BEGIN")) parseStrictCertificatePem(text) else listOf(
                parseCertificate(bytes)
            )
        val existingFingerprints = existing.trustAnchors.mapTo(mutableSetOf()) {
            parseCertificate(it.certificateDerBase64Url.decodeBase64Url()).fingerprintSha256Hex
        }
        val previews = certificates.mapIndexed { index, certificate ->
            validateReaderCa(certificate, clock)
            val fingerprint = certificate.fingerprintSha256Hex
            require(existingFingerprints.add(fingerprint)) {
                "Duplicate Reader CA certificate: $fingerprint"
            }
            certificate.preview(
                defaultDisplayName(
                    sourceName,
                    certificate,
                    index,
                    certificates.size
                )
            )
        }
        val importedAnchors = certificates.zip(previews).map { (certificate, preview) ->
            ProximityStoredReaderTrustAnchor(
                certificateDerBase64Url = certificate.encodedDer.toByteArray().encodeBase64Url(),
                displayName = preview.displayName,
            )
        }
        return ProximityReaderTrustImportPreview(
            kind = ProximityReaderTrustImportKind.ReaderCa,
            sourceName = sourceName,
            readerAuthorities = previews,
            ricalProviders = emptyList(),
            resultingSettings = existing.copy(trustAnchors = existing.trustAnchors + importedAnchors),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun prepareBundleImport(
        sourceName: String,
        text: String,
        existing: ProximityReaderTrustSettings,
        clock: Clock,
    ): ProximityReaderTrustImportPreview {
        val bundle = json.decodeFromString<TrustBundle>(text)
        require(bundle.version == BundleVersion) { "Unsupported reader trust bundle version" }
        require(bundle.type == BundleType) { "Unsupported reader trust bundle type" }
        require(bundle.readerAuthorities.isNotEmpty() || bundle.ricalProviders.isNotEmpty()) {
            "The reader trust bundle contains no trust material"
        }

        val existingFingerprints = existing.trustAnchors.mapTo(mutableSetOf()) {
            parseCertificate(it.certificateDerBase64Url.decodeBase64Url()).fingerprintSha256Hex
        }
        val readerRecords = bundle.readerAuthorities.map { anchor ->
            require(anchor.name.isNotBlank()) { "Reader authority name must not be blank" }
            val certificate = parseCertificate(anchor.certificateDerBase64Url.decodeBase64Url())
            validateReaderCa(certificate, clock)
            require(existingFingerprints.add(certificate.fingerprintSha256Hex)) {
                "Duplicate Reader CA certificate: ${certificate.fingerprintSha256Hex}"
            }
            val preview = certificate.preview(anchor.name)
            preview to ProximityStoredReaderTrustAnchor(
                certificateDerBase64Url = certificate.encodedDer.toByteArray().encodeBase64Url(),
                displayName = preview.displayName,
            )
        }
        val readerPreviews = readerRecords.map { it.first }
        val storedAnchors = readerRecords.map { it.second }

        val providerIds = existing.ricalProviders.mapTo(mutableSetOf()) { it.providerId }
        val ricalPreviews = mutableListOf<ProximityRicalPreview>()
        val storedProviders = bundle.ricalProviders.map { provider ->
            require(providerIds.add(provider.providerId)) {
                "Duplicate RICAL provider identifier: ${provider.providerId}"
            }
            require(
                provider.providerTrustAnchorsDerBase64Url.distinct().size ==
                        provider.providerTrustAnchorsDerBase64Url.size
            ) {
                "Duplicate RICAL provider trust anchor"
            }
            val roots = provider.providerTrustAnchorsDerBase64Url.map { encoded ->
                parseCertificate(encoded.decodeBase64Url()).also {
                    validateReaderCa(it, clock)
                }
            }
            val signedBytes = provider.signedRicalBase64Url.decodeBase64Url()
            val signed = runCatching { SignedRical.decode(signedBytes) }.getOrElse {
                throw IllegalArgumentException("Invalid signed RICAL", it)
            }
            require(signed.rical.provider == provider.providerId) {
                "RICAL provider does not match the configured provider identifier"
            }
            require(signed.rical.type in provider.acceptedTypes) {
                "RICAL type is not accepted by this provider configuration"
            }
            val now = clock.now()
            require(signed.rical.date <= now) { "RICAL issue date is in the future" }
            require(signed.rical.nextUpdate == null || now < signed.rical.nextUpdate!!) {
                "RICAL next-update time has passed"
            }
            require(signed.rical.notAfter == null || now < signed.rical.notAfter!!) {
                "RICAL has expired"
            }
            require(
                signed.rical.extensions.isEmpty() && signed.rical.reserved.isEmpty() &&
                        signed.rical.certificateInfos.all {
                            it.trustConstraints.isEmpty() && it.extensions.isEmpty() && it.reserved.isEmpty()
                        }) {
                "RICAL contains unsupported extension or trust-constraint semantics"
            }
            val signatureValid = X509RicalSignatureValidator(
                provider.acceptedSignerCertificatePolicyOids,
                clock
            ).validate(
                signed,
                roots.map { ByteString(it.encodedDer.toByteArray()) },
            )
            require(signatureValid) { "RICAL signature, signer profile, or signer path is invalid" }
            ricalPreviews += ProximityRicalPreview(
                providerId = provider.providerId,
                providerName = signed.rical.provider,
                type = signed.rical.type,
                issuedAt = signed.rical.date,
                nextUpdate = signed.rical.nextUpdate,
                validUntil = signed.rical.notAfter,
                establishesReaderTrust = provider.establishReaderTrust,
                providerRootFingerprints = roots.map { it.previewFingerprint() },
                acceptedSignerCertificatePolicyOids = provider.acceptedSignerCertificatePolicyOids,
                acceptedTypes = provider.acceptedTypes,
            )
            ProximityStoredRicalProvider(
                providerId = provider.providerId,
                acceptedTypes = provider.acceptedTypes,
                providerTrustAnchorsDerBase64Url = roots.map {
                    it.encodedDer.toByteArray().encodeBase64Url()
                },
                acceptedSignerCertificatePolicyOids = provider.acceptedSignerCertificatePolicyOids,
                establishReaderTrust = provider.establishReaderTrust,
                signedRicalBase64Url = signed.exactMessage.toByteArray().encodeBase64Url(),
            )
        }
        return ProximityReaderTrustImportPreview(
            kind = ProximityReaderTrustImportKind.TrustBundle,
            sourceName = sourceName,
            readerAuthorities = readerPreviews,
            ricalProviders = ricalPreviews,
            resultingSettings = existing.copy(
                trustAnchors = existing.trustAnchors + storedAnchors,
                ricalProviders = existing.ricalProviders + storedProviders,
            ),
        )
    }

    private fun parseStrictCertificatePem(text: String): List<X509Certificate> {
        val blockRegex = Regex(
            "-----BEGIN\\s+([^-]+)-----([\\s\\S]*?)-----END\\s+([^-]+)-----"
        )
        val matches = blockRegex.findAll(text).toList()
        require(matches.isNotEmpty()) { "The PEM file contains no certificates" }
        val remainder = buildString {
            var offset = 0
            for (match in matches) {
                append(text.substring(offset, match.range.first))
                offset = match.range.last + 1
            }
            append(text.substring(offset))
        }
        require(remainder.isBlank()) { "The PEM file contains unsupported content" }
        return matches.map { match ->
            val begin = match.groupValues[1].trim()
            val end = match.groupValues[3].trim()
            require(begin == "CERTIFICATE" && end == "CERTIFICATE") {
                "Only CERTIFICATE PEM blocks are accepted"
            }
            runCatching { X509CertificateUtil.parseCertificatePem(PemUtil.normalizePem(match.value)) }
                .getOrElse { throw IllegalArgumentException("Invalid X.509 certificate", it) }
        }
    }

    private fun parseCertificate(bytes: ByteArray): X509Certificate = runCatching {
        X509CertificateUtil.parseCertificateDerEncoded(ByteString(bytes))
    }.getOrElse { throw IllegalArgumentException("Invalid DER X.509 certificate", it) }

    private suspend fun validateReaderCa(certificate: X509Certificate, clock: Clock) {
        val trustedCaValidator = X509SingleCertificateValidator(
            listOf(
                X509CertificateValidityValidator(
                    allowValidityInFuture = false,
                    clock = clock
                ),
                X509CertificateBasicConstraintsIsCaValidator()
            )
        )
        val validationResult = trustedCaValidator.validate(certificate)
        if (!validationResult.valid) {
            throw IllegalArgumentException(
                "Cannot trust certificate with subject '${certificate.data.subjectDn}' error: ${validationResult.errorLog.joinToString { it.message }}",
            )
        }
    }

    private fun X509Certificate.preview(displayName: String) =
        ProximityReaderTrustAnchorPreview(
            displayName = displayName,
            subject = data.subjectDn,
            issuer = data.issuerDn,
            sha256Fingerprint = previewFingerprint(),
            validFrom = data.validity.notBefore,
            validUntil = data.validity.notAfter,
        )

    private fun X509Certificate.previewFingerprint() =
        fingerprintSha256Hex.chunked(2).joinToString(":") { it.uppercase() }

    private fun defaultDisplayName(
        sourceName: String,
        certificate: X509Certificate,
        index: Int,
        count: Int,
    ): String = certificate.data.subjectDn.takeIf(String::isNotBlank)
        ?: if (count == 1) sourceName else "$sourceName (${index + 1})"

    private fun validateStoredShape(settings: ProximityReaderTrustSettings) {
        settings.trustAnchors.forEach {
            parseCertificate(it.certificateDerBase64Url.decodeBase64Url())
        }
        settings.ricalProviders.forEach { provider ->
            provider.providerTrustAnchorsDerBase64Url.forEach {
                parseCertificate(it.decodeBase64Url())
            }
            runCatching { SignedRical.decode(provider.signedRicalBase64Url.decodeBase64Url()) }
                .getOrElse { throw IllegalArgumentException("Invalid persisted RICAL", it) }
        }
    }

    @Serializable
    private data class PersistedSettings(
        val version: Int,
        val readerPolicy: PersistedReaderPolicy,
        val readerAuthorities: List<PersistedReaderAuthority> = emptyList(),
        val ricalProviders: List<PersistedRicalProvider> = emptyList(),
    )

    @Serializable
    private enum class PersistedReaderPolicy {
        @SerialName("allow_anonymous_or_untrusted")
        AllowAnonymousOrUntrusted,

        @SerialName("require_trusted")
        RequireTrusted,
    }

    @Serializable
    private data class PersistedReaderAuthority(
        val name: String,
        val certificateDerBase64Url: String,
    )

    @Serializable
    private data class PersistedRicalProvider(
        val providerId: String,
        val acceptedTypes: Set<String>,
        val providerTrustAnchorsDerBase64Url: List<String>,
        val acceptedSignerCertificatePolicyOids: Set<String>,
        val establishReaderTrust: Boolean,
        val signedRicalBase64Url: String,
    )

    @Serializable
    private data class TrustBundle(
        val version: Int,
        val type: String,
        val readerAuthorities: List<BundleReaderAuthority> = emptyList(),
        val ricalProviders: List<PersistedRicalProvider> = emptyList(),
    )

    @Serializable
    private data class BundleReaderAuthority(
        val name: String,
        val certificateDerBase64Url: String,
    )

    private fun ProximityReaderTrustSettings.toPersisted() = PersistedSettings(
        version = SettingsVersion,
        readerPolicy = when (readerPolicy) {
            ProximityReaderPolicy.AllowAnonymousOrUntrusted ->
                PersistedReaderPolicy.AllowAnonymousOrUntrusted

            ProximityReaderPolicy.RequireTrusted -> PersistedReaderPolicy.RequireTrusted
        },
        readerAuthorities = trustAnchors.map {
            PersistedReaderAuthority(it.displayName, it.certificateDerBase64Url)
        },
        ricalProviders = ricalProviders.map {
            PersistedRicalProvider(
                providerId = it.providerId,
                acceptedTypes = it.acceptedTypes,
                providerTrustAnchorsDerBase64Url = it.providerTrustAnchorsDerBase64Url,
                acceptedSignerCertificatePolicyOids = it.acceptedSignerCertificatePolicyOids,
                establishReaderTrust = it.establishReaderTrust,
                signedRicalBase64Url = it.signedRicalBase64Url,
            )
        },
    )

    private fun PersistedSettings.toPublic(): ProximityReaderTrustSettings {
        require(version == SettingsVersion) { "Unsupported reader trust settings version" }
        return ProximityReaderTrustSettings(
            readerPolicy = when (readerPolicy) {
                PersistedReaderPolicy.AllowAnonymousOrUntrusted ->
                    ProximityReaderPolicy.AllowAnonymousOrUntrusted

                PersistedReaderPolicy.RequireTrusted -> ProximityReaderPolicy.RequireTrusted
            },
            trustAnchors = readerAuthorities.map {
                ProximityStoredReaderTrustAnchor(it.certificateDerBase64Url, it.name)
            },
            ricalProviders = ricalProviders.map {
                ProximityStoredRicalProvider(
                    providerId = it.providerId,
                    acceptedTypes = it.acceptedTypes,
                    providerTrustAnchorsDerBase64Url = it.providerTrustAnchorsDerBase64Url,
                    acceptedSignerCertificatePolicyOids = it.acceptedSignerCertificatePolicyOids,
                    establishReaderTrust = it.establishReaderTrust,
                    signedRicalBase64Url = it.signedRicalBase64Url,
                )
            },
        )
    }

    private const val SettingsVersion = 1
    private const val BundleVersion = 1
    private const val BundleType = "org.waltid.wallet.reader-trust"
}

private fun ByteArray.encodeBase64Url(): String =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(this)

private fun String.decodeBase64Url(): ByteArray = runCatching {
    require(isNotBlank() && !contains('='))
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(this)
}.getOrElse { throw IllegalArgumentException("Expected unpadded Base64URL data", it) }
