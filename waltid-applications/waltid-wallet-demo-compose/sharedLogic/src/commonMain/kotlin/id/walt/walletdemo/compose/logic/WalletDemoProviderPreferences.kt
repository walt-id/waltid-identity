package id.walt.walletdemo.compose.logic

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class WalletDemoProviderDescriptor(val displayName: String, val baseUrl: String, val servicePath: String) {
    init {
        require(displayName.isNotBlank() && displayName.length <= 100 && displayName.none(Char::isISOControl)) {
            "Enter a Wallet Provider display name."
        }
        val url = runCatching { Url(baseUrl) }.getOrNull()
        val loopback = url?.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")
        val authority = baseUrl.substringAfter("://", "").trimEnd('/')
        // Ignore colons inside a bracketed IPv6 host. Ktor treats an explicit zero like an omitted port.
        val hostAndPort = authority.substringAfterLast(']')
        val port = hostAndPort.takeIf { ':' in it }?.substringAfter(':')
        require(url != null && url.host.isNotBlank() && authority.isNotEmpty() &&
            (port == null || (port.all { it in '0'..'9' } && (port.toIntOrNull() ?: 0) in 1..65535)) &&
            (url.protocol == URLProtocol.HTTPS || (url.protocol == URLProtocol.HTTP && loopback)) &&
            url.encodedPath in setOf("", "/") && baseUrl.none { it in "@?#%\\\\" || it.isWhitespace() || it.isISOControl() }) {
            "Enter the Wallet Provider's HTTPS origin without a path, query, or credentials."
        }
        require(servicePath.length <= 255 && SERVICE_PATH.matches(servicePath)) {
            "Enter the service path as organization.tenant.service."
        }
    }

    val destination: String get() = "$baseUrl · $servicePath"
    val id: String get() = "${Url(baseUrl).toString().trimEnd('/')}/v2/$servicePath/wallet-provider-api"

    private companion object {
        val SERVICE_PATH = Regex("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+){2}")
    }
}

@Serializable
sealed interface WalletDemoProviderRecord {
    @Serializable @SerialName("resetting")
    data object Resetting : WalletDemoProviderRecord

    @Serializable @SerialName("pending")
    data object Pending : WalletDemoProviderRecord

    @Serializable @SerialName("editing")
    data class Editing(val choice: WalletDemoProviderChoice) : WalletDemoProviderRecord

    // Durable across a pending signing-key operation, but never usable for issuance.
    @Serializable @SerialName("staged")
    data class Staged(val choice: WalletDemoProviderChoice) : WalletDemoProviderRecord

    data object Unreadable : WalletDemoProviderRecord

    val isSetup: Boolean get() = this == Pending || this is Editing || this is Staged
}

@Serializable
sealed interface WalletDemoProviderChoice : WalletDemoProviderRecord {
    @Serializable @SerialName("none")
    data object None : WalletDemoProviderChoice

    @Serializable @SerialName("preset")
    data class Preset(val id: String) : WalletDemoProviderChoice

    @Serializable @SerialName("custom")
    data class Custom(val provider: WalletDemoProviderDescriptor) : WalletDemoProviderChoice
}

/** Only these local setup instructions may be shown directly by the Credential Manager host. */
class WalletDemoProviderActionRequired private constructor(val instruction: String) : IllegalStateException(instruction) {
    internal companion object {
        fun finishReset() = WalletDemoProviderActionRequired("Open the wallet app to finish resetting the wallet.")
        fun completeSetup() = WalletDemoProviderActionRequired(
            "Open the wallet app and complete Wallet Provider setup before using this wallet.",
        )
        fun replaceSession() = WalletDemoProviderActionRequired(
            "Open Settings → Wallet Provider and enter a new session token.",
        )
        fun confirmDestination() = WalletDemoProviderActionRequired(
            "Open Settings → Wallet Provider to confirm the destination before receiving.",
        )
    }
}

/** The choice contains public routing settings. The platform supplies the separate secure session store. */
class WalletDemoProviderPreferences internal constructor(
    internal val preset: WalletDemoProviderDescriptor?,
    private val read: () -> String?,
    private val write: (String?) -> Unit,
    private val readSession: () -> String? = { null },
    private val writeSession: (String?) -> Unit = {},
    private val invalidPreset: Boolean = false,
) {
    internal fun load(): WalletDemoProviderRecord? = read()?.let {
        try {
            Json.decodeFromString<WalletDemoProviderRecord>(it)
        } catch (_: IllegalArgumentException) {
            WalletDemoProviderRecord.Unreadable
        }
    }

    private fun save(choice: WalletDemoProviderRecord) = write(Json.encodeToString(choice))

    internal fun beginSetup() {
        if (load() == null) save(WalletDemoProviderRecord.Pending)
    }

    internal fun setup(choice: WalletDemoProviderRecord?) = WalletDemoProviderSetup(
        preset, when (choice) {
            is WalletDemoProviderRecord.Editing -> choice.choice
            is WalletDemoProviderRecord.Staged -> choice.choice
            else -> null
        }, invalidPreset,
    )

    internal fun needsRepair(choice: WalletDemoProviderRecord?): Boolean =
        choice != WalletDemoProviderRecord.Resetting && choice != WalletDemoProviderChoice.None && providerFor(choice) == null

    private fun requireResetComplete(record: WalletDemoProviderRecord? = load()) {
        if (record == WalletDemoProviderRecord.Resetting) throw WalletDemoProviderActionRequired.finishReset()
    }

    /** Local recovery is available during provider repair, but cannot race a wallet reset. */
    fun checkWalletAccess() = requireResetComplete()

    /** Only an explicit opt-out permits issuance without a provider. */
    fun providerForIssuance(): WalletDemoProviderDescriptor? {
        val choice = load()
        requireResetComplete(choice)
        if (choice == null || choice.isSetup) throw WalletDemoProviderActionRequired.completeSetup()
        if (choice == WalletDemoProviderChoice.None) return null
        return providerFor(choice) ?: throw WalletDemoProviderActionRequired.confirmDestination()
    }

    fun checkIssuanceSetup() {
        providerForIssuance()?.let(::session)
    }

    internal fun providerFor(choice: WalletDemoProviderRecord?): WalletDemoProviderDescriptor? = when (choice) {
        is WalletDemoProviderChoice.Preset -> preset?.takeIf { it.id == choice.id }
        is WalletDemoProviderChoice.Custom -> choice.provider
        else -> null
    }

    // Only stage after the session write succeeds. A crash before that point requires confirmation.
    internal fun edit(choice: WalletDemoProviderChoice) {
        requireResetComplete()
        require(choice == WalletDemoProviderChoice.None || providerFor(choice) != null)
        save(WalletDemoProviderRecord.Editing(choice))
        writeSession(null)
    }

    internal fun stage(choice: WalletDemoProviderChoice, bearerToken: String) {
        require(validWalletProviderSession(bearerToken))
        edit(choice)
        providerFor(choice)?.let { saveSession(it, bearerToken) }
        save(WalletDemoProviderRecord.Staged(choice))
    }

    // The signing identity is absent again. Keep the public draft, but never reuse an abandoned session.
    internal fun discardStagedSession() {
        val staged = load() as? WalletDemoProviderRecord.Staged ?: return
        writeSession(null)
        save(WalletDemoProviderRecord.Editing(staged.choice))
    }

    internal fun finishSetup(): WalletDemoProviderRecord? {
        val current = load()
        if (current !is WalletDemoProviderRecord.Staged) return current
        return current.choice.also(::save)
    }

    internal fun repair(choice: WalletDemoProviderChoice, bearerToken: String) {
        check(needsRepair(load()))
        stage(choice, bearerToken)
        finishSetup()
    }

    // One protected slot per wallet makes reset possible even when its public choice is unreadable.
    @Serializable
    private class Session(val destination: String, val token: String?)

    internal fun session(provider: WalletDemoProviderDescriptor): String? {
        if (providerForIssuance()?.id != provider.id) throw WalletDemoProviderActionRequired.confirmDestination()
        val session = try {
            readSession()?.let { Json.decodeFromString<Session>(it) }
        } catch (_: IllegalArgumentException) {
            // A decoding exception can include the protected record.
            null
        }
        if (session == null || session.destination != provider.id || (session.token != null && !validBearerToken(session.token))) {
            throw WalletDemoProviderActionRequired.replaceSession()
        }
        return session.token
    }

    internal fun saveSession(provider: WalletDemoProviderDescriptor, bearerToken: String) {
        requireResetComplete()
        val token = bearerToken.trim().takeIf(String::isNotEmpty)
        require(validWalletProviderSession(bearerToken)) {
            "Enter a valid bearer session token."
        }
        // An explicitly empty session allows anonymous requests. Lost storage must stop the request.
        writeSession(Json.encodeToString(Session(provider.id, token)))
    }

    // A busy store guarantees deletion never started. Only then can we restore the exact prior record.
    internal fun beginReset(): () -> Unit {
        val previous = read()
        save(WalletDemoProviderRecord.Resetting)
        return { write(previous) }
    }

    internal fun finishReset(clearPin: () -> Unit) {
        check(load() == WalletDemoProviderRecord.Resetting)
        writeSession(null)
        clearPin()
        write(null)
    }
}

private val bearerSyntax = Regex("[a-zA-Z0-9._~+/-]+=*")

private fun validBearerToken(token: String) = token.length <= 8192 && bearerSyntax.matches(token)

fun validWalletProviderSession(input: String): Boolean =
    input.trim().let { it.isEmpty() || validBearerToken(it) }

internal val DemoWalletConfig.walletProviderPreset: WalletDemoProviderDescriptor?
    get() = walletProviderDisplayName.trim().takeIf(String::isNotEmpty)?.let { name ->
        runCatching { WalletDemoProviderDescriptor(name, walletProviderBaseUrl.trim(), walletProviderServicePath.trim()) }.getOrNull()
    }

internal val DemoWalletConfig.invalidWalletProviderPreset: Boolean
    get() = walletProviderPreset == null &&
        listOf(walletProviderDisplayName, walletProviderBaseUrl, walletProviderServicePath).any { it.isNotBlank() }

data class WalletDemoProviderSetup(
    val preset: WalletDemoProviderDescriptor?,
    val draft: WalletDemoProviderChoice? = null,
    val invalidPreset: Boolean = false,
)

/** Kept in memory only until the user confirms the complete wallet setup. */
class WalletDemoProviderDraft(
    val choice: WalletDemoProviderChoice = WalletDemoProviderChoice.None,
    val bearerToken: String = "",
)
