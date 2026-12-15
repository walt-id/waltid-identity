package id.walt.openid4vci.resolvers

/** Looks up the issuer-registered error callback independently of the browser request. */
fun interface RegisteredRedirectUriResolver {
    fun resolve(clientId: String): String?
}
