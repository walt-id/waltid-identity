package id.walt.openid4vci.repository.authorization

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.openid4vci.Session
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.pkce.PkceBinding
import kotlin.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.kotlincrypto.hash.sha2.SHA256

/**
 * Authorization code payload. Applications can supply custom implementations if they need extra fields.
 */
interface AuthorizationCodeRecord {
    val code: String
    val clientId: String
    val redirectUri: String?
    val grantedScopes: Set<String>
    val grantedAudience: Set<String>
    val session: Session
    /** Absent on older records whose age cannot be verified. */
    val issuedAt: Instant? get() = null
    val expiresAt: Instant
    /** Null identifies an older code whose original PKCE state is unknown and must be rejected. */
    val pkceBinding: PkceBinding?
    /** Null identifies an older code whose original DPoP binding is unknown. */
    val dpopBinding: DPoPBinding? get() = null
}

@Serializable
data class DefaultAuthorizationCodeRecord(
    override val code: String,
    override val clientId: String,
    override val redirectUri: String?,
    override val grantedScopes: Set<String>,
    override val grantedAudience: Set<String>,
    override val session: Session,
    override val expiresAt: Instant,
    override val pkceBinding: PkceBinding? = null,
    override val dpopBinding: DPoPBinding? = null,
    override val issuedAt: Instant? = null,
) : AuthorizationCodeRecord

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
    /** True until the first consumption. The code deadline is checked separately. */
    val codeActive: Boolean get() = state == AuthorizationGrantState.PENDING

    /** The raw code is replaced by its hashed ID when consumed. */
    val id: String get() = if (codeActive) idFor(record.code) else record.code

    /** Conditional writes advance the same grant by one revision and keep a spent code inactive. */
    fun isNextRevisionOf(expected: AuthorizationGrant?): Boolean {
        if (expected == null) return codeActive && revision == 0L
        if (codeActive && !expected.codeActive) return false
        if (expected.state == AuthorizationGrantState.REVOKED && state != AuthorizationGrantState.REVOKED) return false
        return revision == expected.revision + 1 && id == expected.id
    }

    internal fun isActiveAt(now: Instant): Boolean = state == AuthorizationGrantState.ACTIVE && now < retainUntil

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
