package id.walt.scim

import id.walt.scim.document.CompatMode
import id.walt.scim.document.DocumentParser
import id.walt.scim.document.UnknownAttributePolicy
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.path.AttributePath
import id.walt.scim.schema.CoreSchemas
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentParserTest {
    private val registry = ScimSchemaRegistry.default()
    private val user = CoreSchemas.USER_RESOURCE_TYPE

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun canonicalisesKeysAndDropsUnassignedValues() {
        val doc = DocumentParser(registry).parse(
            user,
            json("""{"USERNAME":"bjensen","Name":{"GIVENNAME":"Barbara"},"title":null,"emails":[],"meta":{"version":"x"}}"""),
        )
        assertEquals(setOf("schemas", "userName", "name"), doc.json.keys)
        assertEquals(JsonPrimitive("Barbara"), doc[AttributePath(null, "name", "givenName")])
        assertEquals(listOf(ScimUrns.CORE_USER), doc.schemas)
    }

    @Test
    fun addsListedAndPresentExtensionsToSchemas() {
        val doc = DocumentParser(registry).parse(
            user,
            json("""{"userName":"a","urn:ietf:params:scim:schemas:extension:enterprise:2.0:user":{"Department":"Ops"}}"""),
        )
        assertEquals(listOf(ScimUrns.CORE_USER, ScimUrns.ENTERPRISE_USER), doc.schemas)
        assertEquals(
            JsonPrimitive("Ops"),
            doc[AttributePath(ScimUrns.ENTERPRISE_USER, "department")],
        )
    }

    @Test
    fun rejectsConflictingCaseInsensitiveDuplicateKeys() {
        val error = assertFailsWith<ScimException> {
            DocumentParser(registry).parse(user, json("""{"displayName":"A","DisplayName":"B","userName":"a"}"""))
        }
        assertEquals(ScimType.INVALID_SYNTAX, error.scimType)

        // Identical duplicates are harmless and collapse to one value.
        val doc = DocumentParser(registry).parse(user, json("""{"displayName":"A","DisplayName":"A","userName":"a"}"""))
        assertEquals(JsonPrimitive("A"), doc[AttributePath(null, "displayName")])
    }

    @Test
    fun appliesTheUnknownAttributePolicy() {
        val body = json("""{"userName":"a","adminRole":"root","urn:example:custom:1.0:User":{"permissions":["*"]}}""")

        val preserved = DocumentParser(registry, unknownAttributes = UnknownAttributePolicy.PRESERVE_OPAQUE).parse(user, body)
        assertEquals(setOf("adminRole", "urn:example:custom:1.0:User"), preserved.opaque.keys)

        val dropped = DocumentParser(registry, unknownAttributes = UnknownAttributePolicy.DROP).parse(user, body)
        assertTrue(dropped.opaque.isEmpty())

        val error = assertFailsWith<ScimException> {
            DocumentParser(registry, unknownAttributes = UnknownAttributePolicy.REJECT).parse(user, body)
        }
        assertEquals(ScimType.INVALID_SYNTAX, error.scimType)
    }

    @Test
    fun opaqueDataNeverReachesRegisteredPaths() {
        val doc = DocumentParser(registry).parse(user, json("""{"userName":"a","roles2":[{"value":"admin"}]}"""))
        assertNull(doc[AttributePath(null, "roles")])
        assertEquals(setOf("roles2"), doc.opaque.keys)
    }

    @Test
    fun checksTypes() {
        val parser = DocumentParser(registry, CompatMode.RFC)
        // String booleans are an Entra variant: RFC mode rejects them, lenient mode coerces them (design §9.2 row 2).
        val error = assertFailsWith<ScimException> {
            parser.parse(user, json("""{"schemas":["${ScimUrns.CORE_USER}"],"userName":"a","active":"False"}"""))
        }
        assertEquals(ScimType.INVALID_VALUE, error.scimType)
        val lenient = DocumentParser(registry).parse(user, json("""{"userName":"a","active":"False"}"""))
        assertEquals(JsonPrimitive(false), lenient[AttributePath(null, "active")])
        assertFailsWith<ScimException> { parser.parse(user, json("""{"userName":"a","emails":{"value":"x"}}""")) }
        assertFailsWith<ScimException> { parser.parse(user, json("""{"userName":["a"]}""")) }
    }

    @Test
    fun rfcModeRequiresSchemas() {
        val error = assertFailsWith<ScimException> {
            DocumentParser(registry, CompatMode.RFC).parse(user, json("""{"userName":"a"}"""))
        }
        assertEquals(ScimType.INVALID_SYNTAX, error.scimType)
        val doc = DocumentParser(registry, CompatMode.RFC)
            .parse(user, json("""{"schemas":["${ScimUrns.CORE_USER}"],"userName":"a"}"""))
        assertFalse(doc.schemas.isEmpty())
    }

    @Test
    fun rejectsTwoPrimaryValues() {
        // RFC 7643 §2.4; rejection follows i2scim and scim2-models (design §4.2).
        val error = assertFailsWith<ScimException> {
            DocumentParser(registry).parse(
                user,
                json("""{"userName":"a","emails":[{"value":"a@x","primary":true},{"value":"b@x","primary":true}]}"""),
            )
        }
        assertEquals(ScimType.INVALID_VALUE, error.scimType)
    }

    @Test
    fun enforcesTheMultiValuedLimit() {
        val parser = DocumentParser(registry, maxMultiValued = 2)
        val error = assertFailsWith<ScimException> {
            parser.parse(user, json("""{"userName":"a","emails":[{"value":"1"},{"value":"2"},{"value":"3"}]}"""))
        }
        assertEquals(ScimType.INVALID_VALUE, error.scimType)
    }
}
