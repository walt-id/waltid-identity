package id.walt.commons.testing

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IssuerReplicaLogTest {
    @Test
    fun `retain the server log only when the parent assertion fails`() = runBlocking {
        val location = Files.createTempFile("replica-log-location", ".txt")
        fun log() = Path.of(Files.readString(location))
        try {
            withIssuerReplica(IssuerReplicaLogTest::class.java, listOf(location.toString())) {}
            assertFalse(Files.exists(log()))

            val assertion = AssertionError("Unexpected token response")
            val failure = assertFailsWith<AssertionError> {
                withIssuerReplica(IssuerReplicaLogTest::class.java, listOf(location.toString())) { throw assertion }
            }
            assertSame(assertion, failure)
            assertEquals("Replica stopped", Files.readString(log()).trim())
            assertTrue(log().parent.toFile().deleteRecursively())
        } finally {
            Files.deleteIfExists(location)
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val ready = Path.of(args[0])
            Files.writeString(Path.of(args[1]), ready.resolveSibling("server.log").toString())
            Files.createFile(ready)
            System.`in`.read()
            println("Replica stopped")
        }
    }
}
