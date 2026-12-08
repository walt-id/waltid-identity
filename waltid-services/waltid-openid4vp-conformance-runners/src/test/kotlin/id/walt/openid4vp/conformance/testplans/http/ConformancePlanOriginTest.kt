package id.walt.openid4vp.conformance.testplans.http

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ConformancePlanOriginTest {
    private val sha = "a".repeat(40)
    private val env = mapOf(
        "GITHUB_REPOSITORY" to "walt-id/waltid-identity",
        "GITHUB_RUN_ID" to "123",
        "GITHUB_RUN_ATTEMPT" to "2",
        "GITHUB_SHA" to sha,
    )

    @Test
    fun recordsTheExactAttemptAndPreservesThePlanConfiguration() {
        val plan = buildJsonObject {
            put("description", "Wallet")
            put("alias", "wallet")
        }
        for (source in listOf("branch", "main", "candidate:1.3.0:main", "candidate:1.3.1:branch")) {
            val tagged = plan.withCiOrigin(env + ("WALT_CONFORMANCE_SOURCE" to source))
            assertEquals("Wallet [walt-ci:$source:123:2:$sha]", tagged.getValue("description").jsonPrimitive.content)
            assertEquals(plan["alias"], tagged["alias"])
        }
    }

    @Test
    fun leavesLocalAndUnclassifiedPlansAlone() {
        val plan = buildJsonObject {}
        assertSame(plan, plan.withCiOrigin(emptyMap()))
        assertSame(plan, plan.withCiOrigin(env))
    }
}
