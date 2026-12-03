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

    val id: String get() = "${Url(baseUrl).toString().trimEnd('/')}/v2/$servicePath/wallet-provider-api"

    private companion object {
        val SERVICE_PATH = Regex("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+){2}")
    }
}

@Serializable
sealed interface WalletDemoProviderChoice {
    @Serializable @SerialName("pending")
    data object Pending : WalletDemoProviderChoice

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
    private val readSession: (String) -> String? = { null },
    private val writeSession: (String, String?) -> Unit = { _, _ -> },
) {
    internal fun load(): WalletDemoProviderChoice? = read()?.let { Json.decodeFromString(it) }

    internal fun beginSetup() {
        if (load() == null) write(Json.encodeToString<WalletDemoProviderChoice>(WalletDemoProviderChoice.Pending))
    }

    internal fun loadForIssuance(hasPin: () -> Boolean): WalletDemoProviderChoice? {
        val choice = load()
        check(choice != WalletDemoProviderChoice.Pending && (choice != null || hasPin())) {
            "Open the wallet app and complete Wallet Provider setup before using this wallet."
        }
        return choice
    }

    internal fun providerFor(choice: WalletDemoProviderChoice?): WalletDemoProviderDescriptor? = when (choice) {
        is WalletDemoProviderChoice.Preset -> preset?.takeIf { it.id == choice.id }
        is WalletDemoProviderChoice.Custom -> choice.provider
        WalletDemoProviderChoice.Pending, WalletDemoProviderChoice.None, null -> null
    }

    internal fun choose(choice: WalletDemoProviderChoice, bearerToken: String) {
        val provider = providerFor(choice)
        check(choice == WalletDemoProviderChoice.None || provider != null) { "The Wallet Provider is no longer available." }
        if (provider != null) saveSession(provider, bearerToken)
        try {
            write(Json.encodeToString<WalletDemoProviderChoice>(choice))
        } catch (error: Exception) {
            if (provider != null) runCatching { writeSession(provider.id, null) }
            throw error
        }
    }

    internal fun session(provider: WalletDemoProviderDescriptor): String? = readSession(provider.id)

    internal fun saveSession(provider: WalletDemoProviderDescriptor, bearerToken: String) {
        val token = bearerToken.trim().takeIf(String::isNotEmpty)
        require(validWalletProviderSession(bearerToken)) {
            "Enter a valid bearer session token."
        }
        writeSession(provider.id, token)
    }

    internal fun clear() {
        val id = when (val choice = load()) {
            is WalletDemoProviderChoice.Preset -> choice.id
            is WalletDemoProviderChoice.Custom -> choice.provider.id
            WalletDemoProviderChoice.Pending, WalletDemoProviderChoice.None, null -> null
        }
        if (id != null) writeSession(id, null)
        if (read() != null) write(null)
    }

}

private val bearerSyntax = Regex("[a-zA-Z0-9._~+/-]+=*")

fun validWalletProviderSession(input: String): Boolean =
    input.trim().let { it.isEmpty() || (it.length <= 8192 && bearerSyntax.matches(it)) }

internal val DemoWalletConfig.walletProviderPreset: WalletDemoProviderDescriptor?
    get() = walletProviderDisplayName.trim().takeIf(String::isNotEmpty)?.let { name ->
        runCatching { WalletDemoProviderDescriptor(name, walletProviderBaseUrl.trim(), walletProviderServicePath.trim()) }.getOrNull()
    }

internal fun providerSessionAccount(walletId: String, providerId: String): String =
    "${walletId.length}:$walletId$providerId"

data class WalletDemoProviderSetup(
    val preset: WalletDemoProviderDescriptor?,
    val confirmedChoice: WalletDemoProviderChoice? = null,
)

/** Kept in memory only until the user confirms the complete wallet setup. */
class WalletDemoProviderDraft(
    val choice: WalletDemoProviderChoice = WalletDemoProviderChoice.None,
    val bearerToken: String = "",
)
