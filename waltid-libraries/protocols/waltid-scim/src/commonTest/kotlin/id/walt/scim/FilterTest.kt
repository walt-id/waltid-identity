package id.walt.scim

import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.CompareOp
import id.walt.scim.filter.Filter
import id.walt.scim.filter.FilterEvaluator
import id.walt.scim.filter.FilterLimits
import id.walt.scim.filter.FilterParser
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FilterTest {
    private val registry = ScimSchemaRegistry.default()
    private val parser = FilterParser(registry.schemaUrns)
    private val evaluator = FilterEvaluator(registry)
    private val user = CoreSchemas.USER_RESOURCE_TYPE

    private val bjensen: JsonObject = Json.parseToJsonElement(
        """
        {
          "schemas": ["${ScimUrns.CORE_USER}", "${ScimUrns.ENTERPRISE_USER}"],
          "id": "2819c223",
          "externalId": "Ext-1",
          "userName": "Bjensen",
          "name": { "familyName": "Jensen", "givenName": "Barbara" },
          "active": true,
          "emails": [
            { "value": "bjensen@example.com", "type": "work", "primary": true },
            { "value": "babs@jensen.org", "type": "home" }
          ],
          "${ScimUrns.ENTERPRISE_USER}": { "employeeNumber": "701984", "department": "Tour Operations" },
          "meta": { "lastModified": "2026-05-13T04:42:34Z" }
        }
        """.trimIndent()
    ).jsonObject

    private fun matches(filter: String) = evaluator.matches(user, bjensen, parser.parse(filter))

    @Test
    fun parsesComparisonWithJsonString() {
        val filter = parser.parse("userName eq \"bjensen\"")
        assertEquals(Filter.Compare(AttributePath(null, "userName"), CompareOp.EQ, JsonPrimitive("bjensen")), filter)
    }

    @Test
    fun andBindsTighterThanOr() {
        val filter = parser.parse("title pr or userType eq \"Employee\" and active eq true")
        val or = assertIs<Filter.Or>(filter)
        assertIs<Filter.Present>(or.left)
        assertIs<Filter.And>(or.right)
    }

    @Test
    fun operatorsAndLiteralsAreCaseInsensitive() {
        assertTrue(matches("userName EQ \"bjensen\" AND active Eq TRUE"))
    }

    @Test
    fun parsesValuePathAndUrnQualifiedPath() {
        val filter = parser.parse("emails[type eq \"work\" and value co \"@example.com\"]")
        val valuePath = assertIs<Filter.ValuePath>(filter)
        assertEquals("emails", valuePath.attribute.name)

        val urn = parser.parse("${ScimUrns.ENTERPRISE_USER}:employeeNumber eq \"701984\"")
        val compare = assertIs<Filter.Compare>(urn)
        assertEquals(ScimUrns.ENTERPRISE_USER, compare.path.schemaUrn)
        assertEquals("employeeNumber", compare.path.name)
    }

    @Test
    fun evaluatesCommonAndComplexAttributes() {
        assertTrue(matches("userName eq \"BJENSEN\""), "userName is not caseExact")
        assertFalse(matches("externalId eq \"ext-1\""), "externalId is caseExact")
        assertTrue(matches("externalId eq \"Ext-1\""))
        assertTrue(matches("name.familyName co \"ens\""))
        assertTrue(matches("emails co \"jensen.org\""), "multi-valued complex compares the value sub-attribute")
        assertTrue(matches("emails[type eq \"work\" and value sw \"bjensen\"]"))
        assertFalse(matches("emails[type eq \"home\" and value sw \"bjensen\"]"))
        assertTrue(matches("meta.lastModified gt \"2026-01-01T00:00:00Z\""))
        assertTrue(matches("${ScimUrns.ENTERPRISE_USER}:department eq \"tour operations\""))
        assertTrue(matches("not (title pr)"))
        assertTrue(matches("title ne \"Manager\""), "ne matches an absent attribute")
        assertFalse(matches("active eq false"))
    }

    @Test
    fun rejectsMalformedFiltersWithInvalidFilter() {
        for (bad in listOf("", "userName", "userName eq", "userName xx \"a\"", "(userName eq \"a\"", "userName eq \"a")) {
            val error = assertFailsWith<ScimException>(bad) { parser.parse(bad) }
            assertEquals(400, error.status)
            assertEquals(ScimType.INVALID_FILTER, error.scimType)
        }
    }

    @Test
    fun enforcesLimits() {
        val strict = FilterParser(registry.schemaUrns, FilterLimits(maxLength = 4096, maxDepth = 2, maxComparisons = 3))
        assertFailsWith<ScimException> { strict.parse("((((userName pr))))") }
        assertFailsWith<ScimException> { strict.parse("a pr and b pr and c pr and d pr") }
        assertFailsWith<ScimException> {
            FilterParser(limits = FilterLimits(maxLength = 10)).parse("userName eq \"bjensen\"")
        }
    }
}
