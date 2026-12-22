package id.walt.wallet2.mobile.digitalcredentials

import android.app.Activity
import android.content.Intent
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderGetCredentialRequest
import androidx.credentials.registry.provider.RegistryManager
import androidx.credentials.registry.provider.selectedCredentialSet
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * One direct Credential Manager selection. Keep this object across activity recreation.
 * Preview through it and return the matching response once. AndroidX needs the original provider
 * request for large responses. After process loss obtain a fresh platform request and consent.
 */
@OptIn(ExperimentalDigitalCredentialApi::class)
public class AndroidDigitalCredentialProviderInput internal constructor(
    internal val request: DigitalCredentialRequest,
    private val providerRequest: ProviderGetCredentialRequest,
) {
    /** Protocol selected by the platform matcher. Use the corresponding preview method below. */
    public val protocol: String get() = request.protocol

    private sealed interface State {
        data object New : State
        data class Pending(val wallet: Wallet, val id: String, val raw: AnnexCRawRequest?) : State
        data object Finished : State
    }

    private val state = AtomicReference<State>(State.New)

    private suspend fun retain(pending: State.Pending) {
        if (!state.compareAndSet(State.New, pending)) {
            discard(pending)
            error("This Credential Manager input already has a preview or reply")
        }
    }

    /** End the request locally on dismissal. Return the appropriate platform result separately. */
    public suspend fun discard() {
        (state.getAndSet(State.Finished) as? State.Pending)?.let { discard(it) }
    }

    private suspend fun discard(pending: State.Pending) {
        if (pending.raw == null) pending.wallet.discardDigitalCredentialPreview(pending.id)
        else pending.wallet.discardAnnexCPreview(pending.id)
    }

    /** Retains the OpenID4VP preview ID for [response]. Review and submit on this same wallet. */
    public suspend fun previewOpenId4Vp(wallet: Wallet): DigitalCredentialPreview {
        check(state.get() == State.New) { "This request already has a preview or reply" }
        return wallet.previewDigitalCredentialPresentation(request).also { retain(State.Pending(wallet, it.requestId, null)) }
    }

    /** Retains the Annex C preview ID and both wire values for [annexCSubmission]. Always review in the app. */
    public suspend fun previewAnnexC(wallet: Wallet): AnnexCPreview {
        check(state.get() == State.New) { "This request already has a preview or reply" }
        val parsed = wallet.annexCRequest(request)
        return wallet.previewAnnexCPresentation(parsed).also {
            retain(State.Pending(wallet, it.requestId, checkNotNull(parsed.rawRequest)))
        }
    }

    /** Combines the approved selections with this input's original Annex C request. */
    public fun annexCSubmission(selected: List<PresentationCredentialSelection>): AnnexCSubmission {
        val review = checkNotNull(state.get() as? State.Pending)
        val raw = checkNotNull(review.raw)
        return AnnexCSubmission(
            review.id, request.verifiedOrigin, raw.deviceRequestBase64Url, raw.encryptionInfoBase64Url, selected.toList(),
        )
    }

    /**
     * Encodes only the wallet response to this input's current preview. Hand it to Android immediately.
     * A failed encoding can follow signing or a large-response write. Never reuse a partial intent.
     * @throws IllegalArgumentException for a crossed response or an expired delivery deadline.
     */
    public fun response(response: DigitalCredentialResponse): Intent {
        val pending = state.get() as? State.Pending
        require(pending != null && response.protocol == protocol && response.requestId == pending.id) {
            "Response belongs to a different Credential Manager request"
        }
        check(state.compareAndSet(pending, State.Finished)) { "Credential Manager request already ended" }
        return encode(response)
    }

    /**
     * Builds a fulfilled OpenID4VP protocol error for this selection, such as `access_denied`.
     * Follow the protocol's privacy rules. This ends the input and dismisses its retained preview.
     */
    public suspend fun errorResponse(wallet: Wallet, error: String): Intent {
        val response = wallet.digitalCredentialErrorResponse(protocol, error)
        val previous = state.getAndSet(State.Finished)
        check(previous != State.Finished) { "Credential Manager request already ended" }
        if (previous is State.Pending) discard(previous)
        return encode(response)
    }

    private fun encode(response: DigitalCredentialResponse): Intent {
        val json = JsonObject(mapOf("protocol" to JsonPrimitive(protocol), "data" to Json.parseToJsonElement(response.dataJson).jsonObject))
        require(response.deliverBefore?.let { kotlin.time.Clock.System.now() < it } != false) {
            "Presentation expired before platform handoff"
        }
        return Intent().also {
            PendingIntentHandler.setGetCredentialResponse(it, GetCredentialResponse(DigitalCredential(json.toString())), providerRequest)
        }
    }
}

/** Android Credential Manager boundary for holder presentation. */
@OptIn(ExperimentalDigitalCredentialApi::class)
public object AndroidDigitalCredentialProvider {
    /**
     * Accepts a direct GET_CREDENTIAL launch with an unambiguous picker selection. Pass the original
     * activity. [trustedBrokers] maps each approved broker package to SHA-256 signing certificate
     * fingerprints in hex, optionally colon-separated. Android checks the installed signing lineage.
     * [privilegedAppsJson] separately authorizes browser packages and signers to assert web origins.
     * Refuse a failed check before preview or signing. Never accept broker policy from the intent.
     */
    public fun extract(
        activity: Activity,
        trustedBrokers: Map<String, Set<String>>,
        privilegedAppsJson: String,
    ): AndroidDigitalCredentialProviderInput =
        parse(activity.credentialIntent(RegistryManager.ACTION_GET_CREDENTIAL, trustedBrokers), privilegedAppsJson)

    internal fun parse(intent: Intent, privilegedAppsJson: String): AndroidDigitalCredentialProviderInput {
        val providerRequest = requireNotNull(PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)) {
            "Missing ProviderGetCredentialRequest"
        }
        val options = providerRequest.credentialOptions.filterIsInstance<GetDigitalCredentialOption>()
        require(options.size == 1) { "Exactly one digital credential option is required" }
        val verifiedOrigin = providerRequest.callingAppInfo.verifiedOrigin(privilegedAppsJson)
        val selectedSet = requireNotNull(providerRequest.selectedCredentialSet) {
            "Registry-based Digital Credentials request has no selected credential set"
        }
        val request = resolveSelectedProtocolRequest(
            requestJson = options.single().requestJson,
            verifiedOrigin = verifiedOrigin,
            selection = parseMatcherSelection(
                credentialSetId = selectedSet.credentialSetId,
                credentials = selectedSet.credentials.map { it.credentialId to it.metadata },
            ),
        )

        return AndroidDigitalCredentialProviderInput(request = request, providerRequest = providerRequest)
    }

    /** Maps explicit user refusal to the platform cancellation exception. */
    public fun setCancellation(resultIntent: Intent) {
        PendingIntentHandler.setGetCredentialException(resultIntent, GetCredentialCancellationException())
    }

    /** Maps malformed, unsupported, or failed requests without leaking sensitive inputs. */
    public fun setFailure(resultIntent: Intent) {
        PendingIntentHandler.setGetCredentialException(resultIntent, GetCredentialUnknownException("Digital credential presentation failed"))
    }

    /**
     * Resolves the request selected by Credential Manager.
     *
     * Ambiguous or inconsistent matcher attribution fails closed; the wallet never substitutes another
     * protocol alternative. Two inferences are permitted, neither of them a wallet preference: a
     * single-alternative envelope, where index 0 is not a choice; and a protocol the matcher named that
     * exactly one alternative offers, which identifies it uniquely. Multipaz's Annex C matcher
     * attributes by protocol rather than by index, so without the second an Annex C alternative could
     * never be selected from a multi-protocol envelope.
     */
    internal fun resolveSelectedProtocolRequest(
        requestJson: String,
        verifiedOrigin: String,
        selection: MatcherSelectedRequest,
    ): DigitalCredentialRequest {
        val requestObject = Json.parseToJsonElement(requestJson).jsonObject
        val requests = requestObject["requests"] as? JsonArray
        val protocolRequests = when {
            requests != null -> {
                require(requests.isNotEmpty()) { "At least one protocol request is required" }
                requests.map { it.jsonObject }
            }
            requestObject["protocol"] != null -> listOf(requestObject)
            else -> throw IllegalArgumentException("Digital credential request has no protocol request")
        }
        val offeredProtocols = protocolRequests.map { protocolRequest ->
            protocolRequest["protocol"]?.jsonPrimitive?.content
                ?: throw IllegalArgumentException("Digital credential request protocol is required")
        }

        val selectedIndex = selection.requestIndex
            ?: selection.protocol?.let { attributedProtocol ->
                val candidates = offeredProtocols.withIndex()
                    .filter { (_, offered) -> offered == attributedProtocol }
                    .map { (index, _) -> index }
                require(candidates.isNotEmpty()) {
                    "Credential Manager attributed the selection to '$attributedProtocol', which the " +
                        "verifier did not offer"
                }
                require(candidates.size == 1) {
                    "Credential Manager attributed the selection to '$attributedProtocol', which the " +
                        "verifier offered ${candidates.size} times, so the request is ambiguous"
                }
                candidates.single()
            }
            ?: if (protocolRequests.size == 1) {
                0
            } else {
                throw IllegalArgumentException(
                    "Credential Manager selection does not name which of ${protocolRequests.size} " +
                        "protocol requests it was made against",
                )
            }
        require(selectedIndex in protocolRequests.indices) {
            "Credential Manager selected protocol request $selectedIndex, but the verifier offered " +
                "${protocolRequests.size}"
        }
        val protocol = offeredProtocols[selectedIndex]
        selection.protocol?.let { attributedProtocol ->
            require(attributedProtocol == protocol) {
                "Credential Manager attributed the selection to '$attributedProtocol' but protocol " +
                    "request $selectedIndex is '$protocol'"
            }
        }
        require(protocol in supportedProtocols) {
            "The selected Digital Credentials protocol is not supported: $protocol"
        }
        val selected = protocolRequests[selectedIndex]["data"]
        val data = if (protocol == DigitalCredentialProtocols.OPENID4VP_MULTISIGNED) {
            // The matcher also accepts Android callers serializing either layer as a JSON string.
            val envelope = selected.multisignedObject()
            JsonObject(envelope + ("request" to envelope["request"].multisignedObject()))
        } else {
            requireNotNull(selected as? JsonObject) { "Digital credential request data must be an object" }
        }
        require(selection.registryEntryIds.isNotEmpty()) {
            "Credential Manager reported a selection with no registry entries"
        }
        return DigitalCredentialRequest(
            protocol = protocol,
            dataJson = Json.encodeToString(JsonObject.serializer(), data),
            verifiedOrigin = verifiedOrigin,
            selectedRegistryEntryIds = selection.registryEntryIds,
        )
    }

    private fun JsonElement?.multisignedObject(): JsonObject {
        val value = if (this is JsonPrimitive && isString) Json.parseToJsonElement(content) else this
        return requireNotNull(value as? JsonObject) { "Expected a multisigned request object" }
    }

    /**
     * Reduces one selected credential set to the single protocol request it belongs to.
     *
     * Every selected credential must agree on that request; a disagreement is an error rather than
     * something to resolve by majority or by taking the first. [credentialSetId] corroborates the
     * per-credential attribution when the OpenID4VP matcher supplies it, and is not the sole source.
     *
     * @param credentialSetId `credentialSetId` reported by Credential Manager.
     * @param credentials Selected `credentialId` to `metadata` pairs, in platform order. `metadata` is
     *   absent for a matcher that emits none, which is the Annex C case.
     */
    internal fun parseMatcherSelection(
        credentialSetId: String,
        credentials: List<Pair<String, String?>>,
    ): MatcherSelectedRequest {
        require(credentials.isNotEmpty()) { "Credential Manager reported an empty selected credential set" }
        val parsed = credentials.map { (credentialId, metadata) ->
            parseMatcherCredentialId(credentialId = credentialId, metadata = metadata)
        }
        val attributedIndexes = parsed.mapNotNull { it.requestIndex }.distinct()
        require(attributedIndexes.size <= 1) {
            "Credential Manager selected credentials from more than one protocol request: $attributedIndexes"
        }
        val attributedProtocols = parsed.mapNotNull { it.protocol }.distinct()
        require(attributedProtocols.size <= 1) {
            "Credential Manager selected credentials for more than one protocol: $attributedProtocols"
        }
        val setIdIndex = openId4VpCredentialSetId.matchEntire(credentialSetId)
            ?.groupValues?.get(1)?.toIntOrNull()
        val requestIndex = attributedIndexes.singleOrNull()
        if (setIdIndex != null && requestIndex != null) {
            require(setIdIndex == requestIndex) {
                "Credential Manager credential set '$credentialSetId' disagrees with its credentials, " +
                    "which name protocol request $requestIndex"
            }
        }
        return MatcherSelectedRequest(
            requestIndex = requestIndex ?: setIdIndex,
            protocol = attributedProtocols.singleOrNull(),
            registryEntryIds = parsed.map { it.registryEntryId },
        )
    }

    /**
     * Reads one selected credential the way the matcher that produced it writes them.
     *
     * The two matchers this wallet registers attribute differently:
     * - The AndroidX OpenID4VP matcher puts the registry entry id in `credentialId` and a JSON object
     *   in `metadata` whose `dc_request_index` names the `requests` entry it matched.
     * - Multipaz's `identitycredentialmatcher.wasm`, which serves the Annex C registry, has no
     *   metadata channel and instead emits `"<combination-index> <protocol> <document-id>"`. The
     *   leading integer is a combination counter, **not** a `requests` index, so only the protocol and
     *   document id are read from it. Such a selection therefore carries no request index, and
     *   [resolveSelectedProtocolRequest] attributes it by protocol instead.
     *
     * A `credentialId` in neither shape is passed through with no attribution, which
     * [resolveSelectedProtocolRequest] accepts only for a single-alternative envelope.
     */
    internal fun parseMatcherCredentialId(credentialId: String, metadata: String?): MatcherCredentialSelection {
        val requestIndex = metadata?.takeIf { it.isNotBlank() }?.let { rawMetadata ->
            val parsedMetadata = runCatching {
                Json.parseToJsonElement(rawMetadata).jsonObject
            }.getOrElse {
                throw IllegalArgumentException("Credential Manager selection metadata is not a JSON object")
            }
            parsedMetadata["dc_request_index"]?.jsonPrimitive?.content?.let { index ->
                index.toIntOrNull()
                    ?: throw IllegalArgumentException("Credential Manager selection names a non-numeric protocol request")
            }
        }
        val annexCParts = credentialId.split(' ', limit = 3)
        return if (annexCParts.size == 3 && annexCParts[0].toIntOrNull() != null &&
            annexCParts[1] == DigitalCredentialProtocols.ISO_MDOC_ANNEX_C
        ) {
            MatcherCredentialSelection(
                registryEntryId = annexCParts[2],
                requestIndex = requestIndex,
                protocol = annexCParts[1],
            )
        } else {
            MatcherCredentialSelection(registryEntryId = credentialId, requestIndex = requestIndex)
        }
    }

    /**
     * Protocols this wallet can answer.
     *
     * A capability filter, not a preference order: it only rejects a selection the wallet cannot
     * fulfill, and never redirects one protocol to another.
     */
    private val supportedProtocols = setOf(
        DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
        DigitalCredentialProtocols.OPENID4VP_SIGNED,
        DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
        DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
    )

    /**
     * `credentialSetId` values the OpenID4VP matcher emits: `req:<n>;null` for a plain DCQL match and
     * `req:<n>;set:<id>;option:<id>` when the match came from a `credential_sets` option. `<n>` is the
     * index into the request envelope's `requests` array.
     */
    private val openId4VpCredentialSetId = Regex("""^req:(\d+);(?:null|set:[^;]*;option:.*)$""")
}

/**
 * One selection Credential Manager attributed to a protocol request, as the matcher emitted it.
 *
 * @property registryEntryId Registry entry identifier the wallet registered.
 * @property requestIndex `requests` index the matcher attributed the selection to, or null when the
 *   matcher supplied no index.
 * @property protocol Protocol the matcher attributed the selection to, or null when it supplied none.
 */
internal data class MatcherCredentialSelection(
    val registryEntryId: String,
    val requestIndex: Int? = null,
    val protocol: String? = null,
)

/**
 * Which protocol request a whole [androidx.credentials.registry.provider.SelectedCredentialSet]
 * belongs to, and the entries selected within it.
 *
 * @property requestIndex Resolved `requests` index, or null when the matcher attributed none.
 * @property protocol Resolved protocol, or null when the matcher attributed none.
 * @property registryEntryIds Registry entry identifiers selected for that request, in matcher order.
 */
internal data class MatcherSelectedRequest(
    val requestIndex: Int?,
    val protocol: String?,
    val registryEntryIds: List<String>,
)
