package id.walt.credentials.status

/** Transport observations carry no list URLs, credential identifiers or status indices. */
enum class TokenStatusListFetchResult { Fetched, Failed, Interrupted }

fun interface TokenStatusListFetchObserver {
    /** Reserve evidence before contacting the aggregate endpoint. */
    suspend fun begin(): suspend (TokenStatusListFetchResult) -> Unit
}
