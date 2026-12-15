package id.walt.openid4vci.handlers.credential

import id.walt.cose.CoseCertificate
import id.walt.crypto.keys.Key
import id.walt.mdoc.objects.mso.Status
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandler
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.mdoc.dataelement.json.JsonObjectToCborMappingConfig as LegacyMdocJsonObjectToCborMappingConfig
import id.walt.openid4vci.proofs.VerifiedCredentialProof
import id.walt.openid4vci.requests.credential.CredentialRequest
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.openid4vci.responses.credential.CredentialResponseResult
import id.walt.openid4vci.responses.credential.IssuedCredential
import id.walt.sdjwt.SDMap
import id.walt.w3c.issuance.dataFunctionsAt
import id.walt.w3c.utils.CredentialDataMergeUtils.mdocNamespaceMapping
import id.walt.w3c.utils.CredentialDataMergeUtils.mergeMdocPayloadWithMapping
import id.walt.x509.CertificateDer
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Native mDoc credential response handler.
 *
 * This mirrors the old issuer2 mDoc flow, but uses the native vci request model and the
 * new mdoc issuer directly.
 */
class MdocCredentialHandler : CredentialEndpointHandler {
    override suspend fun sign(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Key,
        issuerId: String,
        credentialData: JsonObject,
        dataMapping: JsonObject?,
        selectiveDisclosure: SDMap?,
        x5Chain: List<CertificateDer>?,
        display: List<CredentialDisplay>?,
        w3cVersion: String?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        credentialStatus: Status?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        verifiedProofs: List<VerifiedCredentialProof>,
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
                request = request,
                configuration = configuration,
                issuerKey = issuerKey,
                issuerId = issuerId,
                display = display,
                namespaceMapping = dataMapping?.mdocNamespaceMapping(credentialData),
                credentialData = credentialData,
                x5Chain = x5Chain,
                mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                credentialStatus = credentialStatus,
                validFrom = validFrom,
                validUntil = validUntil,
                expectedUpdate = expectedUpdate,
                verifiedProofs = verifiedProofs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CredentialResponseResult.Failure(e.toCredentialHandlerError())
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun computeCredentialResult(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Key,
        issuerId: String,
        display: List<CredentialDisplay>?,
        namespaceMapping: JsonObject?,
        credentialData: JsonObject,
        x5Chain: List<CertificateDer>?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        credentialStatus: Status?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        verifiedProofs: List<VerifiedCredentialProof>,
    ): CredentialResponseResult.Success {
        val docType = configuration.doctype
            ?: throw IllegalArgumentException("Missing doctype for mDoc credential configuration")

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

        val issuerCertificateChain = requireNotNull(x5Chain?.takeIf { it.isNotEmpty() }) {
            "mDoc issuance requests require that the x5Chain parameter contains at least one entry"
        }.map { CoseCertificate(it.bytes.toByteArray()) }

        val proofsToIssue = if (verifiedProofs.isEmpty()) {
            listOf<VerifiedCredentialProof?>(null)
        } else {
            verifiedProofs
        }
        val issuedAt = Clock.System.now()
        val issuedCredentials = proofsToIssue.map { verifiedProof ->
            val mappedData = namespaceMapping?.let { mapping ->
                credentialData.mergeMdocPayloadWithMapping(
                    mapping = mapping,
                    context = buildMap<String, JsonElement> {
                        put("issuerId", JsonPrimitive(issuerId))
                        put("issuerDid", JsonPrimitive(issuerId))
                        verifiedProof?.holderDid?.let { put("subjectDid", JsonPrimitive(it)) }
                        display?.takeIf { it.isNotEmpty() }?.let { put("display", Json.encodeToJsonElement(it)) }
                    },
                    data = dataFunctionsAt(issuedAt),
                )
            } ?: credentialData
            MdocCredentialSigner.generateMdocCredential(
                credentialRequest = request,
                credentialData = mappedData,
                issuerKey = issuerKey,
                issuerCertificate = issuerCertificateChain,
                docType = docType,
                validFrom = validFrom,
                validUntil = resolveValidUntil(validUntil),
                expectedUpdate = expectedUpdate,
                status = credentialStatus,
                mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                verifiedProof = verifiedProof,
            )
        }

        return CredentialResponseResult.Success(
            CredentialResponse(
                credentials = issuedCredentials.map { IssuedCredential(credential = JsonPrimitive(it)) },
            ),
        )
    }

    // Issuer/session policy is authoritative; holder requestForm["validUntil"] is ignored.
    private fun resolveValidUntil(configuredValidUntil: Instant?): Instant =
        configuredValidUntil ?: Clock.System.now().plus(365.days)
}
