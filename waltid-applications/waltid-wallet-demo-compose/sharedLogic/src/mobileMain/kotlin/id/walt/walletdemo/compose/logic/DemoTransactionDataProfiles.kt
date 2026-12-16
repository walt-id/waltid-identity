package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.MobileWalletTransactionDataProfile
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

internal data class DemoTransactionDataProfilesResult(
    val profiles: List<MobileWalletTransactionDataProfile>,
    val warning: String? = null,
)

internal suspend fun DemoWalletConfig.resolveDemoTransactionDataProfiles(
    loadProfiles: suspend (String) -> List<MobileWalletTransactionDataProfile> = ::fetchTransactionDataProfiles,
): DemoTransactionDataProfilesResult {
    val url = transactionDataProfilesUrl.trim()
    if (url.isEmpty()) {
        return transactionDataProfilesUnavailable("transactionDataProfiles.url is not configured")
    }

    return try {
        DemoTransactionDataProfilesResult(profiles = loadProfiles(url))
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        transactionDataProfilesUnavailable(error.message ?: error::class.simpleName.orEmpty())
    }
}

private suspend fun fetchTransactionDataProfiles(url: String) =
    transactionDataProfilesClient.use { client ->
        client.get(url).body<List<TransactionDataProfileDto>>().map {
            MobileWalletTransactionDataProfile(
                type = it.type,
                displayName = it.displayName,
                fields = it.fields,
            )
        }
    }.takeIf { it.isNotEmpty() } ?: error("No transaction data profiles returned from $url")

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
private data class TransactionDataProfileDto(
    val type: String,
    val displayName: String,
    val fields: List<String> = emptyList(),
)

// Loading profiles is part of cold startup, which can suspend networking on busy simulators.
private val TRANSACTION_DATA_PROFILES_TIMEOUT = 30.seconds
