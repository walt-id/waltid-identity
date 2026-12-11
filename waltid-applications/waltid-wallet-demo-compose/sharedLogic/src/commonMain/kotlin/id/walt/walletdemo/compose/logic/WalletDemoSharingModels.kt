package id.walt.walletdemo.compose.logic

/**
 * Everything the user reviews before one presentation is shared, independent of the transport that
 * delivered the request.
 *
 * This is deliberately a demo/UI-layer model rather than a protocol abstraction. It carries no
 * preview or session handle, no raw authorization request, no Annex C DeviceRequest, no encryption
 * input and no platform objects: the flow owner keeps those and submits with them. Without that
 * boundary the review UI would grow into a second protocol implementation, and every transport added
 * later would have to pretend to be an OpenID4VP preview to be renderable.
 *
 * @property request What is worth reviewing about who is asking and how the answer is protected.
 * @property credentialOptions Wallet credentials that can satisfy the request.
 * @property credentialRequirements Credential-query combinations that must be satisfied to submit.
 */
data class WalletDemoSharingReview(
    val request: WalletDemoSharingRequest,
    val credentialOptions: List<WalletDemoPresentationCredentialOption>,
    val credentialRequirements: List<WalletDemoPresentationCredentialRequirement> = emptyList(),
)

/**
 * Request metadata broken into concepts instead of protocol fields.
 *
 * Each transport supplies only the concepts it actually has, and an absent concept stays null or
 * empty so the UI can omit it. Filling an absent concept with a placeholder would claim the request
 * said something it never said - a fabricated `client_id` for an unsigned Digital Credentials
 * request, or an OpenID4VP `state` for an Annex C DeviceRequest.
 *
 * @property requester Available requester details. Their source and authentication are shown separately.
 * @property readerTrust Reader-authentication state, or null when the protocol has no reader auth.
 * @property reply Remote approval or refusal destination, absent for platform handoffs.
 * @property responseProtection Protection applied to the response the wallet is about to produce.
 * @property transactionData Transactions this presentation will authorize, already display-grouped.
 * @property requestEvidence Request signature and source of verifier details, when the transport reports them.
 * @property technicalDetails Protocol-level values shown behind a disclosure for inspection.
 */
data class WalletDemoSharingRequest(
    val requester: WalletDemoSharingRequester?,
    val readerTrust: WalletDemoReaderTrust? = null,
    val reply: WalletDemoReply? = null,
    val responseProtection: WalletDemoSharingResponseProtection = WalletDemoSharingResponseProtection.None,
    val transactionData: List<ClaimGroup> = emptyList(),
    val technicalDetails: List<WalletDemoSharingDetail> = emptyList(),
    val requestEvidence: WalletDemoRequestEvidence? = null,
)

/** A server can omit the address even though approval or refusal will send a reply. */
data class WalletDemoReply(val address: String?, val verifierWebsite: String? = null) {
    val origin = address?.displayOrigin()
    val usesHttps = address?.startsWith("https://", ignoreCase = true) == true

    // A mismatch is worth pointing out. Agreement with a claimed website conveys no assurance.
    fun differsFrom(verifiedOrigin: String?): Boolean {
        val expected = (verifiedOrigin ?: verifierWebsite)?.displayOrigin() ?: return false
        return origin != null && origin.comparisonKey() != expected.comparisonKey()
    }
}

// Shorten only conventional web addresses. Preserve the supplied spelling and the exact address
// for inspection. Never reconstruct a destination from a display name, client ID or parsed URL.
private val webAddress = Regex("""(https?://([a-zA-Z0-9.-]+)(?::([0-9]{1,5}))?)(?:[/?#][!-~]*)?""", RegexOption.IGNORE_CASE)
private val dnsLabel = Regex("""[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?""")

private fun String.displayOrigin(): String? {
    if (any { it.code !in 33..126 || it == '\\' }) return null
    val (origin, host, port) = webAddress.matchEntire(this)?.destructured ?: return null
    if (host.length > 253 || host.substringAfterLast('.').firstOrNull()?.isLetter() != true ||
        host.split('.').any { !dnsLabel.matches(it) || it.startsWith("xn--", ignoreCase = true) }) return null
    if (port.isNotEmpty() && (port.startsWith('0') || port.toInt() !in 1..65535)) return null
    return origin
}

private fun String.comparisonKey(): String =
    lowercase().removeSuffix(if (startsWith("https://", ignoreCase = true)) ":443" else ":80")

data class WalletDemoRequestEvidence(
    val signatureVerified: Boolean,
    val detailsFromRegistration: Boolean,
)

/**
 * The identity shown to the user for the party requesting the presentation.
 *
 * [verifiedOrigin] is separate from [display] because they have different weight: display metadata is
 * supplied in a request or registration, while a verified origin was authenticated by the platform or by
 * request signing. A wallet that renders them identically invites the user to trust the wrong one.
 *
 * @property display Requester display metadata, when available.
 * @property fallbackName Name to show when [display] has none.
 * @property verifiedOrigin Origin authenticated outside the request itself, when there is one.
 * @property details Additional requester-published links, such as privacy policy or terms.
 */
data class WalletDemoSharingRequester(
    val display: WalletDemoMetadataDisplay? = null,
    val fallbackName: String? = null,
    val verifiedOrigin: String? = null,
    val details: List<WalletDemoSharingDetail> = emptyList(),
) {
    internal val hasContent: Boolean
        get() = !display?.name.isNullOrBlank() ||
            !fallbackName.isNullOrBlank() ||
            !verifiedOrigin.isNullOrBlank() ||
            details.any { !it.value.isNullOrBlank() }
}

/** One labelled value in a requester or technical-details list. */
data class WalletDemoSharingDetail(
    val label: String,
    val value: String?,
    val linkUri: String? = null,
)

/**
 * Reader-authentication state as the user needs to understand it.
 *
 * A protocol without reader authentication is a null reader trust rather than a state here, so no
 * section is rendered at all: showing a reassuring or alarming reader row for an OpenID4VP Digital
 * Credentials request would be a statement about something the request does not contain.
 */
sealed interface WalletDemoReaderTrust {
    /** The protocol supports reader authentication but the request carried none. */
    data object NotAuthenticated : WalletDemoReaderTrust

    /**
     * Reader authentication has not been checked yet because the raw request is withheld until the
     * user consents. It is verified before any credential data leaves the wallet.
     */
    data object PendingVerification : WalletDemoReaderTrust

    /**
     * The reader's signature verified, but no trust policy accepts the reader.
     *
     * @property reason Why the trust policy did not accept the reader.
     */
    data class Untrusted(val reason: String) : WalletDemoReaderTrust

    /**
     * Reader authentication verified and a trust policy accepted the reader.
     *
     * @property readerIdentity Certificate subject or comparable reader identity to show.
     */
    data class Trusted(val readerIdentity: String?) : WalletDemoReaderTrust
}

/** Protection applied to the response the wallet is about to produce. */
sealed interface WalletDemoSharingResponseProtection {
    /** A server preview can omit encryption information, especially for an invalid request. */
    data object Unreported : WalletDemoSharingResponseProtection

    /** The response is returned without message-level encryption. */
    data object None : WalletDemoSharingResponseProtection

    /**
     * The response is encrypted to a key the request supplied.
     *
     * The algorithm properties are nullable because transports differ in what they publish before
     * consent: OpenID4VP names the JWE algorithms in verifier metadata, while a Digital Credentials
     * request states only its response mode.
     *
     * @property mechanism Which encryption scheme the transport applies.
     * @property keyManagementAlgorithm JWE `alg`, when the request published it.
     * @property contentEncryptionAlgorithm JWE `enc`, when the request published it.
     * @property verifierKeyId Verifier key identifier, when the request published one.
     * @property verifierKeyThumbprint Thumbprint of the key the response is encrypted to.
     */
    data class Encrypted(
        val mechanism: WalletDemoSharingEncryptionMechanism,
        val keyManagementAlgorithm: String? = null,
        val contentEncryptionAlgorithm: String? = null,
        val verifierKeyId: String? = null,
        val verifierKeyThumbprint: String? = null,
    ) : WalletDemoSharingResponseProtection
}

/** Encryption schemes the demo's transports can apply to a response. */
enum class WalletDemoSharingEncryptionMechanism {
    /** OpenID4VP encrypted response returned over a verifier response URI. */
    Jwe,

    /** OpenID4VP Digital Credentials API `dc_api.jwt` response mode. */
    DcApiJwt,

    /** ISO 18013-7 Annex C HPKE session encryption. */
    AnnexCHpke,
}

/**
 * Credential and disclosure choices made in a sharing review.
 *
 * Kept apart from the review itself so a transport can hold selection state in whatever lifecycle it
 * owns - a wallet-task state machine, or an Activity the operating system started - while the
 * selection *rules* stay in one place.
 */
data class WalletDemoSharingSelection(
    val credentials: Set<WalletDemoPresentationCredentialSelection> = emptySet(),
    val disclosures: Set<WalletDemoPresentationDisclosureSelection> = emptySet(),
    /** Acknowledgment supplied only when the corresponding resolved payment has been displayed. */
    val paymentConsentRevision: String? = null,
    val credentialStatusRevisions: Map<String, String> = emptyMap(),
) : WalletDemoSharingSubmission

/**
 * Applies a credential toggle.
 *
 * Selecting a credential for a query that does not allow multiple matches replaces that query's
 * previous choice, and drops the disclosures selected for the credential that is no longer chosen -
 * otherwise a disclosure the user approved for one credential would silently travel with another.
 *
 * @param selection The credential the user toggled.
 * @param option The matching option, including its initial disclosure choice.
 */
fun WalletDemoSharingSelection.toggleCredential(
    selection: WalletDemoPresentationCredentialSelection,
    option: WalletDemoPresentationCredentialOption?,
): WalletDemoSharingSelection {
    val nextCredentials = when {
        selection in credentials -> credentials - selection
        option?.multiple == true -> credentials + selection
        else -> credentials.filterNot { it.queryId == selection.queryId }.toSet() + selection
    }
    val retainedDisclosures = if (option?.multiple == true) {
        disclosures.filterNot { it.queryId == selection.queryId && it.credentialId == selection.credentialId }
    } else {
        disclosures.filterNot { it.queryId == selection.queryId }
    }.toSet()

    val initial = if (option != null && selection in nextCredentials) {
        option.disclosuresFor(option.disclosureChoices.firstOrNull().orEmpty())
    } else emptySet()
    return WalletDemoSharingSelection(
        credentials = nextCredentials,
        disclosures = retainedDisclosures.forSelectedCredentials(nextCredentials) + initial,
    )
}

internal fun List<WalletDemoPresentationCredentialOption>.initialDisclosures(
    selected: Set<WalletDemoPresentationCredentialSelection>,
): Set<WalletDemoPresentationDisclosureSelection> = filter { it.selection in selected }
    .flatMapTo(linkedSetOf()) { it.disclosuresFor(it.disclosureChoices.firstOrNull().orEmpty()) }

/** Apply a complete change at once so no intermediate combination becomes a review. */
fun WalletDemoSharingSelection.toggleDisclosures(
    changes: Set<WalletDemoPresentationDisclosureSelection>,
    options: List<WalletDemoPresentationCredentialOption>,
): WalletDemoSharingSelection {
    val selected = options.filter { it.selection in credentials }
    if (changes.any { change -> selected.none { option ->
        option.queryId == change.queryId && option.credentialId == change.credentialId &&
            option.disclosures.any { it.path == change.path && it.selectable }
    } }) return this
    return copy(disclosures = ((disclosures - changes) + (changes - disclosures)).forSelectedCredentials(credentials))
}

// A nonempty Annex C response needs a holder choice even when the reader requires no document.
private val WalletDemoSharingReview.onlyOptionalDocuments: Boolean
    get() = request.readerTrust != null && credentialRequirements.isEmpty()

/** Preselect required matches. Leave an entirely optional Annex C request for the holder to choose. */
fun WalletDemoSharingReview.defaultCredentialSelection(): Set<WalletDemoPresentationCredentialSelection> =
    if (onlyOptionalDocuments) emptySet() else defaultCredentialSelection(credentialOptions, credentialRequirements)

/** Whether [selectedCredentialOptions] covers all required groups without repeating a single-return query. */
fun WalletDemoSharingReview.hasCompleteCredentialSelection(
    selectedCredentialOptions: Set<WalletDemoPresentationCredentialSelection>,
): Boolean = hasCompleteCredentialSelection(credentialOptions, credentialRequirements, selectedCredentialOptions)

/** A query is mandatory only when no available combination can satisfy a required set without it. */
fun WalletDemoSharingReview.requiresQuery(queryId: String): Boolean {
    val available = credentialOptions.mapTo(mutableSetOf()) { it.queryId }
    if (credentialRequirements.isEmpty()) return !onlyOptionalDocuments && available == setOf(queryId)
    return credentialRequirements.any { requirement ->
        requirement.required && requirement.options.none { queryId !in it && available.containsAll(it) }
    }
}

/** A sole mandatory match has no selection control. Other cards remain choices. */
fun WalletDemoSharingReview.allowsCredentialSelection(option: WalletDemoPresentationCredentialOption): Boolean =
    !requiresQuery(option.queryId) || credentialOptions.count { it.queryId == option.queryId } > 1

/**
 * Maps a normal OpenID4VP preview onto the shared review model.
 *
 * The dependency direction matters more than the mapping does: the protocol preview is translated
 * into the review model, never the other way round. A transport that instead impersonated an
 * OpenID4VP preview would have to invent the fields it has no answer for.
 */
fun WalletDemoPresentationPreview.toSharingReview(): WalletDemoSharingReview = WalletDemoSharingReview(
    request = toSharingRequest(),
    credentialOptions = credentialOptions,
    credentialRequirements = credentialRequirements,
)

/** Maps the request metadata of a normal OpenID4VP preview or protocol error onto review concepts. */
fun WalletDemoPresentationRequestInfo.toSharingRequest(): WalletDemoSharingRequest = WalletDemoSharingRequest(
    requester = verifierMetadata?.let { metadata ->
        WalletDemoSharingRequester(
            display = metadata.display,
            details = listOf(
                WalletDemoSharingDetail("Client URI", metadata.clientUri, metadata.clientUri),
                WalletDemoSharingDetail("Privacy policy", metadata.policyUri, metadata.policyUri),
                WalletDemoSharingDetail("Terms of service", metadata.termsOfServiceUri, metadata.termsOfServiceUri),
            ),
        )
    }?.takeIf { it.hasContent },
    // Plain OpenID4VP has no reader authentication concept, so no reader-trust section is offered.
    readerTrust = null,
    requestEvidence = requestEvidence,
    reply = WalletDemoReply(responseUri, verifierMetadata?.clientUri),
    responseProtection = when (val encryption = responseEncryption) {
        WalletDemoResponseEncryption.Unreported -> WalletDemoSharingResponseProtection.Unreported
        WalletDemoResponseEncryption.NotRequired -> WalletDemoSharingResponseProtection.None
        is WalletDemoResponseEncryption.Required -> WalletDemoSharingResponseProtection.Encrypted(
            mechanism = WalletDemoSharingEncryptionMechanism.Jwe,
            keyManagementAlgorithm = encryption.keyManagementAlgorithm,
            contentEncryptionAlgorithm = encryption.contentEncryptionAlgorithm,
            verifierKeyId = encryption.verifierKeyId,
            verifierKeyThumbprint = encryption.verifierKeyThumbprint,
        )
    },
    transactionData = transactionData,
    technicalDetails = listOf(
        WalletDemoSharingDetail("Client ID", clientId),
        WalletDemoSharingDetail("State", state),
        WalletDemoSharingDetail("Nonce", nonce),
    ),
)

internal fun defaultCredentialSelection(
    credentialOptions: List<WalletDemoPresentationCredentialOption>,
    credentialRequirements: List<WalletDemoPresentationCredentialRequirement>,
): Set<WalletDemoPresentationCredentialSelection> {
    val firstSelectionByQuery = credentialOptions
        .groupBy { it.queryId }
        .mapValues { (_, options) -> options.first().selection }
    if (firstSelectionByQuery.isEmpty()) return emptySet()
    if (credentialRequirements.isEmpty()) return setOf(firstSelectionByQuery.values.first())

    val selectedQueryIds = linkedSetOf<String>()
    credentialRequirements.filter { it.required }.forEach { requirement ->
        val queryIds = requirement.options.firstOrNull { option ->
            option.isNotEmpty() && option.all { queryId -> queryId in firstSelectionByQuery }
        }
            ?: requirement.options.firstOrNull()
                ?.filter { queryId -> queryId in firstSelectionByQuery }
        queryIds?.let { selectedQueryIds += it }
    }
    return selectedQueryIds
        .mapNotNull { queryId -> firstSelectionByQuery[queryId] }
        .toSet()
}

internal fun hasCompleteCredentialSelection(
    credentialOptions: List<WalletDemoPresentationCredentialOption>,
    credentialRequirements: List<WalletDemoPresentationCredentialRequirement>,
    selectedCredentialOptions: Set<WalletDemoPresentationCredentialSelection>,
): Boolean {
    val optionBySelection = credentialOptions.associateBy { it.selection }
    val selectedOptions = selectedCredentialOptions.mapNotNull { selection -> optionBySelection[selection] }
    if (selectedOptions.isEmpty()) return false
    val selectedCountsByQuery = selectedOptions.groupingBy { it.queryId }.eachCount()
    if (selectedOptions.any { option -> selectedCountsByQuery.getValue(option.queryId) > 1 && !option.multiple }) {
        return false
    }

    val selectedQueryIds = selectedOptions
        .map { it.queryId }
        .toSet()

    if (credentialRequirements.isEmpty()) return true
    return credentialRequirements.filter { it.required }.all { requirement ->
        requirement.options.any { option ->
            option.isNotEmpty() && option.all { queryId -> queryId in selectedQueryIds }
        }
    }
}
