package id.walt.commons.testing

import io.ktor.http.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.*
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.*
import java.net.ServerSocket
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import id.walt.commons.auth.ExternalIdTokenTrust
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Deterministic external login for issuer tests; authorization codes and PKCE stay with issuer2. */
class LocalOAuthIdentityProvider(private val registeredCallback: String? = null) : AutoCloseable {
    private data class Login(val clientId: String, val nonce: String?)
    private val pendingLogins = ConcurrentHashMap<String, Login>()
    private val port = ServerSocket(0).use { it.localPort }
    val baseUrl = "http://127.0.0.1:$port"
    private val signingKey = RSAKeyGenerator(2048).keyID("test").generate()
    private val otherKey by lazy { RSAKeyGenerator(2048).keyID("test").generate() }
    val trust = ExternalIdTokenTrust(baseUrl, JWKSet(signingKey.toPublicJWK()).toString())

    enum class InvalidToken {
        EXPIRED, WRONG_ISSUER, WRONG_AUDIENCE, ADDITIONAL_AUDIENCE, WRONG_AUTHORIZED_PARTY,
        MISSING_SUBJECT, BLANK_SUBJECT, BAD_SIGNATURE, UNSIGNED, WRONG_ALGORITHM, MISSING_EXPIRATION, FUTURE_ISSUED,
    }

    @Volatile
    var invalidToken: InvalidToken? = null

    fun issueIdToken(clientId: String = "issuer", nonce: String? = null): String {
        val fault = invalidToken
        val now = System.currentTimeMillis()
        val claims = JWTClaimsSet.Builder()
            .issuer(if (fault == InvalidToken.WRONG_ISSUER) "$baseUrl/other" else baseUrl)
            .audience(when (fault) {
                InvalidToken.WRONG_AUDIENCE -> listOf("other")
                InvalidToken.ADDITIONAL_AUDIENCE -> listOf(clientId, "other")
                else -> listOf(clientId)
            })
            .issueTime(Date(if (fault == InvalidToken.FUTURE_ISSUED) now + 60_000 else now))
            .claim("given_name", "Jane").claim("family_name", "Doe")
            .apply {
                if (fault != InvalidToken.MISSING_EXPIRATION) {
                    expirationTime(Date(now + if (fault == InvalidToken.EXPIRED) -60_000 else 300_000))
                }
                if (fault != InvalidToken.MISSING_SUBJECT) subject(if (fault == InvalidToken.BLANK_SUBJECT) " " else "challenge-holder")
                if (fault == InvalidToken.WRONG_AUTHORIZED_PARTY) claim("azp", "other")
                if (nonce != null) claim("nonce", nonce)
            }.build()
        if (fault == InvalidToken.UNSIGNED) return com.nimbusds.jwt.PlainJWT(claims).serialize()
        val alg = if (fault == InvalidToken.WRONG_ALGORITHM) JWSAlgorithm.RS512 else JWSAlgorithm.RS256
        return SignedJWT(JWSHeader.Builder(alg).keyID(signingKey.keyID).build(), claims).apply {
            sign(RSASSASigner(if (fault == InvalidToken.BAD_SIGNATURE) otherKey else signingKey))
        }.serialize()
    }

    private val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
        routing {
            get("/authorize") {
                if (registeredCallback != null) {
                    if (call.parameters["redirect_uri"] != registeredCallback) {
                        call.respond(HttpStatusCode.BadRequest)
                    } else {
                        call.respondText("""<form method="post"><button type="submit" name="decision" value="allow">Allow</button>
                            <button type="submit" name="decision" value="deny">Cancel</button></form>""", ContentType.Text.Html)
                    }
                    return@get
                }
                call.respondRedirect(URLBuilder(requireNotNull(call.parameters["redirect_uri"])).apply {
                    parameters.append("code", "local-login")
                    parameters.append("state", requireNotNull(call.parameters["state"]))
                }.buildString())
            }
            post("/authorize") {
                val query = call.request.queryParameters
                val state = query["state"]
                val clientId = query["client_id"]
                val decision = call.receiveParameters()["decision"]
                if (registeredCallback == null || query["redirect_uri"] != registeredCallback || clientId.isNullOrBlank() ||
                    state.isNullOrBlank() || decision !in setOf("allow", "deny")) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                call.respondRedirect(URLBuilder(registeredCallback).apply {
                    if (decision == "deny") parameters.append("error", "access_denied")
                    else {
                        val code = UUID.randomUUID().toString()
                        pendingLogins[code] = Login(clientId, query["nonce"])
                        parameters.append("code", code)
                    }
                    parameters.append("state", state)
                }.buildString())
            }
            post("/token") {
                val idToken = if (registeredCallback == null) issueIdToken() else {
                    val login = call.receiveParameters()["code"]?.let(pendingLogins::remove)
                    if (login == null) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    }
                    issueIdToken(login.clientId, login.nonce)
                }
                call.respondText("""{"access_token":"local-idp-token","token_type":"Bearer","id_token":"$idToken"}""",
                    ContentType.Application.Json)
            }
        }
    }.start(wait = false)
    override fun close() { server.stop(0, 1_000) }
}
