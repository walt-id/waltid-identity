@file:OptIn(ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet

import id.waltid.openid4vp.wallet.presentation.requireCurrentRegistration

import id.waltid.openid4vp.wallet.presentation.RegistrationDeadline

import id.waltid.openid4vp.wallet.presentation.requireCurrentPresentationReview
import id.waltid.openid4vp.wallet.presentation.withRegistrationValidity
import id.walt.crypto2.keys.Signer
import id.walt.verifier.openid.transactiondata.parseTs12PaymentEntries
import kotlin.time.TimeSource
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.crypto.keys.Key
import id.walt.crypto.utils.UuidUtils
import id.walt.crypto.utils.jsonHasDuplicateMembers
import id.walt.crypto.utils.ShaUtils.calculateSha256Base64Url
import id.walt.crypto2.jose.*
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.serialization.BinaryData
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.DcqlQuery
import id.walt.holderpolicies.HolderPolicy
import id.walt.holderpolicies.HolderPolicyDisclosedCredential
import id.walt.holderpolicies.HolderPolicyEngine
import id.walt.holderpolicies.HolderPolicyPresentationContext
import id.walt.holderpolicies.HolderPolicyTransactionData
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.sdjwt.SDJwt
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.transactiondata.DecodedTransactionData
import id.walt.verifier.openid.transactiondata.singleAuthorizer
import id.walt.verifier.openid.transactiondata.calculateTransactionDataHashes
import id.walt.verifier.openid.transactiondata.decodeList
import id.walt.verifier.openid.transactiondata.resolveHashAlgorithm
import id.walt.verifier.openid.transactiondata.validateRequestTransactionData
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.isLegacyPresentationDefinitionRequest
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.legacyFallbackResult
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.resolveAndValidateAuthorizationRequest
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.validateAuthorizationRequest
import id.waltid.openid4vp.wallet.presentation.*
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.util.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.filter
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Instant
import id.walt.verifier.openid.transactiondata.Ts12Payment
import id.walt.verifier.openid.transactiondata.Ts12PaymentSchedule
import id.waltid.openid4vp.wallet.request.requireRequestTime
import id.walt.crypto2.keys.Key as Crypto2Key


/** Signing capability selected for one credential. */
data class CredentialPresentationKey(
    val key: Crypto2Key,
    val did: String?,
    val scaAuthorizer: ScaPresentationAuthorizer? = null,
)

/** Integration between OpenID4VP presentation and the wallet that owns the holder keys. */
@RequiresOptIn
@Retention(AnnotationRetention.BINARY)
annotation class WalletPresentationIntegrationApi

/** The subject for the response and the signing keys for its selected credentials. */
@WalletPresentationIntegrationApi
class PresentationKeys(val did: String?, val credentials: CredentialPresentationKeyResolver?)

/** Resolves the signing capability belonging to one selected credential, across all formats. */
fun interface CredentialPresentationKeyResolver {
    suspend fun resolve(credentialId: String, credential: DigitalCredential): CredentialPresentationKey?
}

// Read the clock again after prompts, encryption and all suspending review checks.
internal suspend fun AuthorizationRequest.releaseCheck(
    clock: Clock,
    transactions: List<DecodedTransactionData> = decodeList(transactionData.orEmpty()),
): () -> Instant? {
    val started = clock.now()
    requireRequestTime(expiresAt, notBefore, started)
    val payments = parseTs12PaymentEntries(transactions, started)
    val scheduled = payments.mapNotNull { (it.schedule as? Ts12PaymentSchedule.Scheduled)?.executionDate }
    val registrationExpiry = currentCoroutineContext()[RegistrationDeadline]?.expiresAt
    val deadline = (scheduled + listOfNotNull(expiresAt?.let { Instant.fromEpochSeconds(it) }, registrationExpiry)).minOrNull()
    return {
        val now = clock.now()
        requireRequestTime(expiresAt, notBefore, now)
        requireCurrentRegistration(registrationExpiry, now)
        payments.forEach { it.requireCurrent(now) }
        deadline
    }
}

/**
 * OpenID4VP request processing and response construction. Mobile apps normally
 * [present through the wallet](https://docs.walt.id/community-stack/mobile-wallet/present-credentials)
 * and can inspect [OID4VPErrorCode] on a rejected request.
 */
object WalletPresentFunctionality2 {

    private val log = KotlinLogging.logger { }

    private val webPostToken = WebDataFetcher(WebDataFetcherId.OPENID4VP_WALLET_POST_TOKEN)

    /**
     * Requires an allow decision for the selected credentials and presentation context.
     * Credential checks see the original credentials, including withheld claims. Disclosed-claim
     * checks see only the claims carried by the presentation. Transaction checks inspect the contents
     * of protocol-validated request items. OpenID4VP also binds those items to the holder proof.
     */
    suspend fun requireHolderPoliciesAllow(
        policies: Flow<HolderPolicy>,
        selectedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        transactionData: List<DecodedTransactionData>,
    ) = evaluateHolderPolicies(policies, selectedCredentials, transactionData).requireAllow()

    private suspend fun evaluateHolderPolicies(
        policies: Flow<HolderPolicy>,
        selectedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        transactionData: List<DecodedTransactionData>,
    ): HolderPolicy.HolderPolicyAction? {
        val presentationPolicies = policies.filter {
            it.direction == null || it.direction == HolderPolicy.HolderPolicyDirection.PRESENT
        }
        val credentials = selectedCredentials.values.flatten().map { it.originalDigitalCredential() }
        val context = HolderPolicyPresentationContext(
            disclosures = {
                selectedCredentials.flatMap { (queryId, matches) ->
                    matches.map { match ->
                        val credential = match.originalDigitalCredential()
                        val claims = WalletPresentationFormatRegistry.resolve(credential.format)?.let {
                            PresentationClaimsProjection.prepare(credential, match).claims
                        }
                        HolderPolicyDisclosedCredential(queryId, claims)
                    }
                }
            },
            transactionData = transactionData.map { item ->
                HolderPolicyTransactionData(
                    type = item.transactionData.type,
                    credentialIds = item.transactionData.credentialIds.filterTo(mutableSetOf()) {
                        selectedCredentials[it].orEmpty().isNotEmpty()
                    },
                    data = item.details,
                )
            },
        )
        return HolderPolicyEngine.evaluate(presentationPolicies, credentials.asFlow(), context)
    }

    private fun DcqlMatcher.DcqlMatchResult.originalDigitalCredential(): DigitalCredential =
        (credential as RawDcqlCredential).originalCredential as DigitalCredential

    private fun HolderPolicy.HolderPolicyAction?.requireAllow(): Unit = when (this) {
        HolderPolicy.HolderPolicyAction.ALLOW -> Unit
        HolderPolicy.HolderPolicyAction.BLOCK ->
            throw IllegalArgumentException("Presentation execution was blocked by Holder Policy.")
        null -> throw IllegalArgumentException("Presentation execution was not allowed by any Holder Policy.")
    }

    private fun mdocPresentationKeyResolver(
        resolver: (suspend (String, DigitalCredential) -> Crypto2Key)?,
    ): CredentialPresentationKeyResolver? = resolver?.let { legacy ->
        CredentialPresentationKeyResolver { id, credential ->
            if (WalletPresentationFormatRegistry.resolve(credential.format) == WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC)
                CredentialPresentationKey(legacy(id, credential), did = null) else null
        }
    }

    /**
     * @param matchedData: Credentials that were choosen by the DCQL query
     */
    internal suspend fun generateVpTokenForRequest(
        authorizationRequest: AuthorizationRequest,
        matchedData: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        /** For mdocs: this is the device key */
        holderKey: Key?,
        holderDid: String?,
        typeRegistry: TransactionDataTypeRegistry,
        verifierJwkThumbprint: String?,
        holderCrypto2Key: Crypto2Key?,
        /** The platform-asserted DC API origin; null for redirect/direct-post flows. */
        dcApiOrigin: String? = null,
        scaAuthorizer: ScaPresentationAuthorizer? = null,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver? = null,
        clock: Clock = Clock.System,
    ): String {
        authorizationRequest.requireNoDirectPostRedirect()
        requireCurrentPresentationReview()
        val transactions = decodeList(authorizationRequest.transactionData.orEmpty())
        val paymentQueries = buildSet {
            for (item in transactions) {
                val authorizer = item.singleAuthorizer(matchedData)
                if (item.transactionData.type == Ts12Payment.TYPE) add(authorizer.originalQuery.id)
            }
        }
        val requireCurrentPayment = authorizationRequest.releaseCheck(clock, transactions)
        val vpTokenMapContents = mutableMapOf<String, JsonArray>()
        // OID4VP 1.0 Appendix A: DC API holder binding is to the platform-asserted origin.
        val holderBindingAudience = dcApiOrigin?.let { "origin:$it" }

        // A denied or unsupported payment must not trigger signing for a companion credential.
        val signingOrder = if (paymentQueries.isEmpty()) matchedData.entries
            else matchedData.entries.sortedBy { it.key !in paymentQueries }
        for ((queryId, matchedCredsWithClaimsList) in signingOrder) {
            val presentationsForThisQueryId = buildJsonArray {
                for (matchResult in matchedCredsWithClaimsList) {
                    val digitalCredential = matchResult.originalDigitalCredential()

                    val resolvedFormat = WalletPresentationFormatRegistry.resolve(digitalCredential.format)
                    val selected = credentialHolderKeyResolver?.resolve(matchResult.credential.id, digitalCredential)
                    val selectedCrypto2Key = selected?.key ?: holderCrypto2Key
                    val selectedLegacyKey = holderKey.takeIf { selected == null }
                    val selectedDid = if (selected == null) holderDid else selected.did
                    if (resolvedFormat == WalletPresentationFormatRegistry.SupportedFormat.JWT_VC_JSON ||
                        resolvedFormat == WalletPresentationFormatRegistry.SupportedFormat.DC_SD_JWT
                    ) requireCredentialHolderKey(queryId, digitalCredential, selectedCrypto2Key, selectedLegacyKey)
                    val presentationStringOrObject: JsonElement = when {
                        resolvedFormat == WalletPresentationFormatRegistry.SupportedFormat.JWT_VC_JSON ->
                            selectedCrypto2Key?.let {
                                W3CPresenter.presentW3C(
                                    digitalCredential,
                                    matchResult,
                                    authorizationRequest,
                                    it,
                                    selectedDid ?: throw IllegalArgumentException("Missing DID for presentation"),
                                    holderBindingAudience,
                                )
                            } ?: W3CPresenter.presentW3C(
                                digitalCredential,
                                matchResult,
                                authorizationRequest,
                                requireNotNull(selectedLegacyKey),
                                selectedDid ?: throw IllegalArgumentException("Missing DID for presentation"),
                                holderBindingAudience,
                            )

                        resolvedFormat == WalletPresentationFormatRegistry.SupportedFormat.DC_SD_JWT ->
                            SdJwtVcPresenter.presentSdJwtVcAuthorized(
                                digitalCredential, matchResult, authorizationRequest, selectedLegacyKey, selectedDid,
                                selectedCrypto2Key, holderBindingAudience,
                                if (selected == null) scaAuthorizer else selected.scaAuthorizer,
                            )

                        resolvedFormat == WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC -> {
                            val mdocHolderKey = requireNotNull(selected?.key) {
                                "A credential-bound holder-key resolver is required for mdoc presentation"
                            }
                            MdocPresenter.presentMdoc(
                                digitalCredential,
                                matchResult,
                                authorizationRequest,
                                mdocHolderKey,
                                typeRegistry,
                                verifierJwkThumbprint,
                                dcApiOrigin,
                            )
                        }

                        // Kept separate because ldp_vc presentation is not implemented yet.
                        digitalCredential.format == CredentialFormat.LDP_VC.id.first() -> LDPPresenter.presentLdpTodo()

                        else ->
                            // Fallback for other formats or if it's a simple signed string
                            JsonPrimitive(
                                digitalCredential.signed
                                    ?: error("Credential for query $queryId is not signed and no specific presentation logic found for format ${digitalCredential.format}")
                            )
                    }
                    add(presentationStringOrObject)
                }
            }
            if (presentationsForThisQueryId.isNotEmpty()) {
                vpTokenMapContents[queryId] = presentationsForThisQueryId
            }
        }

        if (vpTokenMapContents.isEmpty() && authorizationRequest.dcqlQuery?.credentials?.isNotEmpty() == true) {
            // No credentials matched any part of a non-empty DCQL query.
            // Depending on policy, this might be an error or an empty vp_token.
            // OpenID4VP spec implies vp_token is only returned if something matches.
            // "A VP Token is only returned if the corresponding Authorization Request contained a dcql_query parameter..."
            // "...There MUST NOT be any entry in the JSON-encoded object for optional Credential Queries when there are no matching Credentials..."
            // So, if all queries were effectively optional and none matched, an empty vp_token is possible.
            // If required queries didn't match, DcqlMatcher should have failed earlier.
            log.warn { "No presentations generated for any query ID. Returning empty vp_token object." }
        }

        requireCurrentPayment()
        val ordered = if (paymentQueries.isEmpty()) vpTokenMapContents
            else matchedData.keys.filter { it in vpTokenMapContents }.associateWith(vpTokenMapContents::getValue)
        return Json.encodeToString(JsonObject(ordered))
    }

    /**
     * Refuses to present a credential with a key other than its holder key (`cnf.jwk`): the verifier would reject the
     * proof. One request can need a different key per credential (OpenID4VP 1.0 gives each Credential Query its own
     * holder binding); they come from the credential holder-key resolver.
     *
     * Fails closed: signing and exporting the public key are separate capabilities, so a key whose public key cannot be
     * read could still sign - with possibly the wrong key. A failing export is propagated, not treated as a pass.
     */
    private suspend fun requireCredentialHolderKey(
        queryId: String,
        credential: DigitalCredential,
        crypto2Key: Crypto2Key?,
        legacyKey: Key?,
    ) {
        val confirmationKey = (credential.credentialData["cnf"] as? JsonObject)?.get("jwk") as? JsonObject ?: return
        val actual = requireNotNull(publicJwkThumbprint(crypto2Key, legacyKey)) {
            "The key selected to present the credential for query '$queryId' cannot be checked against its holder key " +
                "(cnf.jwk): its public key cannot be exported"
        }
        require(jwkThumbprint(confirmationKey) == actual) {
            "The credential for query '$queryId' is bound to another holder key (cnf.jwk) than the key selected to present it"
        }
    }

    private suspend fun jwkThumbprint(jwk: JsonObject): String =
        Jwk.sha256Thumbprint(EncodedKey.Jwk(BinaryData(jwk.toString().encodeToByteArray()), privateMaterial = false))

    private suspend fun publicJwkThumbprint(crypto2Key: Crypto2Key?, legacyKey: Key?): String? = when {
        crypto2Key != null -> crypto2Key.capabilities.publicKeyExporter?.exportPublicKey()?.toPublicJwk(crypto2Key.spec)
            ?.let { Jwk.sha256Thumbprint(it) }
        legacyKey != null -> jwkThumbprint(Json.parseToJsonElement(legacyKey.getPublicKey().exportJWK()).jsonObject)
        else -> null
    }

    @OptIn(ExperimentalVersionOverloading::class)
    @Serializable
    data class WalletPresentResult(
        @SerialName("get_url")
        val getUrl: String? = null,

        @SerialName("form_post_html")
        val formPostHtml: String? = null,


        @SerialName("transmission_success")
        val transmissionSuccess: Boolean? = null,
        @SerialName("verifier_response")
        val verifierResponse: JsonElement? = null,

        @SerialName("redirect_to")
        val redirectTo: String? = null,

        /** Deliver a prepared URL or form before this instant. Null when the request sets no deadline. */
        @IntroducedAt("2") @SerialName("deliver_before")
        val deliverBefore: Instant? = null,

        /**
         * HTTP status when visible. A browser can hide it on a redirect.
         * Only a conforming direct post acknowledgement sets [transmissionSuccess][WalletPresentResult.transmissionSuccess] to true.
         */
        @IntroducedAt("2") @SerialName("http_status")
        val httpStatus: Int? = null,
    ) {
        override fun toString(): String = "WalletPresentResult(transmissionSuccess=$transmissionSuccess, httpStatus=$httpStatus)"
    }

    /**
     * Authorization errors from [OpenID4VP 1.0 §8.5](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-8.5)
     * and OAuth. Use [code] on the wire. For an extension code, the shared wallet's
     * [walletRejectHandling] also accepts a string.
     */
    enum class OID4VPErrorCode(
        /** Case-sensitive value of the authorization response's error parameter. */
        val code: String,
    ) {
        /** The wallet cannot share the requested credentials, for example after declined consent or failed authentication. */
        ACCESS_DENIED("access_denied"),
        /** The request is malformed or its parameters cannot be used together. */
        INVALID_REQUEST("invalid_request"),
        /** The verifier identity or its supplied client metadata is unacceptable. */
        INVALID_CLIENT("invalid_client"),
        /** The requested scope is unknown, malformed or exceeds what the wallet can grant. */
        INVALID_SCOPE("invalid_scope"),
        /** The verifier may not use the requested authorization method. */
        UNAUTHORIZED_CLIENT("unauthorized_client"),
        /** The wallet cannot return the requested kind of authorization response. */
        UNSUPPORTED_RESPONSE_TYPE("unsupported_response_type"),
        /** An unexpected failure prevented completion. */
        SERVER_ERROR("server_error"),
        /** A temporary condition such as overload prevents completion. */
        TEMPORARILY_UNAVAILABLE("temporarily_unavailable"),
        /** The wallet supports none of the requested presentation formats. */
        VP_FORMATS_NOT_SUPPORTED("vp_formats_not_supported"),
        /** The method for retrieving the request is neither lowercase get nor lowercase post. */
        INVALID_REQUEST_URI_METHOD("invalid_request_uri_method"),
        /** A transaction has an unsupported type, invalid fields or an unusable credential reference. */
        INVALID_TRANSACTION_DATA("invalid_transaction_data"),
        /** A component handling the request could not invoke the wallet. */
        WALLET_UNAVAILABLE("wallet_unavailable"),
    }

    /**
     * Rejects a resolved request using its verified destination and effective client metadata.
     * With a forbidden direct post redirect, OpenID4VP §8.2 only permits invalid_request.
     */
    suspend fun walletRejectHandling(
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
        error: String,
        errorDescription: String? = null,
    ): Result<WalletPresentResult> = runCatching {
        withRegistrationValidity(
            resolvedAuthorizationRequest.client.registrationExpiresAt,
            recheckStatus = resolvedAuthorizationRequest.client.recheckRegistrationStatus,
            checkAfter = { it.transmissionSuccess == null },
        ) {
            sendResolvedRejection(resolvedAuthorizationRequest, error, errorDescription).getOrThrow()
        }
    }

    private suspend fun sendResolvedRejection(
        resolved: ResolvedAuthorizationRequest,
        error: String,
        errorDescription: String? = null,
    ): Result<WalletPresentResult> = runCatching {
        PresentationRequestValidator.requireErrorResponseCanBeSent(resolved)
        val request = resolved.requestWithEffectiveMetadata
        if (request.hasForbiddenDirectPostRedirect()) {
            // Only the error sender gets this copy. Keep the original ineligible for presentation.
            walletRejectHandling(request.copy(redirectUri = null), OID4VPErrorCode.INVALID_REQUEST)
        } else {
            walletRejectHandling(request, error, errorDescription)
        }.getOrThrow()
    }

    /**
     * Produce an OpenID4VP 1.0 §8.5 wallet rejection response for the given
     * [authorizationRequest]. The response is shaped according to the request's `response_mode`
     * and carries `error`, optional `error_description`, and the request's `state` (when
     * present). For `direct_post` and `direct_post.jwt`, the rejection is transmitted to the
     * verifier's `response_uri`. For `direct_post.jwt` the wallet encrypts the complete error and
     * fails locally if it cannot encrypt. Use the overload taking [ResolvedAuthorizationRequest]
     * to retain the verified destination and registered metadata.
     */
    suspend fun walletRejectHandling(
        authorizationRequest: AuthorizationRequest,
        error: OID4VPErrorCode = OID4VPErrorCode.ACCESS_DENIED,
        errorDescription: String? = null,
    ): Result<WalletPresentResult> = walletRejectHandling(authorizationRequest, error.code, errorDescription)

    /**
     * String overload of [walletRejectHandling] for forward-compatibility with error codes
     * not yet in [OID4VPErrorCode]. Prefer the typed variant.
     */
    suspend fun walletRejectHandling(
        authorizationRequest: AuthorizationRequest,
        error: String,
        errorDescription: String? = null,
    ): Result<WalletPresentResult> = runCatching {
        val mode = authorizationRequest.requireWalletResponseMode()
        val destination = authorizationRequest.requireHttpDestination(mode)
        val parameters = buildErrorResponseParameters(authorizationRequest, error, errorDescription)
        val fields = responseFields(authorizationRequest, mode, authorizationRequest.clientMetadata, parameters)
        // Encryption can suspend. Recheck registration before sending without parsing a rejected payment.
        val registration = currentCoroutineContext()[RegistrationDeadline]
        if (registration != null) requireCurrentPresentationReview()
        requireRequestTime(authorizationRequest.expiresAt, authorizationRequest.notBefore, Clock.System.now())
        val deadline = listOfNotNull(authorizationRequest.expiresAt?.let(Instant::fromEpochSeconds), registration?.expiresAt).minOrNull()
        deliverResponse(mode, destination, fields, "Submitting Error Response...", deadline)
    }

    // Both successful and refused direct_post.jwt responses have one encrypted form field.
    private suspend fun responseFields(
        request: AuthorizationRequest,
        mode: OpenID4VPResponseMode,
        metadata: ClientMetadata?,
        fields: Parameters,
    ): Parameters {
        if (mode != OpenID4VPResponseMode.DIRECT_POST_JWT) return fields
        val encryption = requireNotNull(ResponseEncryption.resolveCrypto2(request, metadata))
        val payload = buildJsonObject {
            fields.entries().forEach { (name, values) ->
                val value = values.single()
                if (name == "vp_token") put(name, Json.parseToJsonElement(value)) else put(name, value)
            }
        }
        return parametersOf("response", encryptDirectPostResponse(payload, encryption.recipientPublicKey, encryption.contentEncryption))
    }

    private suspend fun deliverResponse(
        mode: OpenID4VPResponseMode,
        destination: String,
        fields: Parameters,
        formTitle: String,
        deadline: Instant?,
    ): WalletPresentResult = when (mode) {
        OpenID4VPResponseMode.FRAGMENT ->
            WalletPresentResult(getUrl = "$destination#${fields.formUrlEncode()}", deliverBefore = deadline)

        OpenID4VPResponseMode.QUERY -> {
            // Preserve the reviewed URI verbatim. URLBuilder adds a host to single-slash app callbacks.
            val separator = when {
                '?' !in destination -> "?"
                destination.indexOf('?') == destination.lastIndex || destination.endsWith('&') -> ""
                else -> "&"
            }
            WalletPresentResult(getUrl = "$destination$separator${fields.formUrlEncode()}", deliverBefore = deadline)
        }

        OpenID4VPResponseMode.FORM_POST -> WalletPresentResult(
            deliverBefore = deadline,
            formPostHtml = buildFormPostHtml(
                actionUrl = destination,
                title = formTitle,
                fields = fields,
            )
        )

        OpenID4VPResponseMode.DIRECT_POST, OpenID4VPResponseMode.DIRECT_POST_JWT ->
            postFormResponse(destination, fields)

        else -> error("Expected an HTTP response mode")
    }

    private fun buildErrorResponseParameters(
        authorizationRequest: AuthorizationRequest,
        error: String,
        errorDescription: String?,
    ): Parameters {
        requireOAuthErrorValue("error", error)
        errorDescription?.let { requireOAuthErrorValue("error_description", it) }

        return ParametersBuilder().apply {
            append("error", error)
            errorDescription?.let { append("error_description", it) }
            authorizationRequest.state?.let { append("state", it) }
        }.build()
    }

    private fun requireOAuthErrorValue(parameter: String, value: String) {
        require(value.isNotEmpty() && value.all(::isOAuthErrorCharacter)) {
            "$parameter must contain only RFC 6749 error-response characters"
        }
    }

    private fun isOAuthErrorCharacter(character: Char): Boolean =
        character.code in 0x20..0x21 ||
                character.code in 0x23..0x5B ||
                character.code in 0x5D..0x7E

    private suspend fun postFormResponse(
        responseUri: String,
        parameters: Parameters,
    ): WalletPresentResult {
        currentCoroutineContext().ensureActive()
        var status: Int? = null
        return try {
            val response = webPostToken.sendForm(responseUri, parameters)
            status = response.status.value
            directPostResult(status, response.contentType(), response.bodyAsText())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Once dispatch starts a lost reply cannot establish that disclosure failed.
            directPostResult(status)
        }
    }

    // OpenID4VP 1.0 §8.2 acknowledges receipt of an approval or refusal independently of verification.
    internal fun directPostResult(
        status: Int?,
        mediaType: ContentType? = null,
        responseBody: String = "",
    ): WalletPresentResult {
        val body = if (mediaType?.match(ContentType.Application.Json) == true) {
            runCatching {
                require(!jsonHasDuplicateMembers(responseBody))
                Json.parseToJsonElement(responseBody) as? JsonObject
            }.getOrNull()
        } else null
        val redirect = (body?.get("redirect_uri") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val valid = status == 200 && body != null && ("redirect_uri" !in body || redirect?.isAbsoluteContinuation() == true)
        return WalletPresentResult(
            transmissionSuccess = valid,
            verifierResponse = body,
            redirectTo = redirect.takeIf { valid },
            httpStatus = status?.takeUnless { it == 0 }, // Fetch uses zero for an opaque redirect.
        )
    }

    /**
     * Build a self-submitting `form_post` HTML page that POSTs [fields] to [actionUrl].
     * Shared by [walletPresentHandling] (carrying `vp_token`) and [walletRejectHandling]
     * (carrying `error` / `error_description` / `state`).
     */
    private fun buildFormPostHtml(
        actionUrl: String,
        title: String,
        fields: Parameters,
    ): String = buildString {
        appendLine("<!DOCTYPE html>")
        appendLine("<html>")
        appendLine("<head><title>${title.escapeHTML()}</title></head>")
        appendLine("<body onload=\"document.forms[0].submit()\">")
        appendLine("<noscript><p>Your browser does not support JavaScript. Please press the button below to continue.</p></noscript>")
        appendLine("<form method=\"POST\" action=\"${actionUrl.escapeHTML()}\">")
        fields.entries().forEach { (name, values) ->
            val value = values.single()
            appendLine("<input type=\"hidden\" name=\"${name.escapeHTML()}\" value=\"${value.escapeHTML()}\"/>")
        }
        appendLine("<input type=\"submit\" value=\"Continue\"/>")
        appendLine("</form>")
        appendLine("</body>")
        appendLine("</html>")
    }

    // ---------------------------------------------------------------------------
    // Step-by-step presentation API
    //
    // The full flow is: resolveAuthorizationRequest -> (user selects credentials) ->
    // buildVpToken -> sendAuthorizationResponse.
    //
    // Each step can be called independently so wallet UIs can interpose user-consent
    // screens between steps. The combined [walletPresentHandling] function calls
    // these steps internally and remains the preferred path for automated wallets.
    // ---------------------------------------------------------------------------

    /**
     * Step 1 - Resolve and verify the OpenID4VP authorization request.
     *
     * Handles all request_uri transport cases including request_uri_method=post
     * (wallet_nonce), signed JWT request objects (client ID prefix verification),
     * and inline URL-encoded parameters.
     *
     * @param presentationRequestUrl The openid4vp:// or https:// URL containing or
     *   referencing the authorization request.
     * @param unsignedRequestObjectPolicy Whether to accept unsigned JSON / `alg=none` Request
     *   Objects with `redirect_uri`. Defaults to [AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED].
     * @param legacyFallbackCallback Optional fallback for requests carrying explicit legacy
     *   `presentation_definition` or `presentation_definition_uri` parameters. Only consulted after
     *   strict resolution has failed.
     * @return The resolved and verified [AuthorizationRequest].
     * @throws IllegalArgumentException if the request cannot be resolved or verified.
     */
    suspend fun resolveAuthorizationRequest(
        presentationRequestUrl: Url,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
    ): AuthorizationRequest = resolveAuthorizationRequest(
        presentationRequestUrl,
        unsignedRequestObjectPolicy,
        legacyFallbackCallback,
        ClientIdTrustConfiguration(),
    )

    suspend fun resolveAuthorizationRequest(
        presentationRequestUrl: Url,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        requestUriPostWalletMetadata: String? = null,
    ): AuthorizationRequest = resolveAndValidateAuthorizationRequest(
        presentationRequestUrl = presentationRequestUrl,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        legacyFallbackCallback = legacyFallbackCallback,
        requestUriPostWalletMetadata = requestUriPostWalletMetadata,
    ).authorizationRequest

    class MissingNonceException : IllegalArgumentException("Authorization Request nonce is required")

    class InvalidTransactionDataException(message: String) : IllegalArgumentException(message)

    private fun validateAuthorizationRequest(resolved: ResolvedAuthorizationRequest) {
        val request = resolved.authorizationRequest
        require(!request.clientId.isNullOrBlank()) { "Authorization Request client_id is required" }
        if (request.nonce.isNullOrBlank()) throw MissingNonceException()
        require(request.dcqlQuery != null) {
            if (request.scope != null) {
                "Scope-based DCQL is not configured for this wallet"
            } else {
                "Authorization Request must contain dcql_query"
            }
        }
        request.requireHttpDestination(request.requireWalletResponseMode())
    }

    /**
     * Internal marker exception thrown by [resolveAndValidateAuthorizationRequest] when the legacy
     * fallback path produced a result. [walletPresentHandling] catches it and turns it into a
     * successful [WalletPresentResult]; the standalone [resolveAuthorizationRequest] step lets it
     * propagate, because it has no result type to carry a legacy verifier response in.
     */
    internal class LegacyFallbackException(val result: JsonElement) : Exception()

    /**
     * Step 2 - Build the VP token from the matched credentials.
     *
     * Takes the output of the credential-selection step and produces the serialized
     * `vp_token` JSON string ready to include in the authorization response.
     *
     * For SIOPv2 (`vp_token id_token` response type), also build the ID token via
     * [buildIdToken] before calling [sendAuthorizationResponse].
     *
     * @param authorizationRequest The resolved authorization request from [resolveAuthorizationRequest].
     * @param matchedCredentials The DCQL-matched credentials to present, keyed by DCQL query ID.
     * @param holderKey The holder's signing key.
     * @param holderDid The holder's DID, or null for JWK-bound presentations.
     * @param transactionDataTypeRegistry Registry for transaction_data type handlers.
     * @return The serialized `vp_token` JSON string.
     */
    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(),
    ): String = buildVpToken(
        authorizationRequest,
        matchedCredentials,
        holderKey,
        holderDid,
        transactionDataTypeRegistry,
        null,
    )

    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        holderCrypto2Key: Crypto2Key?,
        dcApiOrigin: String? = null,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
    ): String = buildVpToken(
        authorizationRequest = authorizationRequest,
        matchedCredentials = matchedCredentials,
        holderKey = holderKey,
        holderDid = holderDid,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        holderCrypto2Key = holderCrypto2Key,
        dcApiOrigin = dcApiOrigin,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        clientMetadata = clientMetadata,
        scaAuthorizer = null,
    )

    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        holderCrypto2Key: Crypto2Key?,
        dcApiOrigin: String? = null,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
        scaAuthorizer: ScaPresentationAuthorizer?,
    ): String = buildVpToken(
        authorizationRequest = authorizationRequest,
        matchedCredentials = matchedCredentials,
        holderKey = holderKey,
        holderDid = holderDid,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        holderCrypto2Key = holderCrypto2Key,
        dcApiOrigin = dcApiOrigin,
        clientMetadata = clientMetadata,
        scaAuthorizer = scaAuthorizer,
        credentialHolderKeyResolver = mdocPresentationKeyResolver(mdocHolderKeyResolver),
    )

    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        holderCrypto2Key: Crypto2Key?,
        dcApiOrigin: String? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
        scaAuthorizer: ScaPresentationAuthorizer?,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver?,
    ): String {
        val presentationRequest = authorizationRequest.presentingWith(clientMetadata)
        val verifierJwkThumbprint = ResponseEncryption.resolveCrypto2(presentationRequest, clientMetadata)?.thumbprint()
        return generateVpTokenForRequest(
            authorizationRequest = presentationRequest,
            matchedData = matchedCredentials,
            holderKey = holderKey,
            holderDid = holderDid,
            typeRegistry = transactionDataTypeRegistry,
            verifierJwkThumbprint = verifierJwkThumbprint,
            holderCrypto2Key = holderCrypto2Key,
            dcApiOrigin = dcApiOrigin,
            scaAuthorizer = scaAuthorizer,
            credentialHolderKeyResolver = credentialHolderKeyResolver,
        )
    }

    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Crypto2Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(),
        dcApiOrigin: String? = null,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
    ): String = buildVpToken(
        authorizationRequest = authorizationRequest,
        matchedCredentials = matchedCredentials,
        holderKey = holderKey,
        holderDid = holderDid,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        dcApiOrigin = dcApiOrigin,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        clientMetadata = clientMetadata,
        scaAuthorizer = null,
    )

    /**
     * Builds a presentation with application-supplied TS12 authentication.
     * The request must already be authenticated and the credential/disclosure selection approved.
     * Each bound TS12 payment invokes [scaAuthorizer] with its exact proof inputs. It declares
     * factors already applied or guaranteed by successful signing with this key. Missing evidence,
     * failed signing or cancellation releases no proof. Ordinary presentations skip the callback.
     * This callback does not replace platform key-use authorization or establish SCA assurance.
     */
    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Crypto2Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(),
        dcApiOrigin: String? = null,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
        scaAuthorizer: ScaPresentationAuthorizer?,
    ): String = buildVpToken(
        authorizationRequest = authorizationRequest,
        matchedCredentials = matchedCredentials,
        holderKey = holderKey,
        holderDid = holderDid,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        dcApiOrigin = dcApiOrigin,
        clientMetadata = clientMetadata,
        scaAuthorizer = scaAuthorizer,
        credentialHolderKeyResolver = mdocPresentationKeyResolver(mdocHolderKeyResolver),
    )

    suspend fun buildVpToken(
        authorizationRequest: AuthorizationRequest,
        matchedCredentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderKey: Crypto2Key,
        holderDid: String?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(),
        dcApiOrigin: String? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
        scaAuthorizer: ScaPresentationAuthorizer?,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver?,
    ): String {
        val presentationRequest = authorizationRequest.presentingWith(clientMetadata)
        val verifierJwkThumbprint = ResponseEncryption.resolveCrypto2(presentationRequest, clientMetadata)?.thumbprint()
        return generateVpTokenForRequest(
            authorizationRequest = presentationRequest,
            matchedData = matchedCredentials,
            holderKey = null,
            holderDid = holderDid,
            typeRegistry = transactionDataTypeRegistry,
            verifierJwkThumbprint = verifierJwkThumbprint,
            holderCrypto2Key = holderKey,
            dcApiOrigin = dcApiOrigin,
            scaAuthorizer = scaAuthorizer,
            credentialHolderKeyResolver = credentialHolderKeyResolver,
        )
    }

    /**
     * Build the Self-Issued ID Token for `vp_token id_token` (SIOPv2) response types.
     * Returns null for plain `vp_token` requests.
     *
     * Call this after [buildVpToken] and pass the result to [sendAuthorizationResponse].
     */
    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildIdToken(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
    ): String? = buildIdToken(authorizationRequest, holderKey, holderDid, null)

    @Deprecated("Use the Crypto2Key overload")
    suspend fun buildIdToken(
        authorizationRequest: AuthorizationRequest,
        holderKey: Key,
        holderDid: String?,
        holderCrypto2Key: Crypto2Key?,
        holderBindingAudience: String? = null,
    ): String? = if (authorizationRequest.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
        log.trace { "Generating Self-Issued ID Token for vp_token id_token response type" }
        SelfIssuedIdTokenBuilder.build(
            authorizationRequest,
            holderKey,
            holderDid,
            holderCrypto2Key,
            holderBindingAudience,
        )
    } else null

    suspend fun buildIdToken(
        authorizationRequest: AuthorizationRequest,
        holderKey: Crypto2Key,
        holderDid: String?,
        holderBindingAudience: String? = null,
    ): String? = if (authorizationRequest.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
        log.trace { "Generating Self-Issued ID Token for vp_token id_token response type" }
        SelfIssuedIdTokenBuilder.build(authorizationRequest, holderKey, holderDid, holderBindingAudience)
    } else null

    /**
     * Executes an OS-mediated OpenID4VP presentation and returns a DigitalCredential response.
     *
     * Unlike [walletPresentHandling], this entry point never performs redirects or HTTP direct-post
     * transport. The operating-system adapter owns delivery of the returned value.
     */
    suspend fun walletPresentDcApiHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        request: ResolvedDcApiRequest,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
    ): Result<DcApiCredentialResponse> = walletPresentDcApiHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        request = request,
        selectCredentialsForQuery = selectCredentialsForQuery,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        scaAuthorizer = null,
    )

    suspend fun walletPresentDcApiHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        request: ResolvedDcApiRequest,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        scaAuthorizer: ScaPresentationAuthorizer?,
    ): Result<DcApiCredentialResponse> = walletPresentDcApiHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        request = request,
        selectCredentialsForQuery = selectCredentialsForQuery,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        scaAuthorizer = scaAuthorizer,
        credentialHolderKeyResolver = mdocPresentationKeyResolver(mdocHolderKeyResolver),
    )

    suspend fun walletPresentDcApiHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        request: ResolvedDcApiRequest,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: ScaPresentationAuthorizer?,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver?,
        evidence: PresentationEvidence? = null,
    ): Result<DcApiCredentialResponse> = try {
        Result.success(withRegistrationValidity(request.registrationExpiresAt, recheckStatus = request.recheckRegistrationStatus) {
            requireCurrentPresentationReview()
            val authorizationRequest = request.authorizationRequest
            validateRequestTransactionData(
                transactionData = authorizationRequest.transactionData,
                typeRegistry = transactionDataTypeRegistry,
                credentialQueriesById = authorizationRequest.dcqlQuery?.credentials?.associateBy { it.id },
            )
            val credentials = selectCredentialsForQuery(
                requireNotNull(authorizationRequest.dcqlQuery) { "Missing dcql_query for DC API Authorization Request" },
            )
            val vpToken = buildVpToken(
                authorizationRequest = authorizationRequest,
                matchedCredentials = credentials,
                holderKey = holderKey,
                holderDid = holderDid,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                dcApiOrigin = request.origin,
                clientMetadata = request.encryptionMetadata,
                scaAuthorizer = scaAuthorizer,
                credentialHolderKeyResolver = credentialHolderKeyResolver,
            )
            val idToken = buildIdToken(
                authorizationRequest = authorizationRequest.presentingWith(request.encryptionMetadata),
                holderKey = holderKey,
                holderDid = holderDid,
                holderBindingAudience = request.holderBindingAudience,
            )
            if (scaAuthorizer != null) currentCoroutineContext().ensureActive()
            requireCurrentPresentationReview()
            DcApiWallet.buildResponse(request, vpToken, idToken).also {
                evidence?.prepared(request.observedRequest(), vpToken, credentials)
                requireCurrentPresentationReview()
                if (scaAuthorizer != null) currentCoroutineContext().ensureActive()
            }
        })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    /**
     * Step 3 - Send the authorization response to the verifier.
     *
     * Dispatches the `vp_token` (and optional `id_token`) to the verifier according to
     * the request's `response_mode` (fragment, query, form_post, direct_post, direct_post.jwt).
     *
     * @param authorizationRequest The resolved authorization request from [resolveAuthorizationRequest].
     * @param vpToken The VP token string from [buildVpToken].
     * @param idToken The optional ID token from [buildIdToken]. Pass null for plain vp_token flows.
     * @return A [Result] wrapping a [WalletPresentResult] describing the transmission outcome.
     */
    suspend fun sendAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        vpToken: String,
        idToken: String? = null,
        clientMetadata: ClientMetadata? = authorizationRequest.clientMetadata,
    ): Result<WalletPresentResult> = sendAuthorizationResponse(
        authorizationRequest, vpToken, idToken, clientMetadata, Clock.System,
    )

    internal suspend fun sendAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        vpToken: String,
        idToken: String?,
        clientMetadata: ClientMetadata?,
        clock: Clock,
    ): Result<WalletPresentResult> = runCatching {
        val checkRelease = authorizationRequest.releaseCheck(clock)
        val mode = authorizationRequest.requireWalletResponseMode()
        val destination = authorizationRequest.requireHttpDestination(mode)
        val parameters = responseFields(authorizationRequest, mode, clientMetadata, Parameters.build {
            append("vp_token", vpToken)
            idToken?.let { append("id_token", it) }
            authorizationRequest.state?.let { append("state", it) }
        })
        requireCurrentPresentationReview()
        currentCoroutineContext().ensureActive()
        deliverResponse(mode, destination, parameters, "Submitting Presentation...", checkRelease())
    }

    private suspend fun resolveAuthorizationRequestObject(
        presentationRequestUrl: Url,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String,
        requestUriPostWalletMetadata: String?,
    ): ResolvedAuthorizationRequest =
        AuthorizationRequestResolver.resolve(
            requestUrl = presentationRequestUrl,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
            trustConfiguration = clientIdTrustConfiguration,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            fetchRequestUri = { requestUri, requestUriMethod ->
                // Create and close each fetch client using the current startup configuration.
                WebDataFetcher(WebDataFetcherId.OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST).use { fetcher ->
                    AuthorizationRequestResolver.fetchRequestUriWithWebDataFetcher(
                        webResolveAuthReq = fetcher,
                        requestUri = requestUri,
                        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
                        requestUriMethod = requestUriMethod,
                        requestUriPostWalletMetadata = requestUriPostWalletMetadata,
                        sendWalletMetadata = true,
                        expectedRequestObjectAudience = expectedRequestObjectAudience,
                    )
                }
            },
        )

    /**
     * Resolves the request with the strict OpenID4VP 1.0 resolver and validates it.
     *
     * The strict resolver - including client identifier authentication - is always the primary path.
     * A configured legacy fallback is consulted only after resolution or validation has failed, by
     * throwing [LegacyFallbackException]; see [legacyFallbackResult].
     */
    private suspend fun resolveAndValidateAuthorizationRequest(
        presentationRequestUrl: Url,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)?,
        requestUriPostWalletMetadata: String?,
        validate: (ResolvedAuthorizationRequest) -> Unit = ::validateAuthorizationRequest,
    ): ResolvedAuthorizationRequest = try {
        resolveAuthorizationRequestObject(
            presentationRequestUrl,
            unsignedRequestObjectPolicy,
            clientIdTrustConfiguration,
            expectedRequestObjectAudience,
            requestUriPostWalletMetadata,
        ).also(validate)
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        legacyFallbackResult(presentationRequestUrl, legacyFallbackCallback)
            ?.let { throw LegacyFallbackException(it.verifierResponse ?: JsonNull) }
        throw cause
    }

    /**
     * Legacy DIF Presentation Exchange fallback.
     *
     * Reached only after [AuthorizationRequestResolver.resolve] and [validateAuthorizationRequest]
     * have already failed, so a well-formed OpenID4VP 1.0 request is never diverted here, and client
     * identifier trust validation always runs first. [isLegacyPresentationDefinitionRequest]
     * additionally rejects anything carrying a request object, so an attacker cannot downgrade a
     * signed request by appending a legacy parameter to its URL.
     */
    private suspend fun legacyFallbackResult(
        presentationRequestUrl: Url,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)?,
    ): WalletPresentResult? {
        if (legacyFallbackCallback == null || !presentationRequestUrl.isLegacyPresentationDefinitionRequest()) {
            return null
        }

        val fallbackResponse = try {
            legacyFallbackCallback(presentationRequestUrl).getOrNull()
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            null
        } ?: return null

        return WalletPresentResult(
            transmissionSuccess = true,
            verifierResponse = fallbackResponse,
        )
    }

    /**
     * Whether the request explicitly and unambiguously identifies itself as pre-1.0 DIF Presentation
     * Exchange. A request object is disqualifying: those are resolved and authenticated by
     * [AuthorizationRequestResolver] and must never be retried on the legacy path.
     */
    private fun Url.isLegacyPresentationDefinitionRequest(): Boolean =
        !parameters.contains("request") &&
                !parameters.contains("request_uri") &&
                !(parameters.contains("response_uri") && parameters.contains("redirect_uri")) &&
                (
                        protocol.name == "mdoc-openid4vp" ||
                                parameters.contains("presentation_definition") ||
                                parameters.contains("presentation_definition_uri")
                        )

    @Deprecated("Use the Crypto2Key overload")
    suspend fun walletPresentHandling(
        holderKey: Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
    ): Result<WalletPresentResult> = walletPresentHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = legacyFallbackCallback,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        beforeCredentialsUsed = beforeCredentialsUsed,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        holderCrypto2Key = null,
        clientIdTrustConfiguration = ClientIdTrustConfiguration(),
    )

    @Deprecated("Use the Crypto2Key overload")
    suspend fun walletPresentHandling(
        holderKey: Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        holderCrypto2Key: Crypto2Key?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
    ): Result<WalletPresentResult> = walletPresentHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = legacyFallbackCallback,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        holderCrypto2Key = holderCrypto2Key,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        beforeCredentialsUsed = beforeCredentialsUsed,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        scaAuthorizer = null,
    )

    suspend fun walletPresentHandling(
        holderKey: Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        holderCrypto2Key: Crypto2Key?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        scaAuthorizer: ScaPresentationAuthorizer?,
    ): Result<WalletPresentResult> = walletPresentHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = legacyFallbackCallback,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        holderCrypto2Key = holderCrypto2Key,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        beforeCredentialsUsed = beforeCredentialsUsed,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        scaAuthorizer = scaAuthorizer,
        credentialHolderKeyResolver = mdocPresentationKeyResolver(mdocHolderKeyResolver),
    )

    @OptIn(WalletPresentationIntegrationApi::class)
    suspend fun walletPresentHandling(
        holderKey: Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        holderCrypto2Key: Crypto2Key?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        scaAuthorizer: ScaPresentationAuthorizer?,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver?,
        evidence: id.waltid.openid4vp.wallet.presentation.PresentationEvidence? = null,
    ): Result<WalletPresentResult> = walletPresentHandlingWithKey(
        holderKey,
        { _, _ -> PresentationKeys(holderDid, credentialHolderKeyResolver) },
        presentationRequestUrl,
        selectCredentialsForQuery,
        holderPoliciesToRun,
        runPolicies,
        transactionDataTypeRegistry,
        legacyFallbackCallback,
        unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest,
        holderCrypto2Key,
        clientIdTrustConfiguration,
        beforeCredentialsUsed,
        expectedRequestObjectAudience,
        scaAuthorizer,
        evidence,
    )

    suspend fun walletPresentHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
    ): Result<WalletPresentResult> = walletPresentHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = legacyFallbackCallback,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        beforeCredentialsUsed = beforeCredentialsUsed,
        mdocHolderKeyResolver = mdocHolderKeyResolver,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        scaAuthorizer = null,
    )

    suspend fun walletPresentHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        mdocHolderKeyResolver: (suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key)? = null,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        scaAuthorizer: ScaPresentationAuthorizer?,
    ): Result<WalletPresentResult> = walletPresentHandling(
        holderKey = holderKey,
        holderDid = holderDid,
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = legacyFallbackCallback,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        beforeCredentialsUsed = beforeCredentialsUsed,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        scaAuthorizer = scaAuthorizer,
        credentialHolderKeyResolver = mdocPresentationKeyResolver(mdocHolderKeyResolver),
    )

    @OptIn(WalletPresentationIntegrationApi::class)
    suspend fun walletPresentHandling(
        holderKey: Crypto2Key,
        holderDid: String?,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)? = null,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        scaAuthorizer: ScaPresentationAuthorizer?,
        credentialHolderKeyResolver: CredentialPresentationKeyResolver?,
        evidence: id.waltid.openid4vp.wallet.presentation.PresentationEvidence? = null,
    ): Result<WalletPresentResult> = walletPresentHandlingWithKey(
        null,
        { _, _ -> PresentationKeys(holderDid, credentialHolderKeyResolver) },
        presentationRequestUrl,
        selectCredentialsForQuery,
        holderPoliciesToRun,
        runPolicies,
        transactionDataTypeRegistry,
        legacyFallbackCallback,
        unsignedRequestObjectPolicy,
        resolvedAuthorizationRequest,
        holderKey,
        clientIdTrustConfiguration,
        beforeCredentialsUsed,
        expectedRequestObjectAudience,
        scaAuthorizer,
        evidence,
    )

    /** Resolve holder choices once, after validating the request and selecting credentials, before signing. */
    @WalletPresentationIntegrationApi
    suspend fun walletPresentHandlingWithKey(
        holderKey: Key?,
        resolveHolders: suspend (AuthorizationRequest, Map<String, List<DcqlMatcher.DcqlMatchResult>>) -> PresentationKeys,
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        runPolicies: Boolean?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        legacyFallbackCallback: (suspend (Url) -> Result<JsonElement>)?,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest?,
        holderCrypto2Key: Crypto2Key?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        /** Invoked with the credential count before the credentials are used, for usage metering. */
        beforeCredentialsUsed: suspend (Int) -> Unit,
        expectedRequestObjectAudience: String,
        scaAuthorizer: ScaPresentationAuthorizer?,
        evidence: PresentationEvidence? = null,
    ): Result<WalletPresentResult> {
        log.trace { "- Start of Wallet Present Handling -" }

        // Step 1: Resolve AuthorizationRequest. The strict resolver is always the primary path; the
        // legacy fallback is only reached from inside it, after resolution has failed.
        fun validateForPresentation(resolved: ResolvedAuthorizationRequest) {
            // The combined flow can report this error. Standalone resolution must still reject it.
            if (!resolved.authorizationRequest.hasForbiddenDirectPostRedirect()) validateAuthorizationRequest(resolved)
        }
        val resolvedRequest = resolvedAuthorizationRequest ?: try {
            val exactCapabilities = WalletPresentationFormatRegistry.capabilitiesFromKeys(
                keys = listOfNotNull(holderCrypto2Key),
                fallbackKeyTypes = setOfNotNull(holderKey?.keyType.takeIf { holderCrypto2Key == null }),
            )
            val exactWalletMetadata = AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = WalletPresentationFormatRegistry.buildVpFormatsSupported(exactCapabilities),
                trustConfiguration = clientIdTrustConfiguration,
            )
            resolveAndValidateAuthorizationRequest(
                presentationRequestUrl,
                unsignedRequestObjectPolicy,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                legacyFallbackCallback,
                exactWalletMetadata,
                validate = ::validateForPresentation,
            )
        } catch (fallback: LegacyFallbackException) {
            return Result.success(
                WalletPresentResult(transmissionSuccess = true, verifierResponse = fallback.result)
            )
        }
        return withRegistrationValidity(
            resolvedRequest.client.registrationExpiresAt,
            recheckStatus = resolvedRequest.client.recheckRegistrationStatus,
            checkAfter = { it.getOrNull()?.transmissionSuccess == null },
        ) {
            validateForPresentation(resolvedRequest)
            val authorizationRequest = resolvedRequest.authorizationRequest

            val validation = PresentationRequestValidator.validate(
                resolvedRequest = resolvedRequest,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                formatCapabilities = {
                    WalletPresentationFormatRegistry.capabilitiesFromKeys(
                        keys = listOfNotNull(holderCrypto2Key),
                        fallbackKeyTypes = setOfNotNull(holderKey?.keyType.takeIf { holderCrypto2Key == null }),
                    )
                },
            )
            if (validation is PresentationRequestValidationResult.Invalid) {
                // OpenID4VP 1.0 8.x: a Wallet SHOULD NOT return protocol errors before obtaining End-User
                // consent, and may cancel the flow instead. transaction_data is rejected purely from the
                // request, long before the user sees anything, so reporting invalid_transaction_data to the
                // Verifier would leak that a request was received without any interaction having happened.
                // Cancelling matches how the other pre-consent request checks behave (they throw), and 5.1
                // is still satisfied because no Credential is presented.
                if (validation.error.code == OID4VPErrorCode.INVALID_TRANSACTION_DATA) {
                    throw InvalidTransactionDataException(validation.error.message)
                }
                return@withRegistrationValidity sendResolvedRejection(resolvedRequest, validation.error.code.code)
            }
            val validatedTransactionData = (validation as PresentationRequestValidationResult.Valid).transactionData

            // Step 2: Select credentials via the caller-supplied lambda.
            // Phase timings: the wallet leg is ~15ms of a 40ms presentation and had never been attributed
            // beyond the credential selection, so this separates resolving the request, selecting credentials,
            // building the vp_token (holder signing) and posting the response.
            val walletPhaseStart = TimeSource.Monotonic.markNow()
            val query = requireNotNull(authorizationRequest.dcqlQuery)
            val credentials = selectCredentialsForQuery(query)
            val afterSelection = walletPhaseStart.elapsedNow()
            log.trace { "Auto-selected credential count: ${credentials.mapValues { it.value.count() }}" }
            val availabilityError = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
                transactionData = validatedTransactionData,
                availableCredentialQueryIds = credentials.filterValues { it.isNotEmpty() }.keys,
            ) ?: PresentationRequestValidator.validateCredentialAvailability(
                query = query,
                availableCredentialQueryIds = credentials.filterValues { it.isNotEmpty() }.keys,
            )
            availabilityError?.let { error ->
                PresentationRequestValidator.requireErrorResponseCanBeSent(resolvedRequest, error)
                return@withRegistrationValidity sendResolvedRejection(resolvedRequest, error.code.code)
            }

            if (holderPoliciesToRun != null) {
                val policyResult = evaluateHolderPolicies(holderPoliciesToRun, credentials, validatedTransactionData)
                if (runPolicies == true) policyResult.requireAllow()
            }

            requireCurrentPresentationReview()
            val holders = resolveHolders(resolvedRequest.requestWithEffectiveMetadata, credentials)
            val credentialCount = distinctCredentialCount(credentials)
            if (credentialCount > 0) beforeCredentialsUsed(credentialCount)

            // Step 3: Build VP token (and optional ID token for SIOPv2).
            val vpToken = holderCrypto2Key?.let {
                buildVpToken(
                    authorizationRequest,
                    credentials,
                    it,
                    holders.did,
                    transactionDataTypeRegistry,
                    clientMetadata = resolvedRequest.effectiveClientMetadata,
                    scaAuthorizer = scaAuthorizer,
                    credentialHolderKeyResolver = holders.credentials,
                )
            } ?: buildVpToken(
                authorizationRequest,
                credentials,
                requireNotNull(holderKey),
                holders.did,
                transactionDataTypeRegistry,
                holderCrypto2Key = null,
                clientMetadata = resolvedRequest.effectiveClientMetadata,
                scaAuthorizer = scaAuthorizer,
                credentialHolderKeyResolver = holders.credentials,
            )
            val idToken = if (holderCrypto2Key != null) {
                buildIdToken(resolvedRequest.requestWithEffectiveMetadata, holderCrypto2Key, holders.did)
            } else {
                buildIdToken(resolvedRequest.requestWithEffectiveMetadata, requireNotNull(holderKey), holders.did)
            }

            // A native authorization prompt may have outlived the rendered status warning.
            requireCurrentPresentationReview()
            // Step 4: Send response.
            if (scaAuthorizer != null) currentCoroutineContext().ensureActive()
            evidence?.prepared(resolvedRequest, vpToken, credentials)
            val afterVpToken = walletPhaseStart.elapsedNow()
            sendAuthorizationResponse(
                authorizationRequest,
                vpToken,
                idToken,
                clientMetadata = resolvedRequest.effectiveClientMetadata,
            ).also {
                log.debug {
                    "Wallet phases: selection=$afterSelection, " +
                        "vpTokenBuild=${afterVpToken - afterSelection}, " +
                        "postResponse=${walletPhaseStart.elapsedNow() - afterVpToken}"
                }
            }
        }
    }

    internal fun distinctCredentialCount(
        credentials: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    ): Int = credentials.values.flatten().distinctBy { it.credential.id }.size

    /**
     * Creates a Key Binding JWT for SD-JWT presentations.
     *
     * Per OID4VP 1.0 §5.5.1, when the authorization request includes `transaction_data`,
     * the wallet MUST include `transaction_data_hashes` in the KB-JWT. Each entry is the
     * base64url-encoded SHA-256 hash of the corresponding base64url-encoded transaction data
     * item as it appeared in the request. The algorithm is SHA-256 by default.
     */
    @Deprecated("Use the Crypto2Key overload")
    internal suspend fun createKeyBindingJwt(
        disclosed: String,
        nonce: String,
        audience: String?,
        selectedDisclosures: List<SdJwtSelectiveDisclosure>,
        holderKey: Key,
        transactionData: List<String>? = null,
        acceptedAlgorithms: Set<String>? = null,
        holderCrypto2Key: Crypto2Key? = null,
        scaContext: ScaKeyBindingContext? = null,
    ): String = createKeyBindingJwtWithKey(
        disclosed,
        nonce,
        audience,
        selectedDisclosures,
        holderKey,
        transactionData,
        acceptedAlgorithms,
        holderCrypto2Key,
        scaContext,
    )

    internal suspend fun createKeyBindingJwt(
        disclosed: String,
        nonce: String,
        audience: String?,
        selectedDisclosures: List<SdJwtSelectiveDisclosure>,
        holderKey: Crypto2Key,
        transactionData: List<String>? = null,
        acceptedAlgorithms: Set<String>? = null,
        scaContext: ScaKeyBindingContext? = null,
    ): String = createKeyBindingJwtWithKey(
        disclosed,
        nonce,
        audience,
        selectedDisclosures,
        null,
        transactionData,
        acceptedAlgorithms,
        holderKey,
        scaContext,
    )

    private suspend fun createKeyBindingJwtWithKey(
        disclosed: String,
        nonce: String,
        audience: String?,
        selectedDisclosures: List<SdJwtSelectiveDisclosure>,
        holderKey: Key?,
        transactionData: List<String>?,
        acceptedAlgorithms: Set<String>?,
        holderCrypto2Key: Crypto2Key?,
        scaContext: ScaKeyBindingContext?,
    ): String {
        selectedDisclosures.map { it.asEncoded() }
        // Per RFC 9901 §4.3.1, sd_hash is computed over:
        // <Issuer-signed JWT>~<Disclosure 1>~...~<Disclosure N>~
        // The trailing ~ is always required, even when there are no disclosures.
        // disclose() returns "issuer_jwt~disc1~disc2" (no trailing ~) for non-empty disclosures,
        // and "issuer_jwt~" (trailing ~) for zero disclosures — so we only append ~ when needed.
        val stringToHash = if (selectedDisclosures.isNotEmpty()) {
            "$disclosed~"
        } else {
            disclosed // disclose() already produces "issuer_jwt~" for zero disclosures
        }

        val issuerClaims = SDJwt.parse(disclosed).undisclosedPayload
        val sdAlgorithm = issuerClaims["_sd_alg"]?.jsonPrimitive?.contentOrNull
            ?: "sha-256"
        require(sdAlgorithm.equals("sha-256", ignoreCase = true)) {
            "Unsupported SD-JWT disclosure hash algorithm: $sdAlgorithm"
        }
        val sdHash = calculateSha256Base64Url(stringToHash)
        val decodedTransactionData = decodeList(transactionData.orEmpty())
        val paymentClock = scaContext?.clock ?: Clock.System
        val payments = parseTs12PaymentEntries(decodedTransactionData, paymentClock.now())
        val transactionDataHashAlgorithm = resolveHashAlgorithm(decodedTransactionData)
        val transactionDataHashes = transactionDataHashAlgorithm?.let {
            calculateTransactionDataHashes(
                transactionData = transactionData.orEmpty(),
                algorithm = it,
            )
        }

        val crypto2Key = holderCrypto2Key ?: holderKey?.let { WalletCrypto2KeyAdapter.signingKey(it) }
        val crypto2Algorithm = crypto2Key?.selectJwsAlgorithm(acceptedAlgorithms)
        val signingAlgorithm = crypto2Algorithm?.identifier ?: requireNotNull(holderKey).keyType.jwsAlg.also { legacyAlgorithm ->
            acceptedAlgorithms?.let {
                require(legacyAlgorithm in it) { "Verifier does not support KB-JWT algorithm $legacyAlgorithm" }
            }
        }
        val jwsHeaders = buildJsonObject {
            // alg is REQUIRED in the KB-JWT JOSE header per RFC 9901 §4.3
            put("alg", JsonPrimitive(signingAlgorithm))
            put("typ", JsonPrimitive("kb+jwt"))
        }

        val proofId = scaContext?.let { UuidUtils.randomUUIDString() }
        val presentation = scaContext?.let { context ->
            currentCoroutineContext().ensureActive()
            val confirmationKey = (issuerClaims["cnf"] as? JsonObject)?.get("jwk") as? JsonObject
            requireNotNull(confirmationKey) { "TS12 requires the credential's cnf.jwk holder key" }
            val actual = if (crypto2Key != null) {
                Jwk.sha256Thumbprint(requireNotNull(crypto2Key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(crypto2Key.spec))
            } else {
                requireNotNull(publicJwkThumbprint(null, requireNotNull(holderKey)))
            }
            require(jwkThumbprint(confirmationKey) == actual) {
                "TS12 signing key does not match the credential's holder key"
            }
            ScaPresentation(
                proofId = requireNotNull(proofId),
                credentialId = context.credentialId,
                holderKeyId = crypto2Key?.id?.value ?: requireNotNull(holderKey).getKeyId(),
                signingAlgorithm = signingAlgorithm,
                audience = requireNotNull(audience),
                nonce = nonce,
                responseMode = context.responseMode,
                sdHash = sdHash,
                transactionData = transactionData.orEmpty().toList(),
            )
        }
        suspend fun signProof(authentication: ScaAuthenticationMethods?, signer: Signer?): String {
            requireCurrentPresentationReview()
            currentCoroutineContext().ensureActive()
            payments.forEach { it.requireCurrent(paymentClock.now()) }
            val kbJwtPayload = buildJsonObject {
                if (scaContext != null) {
                    put("jti", requireNotNull(proofId))
                    put("response_mode", Json.encodeToJsonElement(scaContext.responseMode))
                    put("amr", requireNotNull(authentication).toJson())
                }
                put("aud", JsonPrimitive(audience))
                put("nonce", JsonPrimitive(nonce))
                put("iat", JsonPrimitive(Clock.System.now().epochSeconds))
                put("sd_hash", JsonPrimitive(sdHash)) // binding to the selected disclosures
                transactionDataHashes?.takeIf { it.isNotEmpty() }?.let { hashes ->
                    put(
                        "transaction_data_hashes",
                        buildJsonArray { hashes.forEach { add(JsonPrimitive(it)) } },
                    )
                    if (decodedTransactionData.any { !it.transactionData.transactionDataHashesAlg.isNullOrEmpty() }) {
                        put(
                            "transaction_data_hashes_alg",
                            JsonPrimitive(transactionDataHashAlgorithm),
                        )
                    }
                }
            }
            val proof = if (crypto2Key != null) {
                CompactJws.sign(
                    payload = Json.encodeToString(kbJwtPayload).encodeToByteArray(),
                    key = if (signer == null) crypto2Key else object : Crypto2Key by crypto2Key {
                        override val capabilities = crypto2Key.capabilities.copy(signer = signer)
                    },
                    algorithm = requireNotNull(crypto2Algorithm),
                    protectedHeader = jwsHeaders,
                )
            } else requireNotNull(holderKey).signJws(
                plaintext = kbJwtPayload.toString().encodeToByteArray(),
                headers = jwsHeaders,
            )
            // A native signer may finish after cancellation without observing the coroutine's Job.
            if (scaContext != null) currentCoroutineContext().ensureActive()
            payments.forEach { it.requireCurrent(paymentClock.now()) }
            requireCurrentPresentationReview()
            return proof
        }
        return if (presentation != null && crypto2Key != null) {
            requireNotNull(scaContext).authorizer.withAuthorizedSigner(
                presentation, requireNotNull(crypto2Key.capabilities.signer), ::signProof,
            )
        } else {
            signProof(presentation?.let { requireNotNull(scaContext).authorizer.authorize(it) }, null)
        }
    }

    internal suspend fun encryptDirectPostResponse(
        payload: JsonObject,
        recipientPublicKey: EncodedKey.Jwk,
        contentEncryption: JweContentEncryption,
    ): String {
        val verifierJwk = Jwk.parse(recipientPublicKey)
        require(!recipientPublicKey.privateMaterial && !Jwk.containsPrivateMaterial(verifierJwk)) {
            "Verifier response-encryption JWK must not contain private material"
        }
        require(isSupportedVerifierEncryptionJwk(verifierJwk)) {
            "Verifier response-encryption JWK must use ECDH-ES with a supported EC curve and kid"
        }
        val verifierKeyId = requireNotNull(Jwk.metadata(recipientPublicKey).keyId) {
            "Verifier response-encryption JWK must contain kid"
        }
        return CompactJwe.encrypt(
            plaintext = Json.encodeToString(payload).encodeToByteArray(),
            recipientPublicKey = recipientPublicKey,
            contentEncryption = contentEncryption,
            protectedHeader = buildJsonObject { put("kid", verifierKeyId) },
        )
    }

    internal fun selectDirectPostContentEncryption(advertised: List<String>?): JweContentEncryption =
        ResponseEncryption.selectContentEncryption(advertised)

    internal fun isSupportedVerifierEncryptionJwk(jwk: JsonObject): Boolean =
        ResponseEncryption.isSupportedVerifierEncryptionJwk(jwk)

}

/**
 * Presenters read algorithm restrictions from [AuthorizationRequest.clientMetadata].
 * Registered metadata is not on the wire, so signing uses this local copy and does not re-emit it.
 */
internal fun AuthorizationRequest.presentingWith(metadata: ClientMetadata?): AuthorizationRequest =
    if (metadata == null || metadata == clientMetadata) this else copy(clientMetadata = metadata)
