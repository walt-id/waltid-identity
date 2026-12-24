package id.walt.verifier2.handlers.sessioncreation

import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.registration.RegistrationCertificate
import id.walt.registration.RegistrationCredential
import id.walt.registration.registrationFixture
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64

internal val registeredAgeQuery = CredentialQuery(
    "pid", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("pid")),
    claims = listOf(ClaimsQuery(pathStrings = listOf("age_over_18"))),
)

internal suspend fun registrationToken(vararg permissions: CredentialQuery): String {
    val fixture = registrationFixture()
    val claims = JsonObject(fixture.claims + ("credentials" to JsonArray(
        permissions.map { RegistrationCredential(it).toJson() },
    )))
    return RegistrationCertificate.generate(claims, fixture.key,
        listOf(fixture.leaf, fixture.root).map { Base64.encode(it.encodedDer.toByteArray()) })
}
