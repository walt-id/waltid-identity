package id.walt.openid4vci.handlers.credential

import kotlinx.serialization.json.jsonArray
import id.walt.credentials.issuance.issuanceTemplateContext
import id.walt.certificate.x509.X509Certificate
import id.walt.cose.CoseCertificate
import id.walt.cose.toCoseKey
import id.walt.crypto.keys.Key
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandler
import id.walt.openid4vci.handlers.endpoints.credential.CredentialIssuanceBatch
import id.walt.openid4vci.handlers.endpoints.credential.CredentialIssuanceInstance
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialEndpointHandler
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialSigningKey
import id.walt.openid4vci.handlers.endpoints.credential.signEach
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.mdoc.objects.mso.ValidityInfo
import id.walt.mdoc.dataelement.json.JsonObjectToCborMappingConfig as LegacyMdocJsonObjectToCborMappingConfig
import id.walt.openid4vci.requests.credential.CredentialRequest
import id.walt.openid4vci.proofs.VerifiedCredentialBinding
import id.walt.openid4vci.proofs.CredentialProofValidationException
import id.walt.openid4vci.proofs.invalidCredentialProof
import id.walt.openid4vci.responses.credential.CredentialResponseResult
import id.walt.sdjwt.SDMap
import id.walt.credentials.issuance.IssuanceClock
import id.walt.mdoc.issuance.MdocDataMapping
import id.walt.mdoc.issuance.UnsupportedMdocMappingFunctionException
import id.walt.mdoc.issuance.MdocValidityWindowException
import id.walt.mdoc.issuance.MdlBirthYear
import id.walt.credentials.issuance.issuanceMappingEvaluator
import id.walt.mdoc.issuance.MdocValidityPolicy
import id.walt.mdoc.issuance.MsoDataMapping
import id.walt.mdoc.issuance.MsoValidityResolver
import id.walt.credentials.issuance.InstantClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Native mDoc credential response handler.
 *
 * This mirrors the old issuer2 mDoc flow, but uses the native vci request model and the
 * new mdoc issuer directly.
 */
@OptIn(ExperimentalSerializationApi::class)
class MdocCredentialHandler(
    private val roundValidityToTwelveHours: Boolean = false,
    private val requireExpectedUpdateWithinWindow: Boolean = false,
    private val now: () -> Instant = { Clock.System.now() },
) : CredentialEndpointHandler, Crypto2CredentialEndpointHandler {
    override suspend fun validateBindings(configuration: CredentialConfiguration, bindings: List<VerifiedCredentialBinding>) {
        bindings.forEach { binding ->
            // Export failures are operational; only an unsupported representation is invalid input.
            val publicJwk = binding.holderKey.exportPublicJwk()
            try {
                publicJwk.toCoseKey()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw invalidCredentialProof("A selected key cannot be represented by the mdoc credential handler", e)
            }
        }
    }

    override suspend fun sign(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Key,
        issuerId: String,
        issuanceBatch: CredentialIssuanceBatch,
        dataMapping: JsonObject?,
        selectiveDisclosure: SDMap?,
        x5Chain: List<X509Certificate>?,
        display: List<CredentialDisplay>?,
        w3cVersion: String?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        authorizedTransactionDataTypes: List<String>?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
    ): CredentialResponseResult {
        return try {
            if (configuration.format != CredentialFormat.MSO_MDOC) {
                return CredentialResponseResult.Failure(
                    CredentialError(
                        CredentialErrorCodes.UNKNOWN_CREDENTIAL_CONFIGURATION,
                        "Unsupported format ${configuration.format.value}"
                    )
                )
            }

            computeCredentialResult(
                configuration = configuration,
                issue = { certificateChain, docType, issuedAt, validity, instance ->
                    MdocCredentialSigner.generateMdocCredential(
                        credentialData = mapMdocData(
                            instance.input.credentialData,
                            dataMapping,
                            issuerId,
                            display,
                            instance.verifiedBinding,
                            issuedAt,
                            docType,
                            validity.validFrom,
                            instance.input.mdlBirthYear,
                        ),
                        issuerKey = issuerKey,
                        issuerCertificate = certificateChain,
                        docType = docType,
                        signedAt = validity.signed,
                        validFrom = validity.validFrom,
                        validUntil = validity.validUntil,
                        expectedUpdate = validity.expectedUpdate,
                        requireExpectedUpdateWithinWindow = requireExpectedUpdateWithinWindow,
                        status = instance.input.credentialStatus,
                        mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                        verifiedBinding = instance.verifiedBinding,
                        authorizedTransactionDataTypes = authorizedTransactionDataTypes,
                    )
                },
                issuanceBatch = issuanceBatch,
                x5Chain = x5Chain,
                mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                validFrom = validFrom,
                validUntil = validUntil,
                expectedUpdate = expectedUpdate,
            )
        } catch (e: CredentialProofValidationException) {
            CredentialResponseResult.Failure(CredentialError(e.errorCode, e.message))
        }
    }

    override suspend fun sign(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Crypto2CredentialSigningKey,
        issuerId: String,
        issuanceBatch: CredentialIssuanceBatch,
        dataMapping: JsonObject?,
        selectiveDisclosure: SDMap?,
        x5Chain: List<X509Certificate>?,
        display: List<CredentialDisplay>?,
        w3cVersion: String?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        authorizedTransactionDataTypes: List<String>?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
    ): CredentialResponseResult = try {
        computeCredentialResult(
            configuration = configuration,
            issuanceBatch = issuanceBatch,
            x5Chain = x5Chain,
            mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
            validFrom = validFrom,
            validUntil = validUntil,
            expectedUpdate = expectedUpdate,
            issue = { certificateChain, docType, issuedAt, validity, instance ->
                MdocCredentialSigner.generateMdocCredential(
                    credentialData = mapMdocData(
                        instance.input.credentialData,
                        dataMapping,
                        issuerId,
                        display,
                        instance.verifiedBinding,
                        issuedAt,
                        docType,
                        validity.validFrom,
                        instance.input.mdlBirthYear,
                    ),
                    issuerKey = issuerKey.key,
                    signatureAlgorithm = issuerKey.requireCoseAlgorithm(),
                    issuerCertificate = certificateChain,
                    docType = docType,
                    signedAt = validity.signed,
                    validFrom = validity.validFrom,
                    validUntil = validity.validUntil,
                    expectedUpdate = validity.expectedUpdate,
                    requireExpectedUpdateWithinWindow = requireExpectedUpdateWithinWindow,
                    status = instance.input.credentialStatus,
                    mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                    verifiedBinding = instance.verifiedBinding,
                    authorizedTransactionDataTypes = authorizedTransactionDataTypes,
                )
            },
        )
    } catch (e: CredentialProofValidationException) {
        CredentialResponseResult.Failure(CredentialError(e.errorCode, e.message))
    }

    /** Resolve namespace element mappings before mdoc-specific JSON-to-CBOR conversions. */
    private suspend fun mapMdocData(
        credentialData: JsonObject,
        dataMapping: JsonObject?,
        issuerId: String,
        display: List<CredentialDisplay>?,
        verifiedBinding: VerifiedCredentialBinding?,
        issuedAt: Instant,
        docType: String,
        validFrom: Instant,
        mdlBirthYear: MdlBirthYear?,
    ): JsonObject {
        val evaluator by lazy {
            issuanceMappingEvaluator(
                InstantClock(issuedAt),
                issuanceTemplateContext(
                    issuerId = issuerId,
                    subjectDid = verifiedBinding?.holderDid?.takeIf { it.isNotBlank() },
                    display = display?.let { Json.encodeToJsonElement(it).jsonArray },
                ),
            )
        }
        return MdocDataMapping.resolve(credentialData, dataMapping, docType, validFrom, mdlBirthYear) {
            evaluator(it)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun computeCredentialResult(
        configuration: CredentialConfiguration,
        issuanceBatch: CredentialIssuanceBatch,
        x5Chain: List<X509Certificate>?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        issue: suspend (
            certificateChain: List<CoseCertificate>,
            docType: String,
            issuedAt: Instant,
            validity: ValidityInfo,
            instance: CredentialIssuanceInstance,
        ) -> String,
    ): CredentialResponseResult = try {
        val docType = configuration.doctype
            ?: throw IllegalArgumentException("Missing doctype for mDoc credential configuration")

        val certificates = requireNotNull(x5Chain?.takeIf { it.isNotEmpty() }) {
            "mDoc issuance requests require that the x5Chain parameter contains at least one entry"
        }
        val issuerCertificateChain = certificates.map { CoseCertificate(it.encodedDer.toByteArray()) }

        val issuedAt = issuanceInstant()
        val policy = MdocValidityPolicy(
            roundTimestampFunctions = roundValidityToTwelveHours,
            requireExpectedUpdateWithinWindow = requireExpectedUpdateWithinWindow,
        )
        val signerValidity = certificates.first().data.validity
        val signingValidity = policy.signingValidity(issuedAt, signerValidity)
        val signedAt = signingValidity.signed
        val defaultValidUntil = signingValidity.validUntil
        val msoData = issuanceBatch.inputs.first().msoData
        require(issuanceBatch.inputs.all { it.msoData == msoData }) {
            "mDoc credentials in the same batch must use the same msoData"
        }
        val resolvedValidity = if (msoData != null) {
            MsoDataMapping.resolve(
                msoData,
                signed = signedAt,
                fallbackValidUntil = validUntil ?: defaultValidUntil,
                policy = policy,
                signerNotAfter = signerValidity.notAfter,
                issuedAt = issuedAt,
            ) { issuanceMappingEvaluator(InstantClock(issuedAt))(it) }
        } else {
            MsoValidityResolver.resolve(
                signed = signedAt,
                validFrom = validFrom,
                explicitValidUntil = validUntil,
                expectedUpdate = expectedUpdate,
                fallbackValidUntil = defaultValidUntil,
                signerNotAfter = signerValidity.notAfter,
                issuedAt = issuedAt,
                requireExpectedUpdateWithinWindow = requireExpectedUpdateWithinWindow,
            )
        }
        val validity = ValidityInfo(
            signed = signedAt,
            validFrom = resolvedValidity.validFrom ?: signedAt,
            validUntil = checkNotNull(resolvedValidity.validUntil),
            expectedUpdate = resolvedValidity.expectedUpdate,
        )
        issuanceBatch.signEach { instance ->
            val credentialData = instance.input.credentialData
            val namespaceIdentifiers = credentialData.keys
            require(namespaceIdentifiers.isNotEmpty()) {
                "At least one namespace identifier needs to be specified for mDoc issuance, found none in credentialData: $credentialData"
            }
            mDocNameSpacesDataMappingConfig?.let { mappingConfig ->
                require(namespaceIdentifiers.containsAll(mappingConfig.keys)) {
                    "Invalid mDoc nameSpace data mapping configuration: found data mapping configuration for nameSpace that is not defined in credentialData namespaces"
                }
            }
            namespaceIdentifiers.forEach { namespaceIdentifier ->
                requireNotNull(credentialData[namespaceIdentifier]?.jsonObject) {
                    "Credential data for namespace $namespaceIdentifier must be a JSON object"
                }
            }
            issue(issuerCertificateChain, docType, issuedAt, validity, instance)
        }
    } catch (e: UnsupportedMdocMappingFunctionException) {
        CredentialResponseResult.Failure(CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, e.message))
    } catch (e: MdocValidityWindowException) {
        CredentialResponseResult.Failure(CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, e.message))
    }

    private suspend fun issuanceInstant(): Instant =
        currentCoroutineContext()[IssuanceClock]?.clock?.now() ?: now()
}
