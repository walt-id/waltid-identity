package id.walt.webdatafetching

data class DataFetchingException(override val message: String, override val cause: Throwable?) : IllegalArgumentException(message, cause) {
    /** Present when the configured success policy rejected an HTTP status. */
    val statusCode: Int? get() = (cause as? RejectedStatus)?.code

    @PublishedApi
    internal constructor(statusCode: Int) : this("The server returned HTTP $statusCode", RejectedStatus(statusCode))

    private class RejectedStatus(val code: Int) : Exception()
}
