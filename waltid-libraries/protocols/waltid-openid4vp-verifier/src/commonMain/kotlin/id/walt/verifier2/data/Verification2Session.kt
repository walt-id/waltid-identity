package id.walt.verifier2.data

import id.walt.sdjwt.SDJwtVerificationException
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.presentations.formats.VerifiablePresentation
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.ktornotifications.core.KtorSessionNotifications
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vp.policies.VPPolicy2
import id.walt.policies2.vp.policies.VPPolicyList
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.walt.verifier2.verification2.Verifier2PolicyResults
import io.ktor.http.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid


/**
 * How long a used session is kept when nothing configures retention.
 *
 * Ten years is not a considered policy, it is what this has always been; it stays the default so no existing
 * deployment changes behaviour. Deployments with a real retention obligation should configure one.
 */
const val DEFAULT_RETENTION_YEARS: Int = 10

/** How long an unused session survives when the request sets no expiry. */
const val UNUSED_SESSION_LIFETIME_MINUTES: Int = 10

@Serializable
data class Verification2Session(
    /**
     * Verification Session ID (does not have to equal any OpenID4VP nonce or state)
     */
    val id: String = Uuid.random().toString(),

    var setup: VerificationSessionSetup,
    val data: JsonElement? = null, // Custom data

    val creationDate: Instant = Clock.System.now(),

    /**
     * (Optional) Expiration time
     * New presentations and authorization request fetches are rejected after this time, even after use.
     * Used sessions remain available for inspection until [retentionDate].
     */
    val expirationDate: Instant? = Clock.System.now().plus(UNUSED_SESSION_LIFETIME_MINUTES, DateTimeUnit.MINUTE, TimeZone.UTC),

    /**
     * (Optional) Retention date.
     * Date until when this Verification Session is kept (if it hasn't expired before that time already).
     *
     * After this date, it will be deleted with all associated verification information.
     * If you would like to keep data of successful/failed Verification Sessions indefinitely, set the retentionDate to null.
     *
     * Set from `retention_duration`/`retention_date` on the request, or from the verifier's configured retention
     * when the request says nothing - see `VerificationSessionCreator.createVerificationSession`.
     */
    val retentionDate: Instant? = Clock.System.now().plus(DEFAULT_RETENTION_YEARS, DateTimeUnit.YEAR, TimeZone.UTC),

    /**
     * Current status for this Verification Session
     */
    var status: VerificationSessionStatus,
    var attempted: Boolean = false,

    var notifications: KtorSessionNotifications? = null,

    val reattemptable: Boolean = true,

    /** Unique ID of the latest accepted presentation attempt, shared by its status callbacks. */
    var presentationId: String? = null,

    /**
     * Minimal authorization request if request is provided by URL
     */
    val bootstrapAuthorizationRequest: AuthorizationRequest? = null,
    val bootstrapAuthorizationRequestUrl: Url? = null,

    /**
     * OpenID4VP Authorization Request used for this Verification Session
     */
    val authorizationRequest: AuthorizationRequest,
    val authorizationRequestUrl: Url?,

    val signedAuthorizationRequestJwt: String? = null,
    /** Opaque service-level reference used to resolve the request-object signing key after restart. */
    val requestSigningKeyReference: String? = null,
    var ephemeralDecryptionKey: DirectSerializedKey? = null,
    /** Versioned crypto2 key used by new OpenID4VP JWE and Annex C HPKE sessions. */
    @Transient
    var crypto2EphemeralDecryptionKey: String? = null,
    /** JWK thumbprint for the response-encryption key. */
    val jwkThumbprint: String? = null,

    /**
     * OpenID4VP configuration for this Verification Session
     */
    val requestMode: RequestMode,

    /**
     * Policies
     */
    var policies: DefinedVerificationPolicies = DefinedVerificationPolicies(),

    @SerialName("policy_results")
    var policyResults: Verifier2PolicyResults? = null,

    @SerialName("presentation_validation_results")
    var presentationValidationResults: Map<String, Map<String, VPPolicy2.PolicyRunResult>>? = null,

    val redirects: VerificationSessionRedirects? = null,

    /**
     * Presented data
     */
    @SerialName("presented_raw_data")
    var presentedRawData: PresentedRawData? = null,

    /**
     * Every presentation per query id, in the order they were received.
     * A query with `multiple: true` keeps each presentation, not only the last.
     * A presentation object stored by an older version is read back as a one-element list.
     */
    @Serializable(with = PresentedPresentationsSerializer::class)
    @SerialName("presented_presentations")
    var presentedPresentations: Map<String, List<VerifiablePresentation>>? = null,

    @SerialName("presented_credentials")
    var presentedCredentials: Map<String, List<DigitalCredential>>? = null,

    var statusReason: String? = null,

    /**
     * A fresh cryptographic random value appended to the success `redirect_uri` per
     * OID4VP 1.0 §implementation_considerations_direct_post (step 6).
     *
     * The Verifier's frontend receives this value when the wallet redirects the user browser
     * back after a successful presentation, and MUST present it alongside the session's
     * `transaction-id` to the Response Endpoint to fetch the VP Token. This prevents session
     * fixation: only the browser that received the redirect can complete the flow.
     *
     * Null when no `successRedirectUri` was configured or the session hasn't been completed yet.
     */
    @SerialName("response_code")
    var responseCode: String? = null,

    /** Short-lived completion capability, independent of result retention. */
    @SerialName("response_code_expires_at")
    var responseCodeExpiresAt: Instant? = null,

    /**
     * Structured failure detail. Populated when the session ends in [VerificationSessionStatus.FAILED]
     * (presentation validation, DCQL fulfillment, VC policy violations, or an OID4VP §8.5 wallet
     * error response). Null for successful sessions or sessions that have not reached a failure
     * state. Additive — legacy consumers that only read [status]/[statusReason] keep working.
     */
    @SerialName("failure")
    var failure: SessionFailure? = null,
) {
    /** Internal outbox generation of this stored snapshot. An attempt keeps the generation it loaded. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    var webhookGeneration: Long = 0

    /** Completed outcome masked by a standalone verifier's pre-admission processing claim. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    var outcomeBeforeProcessingClaim: VerificationSessionStatus? = null

    /** Keep internal delivery state when copying a session for storage or processing rollback. */
    fun copyWithWebhookGeneration(generation: Long = webhookGeneration): Verification2Session =
        copy().also { it.webhookGeneration = generation }

    /** Request retrieval only transitions an idle session; it never resets an attempt's outcome. */
    val needsInUseTransition: Boolean
        get() = status.successful == null && status !in setOf(
            VerificationSessionStatus.IN_USE,
            VerificationSessionStatus.VALIDATING_RECEIVED_REQUEST,
            VerificationSessionStatus.PROCESSING_FLOW,
        )

    /** Explicit lifecycle policy takes precedence over the persisted legacy reattemptable flag. */
    val sessionUsage: VerificationSessionUsage
        get() = setup.core.sessionUsage ?: if (reattemptable) VerificationSessionUsage.REUSABLE else VerificationSessionUsage.SINGLE_SUCCESS

    val isConsumed: Boolean
        get() = when (sessionUsage) {
            VerificationSessionUsage.SINGLE_ATTEMPT -> attempted || status.successful != null
            VerificationSessionUsage.SINGLE_SUCCESS -> status == VerificationSessionStatus.SUCCESSFUL
            VerificationSessionUsage.REUSABLE -> false
        }

    fun requireAvailable(now: Instant = Clock.System.now()) {
        require(setup !is ExternalReaderFlowSetup) { "External-reader sessions do not accept wallet requests or responses." }
        require(expirationDate?.let { now < it } != false) { "This verification session is expired." }
        require(!isConsumed) {
            if (sessionUsage == VerificationSessionUsage.SINGLE_ATTEMPT) "This verification session has already received a presentation."
            else "This verification session has already completed successfully."
        }
    }

    /**
     * When the stored session may be discarded, or null to keep it indefinitely.
     *
     * A session that was used - attempted, or finished either way - is kept until [retentionDate], which is
     * null for a verifier configured to retain indefinitely. An unused one is dropped at [expirationDate], so
     * an abandoned session never lingers because retention is generous.
     */
    fun persistenceExpirationDate(): Instant? =
        if (attempted || status in setOf(VerificationSessionStatus.SUCCESSFUL, VerificationSessionStatus.FAILED)) retentionDate
        else expirationDate ?: creationDate.plus(UNUSED_SESSION_LIFETIME_MINUTES, DateTimeUnit.MINUTE, TimeZone.UTC)


    fun deletePII() {
        responseCode = null
        responseCodeExpiresAt = null
        setup = setup.publicView()
        notifications = notifications?.withoutCredentials()
        ephemeralDecryptionKey = null
        crypto2EphemeralDecryptionKey = null
        policies = policies.publicView()
        presentedRawData = null
        presentedPresentations = null
        presentedCredentials = null

        fun redactPolicyResult(policyResult: CredentialPolicyResult): CredentialPolicyResult {
            if (!policyResult.success && policyResult.policy is WebhookPolicy) return policyResult.publicPolicyResult()
            return policyResult.copy(result = policyResult.result?.let(::redactCredentialSubject))
        }

        policyResults = policyResults?.let { results ->
            results.vpPolicies.values.forEach { policies -> policies.values.forEach { it.results = emptyMap() } }
            results.copy(
                vcPolicies = results.vcPolicies.map(::redactPolicyResult),
                specificVcPolicies = results.specificVcPolicies.mapValues { (_, policies) -> policies.map(::redactPolicyResult) },
            )
        }
        (failure as? SessionFailure.VcPolicyViolations)?.let {
            failure = it.copy(violations = it.violations.map(::redactPolicyResult))
        }

        (failure as? SessionFailure.PresentationValidation)?.failedPolicies?.values
            ?.flatMap { it.values }
            ?.forEach { it.results = emptyMap() }
    }

    fun publicView(): Verification2Session = publicView(includeSameDeviceResult = false)

    /** Session view for the configured callback or an authorized relying party reading a failed session. */
    fun relyingPartyView(): Verification2Session = publicView(includeSameDeviceResult = false, includeWebhookDenials = true)

    /** Release a same-device outcome only to the browser carrying the wallet redirect code. */
    fun completionView(responseCode: String?): Verification2Session = completionView(responseCode, Clock.System.now())

    internal fun completionView(responseCode: String?, now: Instant): Verification2Session {
        if (setup is SameDeviceFlowSetup && status == VerificationSessionStatus.SUCCESSFUL) {
            require(responseCode != null && responseCode == this.responseCode) { "A valid response_code is required to retrieve the same-device result." }
            require(responseCodeExpiresAt?.let { now < it } == true) { "The same-device completion code has expired." }
            return publicView(includeSameDeviceResult = true)
        }
        return publicView()
    }

    private fun publicView(includeSameDeviceResult: Boolean, includeWebhookDenials: Boolean = false): Verification2Session = copy(
        setup = setup.publicView(),
        notifications = notifications?.withoutCredentials(),
        policies = policies.publicView(),
        presentationValidationResults = presentationValidationResults?.publicPolicyResults(),
        policyResults = policyResults?.let { results ->
            results.copy(
                vpPolicies = results.vpPolicies.publicPolicyResults(),
                vcPolicies = results.vcPolicies.map { it.publicPolicyResult(includeWebhookDenials) },
                specificVcPolicies = results.specificVcPolicies.mapValues { (_, policies) ->
                    policies.map { it.publicPolicyResult(includeWebhookDenials) }
                },
            )
        },
        failure = when (val failure = failure) {
            is SessionFailure.VcPolicyViolations -> failure.copy(
                reason = if (setup is ExternalReaderFlowSetup) "Configured credential policies failed"
                    else "${failure.violations.size} credential policy violation(s)",
                violations = failure.violations.map { it.publicPolicyResult(includeWebhookDenials) },
            )
            is SessionFailure.PresentationValidation -> if (failure.failedPolicies.isEmpty()) {
                when {
                    setup is ExternalReaderFlowSetup -> failure.copy(reason = "Mdoc verification failed")
                    // These historical writers appended the underlying exception message verbatim.
                    failure.reason.startsWith("Internal verification error:") -> failure.copy(reason = "Internal verification error")
                    failure.reason.startsWith("Self-Issued ID Token validation failed:") -> failure.copy(reason = "Self-Issued ID Token validation failed")
                    failure.reason.startsWith("Presentation could not be parsed: ") &&
                        SDJwtVerificationException.Reason.entries.none { failure.reason == "Presentation could not be parsed: ${it.description}" } ->
                        failure.copy(reason = "Presentation could not be parsed")
                    else -> failure
                }
            } else {
                val policies = failure.failedPolicies.publicPolicyResults()
                val firstError = policies.values.firstNotNullOfOrNull { results ->
                    results.values.firstNotNullOfOrNull { it.errors.firstOrNull()?.message }
                }
                failure.copy(reason = firstError ?: "Presentation policy validation failed", failedPolicies = policies)
            }
            else -> failure
        },
        ephemeralDecryptionKey = null,
        crypto2EphemeralDecryptionKey = null,
        responseCode = null,
        responseCodeExpiresAt = null,
    ).let { view ->
        if (setup !is SameDeviceFlowSetup || includeSameDeviceResult) {
            if (view.statusReason != null && (failure is SessionFailure.VcPolicyViolations || failure is SessionFailure.PresentationValidation)) {
                view.copy(statusReason = view.failure?.reason)
            } else view
        } else {
            val failed = status == VerificationSessionStatus.FAILED
            val diagnostics = failure?.takeIf { failed }?.diagnosticView(includeWebhookDenials)
            view.copy(
                presentedRawData = null,
                presentedPresentations = null,
                presentedCredentials = null,
                policyResults = policyResults?.takeIf { failed }?.diagnosticView(includeWebhookDenials),
                presentationValidationResults = presentationValidationResults?.takeIf { failed }
                    ?.mapValues { (_, results) -> results.mapValues { (_, result) -> result.diagnosticView() } },
                failure = diagnostics,
                statusReason = if (failed) diagnostics?.reason ?: "Verification failed." else null,
            )
        }
    }

    private fun redactCredentialSubject(resultElement: JsonElement): JsonElement {
        val resultObj = resultElement as? JsonObject ?: return resultElement

        val resultBlacklist = setOf("signed_credential")
        val vcBlacklist = setOf("credentialSubject")

        var redactedObj = JsonObject(resultObj.filterKeys { it !in resultBlacklist })

        val verifiedData = redactedObj["verified_data"] as? JsonObject ?: return redactedObj
        val vc = verifiedData["vc"] as? JsonObject ?: return redactedObj

        val redactedVc = JsonObject(vc.filterKeys { it !in vcBlacklist })
        val redactedVerifiedData = JsonObject(verifiedData + ("vc" to redactedVc))

        return JsonObject(redactedObj + ("verified_data" to redactedVerifiedData))
    }

    @Serializable
    data class VerificationSessionNotifications(
        val webhook: VerificationSessionWebhookNotification? = null
    ) {
        @Serializable
        data class VerificationSessionWebhookNotification(
            val url: String,
            val basicAuthUser: String? = null,
            val basicAuthPass: String? = null,
            val bearerToken: String? = null
        )
    }

    @Serializable
    data class PresentedRawData(
        val vpToken: Map<String, List<String>>,
        val state: String?
    )

    @Serializable
    data class DefinedVerificationPolicies(
        /** Policies to run on the presentations (Policies from: waltid-verification-policies2-vp) */
        @SerialName("vp_policies")
        val vp_policies: VPPolicyList? = null,

        /** Policies to run on the credentials (Policies from: waltid-verification-policies2) */
        @SerialName("vc_policies")
        val vc_policies: VCPolicyList? = null,

        /** Policies to run on specific credential ids (Policies from: waltid-verification-policies2) */
        @SerialName("specific_vc_policies")
        val specific_vc_policies: Map<String, VCPolicyList>? = null
    )

    @Serializable
    data class VerificationSessionRedirects(
        @SerialName("success_redirect_uri")
        var successRedirectUri: Url? = null,
        @SerialName("error_redirect_uri")
        val errorRedirectUri: Url? = null,
    )


    enum class VerificationSessionStatus(val successful: Boolean? = null) {
        /** Session ended up in unknown flow (should be avoided if possible) */
        UNKNOWN,

        /** Session was created and is active (and can be used) */
        ACTIVE,

        /** Session was not used yet, but is not yet expired (and can be used) */
        UNUSED,

        /** Session is in use
         * (AuthorizationRequest was requested)
         */
        IN_USE,

        /** Checking if received presentation will be processed (validated etc) */
        VALIDATING_RECEIVED_REQUEST,

        /** Received presentation is being processed (presentation validation + verification policies) */
        PROCESSING_FLOW,

        /** Verification request expired without being utilized */
        EXPIRED(false),

        /** Verification request was completed fully successfully (all validation & verification policies passed) */
        SUCCESSFUL(true),

        /** Verification request was unsuccessful (presentation validation or verification requests failed) */
        FAILED(false)
    }

    fun toSessionCreationResponse(): VerificationSessionCreationResponse {
        return VerificationSessionCreationResponse(
            sessionId = id,
            bootstrapAuthorizationRequestUrl = bootstrapAuthorizationRequestUrl,
            fullAuthorizationRequestUrl = authorizationRequestUrl,
            creationTarget = null,
            data = data
        )
    }

    enum class RequestMode {
        /**
         * All parameters in the query string, unsigned.
         * Use only for simple, same-device flows (or not at all)
         */
        URL_ENCODED,

        /**
         * Signed Request by Value (can Authenticate the Verifier).
         */
        URL_ENCODED_SIGNED,

        /**
         * Unsigned Request by Reference
         * Always use for cross-device flows (QR codes), large requests
         */
        REQUEST_URI,

        /**
         * Signed Request by Reference
         * Always use for cross-device flows (QR codes), large requests
         */
        REQUEST_URI_SIGNED,

        /**
         * Data object passed to a platform API (optionally signed)
         */
        DC_API,

        /** Completed ISO 18013-5 exchange owned by an external reader. */
        EXTERNAL_READER
    }
}

internal fun Verification2Session.DefinedVerificationPolicies.publicView() = copy(
    vc_policies = vc_policies?.publicView(),
    specific_vc_policies = specific_vc_policies?.mapValues { (_, policies) -> policies.publicView() },
)

private fun VCPolicyList.publicView() = copy(policies = policies.map { it.publicView() })

internal fun CredentialVerificationPolicy2.publicView(): CredentialVerificationPolicy2 =
    if (this is WebhookPolicy) copy(
        basicAuthUsername = null,
        basicAuthPassword = null,
        bearerAuthToken = null,
    ) else this
