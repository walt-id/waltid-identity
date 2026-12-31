package id.walt.scim

import id.walt.scim.audit.ScimAuditRecord
import id.walt.scim.audit.ScimAuditSink
import id.walt.scim.engine.ScimEngine
import id.walt.scim.errors.ScimException
import id.walt.scim.lifecycle.ScimLifecycleEvent.Kind
import id.walt.scim.lifecycle.ScimLifecycleListener
import id.walt.scim.path.AttributePath
import id.walt.scim.store.memory.InMemoryScimStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Lifecycle events (design §10) and audit records (design §7.7). */
class LifecycleAndAuditTest {

    @Test
    fun eventsFollowTheDiffAndNeverFireForNoOps() = runTest {
        val recorder = Recorder()
        val engine = newEngine(recorder = recorder)
        val id = engine.create(context(), "User", userBody("bjensen", """"externalId":"E-1"""")).id

        engine.patch(context(), "User", id, patchBody("""{"op":"replace","value":{"active":false,"title":"Gone"}}"""))
        engine.patch(context(), "User", id, patchBody("""{"op":"replace","path":"active","value":false}""")) // no-op
        engine.patch(context(), "User", id, patchBody("""{"op":"replace","path":"active","value":true}"""))
        engine.delete(context(), "User", id)

        assertEquals(
            listOf(Kind.CREATED, Kind.DEACTIVATED, Kind.UPDATED, Kind.ACTIVATED, Kind.DELETED),
            recorder.kinds(),
        )
        val updated = recorder.events.first { it.kind == Kind.UPDATED }
        assertEquals(setOf(AttributePath(null, "active"), AttributePath(null, "title")), updated.changedAttributes)
        assertTrue(recorder.events.all { it.externalId == "E-1" && it.tenantId == "tenant-a" && it.requestId == "req-1" })
        val revisions = recorder.events.map { it.revision }
        assertEquals(revisions.sorted(), revisions, "revisions order the events")
        assertEquals(recorder.events.size, recorder.events.map { it.eventId }.toSet().size, "event ids are unique")
    }

    @Test
    fun theOutboxHoldsTheSameEventsAsTheListener() = runTest {
        val recorder = Recorder()
        val store = InMemoryScimStore(registry)
        val engine = newEngine(store, recorder = recorder)
        val id = engine.create(context(), "User", userBody("bjensen")).id
        engine.patch(context(), "User", id, patchBody("""{"op":"replace","path":"active","value":false}"""))
        assertEquals(recorder.events.map { it.eventId }, store.outbox().map { it.eventId })
    }

    @Test
    fun aFailingListenerNeverFailsTheRequest() = runTest {
        val listener = ScimLifecycleListener { throw IllegalStateException("downstream is down") }
        val engine = ScimEngine(registry, InMemoryScimStore(registry), listener = listener, audit = ScimAuditSink.NONE)
        val created = engine.create(context(), "User", userBody("bjensen"))
        assertEquals(201, created.status)
        assertEquals(200, engine.get(context(), "User", created.id).status, "the write stays committed")
    }

    @Test
    fun eventsFireOnlyAfterCommit() = runTest {
        val recorder = Recorder()
        val engine = newEngine(recorder = recorder)
        val id = engine.create(context(), "User", userBody("bjensen")).id
        recorder.events.clear()
        assertFailsWith<ScimException> {
            engine.patch(context(), "User", id, patchBody(
                """{"op":"replace","path":"active","value":false}""",
                """{"op":"replace","path":"id","value":"x"}""",
            ))
        }
        assertTrue(recorder.events.isEmpty(), "a rolled-back write raises nothing")
    }

    @Test
    fun auditRecordsNameOutcomesAndPathsButNoValues() = runTest {
        val recorder = Recorder()
        val engine = newEngine(recorder = recorder)
        val id = engine.create(context(), "User", userBody("bjensen", """"password":"s3cret"""")).id
        engine.patch(context(), "User", id, patchBody("""{"op":"replace","path":"title","value":"Secret Title"}"""))
        assertFailsWith<ScimException> { engine.create(context(), "User", userBody("bjensen")) }
        assertFailsWith<ScimException> { engine.delete(context(), "User", "missing") }

        assertEquals(
            listOf(
                ScimAuditRecord.Operation.CREATE to 201,
                ScimAuditRecord.Operation.PATCH to 200,
                ScimAuditRecord.Operation.CREATE to 409,
                ScimAuditRecord.Operation.DELETE to 404,
            ),
            recorder.audit.map { it.operation to it.status },
        )
        val patch = recorder.audit[1]
        assertEquals(id, patch.resourceId)
        assertEquals(setOf(AttributePath(null, "title")), patch.changedAttributes)
        assertEquals("client-entra-prod", patch.principal)
        assertTrue(recorder.audit.none { "s3cret" in it.toString() || "Secret Title" in it.toString() })
    }
}
