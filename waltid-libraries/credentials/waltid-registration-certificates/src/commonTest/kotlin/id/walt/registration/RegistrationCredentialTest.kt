package id.walt.registration

import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RegistrationCredentialTest {
    private val age = ClaimsQuery(pathStrings = listOf("age_over_18"))
    private val requested = CredentialQuery("age", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("pid")), claims = listOf(age))
    private val permission = RegistrationCredential(requested)

    @Test
    fun `ETSI singular claim round trips through the existing DCQL model`() {
        val encoded = permission.toJson()
        assertTrue("claim" in encoded)
        assertFalse("claims" in encoded)
        assertFalse("id" in encoded)
        assertEquals(encoded, RegistrationCredential.fromJson(encoded).toJson())
        assertTrue(permission.covers(requested))
        assertFailsWith<IllegalArgumentException> {
            RegistrationCredential.fromJson(Json.parseToJsonElement("""{"format":"dc+sd-jwt","meta":{"vct_values":["pid"]},"claims":[]}""").jsonObject)
        }
    }

    @Test
    fun `different types additional claims and whole credentials are refused`() {
        for (request in listOf(
            requested.copy(meta = SdJwtVcMeta(listOf("other"))),
            requested.copy(meta = SdJwtVcMeta(listOf("pid", "other"))),
            requested.copy(claims = listOf(age, ClaimsQuery(pathStrings = listOf("name")))),
            requested.copy(claims = emptyList()),
        )) assertFalse(permission.covers(request))
        assertFailsWith<IllegalArgumentException> {
            listOf(permission).requireCovers(DcqlQuery(listOf(requested, requested.copy(id = "other", meta = SdJwtVcMeta(listOf("other"))))))
        }
    }

    @Test
    fun `mandatory-only requests need registered types but no selective claim permission`() {
        val mandatoryOnly = requested.copy(claims = null)
        val typeOnlyPermission = RegistrationCredential(mandatoryOnly)
        assertTrue(typeOnlyPermission.covers(mandatoryOnly))
        listOf(typeOnlyPermission).requireCovers(DcqlQuery(listOf(mandatoryOnly)))
        assertFalse(typeOnlyPermission.covers(requested))
        assertFalse(typeOnlyPermission.covers(mandatoryOnly.copy(meta = SdJwtVcMeta(listOf("other")))))
        val mdoc = CredentialQuery("mdl", CredentialFormat.MSO_MDOC, meta = MsoMdocMeta("mdl"))
        assertTrue(RegistrationCredential(mdoc).covers(mdoc))
        val jwt = CredentialQuery("vc", CredentialFormat.JWT_VC_JSON, meta = JwtVcJsonMeta(listOf(listOf("Identity"))))
        assertFalse(RegistrationCredential(jwt).covers(jwt))
    }

    @Test
    fun `explicit JWT claim paths cannot authorize a whole signed credential`() {
        val query = CredentialQuery("identity", CredentialFormat.JWT_VC_JSON,
            meta = JwtVcJsonMeta(listOf(listOf("Identity"))), claims = listOf(age))
        val permission = RegistrationCredential(query)
        assertFalse(permission.covers(query))
        assertFailsWith<IllegalArgumentException> { listOf(permission).requireCovers(DcqlQuery(listOf(query))) }
    }

    @Test
    fun `registered entries can jointly cover type and claim alternatives`() {
        val name = ClaimsQuery(pathStrings = listOf("name"))
        val permissions = listOf("pid", "another-pid").flatMap { type ->
            listOf(age, name).map { claim -> RegistrationCredential(requested.copy(meta = SdJwtVcMeta(listOf(type)), claims = listOf(claim))) }
        }
        val combined = requested.copy(meta = SdJwtVcMeta(listOf("pid", "another-pid")), claims = listOf(age, name))
        permissions.requireCovers(DcqlQuery(listOf(combined)))
        assertFailsWith<IllegalArgumentException> {
            permissions.requireCovers(DcqlQuery(listOf(combined.copy(meta = SdJwtVcMeta(listOf("pid", "unregistered"))))))
        }
    }

    @Test
    fun `array wildcards allow concrete indices without allowing property wildcards`() {
        val allowed = RegistrationCredential(requested.copy(claims = listOf(ClaimsQuery(path = listOf(JsonPrimitive("people"), JsonNull, JsonPrimitive("age"))))))
        assertTrue(allowed.covers(requested.copy(claims = listOf(ClaimsQuery(path = listOf(JsonPrimitive("people"), JsonPrimitive(0), JsonPrimitive("age")))))))
        assertFalse(allowed.covers(requested.copy(claims = listOf(ClaimsQuery(pathStrings = listOf("people", "admin", "age"))))))
    }

    @Test
    fun `value restrictions cannot be widened and mdoc namespaces remain exact`() {
        val allowed = RegistrationCredential(requested.copy(claims = listOf(age.copy(values = listOf(JsonPrimitive(true))))))
        assertTrue(allowed.covers(requested.copy(claims = listOf(age.copy(values = listOf(JsonPrimitive(true)))))))
        assertFalse(allowed.covers(requested))
        assertFalse(allowed.covers(requested.copy(claims = listOf(age.copy(values = listOf(JsonPrimitive(true), JsonPrimitive(false)))))))
        val mdoc = CredentialQuery("mdl", CredentialFormat.MSO_MDOC, meta = MsoMdocMeta("mdl"), claims = listOf(ClaimsQuery(pathStrings = listOf("ns", "age"))))
        assertTrue(RegistrationCredential(mdoc).covers(mdoc))
        assertFalse(RegistrationCredential(mdoc).covers(mdoc.copy(meta = MsoMdocMeta("other"))))
        assertFalse(RegistrationCredential(mdoc).covers(mdoc.copy(claims = listOf(ClaimsQuery(pathStrings = listOf("other", "age"))))))
    }
}
