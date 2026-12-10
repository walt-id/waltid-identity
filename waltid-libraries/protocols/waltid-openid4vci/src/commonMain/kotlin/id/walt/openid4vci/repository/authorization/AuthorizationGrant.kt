package id.walt.openid4vci.repository.authorization

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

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
) {
    companion object {
        const val TOKEN_CLAIM = "walt_authorization_grant_id"

        fun idFor(code: String): String = SHA256().digest(code.encodeToByteArray()).encodeToBase64Url()
    }
}

/** Persistent stores use the portable payload. In-memory callers can retain their own record type. */
private object GrantCodeRecordSerializer : KSerializer<AuthorizationCodeRecord> {
    private val serializer = DefaultAuthorizationCodeRecord.serializer()
    override val descriptor = serializer.descriptor

    override fun deserialize(decoder: Decoder): AuthorizationCodeRecord = serializer.deserialize(decoder)
    override fun serialize(encoder: Encoder, value: AuthorizationCodeRecord) =
        serializer.serialize(encoder, value.toDefaultRecord())
}

internal fun AuthorizationCodeRecord.toDefaultRecord() = this as? DefaultAuthorizationCodeRecord
    ?: DefaultAuthorizationCodeRecord(code, clientId, redirectUri, grantedScopes, grantedAudience, session,
        expiresAt, pkceBinding, dpopBinding, issuedAt)
