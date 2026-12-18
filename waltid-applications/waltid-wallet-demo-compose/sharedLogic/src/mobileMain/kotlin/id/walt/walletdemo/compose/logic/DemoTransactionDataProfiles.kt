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
            requestTimeoutMillis = TRANSACTION_DATA_PROFILES_TIMEOUT_MS
            connectTimeoutMillis = TRANSACTION_DATA_PROFILES_TIMEOUT_MS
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

private const val TRANSACTION_DATA_PROFILES_TIMEOUT_MS = 3_000L
