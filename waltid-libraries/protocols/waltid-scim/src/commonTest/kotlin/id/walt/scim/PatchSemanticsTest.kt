package id.walt.scim

import id.walt.scim.compat.CompatProfile
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimEngineConfig
import id.walt.scim.engine.ScimResponse
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One test per row of design §4.2 (PATCH semantics), in lenient mode unless the row says otherwise. */
class PatchSemanticsTest {

    private class Subject(val engine: ScimEngine, val id: String, val etag: String?)

    private suspend fun subject(extra: String = "", config: ScimEngineConfig = ScimEngineConfig()): Subject {
        val engine = newEngine(config = config)
        val created = engine.create(context(), "User", userBody("bjensen", extra))
        return Subject(engine, created.id, created.headers["ETag"])
    }

    private suspend fun Subject.patch(vararg ops: String, compat: CompatProfile = CompatProfile.LENIENT): ScimResponse =
        engine.patch(context(compat = compat), "User", id, patchBody(*ops))

    private suspend fun Subject.fails(vararg ops: String, compat: CompatProfile = CompatProfile.LENIENT): ScimException =
        assertFailsWith { patch(*ops, compat = compat) }

    private fun ScimResponse.emails(): List<JsonObject> = array("emails").orEmpty().map { it as JsonObject }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.content

    @Test
    fun addWithoutPathAppliesEachKey() = runTest {
        val s = subject()
        val r = s.patch("""{"op":"add","value":{"title":"Engineer","emails":[{"value":"a@x"}]}}""")
        assertEquals("Engineer", r.string("title"))
        assertEquals(listOf("a@x"), r.values("emails"))
    }

    @Test
    fun addToMultiValuedAppendsAndIgnoresIdenticalValues() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"}]""")
        val r = s.patch("""{"op":"add","path":"emails","value":[{"value":"a@x","type":"work"},{"value":"b@x","type":"home"}]}""")
        assertEquals(listOf("a@x", "b@x"), r.values("emails"))
    }

    @Test
    fun addToExistingSingleValuedReplaces() = runTest {
        val s = subject(""""title":"A"""")
        assertEquals("B", s.patch("""{"op":"add","path":"title","value":"B"}""").string("title"))
    }

    @Test
    fun addOfAPresentValueChangesNothing() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"}]""")
        val r = s.patch("""{"op":"add","path":"emails","value":[{"value":"a@x","type":"work"}]}""")
        assertEquals(s.etag, r.headers["ETag"], "no new version")
    }

    @Test
    fun filteredPathUpsertsInLenientModeOnly() = runTest {
        val s = subject(""""emails":[{"value":"home@x","type":"home"}]""")
        // No work email yet: lenient creates it (Entra, design §9.2 row 8).
        val created = s.patch("""{"op":"replace","path":"emails[type eq \"work\"].value","value":"work@x"}""")
        val work = created.emails().single { it.str("type") == "work" }
        assertEquals("work@x", work.str("value"))
        // Now it exists: updated in place.
        val updated = s.patch("""{"op":"replace","path":"emails[type eq \"work\"].value","value":"new@x"}""")
        assertEquals(listOf("home@x", "new@x"), updated.values("emails"))
        // RFC mode: no match is noTarget.
        val other = subject()
        assertEquals(ScimType.NO_TARGET, other.fails(
            """{"op":"replace","path":"emails[type eq \"work\"].value","value":"x"}""", compat = CompatProfile.RFC,
        ).scimType)
    }

    @Test
    fun filteredPathMatchingSeveralValuesIsNoTarget() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"},{"value":"b@x","type":"work"}]""")
        assertEquals(ScimType.NO_TARGET, s.fails("""{"op":"replace","path":"emails[type eq \"work\"].value","value":"c@x"}""").scimType)
    }

    @Test
    fun upsertNeedsAnEqFilter() = runTest {
        val s = subject()
        assertEquals(ScimType.NO_TARGET, s.fails("""{"op":"replace","path":"emails[type sw \"wo\"].value","value":"x"}""").scimType)
    }

    @Test
    fun removeWithoutPathIsNoTarget() = runTest {
        assertEquals(ScimType.NO_TARGET, subject().fails("""{"op":"remove"}""").scimType)
    }

    @Test
    fun removeOfMultiValuedWithoutFilterRemovesAll() = runTest {
        val s = subject(""""emails":[{"value":"a@x"},{"value":"b@x"}]""")
        assertNull(s.patch("""{"op":"remove","path":"emails"}""").array("emails"))
    }

    @Test
    fun removeWithAFilterThatMatchesNothingSucceedsWithoutChange() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"}]""")
        val r = s.patch("""{"op":"remove","path":"emails[type eq \"home\"]"}""")
        assertEquals(s.etag, r.headers["ETag"])
    }

    @Test
    fun removeWithAFilterRemovesOnlyMatches() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"},{"value":"b@x","type":"home"}]""")
        assertEquals(listOf("b@x"), s.patch("""{"op":"remove","path":"emails[type eq \"work\"]"}""").values("emails"))
        val sub = s.patch("""{"op":"remove","path":"emails[type eq \"home\"].type"}""")
        assertNull(sub.emails().single().str("type"))
    }

    @Test
    fun removeOfRequiredOrReadOnlyIsMutability() = runTest {
        val s = subject()
        assertEquals(ScimType.MUTABILITY, s.fails("""{"op":"remove","path":"userName"}""").scimType)
        assertEquals(ScimType.MUTABILITY, s.fails("""{"op":"remove","path":"id"}""").scimType)
        assertEquals(ScimType.MUTABILITY, s.fails("""{"op":"replace","path":"userName","value":null}""").scimType)
    }

    @Test
    fun replaceWithoutPathReplacesKeys() = runTest {
        val s = subject(""""title":"A","nickName":"N"""")
        val r = s.patch("""{"op":"replace","value":{"title":"B"}}""")
        assertEquals("B", r.string("title"))
        assertEquals("N", r.string("nickName"))
    }

    @Test
    fun replaceOfANonexistentTargetIsAnAdd() = runTest {
        assertEquals("X", subject().patch("""{"op":"replace","path":"title","value":"X"}""").string("title"))
    }

    @Test
    fun replaceOfASingularComplexAttributeMerges() = runTest {
        val s = subject(""""name":{"givenName":"Barbara","familyName":"Jensen"}""")
        val name = s.patch("""{"op":"replace","path":"name","value":{"givenName":"Babs"}}""").obj("name")!!
        assertEquals("Babs", name.str("givenName"))
        assertEquals("Jensen", name.str("familyName"), "RFC 7644 §3.5.2.3 merges sub-attributes")
        // The interop profile replaces wholesale.
        val interop = s.engine.patch(
            context(compat = CompatProfile.INTEROP), "User", s.id,
            json("""{"schemas":["${ScimUrns.PATCH_OP}"],"Operations":[{"op":"replace","path":"name","value":{"givenName":"B"}}]}"""),
        ).obj("name")!!
        assertNull(interop.str("familyName"))
    }

    @Test
    fun replaceWithAValuePathThatMatchesNothingIsNoTargetInRfcMode() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work"}]""")
        assertEquals(ScimType.NO_TARGET, s.fails(
            """{"op":"replace","path":"emails[type eq \"home\"]","value":{"value":"h@x"}}""", compat = CompatProfile.RFC,
        ).scimType)
    }

    @Test
    fun settingPrimaryClearsItElsewhere() = runTest {
        val s = subject(""""emails":[{"value":"a@x","type":"work","primary":true},{"value":"b@x","type":"home"}]""")
        val r = s.patch("""{"op":"replace","path":"emails[type eq \"home\"].primary","value":true}""")
        val primaries = r.emails().filter { it.str("primary") == "true" }.map { it.str("value") }
        assertEquals(listOf("b@x"), primaries)
        val added = s.patch("""{"op":"add","path":"emails","value":[{"value":"c@x","primary":true}]}""")
        assertEquals(listOf("c@x"), added.emails().filter { it.str("primary") == "true" }.map { it.str("value") })
    }

    @Test
    fun twoPrimariesInOneValueAreInvalid() = runTest {
        assertEquals(ScimType.INVALID_VALUE, subject().fails(
            """{"op":"add","path":"emails","value":[{"value":"a@x","primary":true},{"value":"b@x","primary":true}]}""",
        ).scimType)
    }

    @Test
    fun readOnlyTargetsAreMutability() = runTest {
        val s = subject()
        assertEquals(ScimType.MUTABILITY, s.fails("""{"op":"add","path":"groups","value":[{"value":"g"}]}""").scimType)
        assertEquals(ScimType.MUTABILITY, s.fails("""{"op":"replace","path":"meta.created","value":"x"}""").scimType)
    }

    @Test
    fun extensionPathsAddTheirUrnToSchemas() = runTest {
        val s = subject()
        val r = s.patch("""{"op":"add","path":"${ScimUrns.ENTERPRISE_USER}:department","value":"Ops"}""")
        assertTrue(r.array("schemas")!!.contains(JsonPrimitive(ScimUrns.ENTERPRISE_USER)))
    }

    @Test
    fun malformedPathsAreInvalidPath() = runTest {
        val s = subject()
        for (path in listOf("emails[", "emails[type eq \\\"work\\\"", "name..givenName", "emails[type eq \\\"w\\\"]x", "1abc")) {
            assertEquals(ScimType.INVALID_PATH, s.fails("""{"op":"replace","path":"$path","value":"x"}""").scimType, path)
        }
    }

    @Test
    fun tooManyValuesIsInvalidValue() = runTest {
        val s = subject(config = ScimEngineConfig(maxMultiValued = 2))
        assertEquals(ScimType.INVALID_VALUE, s.fails(
            """{"op":"add","path":"emails","value":[{"value":"1"},{"value":"2"},{"value":"3"}]}""",
        ).scimType)
        s.patch("""{"op":"add","path":"emails","value":[{"value":"1"},{"value":"2"}]}""")
        assertEquals(ScimType.INVALID_VALUE, s.fails("""{"op":"add","path":"emails","value":[{"value":"3"}]}""").scimType)
    }

    @Test
    fun tooManyOperationsIsInvalidValue() = runTest {
        val s = subject(config = ScimEngineConfig(maxOperations = 2))
        val op = """{"op":"replace","path":"title","value":"x"}"""
        assertEquals(ScimType.INVALID_VALUE, s.fails(op, op, op).scimType)
    }

    @Test
    fun opsApplyInOrderAndSeeEachOther() = runTest {
        val s = subject()
        val r = s.patch(
            """{"op":"add","path":"emails","value":[{"value":"a@x","type":"work"}]}""",
            """{"op":"replace","path":"emails[type eq \"work\"].value","value":"b@x"}""",
            """{"op":"add","path":"title","value":"T"}""",
            """{"op":"remove","path":"title"}""",
        )
        assertEquals(listOf("b@x"), r.values("emails"))
        assertNull(r.string("title"))
    }

    @Test
    fun immutableMayBeSetOnceButNotChanged() = runTest {
        val engine = newEngine()
        val user = engine.create(context(), "User", userBody("u1")).id
        val group = engine.create(context(), "Group", groupBody("G", user)).id
        // members.value is immutable: changing a member reference in place is refused.
        val error = assertFailsWith<ScimException> {
            engine.patch(context(), "Group", group, patchBody("""{"op":"replace","path":"members[value eq \"$user\"].value","value":"other"}"""))
        }
        assertEquals(ScimType.MUTABILITY, error.scimType)
    }

    @Test
    fun responseHonoursAttributes() = runTest {
        val s = subject(""""title":"T"""")
        val r = s.engine.patch(
            context(), "User", s.id, patchBody("""{"op":"replace","path":"nickName","value":"N"}"""),
            id.walt.scim.document.Projection.parse("userName", null, registry.schemaUrns),
        )
        assertNull(r.string("title"))
        assertEquals("bjensen", r.string("userName"))
    }
}
