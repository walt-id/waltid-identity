package id.walt.openid4vci.repository.authorization

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock
import kotlin.time.Instant

/** A storage namespace must belong to a single authorization server. */
abstract class AuthorizationGrantRepository : AuthorizationCodeRepository {
    companion object {
        const val ACCESS_TOKEN_CLAIM = "walt_authorization_grant_id"

        fun grantId(code: String): String = SHA256().digest(code.encodeToByteArray()).encodeToBase64Url()
    }

    protected abstract suspend fun read(id: String): AuthorizationGrant?

    /** Compare and replace one record, using replacement.retainUntil as its storage deadline. */
    protected abstract suspend fun replace(id: String, expected: AuthorizationGrant?, replacement: AuthorizationGrant): Boolean

    override suspend fun save(record: AuthorizationCodeRecord) {
        val grant = AuthorizationGrant(record)
        if (!replace(grantId(record.code), null, grant)) throw DuplicateCodeException()
    }

    override suspend fun consume(code: String): AuthorizationCodeRecord? = redeem(grantId(code), null)

    /**
     * A pending code can be claimed once. Only the same client and proof bindings can
     * revoke its tokens, including while its first exchange is still signing them.
     * Legacy consume callers receive the pending code without establishing a grant.
     */
    suspend fun redeem(id: String, binding: AuthorizationGrantBinding?): AuthorizationCodeRecord? {
        while (true) {
            val current = read(id) ?: return null
            if (current.retainUntil <= Clock.System.now()) return null
            when (current.state) {
                AuthorizationGrantState.PENDING -> {
                    val next = if (binding == null) AuthorizationGrantState.REVOKED else AuthorizationGrantState.CLAIMED
                    val claimed = current.copy(
                        record = current.record.toDefaultRecord().copy(code = id, pkceBinding = null),
                        state = next,
                        binding = binding,
                        revision = current.revision + 1,
                    )
                    if (replace(id, current, claimed)) return current.record
                }
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> {
                    if (binding == null || binding != current.binding) return null
                    if (replace(id, current, current.copy(state = AuthorizationGrantState.REVOKED, revision = current.revision + 1))) return null
                }
                AuthorizationGrantState.REVOKED -> return null
            }
        }
    }

    suspend fun activate(id: String, retainUntil: Instant): Boolean {
        val current = read(id) ?: return false
        if (current.state != AuthorizationGrantState.CLAIMED || current.retainUntil <= Clock.System.now()) return false
        return replace(id, current, current.copy(state = AuthorizationGrantState.ACTIVE, retainUntil = retainUntil, revision = current.revision + 1))
    }

    /** At refresh, extend retention only if the new access token would outlive the grant. */
    suspend fun isActive(id: String, retainThrough: Instant? = null): Boolean {
        while (true) {
            val current = read(id) ?: return false
            if (current.state != AuthorizationGrantState.ACTIVE || current.retainUntil <= Clock.System.now()) return false
            if (retainThrough == null || retainThrough <= current.retainUntil) return true
            if (replace(id, current, current.copy(retainUntil = retainThrough, revision = current.revision + 1))) return true
        }
    }
}

@Serializable
data class AuthorizationGrantBinding(
    val clientId: String,
    val redirectUri: String?,
    val verifierDigest: String?,
    val dpopThumbprint: String?,
    val attestationThumbprint: String?,
)

@Serializable
enum class AuthorizationGrantState { PENDING, CLAIMED, ACTIVE, REVOKED }

@Serializable
data class AuthorizationGrant(
    @Serializable(with = GrantCodeRecordSerializer::class) val record: AuthorizationCodeRecord,
    val revision: Long = 0,
    val state: AuthorizationGrantState = AuthorizationGrantState.PENDING,
    val binding: AuthorizationGrantBinding? = null,
    val retainUntil: Instant = record.expiresAt,
)

/** Persistent stores use the portable payload. In-memory callers can retain their own record type. */
private object GrantCodeRecordSerializer : KSerializer<AuthorizationCodeRecord> {
    private val serializer = DefaultAuthorizationCodeRecord.serializer()
    override val descriptor = serializer.descriptor

    override fun deserialize(decoder: Decoder): AuthorizationCodeRecord = serializer.deserialize(decoder)
    override fun serialize(encoder: Encoder, value: AuthorizationCodeRecord) =
        serializer.serialize(encoder, value.toDefaultRecord())
}

private fun AuthorizationCodeRecord.toDefaultRecord() = this as? DefaultAuthorizationCodeRecord
    ?: DefaultAuthorizationCodeRecord(code, clientId, redirectUri, grantedScopes, grantedAudience, session,
        expiresAt, pkceBinding, dpopBinding, issuedAt)
