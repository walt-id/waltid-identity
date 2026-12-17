package id.walt.openid4vci.resolvers

/** Resolve the presented client's PAR error callback in the current issuer context, independently of browser input. */
fun interface RegisteredRedirectUriResolver {
    suspend fun resolve(clientId: String): RegisteredRedirectUri?
}

/** Both values come from the same issuer registration, even when a provider serves multiple issuers. */
data class RegisteredRedirectUri(val uri: String, val issuer: String)
