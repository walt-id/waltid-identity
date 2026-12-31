package id.walt.scim

import id.walt.scim.compat.CompatProfile
import id.walt.scim.document.Projection
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimEngineConfig
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.lifecycle.ScimLifecycleEvent.Kind
import id.walt.scim.store.memory.InMemoryScimStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Groups on both store paths (design §4.4, §4.6, §4.7): the whole-document path and the membership-delta path.
 * Each test runs against both, so the two paths cannot drift apart.
 */
class GroupMembershipTest {

    private class World(val engine: ScimEngine, val recorder: Recorder, val users: List<String>)

    private suspend fun world(membershipStore: Boolean, config: ScimEngineConfig = ScimEngineConfig()): World {
        val recorder = Recorder()
        val engine = newEngine(InMemoryScimStore(registry, membershipStore = membershipStore), config, recorder)
        val users = (1..4).map { engine.create(context(), "User", userBody("user$it")).id }
        recorder.events.clear()
        return World(engine, recorder, users)
    }

    private fun bothPaths(test: suspend (World) -> Unit) = runTest {
        test(world(membershipStore = false))
        test(world(membershipStore = true))
    }

    private suspend fun World.members(groupId: String): Set<String> =
        engine.get(context(), "Group", groupId).values("members").toSet()

    private suspend fun World.patch(groupId: String, vararg ops: String, compat: CompatProfile = CompatProfile.LENIENT) =
        engine.patch(context(compat = compat), "Group", groupId, patchBody(*ops))

    @Test
    fun createReadAndListGroups() = bothPaths { w ->
        val created = w.engine.create(context(), "Group", groupBody("Ops", w.users[0], w.users[1]))
        assertEquals(201, created.status)
        assertEquals(setOf(w.users[0], w.users[1]), w.members(created.id))
        val listed = w.engine.search(context(), "Group", SearchParams(filter = "displayName eq \"ops\""))
        assertEquals("1", listed.string("totalResults"))
        assertEquals(listOf(Kind.CREATED, Kind.MEMBERSHIP_CHANGED), w.recorder.kinds())
    }

    @Test
    fun addRemoveAndReplaceMembers() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0])).id
        w.patch(g, """{"op":"add","path":"members","value":[{"value":"${w.users[1]}"},{"value":"${w.users[2]}"}]}""")
        assertEquals(setOf(w.users[0], w.users[1], w.users[2]), w.members(g))
        w.patch(g, """{"op":"remove","path":"members[value eq \"${w.users[1]}\"]"}""")
        assertEquals(setOf(w.users[0], w.users[2]), w.members(g))
        w.patch(g, """{"op":"replace","path":"members","value":[{"value":"${w.users[3]}"}]}""")
        assertEquals(setOf(w.users[3]), w.members(g))
        w.patch(g, """{"op":"remove","path":"members"}""")
        assertEquals(emptySet(), w.members(g))
    }

    @Test
    fun entraRemoveWithAValueListRemovesOnlyThoseMembers() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0], w.users[1], w.users[2])).id
        w.patch(g, """{"op":"Remove","path":"members","value":[{"value":"${w.users[1]}"}]}""")
        assertEquals(setOf(w.users[0], w.users[2]), w.members(g), "never wipes the group")
        w.patch(g, """{"op":"remove","path":"members","value":{"members":[{"value":"${w.users[0]}"}]}}""")
        assertEquals(setOf(w.users[2]), w.members(g), "the {members: [...]} wrapper is accepted too")
        val error = assertFailsWith<ScimException> {
            w.patch(g, """{"op":"remove","path":"members","value":[{"value":"${w.users[2]}"}]}""", compat = CompatProfile.RFC)
        }
        assertEquals(ScimType.INVALID_SYNTAX, error.scimType)
    }

    @Test
    fun memberFiltersOtherThanValueEq() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0], w.users[1])).id
        w.patch(g, """{"op":"remove","path":"members[value eq \"${w.users[0]}\" or value eq \"${w.users[1]}\"]"}""")
        assertEquals(emptySet(), w.members(g))
        w.patch(g, """{"op":"add","path":"members","value":[{"value":"${w.users[2]}","type":"User"}]}""")
        w.patch(g, """{"op":"remove","path":"members[type eq \"User\"]"}""")
        assertEquals(emptySet(), w.members(g))
    }

    @Test
    fun pathlessValueWithMembersAndRename() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops")).id
        // Okta sends the rename together with membership changes, and may echo the id.
        w.patch(g, """{"op":"replace","value":{"id":"$g","displayName":"Ops2","members":[{"value":"${w.users[0]}"}]}}""")
        val group = w.engine.get(context(), "Group", g)
        assertEquals("Ops2", group.string("displayName"))
        assertEquals(listOf(w.users[0]), group.values("members"))
    }

    @Test
    fun entraProfileAnswersGroupPatchWith204() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops")).id
        val add = """{"op":"add","path":"members","value":[{"value":"${w.users[0]}","display":"User 1"}]}"""
        val entra = w.patch(g, add, compat = CompatProfile.entra())
        assertEquals(204, entra.status)
        assertNull(entra.body)
        assertTrue(entra.headers.containsKey("ETag"))
        assertEquals(200, w.patch(g, """{"op":"remove","path":"members"}""", compat = CompatProfile.okta()).status)
        // Naming attributes forces 200 with the resource (RFC 7644 §3.5.2).
        val withAttributes = w.engine.patch(
            context(compat = CompatProfile.entra()), "Group", g, patchBody(add),
            Projection.parse("displayName", null, registry.schemaUrns),
        )
        assertEquals(200, withAttributes.status)
    }

    @Test
    fun putReplacesTheMemberList() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0], w.users[1])).id
        w.engine.replace(context(), "Group", g, groupBody("Ops", w.users[1], w.users[2]))
        assertEquals(setOf(w.users[1], w.users[2]), w.members(g))
    }

    @Test
    fun effectiveDeltasDriveEvents() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0])).id
        w.recorder.events.clear()
        w.patch(g, """{"op":"add","path":"members","value":[{"value":"${w.users[0]}"},{"value":"${w.users[1]}"}]}""")
        val event = w.recorder.events.single()
        assertEquals(Kind.MEMBERSHIP_CHANGED, event.kind)
        assertEquals(setOf(w.users[1]), event.membersAdded, "only the effective addition")
        w.recorder.events.clear()
        w.patch(g, """{"op":"add","path":"members","value":[{"value":"${w.users[1]}"}]}""")
        assertTrue(w.recorder.events.isEmpty(), "a repeated add raises no event")
    }

    @Test
    fun deletingAUserRaisesMembershipEventsForItsGroups() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0])).id
        w.recorder.events.clear()
        w.engine.delete(context(), "User", w.users[0])
        assertEquals(listOf(Kind.DELETED, Kind.MEMBERSHIP_CHANGED), w.recorder.kinds())
        val membership = w.recorder.events.last()
        assertEquals(g, membership.resourceId)
        assertEquals(setOf(w.users[0]), membership.membersRemoved)
    }

    @Test
    fun largeGroupsAreNeverReturnedPartially() = runTest {
        for (membershipStore in listOf(false, true)) {
            val w = world(membershipStore, ScimEngineConfig(maxInlineMembers = 2))
            val g = w.engine.create(context(), "Group", groupBody("Big", w.users[0], w.users[1], w.users[2])).id
            val error = assertFailsWith<ScimException> { w.engine.get(context(), "Group", g) }
            assertEquals(ScimType.TOO_MANY, error.scimType)
            // Entra reads groups with excludedAttributes=members, which never touches the member list.
            val excluded = w.engine.get(context(), "Group", g, Projection.parse(null, "members", registry.schemaUrns))
            assertNull(excluded.array("members"))
            assertEquals("Big", excluded.string("displayName"))
        }
    }

    @Test
    fun membershipCheckWithoutLoadingTheList() = runTest {
        val w = world(membershipStore = true, ScimEngineConfig(maxInlineMembers = 1))
        val g = w.engine.create(context(), "Group", groupBody("Big", w.users[0], w.users[1])).id
        val params = { member: String ->
            SearchParams(filter = "id eq \"$g\" and members[value eq \"$member\"]", excludedAttributes = "members")
        }
        assertEquals("1", w.engine.search(context(), "Group", params(w.users[1])).string("totalResults"))
        assertEquals("0", w.engine.search(context(), "Group", params(w.users[3])).string("totalResults"))
    }

    @Test
    fun nestedGroupsNeedTheCapability() = bothPaths { w ->
        val inner = w.engine.create(context(), "Group", groupBody("Inner")).id
        val outer = w.engine.create(context(), "Group", groupBody("Outer")).id
        val error = assertFailsWith<ScimException> {
            w.patch(outer, """{"op":"add","path":"members","value":[{"value":"$inner","type":"Group"}]}""")
        }
        assertEquals(ScimType.INVALID_VALUE, error.scimType)
    }

    @Test
    fun groupMembersAreReadOnlyInPlace() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0])).id
        val error = assertFailsWith<ScimException> {
            w.patch(g, """{"op":"replace","path":"members[value eq \"${w.users[0]}\"].display","value":"x"}""")
        }
        assertEquals(ScimType.MUTABILITY, error.scimType)
    }

    @Test
    fun userGroupsAttributeIsDerived() = bothPaths { w ->
        val g = w.engine.create(context(), "Group", groupBody("Ops", w.users[0])).id
        val user = w.engine.get(context(), "User", w.users[0])
        assertEquals(listOf(g), user.values("groups"))
        w.engine.delete(context(), "Group", g)
        assertNull(w.engine.get(context(), "User", w.users[0]).array("groups"))
    }
}
