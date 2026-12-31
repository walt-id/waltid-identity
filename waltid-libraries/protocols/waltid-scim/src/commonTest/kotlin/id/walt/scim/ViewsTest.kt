package id.walt.scim

import id.walt.scim.document.DocumentParser
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.schema.CoreSchemas
import id.walt.scim.view.ScimGroupView
import id.walt.scim.view.ScimUserView
import id.walt.scim.view.edit
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Typed views and host-side edits (design §3.4). */
class ViewsTest {
    private val parser = DocumentParser(registry)

    private val user = parser.parse(
        CoreSchemas.USER_RESOURCE_TYPE,
        json(
            """{"userName":"bjensen","name":{"givenName":"Barbara"},"adminRole":"root",
               "emails":[{"value":"home@x","type":"home"},{"value":"work@x","type":"work","primary":true}],
               "${ScimUrns.ENTERPRISE_USER}":{"department":"Ops","manager":{"value":"boss-1"}}}""",
        ),
    )

    @Test
    fun userViewReadsTheDocument() {
        val view = ScimUserView(user)
        assertEquals("bjensen", view.userName)
        assertEquals("Barbara", view.givenName)
        assertNull(view.active, "absent stays null; the view does not assume true")
        assertEquals("work@x", view.primaryEmail)
        assertEquals(listOf("home@x", "work@x"), view.emails)
        assertEquals("Ops", view.enterprise?.department)
        assertEquals("boss-1", view.enterprise?.managerId)
    }

    @Test
    fun editsGoThroughTheSameValidationAsClientInput() {
        val edited = user.edit(registry) {
            set("active", false)
            set("emails[type eq \"home\"].primary", true)
            remove("name.givenName")
        }
        val view = ScimUserView(edited)
        assertEquals(false, view.active)
        assertEquals("home@x", view.primaryEmail, "primary moved, the old one was cleared")
        assertNull(view.givenName)
        assertEquals("root", (edited.opaque["adminRole"] as JsonPrimitive).content, "opaque data is kept, untouched")

        assertEquals(ScimType.MUTABILITY, assertFailsWith<ScimException> { user.edit(registry) { set("groups", JsonPrimitive("x")) } }.scimType)
        assertEquals(ScimType.INVALID_VALUE, assertFailsWith<ScimException> { user.edit(registry) { set("active", "yes") } }.scimType)
    }

    @Test
    fun groupViewListsMembers() {
        val group = parser.parse(CoreSchemas.GROUP_RESOURCE_TYPE, json("""{"displayName":"Ops","members":[{"value":"u1"},{"value":"u1"},{"value":"u2"}]}"""))
        val view = ScimGroupView(group)
        assertEquals("Ops", view.displayName)
        assertEquals(listOf("u1", "u2"), view.memberIds, "member references have set semantics")
    }
}
