package id.walt.scim

import id.walt.scim.compat.CompatProfile
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimResponse
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The fixture corpus for the vendor compatibility layer (design §9.2, §9.3). Each fixture is a request shape a real
 * client sends, replayed in all three modes with the expected outcome per mode. Payloads are transcribed from vendor
 * documentation (Entra tutorial and compatibility page, Okta SCIM reference) and kept short.
 *
 * Rules 16–18 (content types, URL noise, raw Authorization headers) are HTTP concerns and are covered by the
 * server module's tests.
 */
class CompatFixturesTest {

    private sealed interface Expect {
        class Ok(val check: (ScimResponse, Ids) -> Unit = { _, _ -> }) : Expect
        class Fails(val status: Int, val scimType: ScimType? = null) : Expect
    }

    private class Ids(val user: String, val manager: String, val group: String)

    private class Fixture(
        val rule: Int,
        val name: String,
        val lenient: Expect,
        val rfc: Expect,
        val interop: Expect,
        val request: suspend ScimEngine.(ScimRequestContext, Ids) -> ScimResponse,
    )

    private fun patch(vararg ops: String) = patchBody(*ops)

    private val fixtures = listOf(
        Fixture(
            1, "entra-default/patch-replace-family-name",
            lenient = Expect.Ok { r, _ -> assertEquals("Jensen", (r.obj("name")!!["familyName"] as JsonPrimitive).content) },
            rfc = Expect.Ok(), interop = Expect.Ok(),
        ) { ctx, ids -> patch(ctx, "User", ids.user, patch("""{"op":"Replace","path":"name.familyName","value":"Jensen"}""")) },

        Fixture(
            2, "entra-default/patch-disable-string",
            lenient = Expect.Ok { r, _ -> assertEquals("false", r.string("active")) },
            rfc = Expect.Fails(400, ScimType.INVALID_VALUE), interop = Expect.Fails(400, ScimType.INVALID_VALUE),
        ) { ctx, ids -> patch(ctx, "User", ids.user, patch("""{"op":"Replace","path":"active","value":"False"}""")) },

        Fixture(
            3, "entra-default/group-remove-member",
            lenient = Expect.Ok { r, ids -> assertEquals(listOf(ids.manager), r.values("members")) },
            rfc = Expect.Fails(400, ScimType.INVALID_SYNTAX), interop = Expect.Fails(400, ScimType.INVALID_SYNTAX),
        ) { ctx, ids ->
            patch(ctx, "Group", ids.group, patch("""{"op":"Remove","path":"members","value":[{"value":"${ids.user}"}]}"""))
            get(ctx, "Group", ids.group)
        },

        Fixture(
            4, "entra-default/group-add-member (null \$ref, display)",
            lenient = Expect.Ok { r, ids -> assertTrue(ids.user in r.values("members")) },
            rfc = Expect.Ok(), interop = Expect.Ok(),
        ) { ctx, ids ->
            patch(ctx, "Group", ids.group, patch("""{"op":"remove","path":"members[value eq \"${ids.user}\"]"}"""))
            patch(ctx, "Group", ids.group, patch("""{"op":"add","path":"members","value":[{"${'$'}ref":null,"value":"${ids.user}","display":"Babs"}]}"""))
            get(ctx, "Group", ids.group)
        },

        Fixture(
            5, "entra-flag/patch-multi-replace",
            lenient = Expect.Ok { r, _ ->
                assertEquals("Kim", (r.obj("name")!!["givenName"] as JsonPrimitive).content)
                assertEquals("A1", (r.obj(ScimUrns.ENTERPRISE_USER)!!["employeeNumber"] as JsonPrimitive).content)
            },
            rfc = Expect.Fails(400, ScimType.INVALID_SYNTAX), interop = Expect.Fails(400, ScimType.INVALID_PATH),
        ) { ctx, ids ->
            patch(ctx, "User", ids.user, patch(
                """{"op":"replace","value":{"name.givenName":"Kim","${ScimUrns.ENTERPRISE_USER}:employeeNumber":"A1"}}""",
            ))
        },

        Fixture(
            5, "entra-flag/patch-urn-container (RFC shape)",
            lenient = Expect.Ok(), rfc = Expect.Ok(), interop = Expect.Fails(400, ScimType.INVALID_PATH),
        ) { ctx, ids ->
            patch(ctx, "User", ids.user, patch("""{"op":"replace","value":{"${ScimUrns.ENTERPRISE_USER}":{"employeeNumber":"A1"}}}"""))
        },

        Fixture(
            6, "okta-oin/user-deactivate",
            lenient = Expect.Ok { r, _ -> assertEquals("false", r.string("active")) },
            rfc = Expect.Ok(), interop = Expect.Fails(400, ScimType.INVALID_PATH),
        ) { ctx, ids -> patch(ctx, "User", ids.user, patch("""{"op":"replace","value":{"active":false}}""")) },

        Fixture(
            7, "okta-oin/group-rename (id echoed)",
            lenient = Expect.Ok { r, _ -> assertEquals("Renamed", r.string("displayName")) },
            rfc = Expect.Fails(400, ScimType.MUTABILITY), interop = Expect.Fails(400, ScimType.INVALID_PATH),
        ) { ctx, ids ->
            patch(ctx, "Group", ids.group, patch("""{"op":"replace","value":{"id":"${ids.group}","displayName":"Renamed"}}"""))
        },

        Fixture(
            8, "entra-default/patch-work-email-upsert",
            lenient = Expect.Ok { r, _ -> assertEquals(listOf("a@b"), r.values("emails")) },
            rfc = Expect.Fails(400, ScimType.NO_TARGET), interop = Expect.Fails(400, ScimType.NO_TARGET),
        ) { ctx, ids -> patch(ctx, "User", ids.user, patch("""{"op":"Replace","path":"emails[type eq \"work\"].value","value":"a@b"}""")) },

        Fixture(
            9, "entra-tutorial/manager-array",
            lenient = Expect.Ok { r, ids ->
                val manager = r.obj(ScimUrns.ENTERPRISE_USER)!!["manager"] as JsonObject
                assertEquals(ids.manager, (manager["value"] as JsonPrimitive).content)
            },
            rfc = Expect.Fails(400, ScimType.INVALID_PATH), interop = Expect.Fails(400, ScimType.INVALID_PATH),
        ) { ctx, ids -> patch(ctx, "User", ids.user, patch("""{"op":"Add","path":"manager","value":[{"value":"${ids.manager}"}]}""")) },

        Fixture(
            9, "entra-validator/manager-set-change-remove",
            lenient = Expect.Ok { r, _ -> assertNull(r.obj(ScimUrns.ENTERPRISE_USER)?.get("manager")) },
            rfc = Expect.Ok(), interop = Expect.Ok(),
        ) { ctx, ids ->
            val path = "${ScimUrns.ENTERPRISE_USER}:manager"
            patch(ctx, "User", ids.user, patch("""{"op":"add","path":"$path","value":{"value":"${ids.manager}"}}"""))
            patch(ctx, "User", ids.user, patch("""{"op":"replace","path":"$path.value","value":"${ids.user}"}"""))
            patch(ctx, "User", ids.user, patch("""{"op":"remove","path":"$path"}"""))
        },

        Fixture(
            11, "okta-aiw/user-put (id, meta, groups, password omitted)",
            lenient = Expect.Ok { r, _ -> assertEquals("Okta", r.string("nickName")) },
            rfc = Expect.Ok(), interop = Expect.Fails(501),
        ) { ctx, ids ->
            replace(ctx, "User", ids.user, json(
                """{"schemas":["${ScimUrns.CORE_USER}"],"id":"${ids.user}","userName":"bjensen","nickName":"Okta",
                   "meta":{"resourceType":"User"},"groups":[]}""",
            ))
        },

        Fixture(
            12, "okta-oin/group-push-replace",
            lenient = Expect.Ok { r, ids -> assertEquals(listOf(ids.manager), r.values("members")) },
            rfc = Expect.Ok(), interop = Expect.Ok(),
        ) { ctx, ids ->
            patch(ctx, "Group", ids.group, patch("""{"op":"replace","path":"members","value":[{"value":"${ids.manager}"}]}"""))
            get(ctx, "Group", ids.group)
        },

        Fixture(
            14, "entra-default/group-create (meta.resourceType, ADSCIM URN)",
            lenient = Expect.Ok { r, _ -> assertEquals(201, r.status) },
            rfc = Expect.Fails(400, ScimType.INVALID_SYNTAX), interop = Expect.Fails(400, ScimType.INVALID_SYNTAX),
        ) { ctx, _ ->
            create(ctx, "Group", json(
                """{"schemas":["${ScimUrns.CORE_GROUP}","http://schemas.microsoft.com/2006/11/ResourceManagement/ADSCIM/2.0/Group"],
                   "displayName":"New","meta":{"resourceType":"Group"},
                   "http://schemas.microsoft.com/2006/11/ResourceManagement/ADSCIM/2.0/Group":{"objectId":"x"}}""",
            ))
        },

        Fixture(
            15, "entra/test-connection (no match)",
            lenient = Expect.Ok { r, _ ->
                assertEquals("0", r.string("totalResults"))
                assertEquals(0, r.array("Resources")!!.size)
            },
            rfc = Expect.Ok(), interop = Expect.Ok(),
        ) { ctx, _ -> search(ctx, "User", SearchParams(filter = "userName eq \"7f1a2c90-unused\"")) },
    )

    private suspend fun setUp(engine: ScimEngine): Ids {
        val ctx = context()
        val user = engine.create(ctx, "User", userBody("bjensen", """"password":"t1meMaheen"""")).id
        val manager = engine.create(ctx, "User", userBody("boss")).id
        val group = engine.create(ctx, "Group", groupBody("Ops", user, manager)).id
        return Ids(user, manager, group)
    }

    @Test
    fun everyRuleReplaysInAllThreeModes() = runTest {
        val failures = ArrayList<String>()
        for (fixture in fixtures) {
            for ((profile, expected) in listOf(
                CompatProfile.LENIENT to fixture.lenient,
                CompatProfile.RFC to fixture.rfc,
                CompatProfile.INTEROP to fixture.interop,
            )) {
                for (membershipStore in listOf(false, true)) {
                    val engine = newEngine(id.walt.scim.store.memory.InMemoryScimStore(registry, membershipStore = membershipStore))
                    val ids = setUp(engine)
                    val label = "rule ${fixture.rule} ${fixture.name} in ${profile.mode}" +
                        if (membershipStore) " (membership store)" else ""
                    val outcome = try {
                        Result.success(fixture.request(engine, context(compat = profile), ids))
                    } catch (e: ScimException) {
                        Result.failure(e)
                    }
                    when (expected) {
                        is Expect.Ok -> outcome.fold(
                            onSuccess = { response ->
                                try {
                                    expected.check(response, ids)
                                } catch (e: AssertionError) {
                                    failures += "$label: ${e.message}"
                                }
                            },
                            onFailure = { failures += "$label: expected success, got ${(it as ScimException)}" },
                        )
                        is Expect.Fails -> outcome.fold(
                            onSuccess = { failures += "$label: expected HTTP ${expected.status}, got ${it.status}" },
                            onFailure = { e ->
                                e as ScimException
                                if (e.status != expected.status || (expected.scimType != null && e.scimType != expected.scimType)) {
                                    failures += "$label: expected ${expected.status} ${expected.scimType?.value}, got $e"
                                }
                            },
                        )
                    }
                }
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun passwordSurvivesOktaGetThenPut() = runTest {
        val store = id.walt.scim.store.memory.InMemoryScimStore(registry)
        val engine = newEngine(store)
        val ids = setUp(engine)
        engine.replace(context(compat = CompatProfile.okta()), "User", ids.user, userBody("bjensen", """"nickName":"x""""))
        val stored = store.get(context(), "User", ids.user)!!
        assertEquals("t1meMaheen", (stored.document.json["password"] as JsonPrimitive).content, "writeOnly is kept when omitted")
    }

    @Test
    fun emptyStringClearsOnlyUnderTheEntraProfile() = runTest {
        val engine = newEngine()
        val ids = setUp(engine)
        engine.patch(context(), "User", ids.user, patchBody("""{"op":"replace","path":"nickName","value":"Babs"}"""))
        val generic = engine.patch(context(), "User", ids.user, patchBody("""{"op":"replace","path":"nickName","value":""}"""))
        assertEquals("", generic.string("nickName"), "an empty string is an ordinary value by default")
        val entra = engine.patch(context(compat = CompatProfile.entra()), "User", ids.user,
            patchBody("""{"op":"Replace","path":"nickName","value":""}"""))
        assertNull(entra.string("nickName"), "the Entra profile clears with an empty string")
        val nulled = engine.patch(context(), "User", ids.user, patchBody("""{"op":"replace","path":"title","value":null}"""))
        assertNull(nulled.string("title"), "null always unassigns")
    }

    @Test
    fun replaceMembersAsAdditiveIsAnOptIn() = runTest {
        for (membershipStore in listOf(false, true)) {
            val engine = newEngine(id.walt.scim.store.memory.InMemoryScimStore(registry, membershipStore = membershipStore))
            val ids = setUp(engine)
            val replace = patchBody("""{"op":"replace","path":"members","value":[{"value":"${ids.user}"}]}""")
            val hazard = CompatProfile.entra().copy(entraReplaceMembersAsAdditive = true)
            engine.patch(context(compat = hazard), "Group", ids.group, replace)
            assertEquals(setOf(ids.user, ids.manager), engine.get(context(), "Group", ids.group).values("members").toSet())
            engine.patch(context(compat = CompatProfile.entra()), "Group", ids.group, replace)
            assertEquals(listOf(ids.user), engine.get(context(), "Group", ids.group).values("members"))
        }
    }

    @Test
    fun oneLoginGroupPatchOnlyUnderItsProfile() = runTest {
        for (membershipStore in listOf(false, true)) {
            val engine = newEngine(id.walt.scim.store.memory.InMemoryScimStore(registry, membershipStore = membershipStore))
            val ids = setUp(engine)
            val body = json("""{"schemas":["urn:scim:schemas:core:1.0"],"members":[{"value":"${ids.user}","operation":"remove"}]}""")
            val error = runCatching { engine.patch(context(), "Group", ids.group, body) }.exceptionOrNull() as? ScimException
            assertEquals(ScimType.INVALID_SYNTAX, error?.scimType, "not accepted by default")
            engine.patch(context(compat = CompatProfile.oneLogin()), "Group", ids.group, body)
            assertEquals(listOf(ids.manager), engine.get(context(), "Group", ids.group).values("members"))
        }
    }
}
