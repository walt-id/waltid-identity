package id.walt.issuer2.web.plugins

import id.walt.commons.web.plugins.accessLogMessage
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.sse.*
import org.slf4j.event.Level
import kotlin.uuid.Uuid

fun Application.configureMonitoring() {
    install(CallId) {
        header(HttpHeaders.XRequestId)
        generate { Uuid.random().toString() }
    }
    install(CallLogging) {
        level = Level.INFO
        format { it.accessLogMessage(it.processingTimeMillis()) }
        callIdMdc("call-id")
    }
    install(SSE)
}
