package id.walt.wallet2.mobile.presentation

import kotlin.time.Instant

/**
 * Next action after approving or refusing an OpenID4VP request. Acknowledgement confirms protocol
 * delivery only. Ask the verifier for the verification result. If cancellation or process death
 * interrupts a direct post, reconcile it like [Unconfirmed] before offering another disclosure.
 *
 * See [delivery and recovery](https://docs.walt.id/community-stack/mobile-wallet/present-credentials#deliver-the-result) and [OpenID4VP response delivery](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-8.2).
 */
public sealed interface PresentationResult {
    /**
     * Open the reviewed destination once, preserving all response parameters. Treat the URL as secret.
     * Check the scheme and destination against the app's allowed handlers before opening it.
     *
     * @constructor Pair the response URL with its last permitted handoff time.
     */
    public data class OpenUrl(
        /** Complete URL for the host to open unchanged. */
        public val url: String,
        /** Hand off before this instant, or immediately when no deadline was supplied. */
        public val deliverBefore: Instant? = null,
    ) : PresentationResult {
        /** Omits response parameters. */
        override fun toString(): String = "OpenUrl(<redacted>)"
    }

    /**
     * Deliver the self-submitting form once in an isolated browser with no app scripting bridge.
     *
     * @constructor Pair the complete HTML form with its submission deadline.
     */
    public data class SubmitForm(
        /** Complete sensitive HTML for delivery. Never log or persist it. */
        public val html: String,
        /** Submit before this instant, or immediately when no deadline was supplied. */
        public val deliverBefore: Instant? = null,
    ) : PresentationResult {
        /** Omits the form and its inputs. */
        override fun toString(): String = "SubmitForm(<redacted>)"
    }

    /**
     * The response endpoint acknowledged this approval or refusal with HTTP 200 and a JSON object.
     *
     * @constructor Keep the original reply and any continuation together for the calling app.
     */
    public data class Acknowledged(
        /** Sensitive endpoint reply. Verification or application acceptance needs separate confirmation. */
        public val verifierResponseJson: String,
        /** Absolute continuation supplied by the verifier. Check app policy before opening it once. */
        public val redirectUrl: String? = null,
    ) : PresentationResult {
        /** Omits the verifier reply and continuation. */
        override fun toString(): String = "Acknowledged(<redacted>)"
    }

    /**
     * The endpoint returned an HTTP error. The response may already have disclosed data.
     *
     * @constructor Report the response status even when the endpoint supplied no readable error object.
     */
    public data class HttpError(
        /** HTTP client or server error status. */
        public val statusCode: Int,
        /** Sensitive JSON error object, when supplied and readable. */
        public val verifierResponseJson: String? = null,
    ) : PresentationResult {
        /** Omits the verifier reply. */
        override fun toString(): String = "HttpError(statusCode=$statusCode)"
    }

    /**
     * Delivery was attempted without a valid acknowledgement. Check with the verifier before retrying.
     *
     * @constructor Preserve any observed HTTP status without inferring whether the verifier received the disclosure.
     */
    public data class Unconfirmed(
        /** HTTP status, if a reply reached the wallet. Even a 2xx response can be malformed. */
        public val statusCode: Int?,
    ) : PresentationResult
}
