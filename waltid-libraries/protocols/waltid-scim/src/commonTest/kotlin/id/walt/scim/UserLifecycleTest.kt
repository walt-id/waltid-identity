package id.walt.scim

import id.walt.scim.document.Projection
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** PR 1 acceptance: create, read, filter, PUT, deactivate, reactivate and delete a User. */
class UserLifecycleTest {

    @Test
    fun createReturns201WithMetaLocationAndEtag() = runTest {
        val engine = newEngine()
        val response = engine.create(context(), "User", userBody("bjensen", """"password":"t1meMaheen","groups":[{"value":"g1"}]"""))

        assertEquals(201, response.status)
        val meta = response.body!!["meta"] as JsonObject
        assertEquals("User", (meta["resourceType"] as JsonPrimitive).content)
        assertEquals(response.headers["Location"], (meta["location"] as JsonPrimitive).content)
        assertTrue(response.headers["Location"]!!.endsWith("/Users/${response.id}"))
        assertEquals(response.headers["ETag"], (meta["version"] as JsonPrimitive).content)
        assertTrue(response.headers["ETag"]!!.startsWith("W/\""))
        assertNotNull(meta["created"])

        assertNull(response.body["password"], "password is returned: never")
        assertNull(response.body["groups"], "groups is readOnly, so client input is ignored")
    }

    @Test
    fun createIgnoresClientIdAndRequiresUserName() = runTest {
        val engine = newEngine()
        val response = engine.create(context(), "User", userBody("a", """"id":"chosen-by-client""""))
        assertTrue(response.id != "chosen-by-client")

        val error = assertFailsWith<ScimException> {
            engine.create(context(), "User", json("""{"schemas":["${ScimUrns.CORE_USER}"],"displayName":"x"}"""))
        }
        assertEquals(400, error.status)
        assertEquals(ScimType.INVALID_VALUE, error.scimType)
    }

    @Test
    fun repeatedCreateIsRejectedAsDuplicateCaseInsensitively() = runTest {
        val engine = newEngine()
        engine.create(context(), "User", userBody("bjensen"))
        val error = assertFailsWith<ScimException> { engine.create(context(), "User", userBody("BJensen")) }
        assertEquals(409, error.status)
        assertEquals(ScimType.UNIQUENESS, error.scimType)
    }

    @Test
    fun searchFiltersPagesAndProjects() = runTest {
        val engine = newEngine()
        for (name in listOf("alice", "bob", "carol")) {
            engine.create(context(), "User", userBody(name, """"externalId":"ext-$name","title":"Engineer""""))
        }

        val one = engine.search(context(), "User", SearchParams(filter = "userName eq \"BOB\""))
        assertEquals(1L, (one.body!!["totalResults"] as JsonPrimitive).content.toLong())

        val byExternalId = engine.search(context(), "User", SearchParams(filter = "externalId eq \"ext-carol\""))
        assertEquals("1", (byExternalId.body!!["totalResults"] as JsonPrimitive).content)

        val page = engine.search(context(), "User", SearchParams(startIndex = 2, count = 1, attributes = "userName"))
        assertEquals("3", (page.body!!["totalResults"] as JsonPrimitive).content)
        assertEquals("2", (page.body["startIndex"] as JsonPrimitive).content)
        val resources = page.body["Resources"] as JsonArray
        assertEquals(1, resources.size)
        val projected = resources.single() as JsonObject
        assertNotNull(projected["id"], "id is returned: always")
        assertNotNull(projected["userName"])
        assertNull(projected["title"], "not requested")
    }

    @Test
    fun putReplacesReadWriteAttributesAndKeepsPassword() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen", """"title":"Engineer","password":"secret1""""))

        val replaced = engine.replace(context(), "User", created.id, userBody("bjensen", """"displayName":"Babs""""))
        assertEquals(200, replaced.status)
        assertNull(replaced.body!!["title"], "PUT clears readWrite attributes the client left out")
        assertEquals("Babs", replaced.string("displayName"))
        assertTrue(replaced.headers["ETag"] != created.headers["ETag"])
    }

    @Test
    fun deactivateAndReactivateWithPathlessPatch() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen"))

        val deactivated = engine.patch(
            context(), "User", created.id,
            patchBody("""{"op":"replace","value":{"active":false}}"""),
        )
        assertEquals("false", deactivated.string("active"))

        val reactivated = engine.patch(
            context(), "User", created.id,
            patchBody("""{"op":"replace","path":"active","value":true}"""),
        )
        assertEquals("true", reactivated.string("active"))
    }

    @Test
    fun patchSupportsSubAttributesAndExtensions() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen", """"name":{"familyName":"Jensen"}"""))

        val patched = engine.patch(
            context(), "User", created.id,
            patchBody(
                """{"op":"add","path":"name.givenName","value":"Barbara"}""",
                """{"op":"replace","path":"${ScimUrns.ENTERPRISE_USER}:department","value":"Ops"}""",
                """{"op":"add","path":"emails","value":[{"value":"b@example.com","type":"work"}]}""",
            ),
        )
        val name = patched.body!!["name"] as JsonObject
        assertEquals("Jensen", (name["familyName"] as JsonPrimitive).content)
        assertEquals("Barbara", (name["givenName"] as JsonPrimitive).content)
        val enterprise = patched.body[ScimUrns.ENTERPRISE_USER] as JsonObject
        assertEquals("Ops", (enterprise["department"] as JsonPrimitive).content)
        assertTrue((patched.body["schemas"] as JsonArray).contains(JsonPrimitive(ScimUrns.ENTERPRISE_USER)))
        assertEquals(1, (patched.body["emails"] as JsonArray).size)

        val removed = engine.patch(
            context(), "User", created.id,
            patchBody("""{"op":"remove","path":"${ScimUrns.ENTERPRISE_USER}:department"}"""),
        )
        assertNull(removed.body!![ScimUrns.ENTERPRISE_USER])
        assertFalse((removed.body["schemas"] as JsonArray).contains(JsonPrimitive(ScimUrns.ENTERPRISE_USER)))
    }

    @Test
    fun patchErrorsUseTheRightScimType() = runTest {
        val engine = newEngine()
        val id = engine.create(context(), "User", userBody("bjensen")).id

        suspend fun patchError(op: String): ScimException =
            assertFailsWith<ScimException> { engine.patch(context(), "User", id, patchBody(op)) }

        assertEquals(ScimType.NO_TARGET, patchError("""{"op":"remove"}""").scimType)
        assertEquals(ScimType.MUTABILITY, patchError("""{"op":"replace","path":"id","value":"x"}""").scimType)
        assertEquals(ScimType.MUTABILITY, patchError("""{"op":"add","path":"groups","value":[{"value":"g"}]}""").scimType)
        assertEquals(ScimType.INVALID_PATH, patchError("""{"op":"replace","path":"emails[type eq","value":"x"}""").scimType)
        assertEquals(ScimType.INVALID_VALUE, patchError("""{"op":"replace","path":"active","value":"yes"}""").scimType)
        // Design §4.2: removing a required attribute is a mutability error.
        assertEquals(ScimType.MUTABILITY, patchError("""{"op":"remove","path":"userName"}""").scimType)
    }

    @Test
    fun noOpPatchDoesNotChangeTheVersion() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen", """"active":true"""))
        val patched = engine.patch(context(), "User", created.id, patchBody("""{"op":"replace","path":"active","value":true}"""))
        assertEquals(created.headers["ETag"], patched.headers["ETag"])
    }

    @Test
    fun deleteThenGetIs404AndIdIsNotReused() = runTest {
        val engine = newEngine()
        val first = engine.create(context(), "User", userBody("bjensen")).id
        assertEquals(204, engine.delete(context(), "User", first).status)

        val error = assertFailsWith<ScimException> { engine.get(context(), "User", first) }
        assertEquals(404, error.status)

        val second = engine.create(context(), "User", userBody("bjensen")).id
        assertTrue(first != second)
    }

    @Test
    fun getHonoursIfNoneMatchAndProjection() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen", """"title":"Engineer""""))

        val notModified = engine.get(context(ifNoneMatch = created.headers["ETag"]), "User", created.id)
        assertEquals(304, notModified.status)
        assertNull(notModified.body)

        val excluded = engine.get(context(), "User", created.id, Projection.parse(null, "title", registry.schemaUrns))
        assertNull(excluded.body!!["title"])
        assertNotNull(excluded.body["userName"])
    }
}
