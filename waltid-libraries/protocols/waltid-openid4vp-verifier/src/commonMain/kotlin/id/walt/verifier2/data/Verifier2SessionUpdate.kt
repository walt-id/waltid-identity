package id.walt.verifier2.data

import id.walt.ktornotifications.core.KtorSessionUpdate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

@Serializable
data class Verifier2SessionUpdate(
    val target: String,
    val event: SessionEvent,
    val session: Verification2Session
) {
    fun toPublicUpdate() = copy(session = session.publicView()).toKtorSessionUpdate()

    /** Most callbacks can reuse the serialized SSE update, including large successful presentations. */
    fun toWebhookUpdate(publicUpdate: KtorSessionUpdate): KtorSessionUpdate {
        return if (session.policyResults?.overallSuccess == false || session.failure is SessionFailure.VcPolicyViolations) {
            copy(session = session.relyingPartyView()).toKtorSessionUpdate()
        } else publicUpdate
    }

    fun toKtorSessionUpdate() =
        KtorSessionUpdate(target = target, event = event.toString(), session = Json.encodeToJsonElement(session).jsonObject)
}
