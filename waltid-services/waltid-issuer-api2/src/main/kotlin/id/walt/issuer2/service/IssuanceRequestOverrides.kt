package id.walt.issuer2.service

import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.models.CredentialOfferRuntimeOverrides
import id.walt.mdoc.issuance.MsoData
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal fun IssuanceRequest.withOverrides(overrides: CredentialOfferRuntimeOverrides?) = copy(
    issuerKey = overrides?.issuerKey ?: issuerKey,
    crypto2IssuerStoredKey = crypto2IssuerStoredKey.takeIf { overrides?.issuerKey == null || overrides.issuerKey == issuerKey },
    issuerDid = overrides?.issuerDid ?: issuerDid,
    expectedCredentialProofKeyJwks = overrides?.expectedCredentialProofKeyJwk?.let(::listOf) ?: expectedCredentialProofKeyJwks,
    credentialData = credentialData.mergeCredentialDataOverride(overrides?.credentialData),
    idTokenClaimsMapping = overrides?.idTokenClaimsMapping ?: idTokenClaimsMapping,
    mapping = overrides?.mapping ?: mapping,
    selectiveDisclosure = overrides?.selectiveDisclosure ?: selectiveDisclosure,
    mDocNameSpacesDataMappingConfig = overrides?.mDocNameSpacesDataMappingConfig ?: mDocNameSpacesDataMappingConfig,
    authorizedTransactionDataTypes = overrides?.authorizedTransactionDataTypes ?: authorizedTransactionDataTypes,
    msoData = (msoData ?: MsoData()).merge(overrides?.msoData).takeUnless { it.isEmpty() },
    x5Chain = overrides?.x5Chain ?: x5Chain,
    credentialStatus = overrides?.credentialStatus ?: credentialStatus,
)

internal fun JsonObject.mergeCredentialDataOverride(override: JsonObject?): JsonObject =
    override?.let { mergeCredentialDataPatch(it) } ?: this

private fun JsonObject.mergeCredentialDataPatch(patch: JsonObject): JsonObject =
    JsonObject(
        toMutableMap().apply {
            patch.forEach { (key, patchValue) ->
                this[key] = mergeCredentialDataValue(this[key], patchValue)
            }
        }
    )

private fun mergeCredentialDataValue(
    configuredValue: JsonElement?,
    patchValue: JsonElement,
): JsonElement =
    if (configuredValue is JsonObject && patchValue is JsonObject) {
        configuredValue.mergeCredentialDataPatch(patchValue)
    } else {
        patchValue
    }
