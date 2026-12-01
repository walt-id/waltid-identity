import id.walt.wallet2.handlers.GenerateAuthorizationUrlRequest
import io.ktor.http.Url

class ReleasedAuthorizationUrlRequestClient {
    fun createWithExplicitArguments(): GenerateAuthorizationUrlRequest =
        GenerateAuthorizationUrlRequest(
            Url("https://issuer.example/offer"),
            null,
            "explicit-client",
            Url("openid://callback"),
            false,
            true,
        )

    fun createWithDefaultArguments(): GenerateAuthorizationUrlRequest =
        GenerateAuthorizationUrlRequest(offerUrl = Url("https://issuer.example/offer"), useScope = true)

    fun copyWithExplicitArguments(request: GenerateAuthorizationUrlRequest): GenerateAuthorizationUrlRequest =
        request.copy(
            request.offerUrl,
            request.offerJson,
            "explicit-copy",
            request.redirectUri,
            request.usePkce,
            request.useScope,
        )

    fun copyWithDefaultArguments(request: GenerateAuthorizationUrlRequest): GenerateAuthorizationUrlRequest =
        request.copy(clientId = "default-copy")
}
