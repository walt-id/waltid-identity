package id.walt.wallet2.mobile.proximity

import kotlin.time.Instant

/**
 * One requested or alternative data element shown during consent.
 *
 * @constructor Use a nonblank namespace and element name. List distinct original requests this alternative can
 * satisfy, if any.
 */
public data class ProximityRequestedElement(
    /** Issuer-signed namespace containing the element. */
    public val namespace: String,
    /** Element identifier within [namespace][ProximityRequestedElement.namespace]. */
    public val elementIdentifier: String,
    /** Reader-declared retention intent. */
    public val intentToRetain: Boolean,
    /** Requested elements satisfied by this disclosed alternative. */
    public val satisfiesRequestedElements: List<ProximityElementReference> = emptyList(),
) {
    init {
        require(namespace.isNotBlank() && elementIdentifier.isNotBlank())
        require(satisfiesRequestedElements.distinct().size == satisfiesRequestedElements.size)
    }
}

/**
 * Original requested-document context when the final request cannot be satisfied overall.
 * This does not imply that every document was individually unmatched. Reader authentication
 * has not been evaluated on this path. No wallet credential values or identifiers are retained.
 *
 * @constructor Copies the nonempty list of documents from the unmatched request in its original order.
 * @param documents Requested documents in their original order, including repeated document types.
 */
public class ProximityUnsatisfiedRequest(documents: List<ProximityUnsatisfiedDocument>) {
    /** Requested documents. The returned collection can be changed without altering this summary. */
    public val documents: List<ProximityUnsatisfiedDocument> get() = ownedDocuments.toList()

    private val ownedDocuments = documents.toList()

    init { require(ownedDocuments.isNotEmpty()) }
}

/**
 * One document in the original reader request, without credential or raw cryptographic data.
 *
 * @constructor Preserve the zero-based request index and nonblank document type. Supply the original nonempty
 * element list without alternative mappings.
 * @param requestedElements Requested namespace/element pairs and reader-declared retention intent.
 */
public class ProximityUnsatisfiedDocument(
    /** Original zero-based document request index. */
    public val requestIndex: Int,
    /** Requested mdoc document type, unchanged from the request. */
    public val docType: String,
    requestedElements: List<ProximityRequestedElement>,
) {
    /** Original requested elements. The returned collection does not expose owned mutable state. */
    public val requestedElements: List<ProximityRequestedElement> get() = ownedElements.toList()

    private val ownedElements = requestedElements.map { it.copy(satisfiesRequestedElements = it.satisfiesRequestedElements.toList()) }

    init {
        require(requestIndex >= 0 && docType.isNotBlank())
        require(ownedElements.isNotEmpty())
        require(ownedElements.all { it.satisfiesRequestedElements.isEmpty() }) {
            "An unsatisfied request contains original requested elements, not disclosure alternatives"
        }
    }
}

/**
 * Dependency-free namespace and element identifier.
 *
 * @constructor Copy the nonblank namespace and element name together from the reviewed document.
 */
public data class ProximityElementReference(
    /** Namespace containing the element. */
    public val namespace: String,
    /** Element identifier within [namespace][ProximityElementReference.namespace]. */
    public val elementIdentifier: String,
) {
    init { require(namespace.isNotBlank() && elementIdentifier.isNotBlank()) }
}

/**
 * Eligible wallet credential projected without raw credential or key material.
 *
 * @constructor Associate a nonblank wallet ID and authentication method with a nonempty set of distinct eligible
 * elements.
 */
public data class ProximityCredentialOption(
    /** Stable wallet-local credential identifier. */
    public val credentialId: String,
    /** Display-safe credential label when available. */
    public val label: String?,
    /** Display-safe issuer identifier when available. */
    public val issuer: String?,
    /** End of the locally verified MSO validity interval. */
    public val validUntil: Instant,
    /** Holder authentication frozen for this option. */
    public val deviceAuthentication: ProximityDeviceAuthenticationMethod,
    /** Exact requested or alternative elements this credential would disclose. */
    public val requestedElements: List<ProximityRequestedElement>,
) {
    init {
        require(credentialId.isNotBlank())
        require(requestedElements.isNotEmpty())
        require(requestedElements.distinctBy { it.namespace to it.elementIdentifier }.size == requestedElements.size)
    }
}

/**
 * One satisfiable document request in an immutable review snapshot.
 *
 * @constructor Pair a zero-based request index and nonblank document type with one or more options bearing
 * distinct credential IDs.
 */
public data class ProximityDocumentReview(
    /** Zero-based document request index. */
    public val requestIndex: Int,
    /** Requested mdoc document type. */
    public val docType: String,
    /** Eligible credentials and their exact disclosure choices. */
    public val credentialOptions: List<ProximityCredentialOption>,
    /** Profile-defined data required if this document is shared, such as the requested mDL portrait. */
    public val requiredElements: Set<ProximityElementReference> = emptySet(),
) {
    init {
        require(requestIndex >= 0 && docType.isNotBlank())
        require(credentialOptions.isNotEmpty())
        require(credentialOptions.distinctBy { it.credentialId }.size == credentialOptions.size)
    }
}

/**
 * Reader-asserted purpose hint associated with the selected use case.
 *
 * @constructor Supply a nonblank hint type and its code. The default attributes the purpose to the reader.
 */
public data class ProximityPurposeHint(
    /** Purpose-hint type defined by the selected profile. */
    public val type: String,
    /** Purpose-hint code defined by the selected profile. */
    public val code: Int,
    /** Whether the value came from the reader request. */
    public val readerAsserted: Boolean = true,
) {
    init { require(type.isNotBlank()) }
}

/**
 * Selected edition-2 use case projected for review.
 *
 * @constructor Keep the zero-based use case index and one or more distinct, nonnegative document indices from
 * the request.
 */
public data class ProximityUseCase(
    /** Zero-based use-case index in the request. */
    public val index: Int,
    /** Whether the reader marked the use case mandatory. */
    public val mandatory: Boolean,
    /** Document requests governed by the use case. */
    public val documentRequestIndices: List<Int>,
    /** Reader-asserted purpose hints associated with the use case. */
    public val purposeHints: List<ProximityPurposeHint>,
) {
    init {
        require(index >= 0)
        require(documentRequestIndices.isNotEmpty() && documentRequestIndices.all { it >= 0 })
        require(documentRequestIndices.distinct().size == documentRequestIndices.size)
    }
}

/**
 * Immutable holder-consent snapshot bound to one exchange and exact request.
 *
 * @constructor Bind one or more uniquely indexed documents to a positive exchange number. Scope reader evidence,
 * use cases and application authorizations to those documents and their credentials.
 */
public data class ProximityReview(
    /** Opaque identity unique to this review across session instances. */
    public val reviewId: ProximityReviewId,
    /** One-based request number within the current connection. */
    public val exchange: Int,
    /** Satisfiable document requests and eligible credential choices. */
    public val documents: List<ProximityDocumentReview>,
    /** Reader authentication, certificate, revocation, RICAL, and trust facts. */
    public val readerAuthentication: List<ProximityReaderAuthentication>,
    /** Edition-2 use cases selected by the request. */
    public val useCases: List<ProximityUseCase>,
    /** Validated application-profile authorizations. */
    public val applicationAuthorizations: List<ProximityApplicationAuthorization>,
    /**
     * Display JSON from the reviewed signed items, keyed by wallet credential ID. Each object maps
     * namespace to element name to value. Byte strings appear as numeric arrays. When a credential
     * can answer multiple requests the object contains their union. For each document show only
     * its offered fields, retention and alternatives. Never substitute values from a later store read.
     *
     * Approval also carries the issuer authentication (including the signed security object and
     * device public key), a device proof and every [ProximityApplicationAuthorization.deviceSignedElements]
     * entry for the selected credential. Show the profile details before approval. Keep values out of logs.
     */
    public val issuerClaimsJson: Map<String, String> = emptyMap(),
) {
    /** Excludes claim values, credential identifiers and reader information from diagnostic text. */
    override fun toString(): String = "ProximityReview(exchange=$exchange, documents=${documents.size})"

    /**
     * A single recipient name suitable for the whole review. Requires trusted coverage, a consistent
     * name and one signing certificate across all supplied statements. Otherwise inspect the individual
     * scopes, [ProximityReaderAuthentication.readerIndex] and trust decisions.
     */
    public val trustedReaderName: String?
        get() {
            if (readerAuthenticationSummary != ProximityReaderAuthenticationSummary.Trusted) return null
            val signed = readerAuthentication.filter { it.validity == ProximityReaderAuthenticationValidity.Valid }
            if (signed.size > 1 && signed.map { it.readerIndex }.distinct().singleOrNull() == null) return null
            return signed.map { it.displayName }.distinct().singleOrNull()
        }

    /**
     * Coverage and trust summary computed in the shared SDK for all reviewed documents.
     * The model preserves invalid, malformed and revoked states for completeness. The session
     * processor rejects those states before consent; render their terminal error instead.
     */
    public val readerAuthenticationSummary: ProximityReaderAuthenticationSummary
        get() {
            if (readerAuthentication.any { it.validity == ProximityReaderAuthenticationValidity.Malformed }) {
                return ProximityReaderAuthenticationSummary.Malformed
            }
            if (readerAuthentication.any { it.validity == ProximityReaderAuthenticationValidity.Invalid }) {
                return ProximityReaderAuthenticationSummary.Invalid
            }
            if (readerAuthentication.any { it.trust == ProximityReaderTrustState.Revoked }) {
                return ProximityReaderAuthenticationSummary.Revoked
            }
            val valid = readerAuthentication.filter { it.validity == ProximityReaderAuthenticationValidity.Valid }
            if (valid.isEmpty()) return ProximityReaderAuthenticationSummary.Absent
            val coverage = documents.map { document ->
                valid.filter { authentication ->
                    authentication.scope == ProximityReaderAuthenticationScope.WholeRequest ||
                        authentication.scope.documentRequestIndex == document.requestIndex
                }.map { it.trust }.let { trust ->
                    when {
                        ProximityReaderTrustState.Trusted in trust -> ProximityReaderAuthenticationSummary.Trusted
                        ProximityReaderTrustState.ValidButUntrusted in trust -> ProximityReaderAuthenticationSummary.ValidButUntrusted
                        else -> ProximityReaderAuthenticationSummary.Partial
                    }
                }
            }
            return when {
                ProximityReaderAuthenticationSummary.Partial in coverage -> ProximityReaderAuthenticationSummary.Partial
                ProximityReaderAuthenticationSummary.ValidButUntrusted in coverage -> ProximityReaderAuthenticationSummary.ValidButUntrusted
                else -> ProximityReaderAuthenticationSummary.Trusted
            }
        }

    init {
        require(exchange > 0 && documents.isNotEmpty())
        require(documents.distinctBy { it.requestIndex }.size == documents.size)
        val requestIndices = documents.map { it.requestIndex }.toSet()
        require(readerAuthentication.all { authentication ->
            authentication.scope.documentRequestIndex == null || authentication.scope.documentRequestIndex in requestIndices
        }) { "Reader authentication refers to a document outside this review" }
        require(readerAuthentication.distinctBy {
            it.scope to it.authenticationIndex
        }.size == readerAuthentication.size) { "Reader-authentication statements must be unique" }
        require(useCases.distinctBy { it.index }.size == useCases.size)
        require(useCases.all { useCase -> useCase.documentRequestIndices.all { it in requestIndices } }) {
            "A selected use case refers to a document outside this review"
        }
        require(applicationAuthorizations.distinctBy { it.profileId }.size == applicationAuthorizations.size)
        val credentialIds = documents.flatMap { it.credentialOptions }.map { it.credentialId }.toSet()
        require(applicationAuthorizations.all { it.compatibleCredentialIds.all(credentialIds::contains) }) {
            "An application authorization refers to a credential outside this review"
        }
    }
}
