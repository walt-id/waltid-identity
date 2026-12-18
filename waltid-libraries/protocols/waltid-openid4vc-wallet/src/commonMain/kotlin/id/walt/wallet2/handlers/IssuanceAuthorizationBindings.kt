package id.walt.wallet2.handlers

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.keys.KeyUsage
import id.walt.errors.ClientRequestException
import id.walt.errors.ClientStateConflictException
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.resolveKeyMaterial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.hours

/** The key reference identifies a store as well as a key. The thumbprint detects rotation in place. */
@Serializable
internal data class IssuanceSender(val keyId: String, val reference: String, val thumbprint: String) {
    suspend fun resolve(wallet: Wallet): WalletKeyStoreEntry {
        val key = wallet.resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
        if (key == null || key.keyReference != reference || key.jwkThumbprint() != thumbprint) {
            throw ClientStateConflictException("The original DPoP signing key is unavailable")
        }
        return key
    }
}

internal suspend fun WalletKeyStoreEntry.issuanceSender(): IssuanceSender =
    IssuanceSender(keyId, requireNotNull(keyReference) { "A recoverable DPoP signing key is required" }, jwkThumbprint())

@Serializable
internal sealed interface IssuanceBinding {
    @Serializable
    @SerialName("browser")
    class Browser(
        val issuer: CredentialIssuerMetadata,
        val server: AuthorizationServerMetadata,
        val clientId: String,
        val redirect: String,
        val configurations: List<String>,
        // Null denotes authorization_details. Preserve the actual selector, including on PAR.
        val scope: String?,
        val sender: IssuanceSender?,
        val challenge: String?,
        val nonce: String?,
    ) : IssuanceBinding

    @Serializable
    @SerialName("spent")
    data object Spent : IssuanceBinding

    @Serializable
    @SerialName("sender")
    class Sender(
        val issuer: String,
        val server: String,
        val key: IssuanceSender,
        val algorithms: Set<String>,
    ) : IssuanceBinding
}

@Serializable
private class StoredBinding(
    val version: Int,
    val wallet: String,
    val id: String,
    val expiresAt: Long,
    val binding: IssuanceBinding,
)

/** Only the wallet's current generation owns these records. Never retain a verifier, code or access token. */
internal class IssuanceAuthorizationBindings(private val state: WalletIssuanceSessionState) {
    private val transient = mutableMapOf<String, WalletIssuanceSessionRecord>()
    private var lastSweep: Long? = null
    // Keep a digest-only rejection for one fallback token lifetime. Sweeping must not change eligibility.
    private fun StoredBinding.forgottenAt(now: Long) = expiresAt <= now - 1.hours.inWholeMilliseconds
    private fun now() = state.challengeNow()

    private fun id(purpose: String, secret: String) = "issuance-$purpose:" +
        SHA256().digest("wallet2:$purpose:$secret".encodeToByteArray()).encodeToBase64Url()

    private fun record(key: String, expiresAt: Long, binding: IssuanceBinding) = WalletIssuanceSessionRecord(
        key, key, WalletIssuanceSessionRecordKind.AUTHORIZATION_BINDING,
        Json.encodeToString(StoredBinding(1, state.walletId, key, expiresAt, binding)), now(),
    )

    private fun decode(record: WalletIssuanceSessionRecord): StoredBinding {
        check(record.kind == WalletIssuanceSessionRecordKind.AUTHORIZATION_BINDING && record.sessionId == record.id)
        return Json.decodeFromString<StoredBinding>(record.payload).also {
            check(it.version == 1 && it.wallet == state.walletId && it.id == record.id) { "Invalid wallet authorization binding" }
        }
    }

    private suspend fun read(key: String): WalletIssuanceSessionRecord? {
        check(!state.closed) { "Wallet issuance is closed" }
        val store = state.store
        return (if (store == null) transient[key] else store.get(key))?.also { check(it.id == key) }
    }

    private suspend fun replace(expected: WalletIssuanceSessionRecord, next: WalletIssuanceSessionRecord?): Boolean {
        if (state.store != null) return state.compareAndSet(expected, next)
        if (transient[expected.id] != expected) return false
        if (next == null) transient.remove(expected.id) else transient[expected.id] = next
        return true
    }

    private suspend fun save(entry: WalletIssuanceSessionRecord) = state.mutex.withLock {
        check(!state.closed) { "Wallet issuance is closed" }
        val now = now()
        if (lastSweep?.let { now - it >= 60_000 } != false) {
            val records = state.store?.list() ?: transient.values.toList()
            for (item in records) {
                if (item.kind != WalletIssuanceSessionRecordKind.AUTHORIZATION_BINDING) continue
                val stored = runCatching { decode(item) }.getOrNull() ?: continue
                if (stored.expiresAt > now) continue
                if (!item.id.startsWith("issuance-sender:") || stored.forgottenAt(now)) {
                    replace(item, null)
                } else if (stored.binding is IssuanceBinding.Sender) {
                    replace(item, record(item.id, stored.expiresAt, IssuanceBinding.Spent))
                }
            }
            lastSweep = now
        }
        if (state.store != null) check(state.putIfAbsent(entry)) { "Authorization binding already exists" }
        else {
            check(entry.id !in transient)
            transient[entry.id] = entry
        }
    }

    fun clearLocal() = transient.clear()

    suspend fun remember(verifier: String, launch: IssuanceBinding.Browser) =
        save(record(id("browser", verifier), now() + 10.minutes.inWholeMilliseconds, launch))

    suspend fun browser(request: ExchangeCodeRequest): BrowserClaim = state.mutex.withLock {
        val verifier = request.codeVerifier?.takeIf { it.isNotBlank() } ?: missingLaunch()
        val snapshot = read(id("browser", verifier)) ?: missingLaunch()
        val stored = decode(snapshot)
        val launch = stored.binding as? IssuanceBinding.Browser ?: missingLaunch()
        if (stored.expiresAt <= now() || request.code.isBlank() || request.clientId != launch.clientId ||
            request.redirectUri.registeredRedirect(request.rawRedirectUri) != launch.redirect || request.credentialIssuerBaseUrl != launch.issuer.credentialIssuer ||
            launch.server.issuer !in launch.issuer.authorizationServerIssuers()) missingLaunch()
        BrowserClaim(snapshot, launch, stored.expiresAt)
    }

    private fun missingLaunch(): Nothing = throw ClientRequestException(
        "Start authorization through this wallet with PKCE and use the original client, redirect and verifier"
    )

    internal inner class BrowserClaim(
        private val snapshot: WalletIssuanceSessionRecord,
        val launch: IssuanceBinding.Browser,
        private val expiresAt: Long,
    ) {
        private var claimed = false

        // Executed after proof preparation. An approved challenge retry belongs to this same attempt.
        suspend fun beforeSubmission() = state.mutex.withLock {
            if (state.closed || expiresAt <= now()) missingLaunch()
            if (!claimed) {
                if (!replace(snapshot, record(snapshot.id, expiresAt, IssuanceBinding.Spent))) missingLaunch()
                claimed = true
            }
        }
    }

    suspend fun rememberSender(token: RequestTokenDetailedResult, sender: IssuanceBinding.Sender) {
        try {
            val now = now()
            val seconds = token.expiresIn ?: 1.hours.inWholeSeconds
            check(seconds in 1..((Long.MAX_VALUE - now) / 1000))
            save(record(id("sender", token.accessToken), now + seconds * 1000, sender))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw ClientStateConflictException("Token issued but sender binding could not be saved. Start a new authorization.")
        }
    }

    suspend fun sender(token: String): IssuanceBinding.Sender? = state.mutex.withLock {
        val stored = decode(read(id("sender", token)) ?: return@withLock null)
        val now = now()
        if (stored.forgottenAt(now)) return@withLock null
        if (stored.expiresAt <= now || stored.binding == IssuanceBinding.Spent) throw ClientStateConflictException("The DPoP token binding expired")
        stored.binding as IssuanceBinding.Sender
    }
}
