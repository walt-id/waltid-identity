package id.walt.commons.persistence

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class InMemoryPersistenceTest {

    @Test
    fun absoluteDeadlineIsCheckedAfterMatchingTheExpectedValue() {
        var now = Clock.System.now()
        val clock = object : Clock { override fun now() = now }
        val deadline = now + 5.minutes
        // Model a comparison that started in time and finished exactly at the deadline.
        val current = object {
            override fun equals(other: Any?): Boolean { now = deadline; return true }
            override fun hashCode() = 0
        }
        val store = InMemoryPersistence<Any>("grant", 60.minutes, clock = clock)
        store["claimed"] = current
        assertFalse(store.compareAndSetUntil("claimed", Any(), "active", deadline, deadline + 60.minutes))
        assertTrue(store["claimed"] === current)

        assertTrue(store.compareAndSetUntil("new", null, "claimed", null, now + 5.minutes))
        now += 5.minutes
        assertNull(store["new"])
    }

    @Test
    fun `per-entry TTL overrides default expiration`() {
        val timeSource = TestTimeSource()
        val persistence = InMemoryPersistence<String>("test", 5.minutes, timeSource)
        persistence["default"] = "default-value"
        persistence.set("extended", "extended-value", 30.minutes)
        persistence.listAdd("extended-list", "list-value", 30.minutes)

        timeSource += 6.minutes

        assertNull(persistence["default"])
        assertEquals("extended-value", persistence["extended"])
        assertEquals(1, persistence.listSize("extended-list"))

        timeSource += 24.minutes

        assertNull(persistence["extended"])
        assertEquals(0, persistence.listSize("extended-list"))
        assertFalse("extended" in persistence)
    }

    @Test
    fun `retention extends atomically without shortening existing expiry`() {
        val time = TestTimeSource()
        val persistence = InMemoryPersistence<String>("retention", 5.minutes, time)
        persistence["key"] = "private-key"
        kotlin.test.assertTrue(persistence.retainForAtLeast("key", 30.minutes))
        kotlin.test.assertTrue(persistence.retainForAtLeast("key", 1.minutes))
        time += 6.minutes
        assertEquals("private-key", persistence["key"])
        time += 24.minutes
        assertNull(persistence["key"])
        assertFalse(persistence.retainForAtLeast("key", 30.minutes))
    }

    @Test
    fun `scans prune multiple expired entries safely`() {
        val timeSource = TestTimeSource()
        val persistence = InMemoryPersistence<String>("test", 1.minutes, timeSource)
        persistence["one"] = "one"
        persistence["two"] = "two"
        timeSource += 2.minutes

        assertEquals(emptySet(), persistence.listAllKeys())
        assertEquals(emptyList(), persistence.getAll().toList())
    }
}
