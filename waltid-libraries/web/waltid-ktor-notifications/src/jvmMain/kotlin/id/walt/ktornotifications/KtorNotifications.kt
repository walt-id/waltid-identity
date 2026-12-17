package id.walt.ktornotifications

import id.walt.ktornotifications.core.KtorSessionNotifications
import id.walt.ktornotifications.core.KtorSessionUpdate
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger { }

object KtorNotifications {

    suspend fun KtorSessionUpdate.notifySessionUpdate(sessionId: String, sessionNotifications: KtorSessionNotifications?) {
        notifySessionUpdate(sessionId, sessionNotifications, sessionOwner = null, retainOnFailure = true)
    }

    suspend fun KtorSessionUpdate.notifySessionUpdate(
        sessionId: String,
        sessionNotifications: KtorSessionNotifications?,
        sessionOwner: String?,
        retainOnFailure: Boolean = true,
        sessionGeneration: Long = 0,
    ) {
        notifySessionUpdate(sessionId, sessionNotifications, sessionOwner, retainOnFailure, sessionGeneration) { this }
    }

    /** SSE uses the receiver. Construct the callback payload only for a configured destination. */
    suspend fun KtorSessionUpdate.notifySessionUpdate(
        sessionId: String,
        sessionNotifications: KtorSessionNotifications?,
        sessionOwner: String?,
        retainOnFailure: Boolean = true,
        sessionGeneration: Long = 0,
        webhookUpdate: () -> KtorSessionUpdate,
    ) {
        val update = this

        SseNotifier.notify(sessionId, update)

        if (sessionNotifications != null && sessionNotifications.webhook != null) {
            log.debug { "Webhook configured for session $sessionId, sending notification for event: ${update.event}" }
            WebhookNotifier.enqueue(webhookUpdate(), sessionNotifications.webhook!!, sessionOwner, retainOnFailure, sessionGeneration)
        } else {
            log.trace { "No webhook configured for session $sessionId (notifications: ${sessionNotifications != null}, webhook: ${sessionNotifications?.webhook != null})" }
        }
    }

}
