package id.walt.wallet2.mobile.digitalcredentials

import id.walt.credentials.formats.MdocsCredential
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.toCredentialSummary
import id.walt.wallet2.mobile.credentials.toSummary
import id.walt.wallet2.mobile.presentation.DisclosureDisposition
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationDisclosure
import id.walt.wallet2.mobile.presentation.toReviewValueOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal fun DeviceRequest.toParsedRequest(): AnnexCParsedRequest {
    val info = deviceRequestInfo?.value
    require(extensions.isEmpty() && info?.extensions.isNullOrEmpty()) { "Unsupported Annex C request extensions" }
    val documents = docRequests.map { request ->
        val items = request.itemsRequest.value
        require(request.extensions.isEmpty() && items.extensions.isEmpty() && items.requestInfo == null) {
            "Unsupported Annex C document constraints"
        }
        // Without use cases the reader specified no grouping. Allow any nonempty response.
        AnnexCDocumentRequest(
            docType = items.docType,
            intentToRetain = items.namespaces.mapValues { (_, fields) ->
                fields.entries.associate { it.key to it.value }.also {
                    require(it.size == fields.entries.size) { "Duplicate Annex C element" }
                }
            },
            mandatory = docRequests.size == 1,
        )
    }
    val cases = info?.useCases ?: return AnnexCParsedRequest(documents)
    val seen = mutableSetOf<Int>()
    val ordered = cases.flatMap { useCase ->
        require(useCase.extensions.isEmpty() && useCase.purposeHints == null) {
            "Unsupported Annex C use case details"
        }
        val group = requireNotNull(useCase.documentSets.singleOrNull()) {
            "Alternative Annex C document sets are unsupported"
        }
        require(useCase.mandatory || group.size == 1) { "Optional Annex C document groups are unsupported" }
        group.map { id ->
            val index = id.toInt()
            require(index in documents.indices && seen.add(index)) { "Invalid or repeated Annex C document reference" }
            documents[index].copy(mandatory = useCase.mandatory)
        }
    }
    require(seen.size == documents.size) { "Unreferenced Annex C document" }
    return AnnexCParsedRequest(ordered)
}

internal fun AnnexCParsedRequest.snapshot(): AnnexCParsedRequest {
    require(documents.isNotEmpty()) { "Annex C request has no documents" }
    return AnnexCParsedRequest(
        documents = buildList {
            documents.forEach { document ->
                require(document.docType.isNotBlank() && document.intentToRetain.isNotEmpty()) {
                    "Annex C requires a document type and requested elements"
                }
                add(document.copy(intentToRetain = buildMap {
                    document.intentToRetain.forEach { (namespace, elements) ->
                        require(namespace.isNotBlank() && elements.isNotEmpty() && elements.keys.none { it.isBlank() }) {
                            "Annex C requires a namespace and named elements"
                        }
                        put(namespace, buildMap { putAll(elements) })
                    }
                }))
            }
        },
        readerCertificateChains = readerCertificateChains?.let { chains ->
            buildList { chains.forEach { chain -> add(buildList { addAll(chain) }) } }
        },
    )
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal fun StoredCredential.toAnnexCOption(
    index: Int,
    request: AnnexCDocumentRequest,
): PresentationCredentialOption? {
    val mdoc = credential as? MdocsCredential ?: return null
    if (mdoc.docType != request.docType || mdoc.signed == null) return null
    // Use the very issuer-signed items the presenter will send. A store can supply a stale
    // decoded projection, and duplicate element names would make the choice ambiguous.
    val document = mdoc.document
    if (document.docType != request.docType) return null
    val disclosures = request.intentToRetain.flatMap { (namespace, elements) ->
        val signed = document.issuerSigned.namespaces?.get(namespace)?.entries ?: return null
        elements.map { (elementName, retain) ->
            val item = signed.singleOrNull { it.value.elementIdentifier == elementName } ?: return null
            val value = item.value.elementValue.toReviewValueOrNull() ?: return null
            PresentationDisclosure(
                // Both names may contain periods. Keep the pair intact when review groups fields by path.
                path = Json.encodeToString(listOf(namespace, elementName)),
                name = elementName,
                valueJson = Json.encodeToString(JsonElement.serializer(), value),
                displayValue = value.displayValue(),
                disposition = DisclosureDisposition.RequiredSelective,
                intentToRetain = retain,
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
