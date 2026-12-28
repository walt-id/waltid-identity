package id.walt.trust.fetcher

/**
 * Describes trust source URLs for logs and error texts without what can carry a credential: a publisher URL may be
 * signed in its query, or hold a user and password. What remains still tells an operator where the list comes from.
 */
object SourceUrlRedaction {

    private val absoluteUrl = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*)://([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$""")

    /** Finds URLs in free text. Ends only at whitespace, quotes or angle brackets, so no part of a query is left behind. */
    private val urlInText = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")

    private const val TRAILING_PUNCTUATION = ".,;:)]}"

    /** Replaces the query of a URL. */
    const val QUERY_REMOVED = "?…"

    /** Stands for a value that is not an absolute URL. */
    const val NOT_A_URL = "<not an absolute URL>"

    /**
     * [url] as `scheme://host[:port]/path`: user information, query and fragment are removed, and a removed query is
     * marked with [QUERY_REMOVED]. A value that is not an absolute URL gives [NOT_A_URL].
     */
    fun describe(url: String): String {
        val match = absoluteUrl.matchEntire(url.trim()) ?: return NOT_A_URL
        val (scheme, authority, path, query) = match.destructured
        val host = authority.substringAfterLast('@')
        return "$scheme://$host$path" + if (query.length > 1) QUERY_REMOVED else ""
    }

    /** [text] with every URL in it replaced by its [describe]. */
    fun redactUrlsIn(text: String): String = urlInText.replace(text) { found ->
        // A URL at the end of a sentence or in brackets: keep the punctuation, it is not part of the URL.
        val url = found.value.trimEnd { it in TRAILING_PUNCTUATION }
        describe(url) + found.value.substring(url.length)
    }
}
