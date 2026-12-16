package id.walt.commons.testing

import io.ktor.http.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.*
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.*
import java.net.ServerSocket
import java.util.Base64

/** Deterministic external login for issuer tests; authorization codes and PKCE stay with issuer2. */
class LocalOAuthIdentityProvider(private val registeredCallback: String? = null) : AutoCloseable {
    private val port = ServerSocket(0).use { it.localPort }
    val baseUrl = "http://127.0.0.1:$port"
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
                val state = call.request.queryParameters["state"]
                val decision = call.receiveParameters()["decision"]
                if (registeredCallback == null || call.request.queryParameters["redirect_uri"] != registeredCallback ||
                    state.isNullOrBlank() || decision !in setOf("allow", "deny")) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                call.respondRedirect(URLBuilder(registeredCallback).apply {
                    if (decision == "deny") parameters.append("error", "access_denied")
                    else parameters.append("code", "local-login")
                    parameters.append("state", state)
                }.buildString())
            }
            post("/token") {
                fun encoded(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
                val claims = """{"sub":"challenge-holder","given_name":"Jane","family_name":"Doe"}"""
                val idToken = "${encoded("""{"alg":"none"}""")}.${encoded(claims)}."
                call.respondText("""{"access_token":"local-idp-token","token_type":"Bearer","id_token":"$idToken"}""",
                    ContentType.Application.Json)
            }
        }
    }.start(wait = false)
    override fun close() { server.stop(0, 1_000) }
}
