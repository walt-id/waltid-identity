package id.walt.openid4vp.conformance.testplans.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** The hosted suite persists the description on the plan, including when a run never uploads a report. */
internal fun JsonObject.withCiOrigin(env: Map<String, String>): JsonObject {
    if (env["GITHUB_REPOSITORY"] != "walt-id/waltid-identity") return this
    val source = env["WALT_CONFORMANCE_SOURCE"]?.takeIf { it.isNotBlank() } ?: return this
    val run = env.getValue("GITHUB_RUN_ID")
    val attempt = env.getValue("GITHUB_RUN_ATTEMPT")
    val sha = env.getValue("GITHUB_SHA")
    require(source.matches(Regex("main|branch|candidate:[A-Za-z0-9._+-]+:(main|branch)")))
    require(run.toLong() > 0 && attempt.toInt() > 0 && sha.matches(Regex("[a-f0-9]{40}")))

    val marker = "[walt-ci:$source:$run:$attempt:$sha]"
    val description = get("description")?.jsonPrimitive?.content.orEmpty()
    return JsonObject(this + ("description" to JsonPrimitive("$description $marker".trimStart())))
}
