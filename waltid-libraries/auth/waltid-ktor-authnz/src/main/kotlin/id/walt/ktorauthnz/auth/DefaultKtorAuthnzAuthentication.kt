package id.walt.ktorauthnz.auth

import id.walt.ktorauthnz.tenants.authnzTenant
import id.walt.ktorauthnz.KtorAuthnzManager
import io.klogging.logger
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.response.*

/**
 * The authenticated caller: its login token, account and session (the session is unknown for foreign JWTs), and the
 * tenant it logged in to, if any.
 */
data class KtorAuthnzPrincipal(
    val token: String,
    val accountId: String,
    val sessionId: String?,
    val tenant: String? = null,
    /** When the login completed, if known - e.g. to ask for a fresh login before a sensitive change ([requireRecentLogin]). */
    val authenticatedAt: kotlin.time.Instant? = null,
    /** The methods the login used, in order (e.g. `email`, `totp`). */
    val methods: List<String> = emptyList(),
)

/**
 * The ktor-authnz [Authentication] provider: takes the token from the `ktor-authnz-auth` header, a Bearer
 * `Authorization` header, or the session cookie, validates it with the configured token handler, and sets a
 * [KtorAuthnzPrincipal].
 *
 * @see [ktorAuthnz]
 */
class DefaultKtorAuthnzAuthentication internal constructor(
    private val config: Config,
) : KtorAuthnzAuthenticationProvider(config) {

    val log = logger<DefaultKtorAuthnzAuthentication>()

    suspend fun fail(context: AuthenticationContext, cause: AuthenticationFailedCause) {
        log.debug { "Fail http request auth for: $cause" }
        context.challenge("ktor-authnz-challenge", cause) { challenge, call ->
            call.respond(HttpStatusCode.Unauthorized, "Unauthorized ($cause)")
            if (!challenge.completed && call.response.status() != null) {
                challenge.complete()
            }
        }
    }

    override suspend fun onAuthenticate(context: AuthenticationContext) {
        val call = context.call

        val token = call.getEffectiveRequestAuthToken()
        if (token == null) {
            log.debug { "Missing authentication token for request" }
            fail(context, AuthenticationFailedCause.NoCredentials)
            return
        }

        val principal = call.authenticateKtorAuthnzToken(token)?.let { config.validate(call, it) }

        if (principal == null) {
            log.debug { "Missing principal (Invalid Credentials) for request" }
            fail(context, AuthenticationFailedCause.InvalidCredentials)
            return
        }
        context.principal(name, principal)
    }

    /**
     * A configuration for the ktor-authnz authentication provider.
     */
    class Config internal constructor(name: String?) : AuthenticationProvider.Config(name) {
        internal var validate: suspend (io.ktor.server.application.ApplicationCall, KtorAuthnzPrincipal) -> Any? = { _, p -> p }

        /**
         * Checks or enriches an authenticated caller: return the principal to use (the given one, or your own), or
         * null to answer 401. Runs after the token was validated, e.g. to check the account is active or to meter use.
         */
        fun validate(block: suspend io.ktor.server.application.ApplicationCall.(KtorAuthnzPrincipal) -> Any?) {
            validate = { call, principal -> call.block(principal) }
        }
    }
}

private val tokenLog = logger("KtorAuthnzToken")

/**
 * The caller that [token] authenticates, as the ktor-authnz provider decides it: the configured token handler accepts
 * the token and, under a tenant scope ([authnzTenant]), it was issued for that tenant. Null otherwise, also if the
 * handler fails. For providers that take the token from elsewhere or combine ktor-authnz with other credentials.
 */
suspend fun io.ktor.server.application.ApplicationCall.authenticateKtorAuthnzToken(token: String): KtorAuthnzPrincipal? {
    val handler = KtorAuthnzManager.tokenHandler
    return runCatching {
        if (!handler.validateToken(token)) return@runCatching null
        val principal = KtorAuthnzPrincipal(
            token = token,
            accountId = handler.getTokenAccountId(token),
            sessionId = runCatching { handler.getTokenSessionId(token) }.getOrNull(),
            tenant = runCatching { handler.getTokenTenant(token) }.getOrNull(),
        ).let { p ->
            runCatching { handler.getTokenLogin(token) }.getOrNull()
                ?.let { p.copy(authenticatedAt = it.authenticatedAt, methods = it.methods) } ?: p
        }
        // Under a tenant scope, a login to another tenant (or to none) does not count.
        val tenant = authnzTenant
        if (tenant != null && principal.tenant != tenant) {
            tokenLog.debug { "Token is for tenant ${principal.tenant}, not $tenant" }
            return@runCatching null
        }
        principal
    }.getOrElse {
        tokenLog.debug { "Token rejected: ${it.message}" }
        null
    }
}

/**
 * Installs the ktor-authnz [Authentication] provider.
 */
fun AuthenticationConfig.ktorAuthnz(
    name: String? = null,
    configure: DefaultKtorAuthnzAuthentication.Config.() -> Unit = {},
) {
    val provider = DefaultKtorAuthnzAuthentication(DefaultKtorAuthnzAuthentication.Config(name).apply(configure))
    register(provider)
}
