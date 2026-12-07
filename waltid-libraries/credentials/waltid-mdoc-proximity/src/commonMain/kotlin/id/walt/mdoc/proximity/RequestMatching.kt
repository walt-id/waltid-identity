package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.ElementReference
import id.walt.mdoc.objects.edition2.deviceretrieval.ItemsRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.UseCase

/**
 * Inventory projection needed by the protocol matcher; storage and key handles remain outside this module.
 *
 * @constructor Use a distinct local identifier and only verified elements and issuer identifiers.
 */
class MdocCredentialCandidate(
    /** Wallet-local identifier used to resolve a later selection. */
    val id: String,
    /** Issued document type matched against the request. */
    val docType: String,
    issuerAuthorityKeyIdentifiers: Collection<ByteString>,
    availableElements: Collection<ElementReference>,
    booleanElements: Map<ElementReference, Boolean> = emptyMap(),
) {
    private val ownedIssuerAuthorityKeyIdentifiers: Set<ByteString> = issuerAuthorityKeyIdentifiers.toSet()
    /** Issuer authority key identifiers available for the request's issuer filter. */
    val issuerAuthorityKeyIdentifiers: Set<ByteString> get() = ownedIssuerAuthorityKeyIdentifiers.toSet()
    private val ownedAvailableElements: Set<ElementReference> = availableElements.toSet()
    /** Qualified names the credential can supply. */
    val availableElements: Set<ElementReference> get() = ownedAvailableElements.toSet()
    private val ownedBooleanElements: Map<ElementReference, Boolean> = booleanElements.toMap()
    /** Boolean attestations used when selecting an applicable age threshold. */
    val booleanElements: Map<ElementReference, Boolean> get() = ownedBooleanElements.toMap()

    init {
        require(id.isNotBlank() && docType.isNotBlank())
        require(this.availableElements.isNotEmpty()) { "An mdoc candidate must expose at least one data element" }
        require(this.booleanElements.keys.all { it in this.availableElements }) {
            "Boolean candidate values must belong to available data elements"
        }
    }
}

/**
 * One eligible disclosure with its retention intent and possible substitutions.
 *
 * @constructor Preserve the actual element and the requested fields it can satisfy.
 */
data class SelectedElement(
    /** Namespace and identifier of the actual disclosure. */
    val reference: ElementReference,
    /** Whether the reader declares retention for this disclosure. */
    val intentToRetain: Boolean,
    /** Requested elements satisfied by this returned element; empty means the element was requested directly. */
    val satisfiesAlternativesFor: Set<ElementReference> = emptySet(),
)

/**
 * One candidate answer to a document request. The holder must still approve disclosure.
 *
 * @constructor Keep the request index, credential and actual fields together.
 */
data class SelectedDocument(
    /** Zero-based document request index. */
    val requestIndex: Int,
    /** Matching wallet-local credential identifier. */
    val credentialId: String,
    /** Eligible elements and their retention declarations. */
    val elements: Set<SelectedElement>,
    /** Selected proof system when a supported proof request applies. */
    val zkp: SelectedZkpSystem? = null,
)

/**
 * A satisfiable use case and its chosen document set.
 *
 * @constructor Retain the original use-case index and reader purpose hints.
 */
data class SelectedUseCase(
    /** Zero-based use-case index in the request. */
    val index: Int,
    /** Whether satisfying this use case is required. */
    val mandatory: Boolean,
    /** Zero-based document request indices in the selected set. */
    val documentSet: List<Int>,
    /** Reader-declared purpose type to code. These are assertions. */
    val purposeHints: Map<String, Int>,
)

/**
 * Matched documents and alternative candidates available for consent.
 *
 * @constructor Supply the default selection and all eligible alternatives for those requests.
 */
data class MdocRequestSelection(
    /** Default candidate answers chosen by the matcher. */
    val documents: List<SelectedDocument>,
    /** Selected use cases, empty for a conventional request. */
    val useCases: List<SelectedUseCase>,
    /** Every credential choice that can satisfy one of the selected document requests. */
    val eligibleDocuments: List<SelectedDocument> = documents,
) {
    init {
        require(documents.isNotEmpty()) { "A successful selection must contain at least one document" }
        require(documents.map { it.credentialId to it.requestIndex }.distinct().size == documents.size)
        require(eligibleDocuments.isNotEmpty()) { "A successful selection must retain eligible document choices" }
        require(eligibleDocuments.map { it.credentialId to it.requestIndex }.distinct().size == eligibleDocuments.size)
        require(documents.all { selected ->
            eligibleDocuments.any {
                it.requestIndex == selected.requestIndex && it.credentialId == selected.credentialId
            }
        }) { "Every selected document must be one of the eligible choices" }
    }
}

/** Matching outcome before reader authorization and holder consent. */
sealed interface MdocRequestMatchResult {
    /**
     * At least one allowed selection satisfies the request.
     *
     * @constructor Return the matched choices for review.
     */
    data class Matched(
        /** Defaults and eligible alternatives. */
        val selection: MdocRequestSelection,
    ) : MdocRequestMatchResult
    /**
     * No eligible selection satisfies the request constraints.
     *
     * @constructor Explain the mismatch and identify the affected requests.
     */
    data class Unsatisfied(
        /** Local diagnostic reason. */
        val reason: String,
        /** Zero-based document request indices involved in the mismatch. */
        val unsatisfiedRequestIndices: Set<Int>,
    ) : MdocRequestMatchResult
}

/**
 * Deterministic edition-2 matcher. Consent and reader-authorization policy are intentionally separate.
 *
 * @constructor Supply proof providers for supported ZKP requests. The default registry is empty.
 */
class MdocRequestMatcher(
    private val zkpRegistry: ZkpRegistry = ZkpRegistry.EMPTY,
) {
    /** Match distinct candidate IDs against request references, document sets and alternatives. Rejects invalid references. */
    suspend fun match(
        request: DeviceRequest,
        candidates: List<MdocCredentialCandidate>,
    ): MdocRequestMatchResult {
        require(candidates.map { it.id }.distinct().size == candidates.size) { "Credential candidate IDs must be unique" }
        validateRequestReferences(request)

        val eligible = request.docRequests.mapIndexed { index, docRequest ->
            val items = docRequest.itemsRequest.value
            candidates.filter { candidate ->
                candidate.docType == items.docType && issuerAccepted(items, candidate)
            }.mapNotNull { candidate ->
                val requiresCompleteDocument = request.deviceRequestInfo != null || items.requestInfo != null
                selectElements(items, candidate, requiresCompleteDocument)?.let { elements ->
                    val zkp = zkpRegistry.select(items.requestInfo?.zkRequest, candidate)
                    if (items.requestInfo?.zkRequest?.zkRequired == true && zkp == null) null
                    else SelectedDocument(index, candidate.id, elements, zkp)
                }
            }
        }
        val matches = request.docRequests.mapIndexed { index, docRequest ->
            val suitable = eligible[index]
            val items = docRequest.itemsRequest.value
            when (items.requestInfo?.uniqueDocSetRequired) {
                false -> suitable
                true -> suitable.take(1)
                // Reader support for multiple responses is undefined when the field is absent.
                null -> suitable.take(1)
            }
        }

        val useCases = request.deviceRequestInfo?.value?.useCases
        if (useCases == null) {
            val selected = matches.flatten()
            return if (selected.isEmpty()) MdocRequestMatchResult.Unsatisfied(
                "None of the requested documents can be satisfied",
                matches.indices.toSet(),
            ) else MdocRequestMatchResult.Matched(
                MdocRequestSelection(
                    documents = selected,
                    useCases = emptyList(),
                    eligibleDocuments = eligible.flatten(),
                )
            )
        }

        val satisfiable = useCases.mapIndexedNotNull { index, useCase ->
            firstSatisfiableSet(useCase, matches)?.let { set ->
                SelectedUseCase(index, useCase.mandatory, set, useCase.purposeHints.orEmpty().toMap())
            }
        }
        val unsatisfiedMandatory = useCases.indices.filter { useCases[it].mandatory && satisfiable.none { selected -> selected.index == it } }
        if (unsatisfiedMandatory.isNotEmpty()) {
            return MdocRequestMatchResult.Unsatisfied(
                "A mandatory use case cannot be satisfied",
                unsatisfiedMandatory.flatMap { useCases[it].documentSets.flatten() }.map(UInt::toInt).toSet(),
            )
        }
        val selectedUseCases = satisfiable.filter { it.mandatory }.ifEmpty { satisfiable.take(1) }
        if (selectedUseCases.isEmpty()) {
            return MdocRequestMatchResult.Unsatisfied("No use case can be satisfied", matches.indices.toSet())
        }
        val selectedDocuments = selectedUseCases
            .flatMap { it.documentSet }
            .distinct()
            .flatMap { matches[it] }
            .distinctBy { it.requestIndex to it.credentialId }
        val selectedRequestIndices = selectedUseCases.flatMap(SelectedUseCase::documentSet).toSet()
        return MdocRequestMatchResult.Matched(
            MdocRequestSelection(
                documents = selectedDocuments,
                useCases = selectedUseCases,
                eligibleDocuments = selectedRequestIndices.flatMap(eligible::get),
            )
        )
    }

    private fun firstSatisfiableSet(useCase: UseCase, matches: List<List<SelectedDocument>>): List<Int>? =
        useCase.documentSets.firstNotNullOfOrNull { documentSet ->
            documentSet.map(UInt::toInt).takeIf { indices -> indices.all { matches[it].isNotEmpty() } }
        }

    private fun issuerAccepted(items: ItemsRequest, candidate: MdocCredentialCandidate): Boolean {
        val accepted = items.requestInfo?.issuerIdentifiers ?: return true
        return accepted.any { requested ->
            candidate.issuerAuthorityKeyIdentifiers.any { candidateIdentifier -> candidateIdentifier == ByteString(requested) }
        }
    }

    private fun selectElements(
        items: ItemsRequest,
        candidate: MdocCredentialCandidate,
        requiresCompleteDocument: Boolean,
    ): Set<SelectedElement>? {
        val alternatives = items.requestInfo?.alternativeDataElements.orEmpty().associateBy { it.requestedElement }
        val selected = linkedMapOf<ElementReference, SelectedElement>()
        fun include(reference: ElementReference, retain: Boolean, alternativeFor: ElementReference? = null) {
            val previous = selected[reference]
            selected[reference] = SelectedElement(
                reference = reference,
                intentToRetain = retain || previous?.intentToRetain == true,
                satisfiesAlternativesFor = previous?.satisfiesAlternativesFor.orEmpty() + listOfNotNull(alternativeFor),
            )
        }
        items.namespaces.forEach { (namespace, requested) ->
            requested.entries.forEach { item ->
                val reference = ElementReference(namespace, item.key)
                if (reference in candidate.availableElements) {
                    include(reference, item.value)
                } else {
                    val replacement = alternatives[reference]?.alternativeElementSets
                        ?.firstOrNull { set -> set.all { it in candidate.availableElements } }
                    when {
                        replacement != null -> replacement.forEach { include(it, item.value, reference) }
                        reference.mdlAgeThreshold() != null -> {
                            val proof = candidate.closestAgeAttestation(reference)
                            if (proof != null) include(proof, item.value, reference)
                            else if (requiresCompleteDocument) return null
                        }

                        requiresCompleteDocument -> return null
                        else -> Unit // Basic requests may return the known subset of requested elements.
                    }
                }
            }
        }
        return selected.values.toSet().takeIf { it.isNotEmpty() }
    }

    private fun MdocCredentialCandidate.closestAgeAttestation(
        requested: ElementReference,
    ): ElementReference? {
        val requestedThreshold = requested.mdlAgeThreshold() ?: return null
        val attestations = booleanElements.mapNotNull { (reference, value) ->
            reference.mdlAgeThreshold()?.let { threshold -> Triple(reference, threshold, value) }
        }
        val nearestTrue = attestations
            .filter { (_, threshold, value) -> value && threshold >= requestedThreshold }
            .minByOrNull { (_, threshold) -> threshold }
        val nearestFalse = attestations
            .filter { (_, threshold, value) -> !value && threshold <= requestedThreshold }
            .maxByOrNull { (_, threshold) -> threshold }
        return when {
            nearestTrue != null && nearestFalse != null -> null
            nearestTrue != null -> nearestTrue.first
            else -> nearestFalse?.first
        }
    }

    private fun ElementReference.mdlAgeThreshold(): Int? =
        takeIf { namespace == MDL_NAMESPACE }
            ?.elementIdentifier
            ?.takeIf { it.startsWith(AGE_OVER_PREFIX) }
            ?.removePrefix(AGE_OVER_PREFIX)
            ?.takeIf { it.length == 2 && it.all { digit -> digit in '0'..'9' } }
            ?.toInt()

    private fun validateRequestReferences(request: DeviceRequest) {
        request.docRequests.forEach { docRequest ->
            val items = docRequest.itemsRequest.value
            val requested = items.namespaces.flatMap { (namespace, values) ->
                values.entries.map { ElementReference(namespace, it.key) }
            }.toSet()
            val alternatives = items.requestInfo?.alternativeDataElements.orEmpty()
            require(alternatives.map { it.requestedElement }.distinct().size == alternatives.size) {
                "AlternativeDataElements cannot repeat a requested element"
            }
            require(alternatives.all { it.requestedElement in requested }) {
                "AlternativeDataElements must reference an element in nameSpaces"
            }
            require(alternatives.all { alternative ->
                alternative.alternativeElementSets.distinct().size == alternative.alternativeElementSets.size &&
                    alternative.alternativeElementSets.all { it.distinct().size == it.size }
            }) { "AlternativeDataElements cannot repeat an alternative set or element" }
        }
        request.deviceRequestInfo?.value?.useCases.orEmpty().forEach { useCase ->
            require(useCase.documentSets.flatten().all { it < request.docRequests.size.toUInt() }) {
                "UseCase references a DocRequest outside the request"
            }
        }
    }

    private companion object {
        const val MDL_NAMESPACE = "org.iso.18013.5.1"
        const val AGE_OVER_PREFIX = "age_over_"
    }
}
