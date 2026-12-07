package id.walt.wallet2.mobile.digitalcredentials

import id.walt.credentials.formats.MdocsCredential
import id.walt.mdoc.objects.deviceretrieval.DeviceRequest
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.toCredentialSummary
import id.walt.wallet2.mobile.credentials.toSummary
import id.walt.wallet2.mobile.presentation.DisclosureDisposition
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationDisclosure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun DeviceRequest.toParsedRequest(): AnnexCParsedRequest =
    AnnexCParsedRequest(
        documents = docRequests.map { docRequest ->
            val items = docRequest.itemsRequest.value
            AnnexCDocumentRequest(
                docType = items.docType,
                namespaces = items.namespaces.entries
                    .sortedBy { it.key }
                    .associate { (namespace, requests) ->
                        namespace to requests.entries.map { it.key }.distinct().sorted()
                    },
            )
        },
    ).normalized()

internal fun AnnexCParsedRequest.normalized(): AnnexCParsedRequest =
    copy(
        documents = documents.map { document ->
            document.copy(
                namespaces = document.namespaces.entries
                    .sortedBy { it.key }
                    .associate { (namespace, elements) ->
                        namespace to elements.distinct().sorted()
                    },
            )
        },
    )

internal fun StoredCredential.toAnnexCOption(
    index: Int,
    request: AnnexCDocumentRequest,
): PresentationCredentialOption? {
    val mdoc = credential as? MdocsCredential ?: return null
    if (mdoc.docType != request.docType) return null
    val disclosures = request.namespaces.flatMap { (namespace, elementNames) ->
        val namespaceData = mdoc.credentialData[namespace] as? JsonObject ?: return null
        elementNames.map { elementName ->
            val value = namespaceData[elementName] ?: return null
            PresentationDisclosure(
                path = "$namespace.$elementName",
                name = elementName,
                valueJson = Json.encodeToString(JsonElement.serializer(), value),
                displayValue = value.displayValue(),
                disposition = DisclosureDisposition.RequiredSelective,
            )
        }
    }
    return PresentationCredentialOption(
        queryId = annexCQueryId(index, request.docType),
        credential = toCredentialSummary().toSummary(),
        multiple = false,
        disclosures = disclosures,
    )
}

private fun JsonElement.displayValue(): String? =
    (this as? JsonPrimitive)?.contentOrNull ?: toString()

internal fun annexCQueryId(index: Int, docType: String): String = "$index:$docType"
