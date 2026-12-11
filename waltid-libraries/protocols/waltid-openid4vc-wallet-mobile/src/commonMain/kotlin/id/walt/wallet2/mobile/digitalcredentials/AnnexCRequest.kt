package id.walt.wallet2.mobile.digitalcredentials

import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationCredentialRequirement
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection

/**
 * Parsed request shape Apple exposes before the user grants access to the raw Annex C request.
 *
 * @constructor Preserve document order from the platform preview. The wallet needs the raw request to verify
 * reader authentication.
 */
public data class AnnexCParsedRequest(
    /** Requested mdoc documents. */
    public val documents: List<AnnexCDocumentRequest>,
    /**
     * Certificate chains reported by the platform before consent, leaf first, as unpadded base64url DER.
     * Pass an empty list if the platform reports none. Null means no chain information was available.
     * These hints constrain the final verified signatures and never establish trust.
     */
    public val readerCertificateChains: List<List<String>>? = null,
)

/**
 * Requested mdoc document and namespace elements.
 *
 * @constructor Group each requested element by its namespace for this document type.
 */
public data class AnnexCDocumentRequest(
    /** Requested mdoc document type. */
    public val docType: String,
    /** Each namespace maps element names to the reader's stated intent to retain the value. */
    public val intentToRetain: Map<String, Map<String, Boolean>>,
    /** Whether this document must be selected. A response always needs at least one document. */
    public val mandatory: Boolean,
)

/**
 * Two-phase Annex C input. Android supplies raw fields immediately; Apple may defer them.
 *
 * @constructor Use the origin authenticated by the platform. Omit [rawRequest] only while awaiting platform
 * release of both wire values.
 */
public data class AnnexCRequest(
    /** Parsed request supplied before consent. */
    public val parsedRequest: AnnexCParsedRequest,
    /** Authenticated requesting origin. */
    public val verifiedOrigin: String,
    /**
     * Nonempty IDs limit review to those entries and check current registration eligibility.
     * A stale ID fails the request. Empty explicitly allows matching across stored credentials,
     * including cards excluded from registration. Stop if a required projection is missing or empty.
     */
    public val selectedRegistryEntryIds: List<String> = emptyList(),
    /** Both wire values, once the platform makes them available. */
    public val rawRequest: AnnexCRawRequest? = null,
)

/**
 * Raw Annex C inputs bound to the same request.
 *
 * @constructor Keep the encoded DeviceRequest and encryption information from one platform request together.
 */
public data class AnnexCRawRequest(
    /** Base64url-encoded DeviceRequest. */
    public val deviceRequestBase64Url: String,
    /** Base64url-encoded encryption information for this request. */
    public val encryptionInfoBase64Url: String,
)

/**
 * Consent preview for an ISO 18013-7 Annex C presentation.
 *
 * @constructor Pair the preview ID and origin with the reader evidence available at review time. Annex C
 * requires an authentication state other than `NotApplicable`.
 */
public data class AnnexCPreview(
    /**
     * Opaque token for [AnnexCSubmission] on the same wallet. Keep it with the reviewed origin and start a fresh
     * preview after reopening.
     */
    public val requestId: String,
    /** Authenticated requesting origin. */
    public val verifiedOrigin: String,
    /** Parsed mdoc request. */
    public val parsedRequest: AnnexCParsedRequest,
    /** Matching wallet credentials. */
    public val credentialOptions: List<PresentationCredentialOption>,
    /** Whether and how the reader authenticated the request. */
    public val readerAuthentication: DigitalCredentialReaderAuthentication,
) {
    /**
     * A choice is needed for each mandatory document. When all documents are optional the holder
     * may choose any nonempty subset. An optional document can have no matching wallet credential.
     */
    public val credentialRequirements: List<PresentationCredentialRequirement>
        get() = parsedRequest.documents.mapIndexedNotNull { index, document ->
            if (document.mandatory) PresentationCredentialRequirement(listOf(listOf(annexCQueryId(index, document.docType))))
            else null
        }

    init {
        require(readerAuthentication != DigitalCredentialReaderAuthentication.NotApplicable) {
            "Annex C requests participate in reader authentication"
        }
    }
}

/**
 * Raw post-consent Annex C data required to sign and encrypt a response.
 *
 * @constructor Return the same preview ID and origin with both raw wire values and the holder's choices.
 */
public data class AnnexCSubmission(
    /** Token from [AnnexCPreview.requestId] for this wallet and reviewed request. */
    public val requestId: String,
    /** Authenticated requesting origin. */
    public val verifiedOrigin: String,
    /** Base64URL-encoded DeviceRequest supplied by the platform for the reviewed request. */
    public val deviceRequestBase64Url: String,
    /** Base64URL-encoded encryption information supplied by the platform for the same request. */
    public val encryptionInfoBase64Url: String,
    /** One credential per included document. Include every mandatory document and at least one overall. */
    public val selectedCredentialOptions: List<PresentationCredentialSelection>,
)
