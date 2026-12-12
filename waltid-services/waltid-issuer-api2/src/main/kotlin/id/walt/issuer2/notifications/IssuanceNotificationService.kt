package id.walt.issuer2.notifications

import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.models.toPublicJson
import id.walt.ktornotifications.KtorNotifications.notifySessionUpdate
import id.walt.ktornotifications.SseNotifier
import id.walt.ktornotifications.core.KtorSessionNotifications
import id.walt.ktornotifications.core.KtorSessionUpdate
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.Url
import kotlinx.serialization.json.buildJsonObject
import kotlin.coroutines.cancellation.CancellationException

class IssuanceNotificationService(private val loadSession: suspend (String) -> IssuanceSession? = { null }) {
    private val logger = KotlinLogging.logger {}

    suspend fun notify(
        session: IssuanceSession,
        event: IssuanceSessionEvent,
    ) = notify(
        requestId = session.sessionId,
        session = session,
        event = event,
        error = session.failure?.error,
        errorDescription = session.failure?.errorDescription,
    )

    suspend fun notify(
        requestId: String,
        session: IssuanceSession?,
        event: IssuanceSessionEvent,
        error: String? = null,
        errorDescription: String? = null,
    ) {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        try {
            val eventSession = if (session?.deferredStatus == id.walt.openid4vci.deferred.DeferredStatus.PENDING) {
                loadSession(session.sessionId)?.takeIf { it.deferredCompletion != null } ?: session
            } else session
            val update = KtorSessionUpdate(
                target = eventSession?.sessionId ?: requestId,
                event = event.value,
                session = eventSession?.copy(failure = null)?.toPublicJson() ?: buildJsonObject {},
                requestId = requestId,
                error = error,
                errorDescription = errorDescription,
            )
            SseNotifier.notify(ISSUER_EVENT_STREAM_TARGET, update)
            eventSession?.let {
                update.notifySessionUpdate(
                    sessionId = it.sessionId,
                    sessionNotifications = it.notifications.toKtorSessionNotifications(),
                )
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            // Session state may already be committed. Preserve the protocol result and surface enqueue failures.
            // Never log the session ID: it is the live credential offer reference.
            val loggableRequestId = requestId.takeUnless { it == session?.sessionId }
            logger.error {
                "Failed to publish issuance event (" +
                    (loggableRequestId?.let { "requestId=$it, " } ?: "") +
                    "event=$event, error=${ex::class.simpleName})"
            }
        }
    }

    suspend fun emitIssuanceStatus(
        requestId: String,
        session: IssuanceSession,
    ) =
        notify(
            requestId = requestId,
            session = session,
            event = IssuanceSessionEvent.ISSUANCE_STATUS_CHANGED,
            error = session.failure?.error,
            errorDescription = session.failure?.errorDescription,
        )

    private fun IssuanceNotifications?.toKtorSessionNotifications(): KtorSessionNotifications? =
        this?.webhook?.let { webhook ->
            KtorSessionNotifications(
                webhook = KtorSessionNotifications.VerificationSessionWebhookNotification(
                    url = Url(webhook.url),
                    signingSecret = webhook.signingSecret,
                    retryPolicy = webhook.retryPolicy,
                ),
            )
        }

    companion object {
        const val ISSUER_EVENT_STREAM_TARGET = "issuer2"
    }
}
