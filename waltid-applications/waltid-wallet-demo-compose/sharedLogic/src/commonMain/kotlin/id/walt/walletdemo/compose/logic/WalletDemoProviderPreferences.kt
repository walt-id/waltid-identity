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
        require(url != null && url.host.isNotBlank() && baseUrl.substringAfter("://", "").trimEnd('/').isNotEmpty() &&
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
sealed interface WalletDemoProviderChoice {
    @Serializable @SerialName("pending")
    data object Pending : WalletDemoProviderChoice

    @Serializable @SerialName("editing")
    data class Editing(val choice: WalletDemoProviderChoice) : WalletDemoProviderChoice

    // Durable across a pending signing-key operation, but never usable for issuance.
    @Serializable @SerialName("staged")
    data class Staged(val choice: WalletDemoProviderChoice) : WalletDemoProviderChoice

    data object Unreadable : WalletDemoProviderChoice

    @Serializable @SerialName("none")
    data object None : WalletDemoProviderChoice

    @Serializable @SerialName("preset")
    data class Preset(val id: String) : WalletDemoProviderChoice

    @Serializable @SerialName("custom")
    data class Custom(val provider: WalletDemoProviderDescriptor) : WalletDemoProviderChoice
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
    internal fun load(): WalletDemoProviderChoice? = read()?.let {
        try {
            Json.decodeFromString<WalletDemoProviderChoice>(it)
        } catch (_: IllegalArgumentException) {
            WalletDemoProviderChoice.Unreadable
        }
    }

    private fun save(choice: WalletDemoProviderChoice) = write(Json.encodeToString(choice))

    internal fun beginSetup() {
        if (load() == null) save(WalletDemoProviderChoice.Pending)
    }

    internal fun setup(choice: WalletDemoProviderChoice?) = WalletDemoProviderSetup(
        preset, when (choice) {
            is WalletDemoProviderChoice.Editing -> choice.choice
            is WalletDemoProviderChoice.Staged -> choice.choice
            else -> null
        }, invalidPreset,
    )

    internal fun needsRepair(choice: WalletDemoProviderChoice?): Boolean =
        choice != null && choice != WalletDemoProviderChoice.None && providerFor(choice) == null

    internal fun loadForIssuance(hasPin: () -> Boolean): WalletDemoProviderChoice? {
        val choice = load()
        check(choice != WalletDemoProviderChoice.Pending && choice !is WalletDemoProviderChoice.Editing &&
            choice !is WalletDemoProviderChoice.Staged &&
            (choice != null || hasPin())) {
            "Open the wallet app and complete Wallet Provider setup before using this wallet."
        }
        check(!needsRepair(choice)) { "Open Settings → Wallet Provider to confirm the destination before receiving." }
        return choice
    }

    internal fun providerFor(choice: WalletDemoProviderChoice?): WalletDemoProviderDescriptor? = when (choice) {
        is WalletDemoProviderChoice.Preset -> preset?.takeIf { it.id == choice.id }
        is WalletDemoProviderChoice.Custom -> choice.provider
        else -> null
    }

    // Only stage after the session write succeeds. A crash before that point requires confirmation.
    internal fun edit(choice: WalletDemoProviderChoice) {
        require(choice == WalletDemoProviderChoice.None || providerFor(choice) != null)
        save(WalletDemoProviderChoice.Editing(choice))
        writeSession(null)
    }

    internal fun stage(choice: WalletDemoProviderChoice, bearerToken: String) {
        require(validWalletProviderSession(bearerToken))
        edit(choice)
        providerFor(choice)?.let { saveSession(it, bearerToken) }
        save(WalletDemoProviderChoice.Staged(choice))
    }

    internal fun finishSetup(): WalletDemoProviderChoice? {
        val current = load()
        if (current !is WalletDemoProviderChoice.Staged) return current
        return current.choice.also(::save)
    }

    internal fun repair(choice: WalletDemoProviderChoice, bearerToken: String) {
        check(needsRepair(load()))
        stage(choice, bearerToken)
        finishSetup()
    }

    // One protected slot per wallet makes reset possible even when its public choice is unreadable.
    @Serializable
    private class Session(val destination: String, val token: String)

    internal fun session(provider: WalletDemoProviderDescriptor): String? {
        val stored = readSession() ?: return null
        val session = Json.decodeFromString<Session>(stored)
        return session.token.takeIf { session.destination == provider.id }
    }

    internal fun saveSession(provider: WalletDemoProviderDescriptor, bearerToken: String) {
        val token = bearerToken.trim().takeIf(String::isNotEmpty)
        require(validWalletProviderSession(bearerToken)) {
            "Enter a valid bearer session token."
        }
        writeSession(token?.let { Json.encodeToString(Session(provider.id, it)) })
    }

    internal fun clear() {
        writeSession(null)
        write(null)
    }
}

private val bearerSyntax = Regex("[a-zA-Z0-9._~+/-]+=*")

fun validWalletProviderSession(input: String): Boolean =
    input.trim().let { it.isEmpty() || (it.length <= 8192 && bearerSyntax.matches(it)) }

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
