package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.walletdemo.transactions.demoTransactionProfiles
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

internal class DemoTransactionDataProfiles(private val config: DemoWalletConfig) {
    var warning: String? = null
        private set

    suspend fun load(): List<TransactionDataProfile> =
        config.resolveDemoTransactionDataProfiles().also { warning = it.warning }.let { result ->
            check(result.warning == null) { requireNotNull(result.warning) }
            result.profiles
        }
}

internal data class DemoTransactionDataProfilesResult(
    val profiles: List<TransactionDataProfile>,
    val warning: String? = null,
)

internal suspend fun DemoWalletConfig.resolveDemoTransactionDataProfiles(
    loadProfiles: suspend (String) -> Set<String> = ::fetchTransactionDataProfiles,
): DemoTransactionDataProfilesResult {
    val url = transactionDataProfilesUrl.trim()
    if (url.isEmpty()) {
        return transactionDataProfilesUnavailable("transactionDataProfiles.url is not configured")
    }

    return try {
        val profiles = demoTransactionProfiles(loadProfiles(url))
        check(profiles.isNotEmpty()) { "No supported transaction data profiles" }
        DemoTransactionDataProfilesResult(profiles = profiles)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        transactionDataProfilesUnavailable(error.message ?: error::class.simpleName.orEmpty())
    }
}

private suspend fun fetchTransactionDataProfiles(url: String) =
    transactionDataProfilesClient.use { client ->
        client.get(url).body<List<TransactionDataProfileDto>>().mapTo(mutableSetOf()) { it.type }
    }

private fun transactionDataProfilesUnavailable(reason: String): DemoTransactionDataProfilesResult {
    println("Transaction data profiles unavailable: $reason")
    return DemoTransactionDataProfilesResult(
        profiles = emptyList(),
        warning = "Transaction data profiles could not be loaded; transaction-data presentation requests will be rejected.",
    )
}

private val transactionDataProfilesClient: HttpClient
    get() = HttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = TRANSACTION_DATA_PROFILES_TIMEOUT.inWholeMilliseconds
            connectTimeoutMillis = TRANSACTION_DATA_PROFILES_TIMEOUT.inWholeMilliseconds
        }
        install(ContentNegotiation) {
            json(
                Json {
                    ignoreUnknownKeys = true
                    encodeDefaults = false
                }
            )
        }
    }

@Serializable
private data class TransactionDataProfileDto(val type: String)

// Profiles load only for transaction-data requests; failures remain retryable.
private val TRANSACTION_DATA_PROFILES_TIMEOUT = 30.seconds
