package id.walt.scim.testkit

import id.walt.scim.context.ProvisioningScope
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.FilterOp
import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.store.MembersRead
import id.walt.scim.store.ScimMembershipStore
import id.walt.scim.testkit.ScimStoreContract.Companion.scenario
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The scenarios of design §13, in the order the design lists them. */
internal object ContractScenarios {

    val all = listOf(
        // ---------------------------------------------------------------- isolation (§5.3)

        scenario("isolation: another connection's resources behave as missing") {
            val a = context(connection = "subsidiary-a")
            val b = context(connection = "subsidiary-b")
            val id = createUser(a, "ana")
            expectError(404, what = "GET from B") { engine.get(b, "User", id) }
            expectError(404, what = "PUT from B") { engine.replace(b, "User", id, user("ana")) }
            expectError(404, what = "PATCH from B") {
                engine.patch(b, "User", id, patch("""{"op":"replace","path":"active","value":false}"""))
            }
            expectError(404, what = "DELETE from B") { engine.delete(b, "User", id) }
            expect(count(b, "User", "userName eq \"ana\"") == 0L, "B's search must neither return nor count A's user")
            expect(count(b, "User") == 0L, "B's unfiltered search must not count A's user")
            expect(engine.get(a, "User", id).status == 200, "A still sees its user")
        },

        scenario("isolation: member references resolve only in the caller's domain", needsGroups = true) {
            val a = context(connection = "subsidiary-a")
            val b = context(connection = "subsidiary-b")
            val foreign = createUser(a, "ana")
            expectError(400, ScimType.INVALID_VALUE, "Group in B with A's user") { createGroup(b, "Ops", listOf(foreign)) }
            val groupId = createGroup(b, "Ops")
            expectError(400, ScimType.INVALID_VALUE, "add A's user to B's group") {
                engine.patch(b, "Group", groupId, patch("""{"op":"add","path":"members","value":[{"value":"$foreign"}]}"""))
            }
            expect(members(b, groupId).isEmpty(), "nothing is written when a member reference is rejected")
        },

        scenario("isolation: two tenants with the same connection id never cross") {
            val tenantA = context(tenant = "tenant-a", connection = "entra-prod")
            val tenantB = context(tenant = "tenant-b", connection = "entra-prod")
            val id = createUser(tenantA, "ana")
            expectError(404, what = "tenant B reads tenant A's user") { engine.get(tenantB, "User", id) }
            expect(engine.create(tenantB, "User", user("ana")).status == 201, "tenant B creates its own ana")
            expect(count(tenantA, "User") == 1L && count(tenantB, "User") == 1L, "each tenant sees exactly its own user")
        },

        // ---------------------------------------------------------------- identity correlation (§3.5, §13)

        scenario("correlation: same userName in two connections, per-connection domains") {
            val a = context(connection = "subsidiary-a")
            val b = context(connection = "subsidiary-b")
            val first = createUser(a, "ana")
            val second = createUser(b, "ana")
            expect(first != second, "each domain gets its own resource")
        },

        scenario("correlation: same userName in two connections, one per-tenant domain") {
            val shared = ProvisioningScope.perTenant("tenant-a")
            val a = context(connection = "entra-old", scope = shared)
            val b = context(connection = "entra-new", scope = shared)
            createUser(a, "ana")
            expectError(409, ScimType.UNIQUENESS, "second connection creates the same userName") { createUser(b, "ANA") }
            expect(count(b, "User", "userName eq \"ana\"") == 1L, "the second connection can see the user it collided with")
        },

        scenario("correlation: a repeated POST is a 409 and never a second account") {
            val ctx = context()
            createUser(ctx, "bjensen")
            expectError(409, ScimType.UNIQUENESS, "re-POST") { createUser(ctx, "bjensen") }
            expect(count(ctx, "User") == 1L, "still exactly one account")
        },

        scenario("correlation: an existing account with the same email is not linked") {
            val ctx = context()
            val email = """"emails":[{"value":"ana@example.com","type":"work"}]"""
            val first = createUser(ctx, "ana.local", email)
            val second = createUser(ctx, "ana.scim", email)
            expect(first != second, "a matching email never adopts an existing account")
        },

        scenario("correlation: the same externalId from two directories") {
            val a = context(connection = "subsidiary-a")
            val b = context(connection = "subsidiary-b")
            createUser(a, "ana", """"externalId":"E-1"""")
            createUser(b, "ana.b", """"externalId":"E-1"""")
            expect(count(a, "User", "externalId eq \"E-1\"") == 1L, "A finds only its own E-1")
            expect(count(b, "User", "externalId eq \"E-1\"") == 1L, "B finds only its own E-1")
            expect(count(a, "User", "externalId eq \"e-1\"") == 0L, "externalId is case-exact")
        },

        scenario("correlation: a replaced connection keeps its domain, so a full sync creates no duplicates") {
            val old = context(connection = "entra-prod")
            createUser(old, "ana")
            // The host moved the domain to the new connection: same scope, new connection id.
            val replaced = context(connection = "entra-prod-2", scope = ProvisioningScope("tenant-a", "entra-prod"))
            expect(count(replaced, "User", "userName eq \"ana\"") == 1L, "the new connection finds the existing user")
            expectError(409, ScimType.UNIQUENESS, "a sync that POSTs anyway") { createUser(replaced, "ana") }
            expect(count(replaced, "User") == 1L, "no duplicate after the full sync")
        },

        scenario("correlation: delete then re-create gives a new id and the old id stays dead") {
            val ctx = context()
            val first = createUser(ctx, "ana")
            engine.delete(ctx, "User", first)
            val second = createUser(ctx, "ana")
            expect(first != second, "ids are never reused")
            expectError(404, what = "GET the deleted id") { engine.get(ctx, "User", first) }
        },

        scenario("uniqueness: a rename into an existing userName is a 409 on PUT and PATCH") {
            val ctx = context()
            createUser(ctx, "ana")
            val bob = createUser(ctx, "bob")
            expectError(409, ScimType.UNIQUENESS, "PUT rename") { engine.replace(ctx, "User", bob, user("Ana")) }
            expectError(409, ScimType.UNIQUENESS, "PATCH rename") {
                engine.patch(ctx, "User", bob, patch("""{"op":"replace","path":"userName","value":"ANA"}"""))
            }
        },

        // ---------------------------------------------------------------- membership rules (§4.6)

        scenario("membership: an unknown member fails the whole request and writes nothing", needsGroups = true) {
            val ctx = context()
            val ana = createUser(ctx, "ana")
            val groupId = createGroup(ctx, "Ops", listOf(ana))
            val before = engine.get(ctx, "Group", groupId).headers["ETag"]
            expectError(400, ScimType.INVALID_VALUE, "add an unknown member") {
                engine.patch(ctx, "Group", groupId, patch(
                    """{"op":"replace","path":"displayName","value":"Ops2"}""",
                    """{"op":"add","path":"members","value":[{"value":"no-such-user"}]}""",
                ))
            }
            val after = engine.get(ctx, "Group", groupId)
            expect(after.headers["ETag"] == before, "the group version is unchanged")
            expect((after.body!!["displayName"] as JsonPrimitive).content == "Ops", "the rename was rolled back too")
        },

        scenario("membership: set semantics, a repeated add is a no-op", needsGroups = true) {
            val ctx = context()
            val ana = createUser(ctx, "ana")
            val groupId = createGroup(ctx, "Ops")
            val add = patch("""{"op":"add","path":"members","value":[{"value":"$ana"},{"value":"$ana","display":"Ana"}]}""")
            engine.patch(ctx, "Group", groupId, add)
            val etag = engine.get(ctx, "Group", groupId).headers["ETag"]
            engine.patch(ctx, "Group", groupId, add)
            expect(members(ctx, groupId) == setOf(ana), "the member is stored once")
            expect(engine.get(ctx, "Group", groupId).headers["ETag"] == etag, "re-adding changes nothing")
        },

        scenario("membership: nested groups need the capability", needsGroups = true) {
            val ctx = context()
            val inner = createGroup(ctx, "Inner")
            val outer = createGroup(ctx, "Outer")
            val add = patch("""{"op":"add","path":"members","value":[{"value":"$inner","type":"Group"}]}""")
            if (capabilities.nestedGroups) {
                engine.patch(ctx, "Group", outer, add)
                expect(members(ctx, outer) == setOf(inner), "nested member stored")
            } else {
                expectError(400, ScimType.INVALID_VALUE, "nested member without the capability") {
                    engine.patch(ctx, "Group", outer, add)
                }
            }
        },

        scenario("membership: deleting a user removes its memberships in the same transaction", needsGroups = true) {
            val ctx = context()
            val ana = createUser(ctx, "ana")
            val bob = createUser(ctx, "bob")
            val groupId = createGroup(ctx, "Ops", listOf(ana, bob))
            val before = engine.get(ctx, "Group", groupId).headers["ETag"]
            engine.delete(ctx, "User", ana)
            expect(members(ctx, groupId) == setOf(bob), "the deleted user is no longer a member")
            expect(engine.get(ctx, "Group", groupId).headers["ETag"] != before, "the group got a new version")
        },

        scenario("membership: deactivation keeps memberships", needsGroups = true) {
            val ctx = context()
            val ana = createUser(ctx, "ana")
            val groupId = createGroup(ctx, "Ops", listOf(ana))
            engine.patch(ctx, "User", ana, patch("""{"op":"replace","path":"active","value":false}"""))
            expect(members(ctx, groupId) == setOf(ana), "a deactivated user stays a member")
        },

        scenario("membership: groups is derived and read-only", needsGroups = true) {
            val ctx = context()
            val ana = createUser(ctx, "ana")
            val groupId = createGroup(ctx, "Ops", listOf(ana))
            expect(groupsOf(ctx, ana) == setOf(groupId), "User.groups lists the group")
            expectError(400, ScimType.MUTABILITY, "PATCH groups") {
                engine.patch(ctx, "User", ana, patch("""{"op":"add","path":"groups","value":[{"value":"$groupId"}]}"""))
            }
            engine.replace(ctx, "User", ana, user("ana", """"groups":[]"""))
            expect(groupsOf(ctx, ana) == setOf(groupId), "PUT ignores groups")
            engine.delete(ctx, "Group", groupId)
            expect(groupsOf(ctx, ana).isEmpty(), "deleting the group updates groups on the next read")
        },

        // ---------------------------------------------------------------- atomicity and conditional writes (§4.5)

        scenario("rollback: a PATCH failing at operation n leaves version, data and outbox untouched") {
            val ctx = context()
            val created = engine.create(ctx, "User", user("ana", """"title":"Engineer""""))
            val outboxBefore = outbox().size
            expectError(400, ScimType.MUTABILITY, "PATCH that fails at its second operation") {
                engine.patch(ctx, "User", created.id, patch(
                    """{"op":"replace","path":"title","value":"Manager"}""",
                    """{"op":"replace","path":"id","value":"x"}""",
                ))
            }
            val after = engine.get(ctx, "User", created.id)
            expect((after.body!!["title"] as JsonPrimitive).content == "Engineer", "data unchanged")
            expect(after.headers["ETag"] == created.headers["ETag"], "version unchanged")
            if (hasOutbox) expect(outbox().size == outboxBefore, "no outbox rows for a failed write")
        },

        scenario("conditional delete: a stale If-Match is 412 and the resource stays") {
            val ctx = context()
            val created = engine.create(ctx, "User", user("ana"))
            engine.patch(ctx, "User", created.id, patch("""{"op":"replace","path":"title","value":"x"}"""))
            expectError(412, what = "DELETE with the old ETag") {
                engine.delete(context(ifMatch = created.headers["ETag"]), "User", created.id)
            }
            expect(engine.get(ctx, "User", created.id).status == 200, "the resource was not deleted")
        },

        scenario("concurrency: parallel PATCHes on one user lose no update") {
            val ctx = context()
            val id = createUser(ctx, "ana")
            concurrently(8) { i ->
                interleavingEngine.patch(ctx, "User", id, patch(
                    """{"op":"add","path":"emails","value":[{"value":"a$i@example.com","type":"other"}]}""",
                ))
            }
            val emails = (engine.get(ctx, "User", id).body!!["emails"] as JsonArray).size
            expect(emails == 8, "all 8 parallel additions survive (found $emails)")
        },

        scenario("concurrency: parallel member adds on one group lose no update", needsGroups = true) {
            val ctx = context()
            val users = (0 until 8).map { createUser(ctx, "user$it") }
            val groupId = createGroup(ctx, "Ops")
            concurrently(users.size) { i ->
                interleavingEngine.patch(ctx, "Group", groupId, patch(
                    """{"op":"add","path":"members","value":[{"value":"${users[i]}"}]}""",
                ))
            }
            expect(members(ctx, groupId) == users.toSet(), "every parallel add is applied")
        },

        scenario("concurrency: non-commuting membership changes end in a serial outcome", needsGroups = true) {
            val ctx = context()
            val (a, b, c) = listOf(createUser(ctx, "a"), createUser(ctx, "b"), createUser(ctx, "c"))
            val groupId = createGroup(ctx, "Ops", listOf(a))
            concurrently(3) { i ->
                when (i) {
                    0 -> interleavingEngine.patch(ctx, "Group", groupId, patch("""{"op":"replace","path":"members","value":[{"value":"$b"}]}"""))
                    1 -> interleavingEngine.patch(ctx, "Group", groupId, patch("""{"op":"add","path":"members","value":[{"value":"$c"}]}"""))
                    else -> interleavingEngine.patch(ctx, "Group", groupId, patch("""{"op":"remove","path":"members[value eq \"$c\"]"}"""))
                }
            }
            val result = members(ctx, groupId)
            // Every serial order of {replace→[b], add c, remove c} ends in [b] or [b, c].
            expect(result == setOf(b) || result == setOf(b, c), "result $result is not the outcome of any serial order")
        },

        scenario("revision: increases on every committed write") {
            val ctx = context()
            val id = createUser(ctx, "ana")
            var last = store.get(ctx, "User", id)!!.revision
            repeat(3) { i ->
                engine.patch(ctx, "User", id, patch("""{"op":"replace","path":"title","value":"t$i"}"""))
                val next = store.get(ctx, "User", id)!!.revision
                expect(next > last, "revision must increase ($last then $next)")
                last = next
            }
        },

        scenario("outbox: events are written with the commit, in revision order") {
            if (!hasOutbox) return@scenario
            val ctx = context()
            val id = createUser(ctx, "ana")
            engine.patch(ctx, "User", id, patch("""{"op":"replace","path":"active","value":false}"""))
            engine.patch(ctx, "User", id, patch("""{"op":"replace","path":"active","value":true}"""))
            val kinds = outbox().filter { it.resourceId == id }.map { it.kind }
            expect(
                kinds == listOf(ScimLifecycleEvent.Kind.CREATED, ScimLifecycleEvent.Kind.DEACTIVATED, ScimLifecycleEvent.Kind.ACTIVATED),
                "unexpected outbox sequence $kinds",
            )
            val revisions = outbox().filter { it.resourceId == id }.map { it.revision }
            expect(revisions == revisions.sorted() && revisions.toSet().size == revisions.size, "revisions must increase: $revisions")
        },

        scenario("members: readMembers returns one consistent snapshot", needsGroups = true, needsMembershipStore = true) {
            val ctx = context()
            val users = (0 until 3).map { createUser(ctx, "user$it") }
            val groupId = createGroup(ctx, "Ops", users)
            val group = store.get(ctx, "Group", groupId)!!
            val read = (store as ScimMembershipStore).readMembers(ctx, groupId, 10)
            expect(read is MembersRead.Complete, "a small group reads completely")
            read as MembersRead.Complete
            expect(read.version == group.version, "the member list belongs to the group version that was read")
            expect(read.members.map { it.value }.toSet() == users.toSet(), "every member is listed")
            val tooMany = (store as ScimMembershipStore).readMembers(ctx, groupId, 2)
            expect(tooMany is MembersRead.TooMany, "a limit below the size answers TooMany, never a partial list")
        },

        // ---------------------------------------------------------------- capabilities (§7.5)

        scenario("capabilities: declared filters work") {
            val ctx = context()
            createUser(ctx, "ana", """"externalId":"E-1","displayName":"Ana"""")
            val filterable = capabilities.filterableAttributes ?: id.walt.scim.store.StoreCapabilities.MINIMUM_FILTERABLE
            if (FilterOp.EQ in capabilities.filterOperators) {
                for (path in filterable) {
                    if (path.schemaUrn != null || path.subAttribute != null) continue
                    val value = when (path.name.lowercase()) {
                        "id" -> engine.search(ctx, "User", SearchParams()).let { r ->
                            ((r.body!!["Resources"] as JsonArray).first() as JsonObject)["id"]!!.let { (it as JsonPrimitive).content }
                        }
                        "externalid" -> "E-1"
                        "username" -> "ana"
                        "displayname" -> "Ana"
                        else -> continue
                    }
                    expect(count(ctx, "User", "${path.name} eq ${JsonPrimitive(value)}") == 1L, "eq on ${path.name}")
                }
            }
            expect(count(ctx, "User", "userName eq \"nobody\"") == 0L, "no match is 200 with totalResults 0")
        },

        scenario("discovery: advertises exactly the declared resource types") {
            val ctx = context()
            val types = (engine.resourceTypes(ctx).body!!["Resources"] as JsonArray)
                .map { ((it as JsonObject)["id"] as JsonPrimitive).content.lowercase() }.toSet()
            val declared = capabilities.resourceTypes.map { it.lowercase() }.toSet()
            expect(types == declared intersect setOf("user", "group"), "ResourceTypes $types do not match declared $declared")
        },
    )
}
