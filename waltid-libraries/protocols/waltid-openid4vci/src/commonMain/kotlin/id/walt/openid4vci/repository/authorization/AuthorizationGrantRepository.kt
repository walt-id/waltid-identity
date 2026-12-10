package id.walt.openid4vci.repository.authorization

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** A storage namespace must belong to a single authorization server. */
abstract class AuthorizationGrantRepository(private val clock: Clock = Clock.System) : AuthorizationCodeRepository {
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

    override suspend fun consume(
        id: String,
        binding: AuthorizationGrantBinding,
        isWithinLifetime: suspend (AuthorizationCodeRecord) -> Boolean,
    ): AuthorizationCodeConsumption {
        while (true) {
            val current = read(id) ?: return AuthorizationCodeConsumption.Invalid
            if (current.retainUntil <= clock.now()) return AuthorizationCodeConsumption.Invalid
            when (current.state) {
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> return AuthorizationCodeConsumption.AlreadyUsed
                AuthorizationGrantState.REVOKED -> return AuthorizationCodeConsumption.Invalid
                AuthorizationGrantState.PENDING -> {
                    val withinLifetime = isWithinLifetime(current.record)
                    val now = clock.now()
                    if (current.retainUntil <= now) return AuthorizationCodeConsumption.Invalid
                    val next = if (withinLifetime) {
                        current.copy(
                            record = current.record.spent(id),
                            state = AuthorizationGrantState.CLAIMED,
                            binding = binding,
                            retainUntil = now + 5.minutes,
                            revision = current.revision + 1,
                        )
                    } else current.invalidatePending(id)
                    if (replace(id, current, next)) {
                        return if (withinLifetime) AuthorizationCodeConsumption.Claimed(current.record)
                        else AuthorizationCodeConsumption.Invalid
                    }
                }
            }
        }
    }

    override suspend fun invalidatePendingCode(id: String): AuthorizationCodeRecord? {
        while (true) {
            val current = read(id) ?: return null
            if (current.state != AuthorizationGrantState.PENDING || current.retainUntil <= clock.now()) return null
            if (replace(id, current, current.invalidatePending(id))) return current.record
        }
    }

    override suspend fun revokeIfBindingsMatch(id: String, binding: AuthorizationGrantBinding) {
        while (true) {
            val current = read(id) ?: return
            when (current.state) {
                AuthorizationGrantState.PENDING, AuthorizationGrantState.REVOKED -> return
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> {
                    if (current.retainUntil <= clock.now() || current.binding?.matches(binding) != true) return
                    val revoked = current.copy(state = AuthorizationGrantState.REVOKED, revision = current.revision + 1)
                    if (replace(id, current, revoked)) return
                }
            }
        }
    }

    private fun AuthorizationGrant.invalidatePending(id: String) = copy(
        record = record.spent(id),
        state = AuthorizationGrantState.REVOKED,
        revision = revision + 1,
    )

    private fun AuthorizationCodeRecord.spent(id: String) = toDefaultRecord().copy(code = id, pkceBinding = null)

    override suspend fun activate(id: String, retainUntil: Instant): Boolean {
        val current = read(id) ?: return false
        if (current.state != AuthorizationGrantState.CLAIMED || current.retainUntil <= clock.now()) return false
        return replace(id, current, current.copy(state = AuthorizationGrantState.ACTIVE, retainUntil = retainUntil, revision = current.revision + 1))
    }

    /** At refresh, extend retention only if the new access token would outlive the grant. */
    override suspend fun isActive(id: String, retainThrough: Instant?): Boolean {
        while (true) {
            val current = read(id) ?: return false
            if (current.state != AuthorizationGrantState.ACTIVE || current.retainUntil <= clock.now()) return false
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
) {
    fun matches(other: AuthorizationGrantBinding): Boolean =
        clientId == other.clientId && redirectUri == other.redirectUri && verifierDigest == other.verifierDigest &&
            (dpopThumbprint == null || dpopThumbprint == other.dpopThumbprint) &&
            (attestationThumbprint == null || attestationThumbprint == other.attestationThumbprint)
}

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
