package id.walt.verifier2.handlers.sessioncreation

import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.InvalidJwsSignatureException
import id.walt.iso18013.annexc.protocol.AnnexCRequestResponse
import id.walt.mdoc.objects.deviceretrieval.DeviceRequest
import id.walt.registration.RegistrationCertificate
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.CredentialSetQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.dcql.models.CredentialFormat
import id.walt.registration.registrationFixture
import id.walt.verifier.openid.models.authorization.VerifierInfoItem
import id.walt.verifier.openid.models.credentials.AttestationFormat
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.DcApiAnnexCFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.SameDeviceFlowSetup
import id.walt.verifier2.data.Verification2Session.VerificationSessionRedirects
import io.ktor.http.Url
import id.walt.verifier2.data.VerificationSessionSetup
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class RegistrationPreflightTest {
    private fun setup(token: String?, query: DcqlQuery? = DcqlQuery(listOf(registeredAgeQuery)), ids: List<String>? = null) =
        CrossDeviceFlowSetup(core = GeneralFlowConfig(
            dcqlQuery = query, verifierInfo = token?.let {
                listOf(VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, it, ids))
            },
        ))

    private suspend fun create(setup: VerificationSessionSetup) = VerificationSessionCreator.createVerificationSession(
        setup, clientId = "verifier", urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
    )

    @Test
    fun `authorized registrations are retained in the created authorization request`() = runTest {
        val token = registrationToken(registeredAgeQuery)
        for (encoded in listOf(token, Base64.UrlSafe.encode(token.encodeToByteArray()))) {
            val setup = setup(encoded)
            val session = create(setup)
            assertEquals(setup.core.dcqlQuery, session.authorizationRequest.dcqlQuery)
            assertEquals(setup.core.verifierInfo, session.authorizationRequest.verifierInfo)
        }
        val key = registrationFixture().key
        val setup = setup(token)
        assertNotNull(VerificationSessionCreator.createVerificationSession(
            setup, clientId = "verifier", urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
            key = key, jwsAlgorithm = JwsAlgorithm.ES256, coseAlgorithm = -7,
        ))
    }

    @Test
    fun `every credential type and claim alternative must be permitted`() = runTest {
        val token = registrationToken(registeredAgeQuery)
        val extra = registeredAgeQuery.copy(id = "other", meta = SdJwtVcMeta(listOf("other")))
        val cases = listOf(
            DcqlQuery(listOf(extra)),
            DcqlQuery(listOf(registeredAgeQuery.copy(claims = listOf(ClaimsQuery(pathStrings = listOf("name")))))),
            DcqlQuery(listOf(registeredAgeQuery.copy(meta = SdJwtVcMeta(listOf("pid", "other"))))),
            DcqlQuery(listOf(registeredAgeQuery, extra), credentialSets = listOf(CredentialSetQuery(options = listOf(listOf("pid"), listOf("other"))))),
            DcqlQuery(listOf(registeredAgeQuery.copy(claims = listOf(
                registeredAgeQuery.claims!!.single().copy(id = "age"), ClaimsQuery(pathStrings = listOf("name"), id = "name"),
            ), claimSets = listOf(listOf("age"), listOf("name"))))),
        )
        for (query in cases) {
            val failure = assertFailsWith<RegistrationPreflightException> { create(setup(token, query)) }
            assertEquals(400, failure.status)
            assertEquals("Credential query exceeds the registration certificate's permissions", failure.message)
        }
        // Both URL-based flows go through the same pre-check.
        val invalid = setup(token, cases.first())
        assertFailsWith<RegistrationPreflightException> { create(SameDeviceFlowSetup(core = invalid.core, redirects = VerificationSessionRedirects(successRedirectUri = Url("https://operator.example/complete")))) }
    }

    @Test
    fun `scoped certificates must cover the entire query without borrowing permissions`() = runTest {
        val second = registeredAgeQuery.copy(id = "address", meta = SdJwtVcMeta(listOf("address")))
        val query = DcqlQuery(listOf(registeredAgeQuery, second))
        val firstToken = registrationToken(registeredAgeQuery)
        val secondToken = registrationToken(second)
        val first = VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, firstToken, listOf("pid"))
        val other = VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, secondToken, listOf("address"))
        val setup = setup(null, query).copy(core = GeneralFlowConfig(dcqlQuery = query, verifierInfo = listOf(first, other)))
        assertNotNull(create(setup))
        for (items in listOf(
            listOf(first), listOf(first.copy(credentialIds = emptyList())),
            listOf(first.copy(credentialIds = listOf("missing"))), listOf(first.copy(credentialIds = listOf("pid", "pid"))),
            listOf(first.copy(credentialIds = listOf("address")), other.copy(credentialIds = listOf("pid"))),
        )) assertFailsWith<RegistrationPreflightException> { create(setup.copy(core = setup.core.copy(verifierInfo = items))) }
    }

    @Test
    fun `malformed registrations and missing queries are client errors`() = runTest {
        for (token in listOf("invalid", "e30.e30.invalid")) {
            assertEquals(400, assertFailsWith<RegistrationPreflightException> { create(setup(token)) }.status)
        }
        val token = registrationToken(registeredAgeQuery)
        val parts = token.split('.')
        val signature = parts[2].decodeFromBase64Url().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val invalidSignature = "${parts[0]}.${parts[1]}.${Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(signature)}"
        RegistrationCertificate.parse(invalidSignature)
        val rejected = assertFailsWith<RegistrationPreflightException> { create(setup(invalidSignature)) }
        assertEquals(InvalidJwsSignatureException::class, rejected.cause!!::class)
        assertFailsWith<RegistrationPreflightException> { create(setup(token, null)) }
        // Existing sessions without a registration certificate are unchanged.
        assertNotNull(create(setup(null)))
        val ignored = setup(null).let { it.copy(core = it.core.copy(verifierInfo = listOf(VerifierInfoItem(AttestationFormat.JWT, "other-attestation")))) }
        assertNotNull(create(ignored))
    }

    @Test
    fun `requestedElements checks preserve internal document type identifiers`() = runTest {
        val mdl = CredentialQuery("mdl", CredentialFormat.MSO_MDOC, meta = MsoMdocMeta("org.iso.18013.5.1.mDL"),
            claims = listOf(ClaimsQuery(pathStrings = listOf("org.iso.18013.5.1", "age_over_18")).copy(intentToRetain = false)))
        val token = registrationToken(mdl)
        val setup = DcApiAnnexCFlowSetup(
            coreFlow = GeneralFlowConfig(requestedElements = mapOf("org.iso.18013.5.1.mDL" to mapOf("org.iso.18013.5.1" to listOf("age_over_18"))),
                verifierInfo = listOf(VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, token))),
            expectedOrigins = listOf("https://operator.example"),
        )
        setup.requireRegisteredRequest()
        for (signed in listOf(false, true)) {
            val signing = DcApiAnnexCFlowSetup.SIGNED_MDL_EXAMPLE.core
            val session = VerificationSessionCreator.createVerificationSession(
                setup.copy(coreFlow = setup.coreFlow.copy(signedRequest = signed)),
                clientId = if (signed) signing.clientId else null, urlPrefix = null, urlHost = setup.origin,
                key = if (signed) signing.key!!.key else null, x5c = if (signed) signing.x5c else null,
            )
            val response = Json.decodeFromJsonElement(AnnexCRequestResponse.serializer(), session.data!!)
            val deviceRequest = DeviceRequest.decodeFromBase64Url(response.data.deviceRequest)
            assertEquals(false, deviceRequest.docRequests.single().itemsRequest.value.namespaces.getValue("org.iso.18013.5.1").entries.single { it.key == "age_over_18" }.value)
        }
        assertFailsWith<RegistrationPreflightException> {
            setup.copy(coreFlow = setup.coreFlow.copy(requestedElements = mapOf("other" to mapOf("org.iso.18013.5.1" to listOf("age_over_18"))))).requireRegisteredRequest()
        }
    }
}
