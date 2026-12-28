package id.walt.commons.web.plugins

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path

private const val EXTERNAL_LOGIN = "/external_login/"

/** Omit query strings and redirect targets. Issuer2 also carries the authorization request in the path. */
fun ApplicationCall.accessLogMessage(durationMillis: Long): String {
    val path = request.path()
    val login = path.indexOf(EXTERNAL_LOGIN)
    val safePath = if (login < 0) path else path.take(login + EXTERNAL_LOGIN.length) + "[redacted]"
    return "${response.status()}: ${request.httpMethod.value} $safePath in $durationMillis ms"
}
