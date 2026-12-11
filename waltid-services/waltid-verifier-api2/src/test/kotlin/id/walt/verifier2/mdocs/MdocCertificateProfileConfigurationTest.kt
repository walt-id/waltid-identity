package id.walt.verifier2.mdocs

import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.mdoc.verification.MdocCertificateProfile
import id.walt.policies2.vp.policies.CertificateProfileMdocVpPolicy
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier2.OSSVerifier2FeatureCatalog
import id.walt.verifier2.OSSVerifier2ServiceConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.walt.verifier2.useBoundVerifierAddress
import id.walt.verifier2.verifierModule
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MdocCertificateProfileConfigurationTest {
    @Test
    fun `session creation wires selected profile and rejects unknown profiles`() {
        E2ETest("127.0.0.1", 0, true).testBlock(
            features = listOf(OSSVerifier2FeatureCatalog),
            preload = { ConfigManager.preloadConfig("verifier-service", OSSVerifier2ServiceConfig(
                clientId = null, clientMetadata = ClientMetadata(clientName = "Certificate profiles"),
                urlPrefix = "http://127.0.0.1/verification-session", urlHost = "openid4vp://authorize",
            )) },
            init = {},
            module = Application::verifierModule,
        ) {
            useBoundVerifierAddress()
            test("configured and invalid profiles through the session routes") {
                val http = testHttpClient()
                val setup = """{
                    "flow_type":"cross_device",
                    "core_flow":{
                        "dcql_query":{"credentials":[{"id":"pid","format":"mso_mdoc","meta":{"doctype_value":"eu.europa.ec.eudi.pid.1"}}]},
                        "policies":{"vp_policies":{"mso_mdoc":["mso_mdoc/issuer_auth",{"policy":"mso_mdoc/certificate_profile","args":{"profile":"etsi-pid"}}]}}
                    }
            }"""
            val created = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            assertEquals(HttpStatusCode.OK, created.status, created.bodyAsText())
            val id = created.body<VerificationSessionCreationResponse>().sessionId
            val session = http.get("/verification-session/$id/info").body<Verification2Session>()
            val profile = assertIs<CertificateProfileMdocVpPolicy>(session.policies.vp_policies!!.msoMdoc.last())
            assertEquals(MdocCertificateProfile.ETSI_PID, profile.args.profile)
            val invalid = http.post("/verification-session/create") {
                contentType(ContentType.Application.Json); setBody(setup.replace("etsi-pid", "unknown"))
            }
            assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
            }
        }
    }
}
