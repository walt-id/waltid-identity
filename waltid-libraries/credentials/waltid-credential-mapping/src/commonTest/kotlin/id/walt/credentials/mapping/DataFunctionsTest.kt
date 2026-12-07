package id.walt.credentials.mapping

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

class DataFunctionsTest {
    @Test
    fun ebsiTimestampsUseWholeUtcSeconds() = runTest {
        for (input in listOf("2026-09-01T12:00:00Z", "2026-09-01T12:00:00.987Z")) {
            val clock = object : Clock { override fun now() = Instant.parse(input) }
            val evaluator = MappingExpressionEvaluator(mappingDataFunctions(clock))
            assertEquals(JsonPrimitive("2026-09-01T12:00:00Z"), evaluator.evaluate("<timestamp-ebsi>"))
            assertEquals(JsonPrimitive("2026-09-02T12:00:00Z"), evaluator.evaluate("<timestamp-ebsi-in:1d>"))
        }
    }
}
