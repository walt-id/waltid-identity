package id.walt.wallet2.mobile.proximity

import kotlin.io.encoding.Base64

/**
 * One candidate made available to an application-profile adapter.
 *
 * @constructor Identify an eligible credential by its nonblank wallet ID and mdoc type. Omit the label when
 * unknown.
 */
public data class ProximityApplicationCredential(
    /** Stable wallet-local credential identifier. */
    public val credentialId: String,
    /** Credential mdoc document type. */
    public val docType: String,
    /** Display-safe credential label when available. */
    public val label: String?,
) {
    init {
        require(credentialId.isNotBlank() && docType.isNotBlank())
    }
}

/**
 * Exact request and compatible candidates supplied to a versioned application profile.
 *
 * @constructor Pair the encoded request with distinct credential IDs and a nonempty set of indexed documents.
 * Each authentication statement must have a unique position within its scope.
 */
public data class ProximityApplicationProfileInput(
    /** Exact DeviceRequest bytes, encoded as unpadded Base64URL. */
    public val deviceRequestBase64Url: String,
    /** Compatible metadata-only credential candidates. */
    public val credentials: List<ProximityApplicationCredential>,
    /** Dependency-free parsed document request facts. */
    public val requestedDocuments: List<ProximityApplicationDocumentRequest>,
    /** Display-safe authentication and trust facts for the request. */
    public val readerAuthentication: List<ProximityReaderAuthentication>,
) {
    init {
        require(deviceRequestBase64Url.isNotBlank())
        require(credentials.distinctBy(ProximityApplicationCredential::credentialId).size == credentials.size)
        require(requestedDocuments.isNotEmpty())
        require(requestedDocuments.distinctBy { it.requestIndex }.size == requestedDocuments.size)
        val requestIndices = requestedDocuments.map { it.requestIndex }.toSet()
        require(readerAuthentication.all { authentication ->
            authentication.scope.documentRequestIndex == null || authentication.scope.documentRequestIndex in requestIndices
        }) { "Reader authentication refers to a document outside this request" }
        require(readerAuthentication.distinctBy { it.scope to it.authenticationIndex }.size ==
            readerAuthentication.size) { "Reader-authentication scopes must be unique" }
    }
}

/**
 * Dependency-free parsed request facts supplied to application-profile adapters.
 *
 * @constructor Preserve the zero-based request index and nonblank document type. Include at least one distinct
 * namespace and element pair.
 */
public data class ProximityApplicationDocumentRequest(
    /** Zero-based document request index. */
    public val requestIndex: Int,
    /** Requested mdoc document type. */
    public val docType: String,
    /** Requested issuer-signed elements and retention intent. */
    public val requestedElements: List<ProximityRequestedElement>,
) {
    init {
        require(requestIndex >= 0 && docType.isNotBlank() && requestedElements.isNotEmpty())
        require(requestedElements.distinctBy { it.namespace to it.elementIdentifier }.size == requestedElements.size)
    }
}

/**
 * One locally validated, display-safe application authorization value.
 *
 * @constructor Supply a nonblank identifier, label and display value that the holder can review.
 */
public data class ProximityApplicationAuthorizationDetail(
    /** Stable detail identifier within the application profile. */
    public val id: String,
    /** Display-safe detail label. */
    public val label: String,
    /** Display-safe detail value. */
    public val value: String,
) {
    init {
        require(id.isNotBlank() && label.isNotBlank() && value.isNotBlank())
    }
}

/**
 * Generic device-signed value proposed by a recognized application profile.
 *
 * @constructor Identify the credential, namespace and element with nonblank values. Encode the CBOR value as
 * unpadded Base64URL.
 */
public data class ProximityDeviceSignedElement(
    /** Credential to which the device-signed value is bound. */
    public val credentialId: String,
    /** Device namespace containing the value. */
    public val namespace: String,
    /** Element identifier within [namespace][ProximityDeviceSignedElement.namespace]. */
    public val elementIdentifier: String,
    /** Exact encoded CBOR value as unpadded Base64URL. */
    public val valueCborBase64Url: String,
) {
    init {
        require(credentialId.isNotBlank())
        require(namespace.isNotBlank() && elementIdentifier.isNotBlank())
        require(valueCborBase64Url.isNonEmptyBase64Url()) {
            "A device-signed value must be non-empty unpadded Base64URL"
        }
    }
}

/**
 * Validated output of one recognized, versioned wallet application profile.
 *
 * @constructor Bind the nonblank profile ID and title to distinct review details and eligible credentials with a
 * SHA-256 digest. Device-signed elements must target those credentials.
 */
public data class ProximityApplicationAuthorization(
    /** Identifier of the profile that produced the authorization. */
    public val profileId: String,
    /** Display-safe title for holder review. */
    public val displayTitle: String,
    /** Display-safe authorization details. */
    public val details: List<ProximityApplicationAuthorizationDetail>,
    /** Credentials for which this authorization remains valid. */
    public val compatibleCredentialIds: Set<String>,
    /** Profile-owned exact result digest, encoded as unpadded Base64URL SHA-256 bytes. */
    public val resultBindingDigestBase64Url: String,
    /** Profile-proposed device-signed values, bound to compatible credentials. */
    public val deviceSignedElements: List<ProximityDeviceSignedElement> = emptyList(),
) {
    init {
        require(profileId.isNotBlank() && displayTitle.isNotBlank())
        require(details.isNotEmpty() && details.distinctBy { it.id }.size == details.size)
        require(compatibleCredentialIds.isNotEmpty() && compatibleCredentialIds.none(String::isBlank))
        require(resultBindingDigestBase64Url.isSha256Base64Url()) {
            "Application-profile binding must be an unpadded Base64URL SHA-256 digest"
        }
        require(deviceSignedElements.all { it.credentialId in compatibleCredentialIds })
        require(
            deviceSignedElements.distinctBy { Triple(it.credentialId, it.namespace, it.elementIdentifier) }.size ==
                deviceSignedElements.size
        )
    }
}

/** Result of asking one application profile to recognize and validate the exact request. */
public sealed interface ProximityApplicationProfileResult {
    /** This profile does not recognize the request. */
    public data object NotRecognized : ProximityApplicationProfileResult

    /**
     * This profile recognized the request and produced a locally validated result.
     *
     * @constructor Return the validated authorization for holder review. Recognition alone does not authorize
     * disclosure.
     */
    public data class Recognized(
        /** Validated authorization produced by the profile. */
        public val authorization: ProximityApplicationAuthorization,
    ) : ProximityApplicationProfileResult

    /**
     * This profile recognized the request but rejected invalid or unsupported application data.
     * [reason] must be safe to expose to the wallet UI.
     *
     * @constructor Supply a nonblank reason when the profile recognizes a request but cannot safely authorize
     * it.
     */
    public data class Rejected(
        /** Display-safe rejection reason. */
        public val reason: String,
    ) : ProximityApplicationProfileResult {
        init { require(reason.isNotBlank()) }
    }
}

/** Versioned wallet-owned interpreter for application-specific request data. */
public interface ProximityApplicationProfile {
    /** Stable, versioned profile identifier. */
    public val id: String

    /**
     * Inspect the supplied request before holder approval. Return `NotRecognized` only when this
     * profile does not apply. Reject invalid or unsupported data that belongs to the profile.
     * For a match, return the validated display details and response binding for this exact input.
     * The wallet rejects competing matches.
     */
    public suspend fun evaluate(
        input: ProximityApplicationProfileInput,
    ): ProximityApplicationProfileResult
}

/**
 * Ordered registry requiring at most one profile to recognize a request.
 *
 * @constructor Captures the profile order and unique nonblank IDs. The app supplies the evaluators. At most one
 * profile may recognize each request.
 */
public class ProximityApplicationProfileRegistry(
    profiles: List<ProximityApplicationProfile>,
) {
    internal val profiles: List<ProximityApplicationProfile> = profiles.map { profile ->
        val capturedId = profile.id
        object : ProximityApplicationProfile {
            override val id: String = capturedId
            override suspend fun evaluate(input: ProximityApplicationProfileInput):
                ProximityApplicationProfileResult = profile.evaluate(input)
        }
    }

    init {
        require(this.profiles.none { it.id.isBlank() })
        require(this.profiles.distinctBy { it.id }.size == this.profiles.size) {
            "Application profile identifiers must be unique"
        }
    }

    /** Standard registry instances. */
    public companion object {
        /** Registry that recognizes no application-specific request semantics. */
        public val Empty: ProximityApplicationProfileRegistry =
            ProximityApplicationProfileRegistry(emptyList())
    }
}

internal fun String.isNonEmptyBase64Url(): Boolean =
    isNotBlank() && !contains('=') && runCatching {
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(this).isNotEmpty()
    }.getOrDefault(false)

private fun String.isSha256Base64Url(): Boolean =
    isNotBlank() && !contains('=') && runCatching {
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(this).size == 32
    }.getOrDefault(false)
