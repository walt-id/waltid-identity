package id.walt.openid4vp.conformance

import com.nimbusds.jose.jwk.ECKey
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigRenderOptions
import id.walt.openid4vp.conformance.fixtures.IssuerTestPki
import id.walt.commons.testing.LocalOAuthIdentityProvider
import id.walt.openid4vp.conformance.testplans.HaipIssuerMatrix
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.time.Duration.Companion.minutes

class LocalHaipIssuerTest {
    @Test
    fun runLocalIssuer() {
        assumeTrue(System.getenv("OPENID4VCI_CONFORMANCE_PRESET") == "haip-full-issuer")
        val run = Path.of(requireNotNull(System.getenv("HAIP_ISSUER_REPORT_DIR")))
        val fixtures = Path.of("src/test/resources/issuer2").toAbsolutePath()
        val base = "https://localhost:9443"
        val profileText = Files.readString(fixtures.resolve("issuer2-profiles-ci.conf"))
        val mdocProfile = ConfigFactory.parseString(profileText).resolve().getConfig("profiles.isoMdlHaip")
        val haipKey = mdocProfile.getConfig("issuerKey.jwk")
        val pki = IssuerTestPki(
            "$base/crl/mdoc.crl", ECKey.parse(haipKey.root().render(ConfigRenderOptions.concise())).toECPublicKey(),
            issuingCountry = mdocProfile.getString("""credentialData."org.iso.18013.5.1".issuing_country"""),
        )
        val signerPem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(pki.signerCertificate) + "\n-----END CERTIFICATE-----"
        // Resolve HOCON substitutions against the fresh signer, including the attestation profile.
        Files.writeString(run.resolve("profiles.conf"), profileText +
            "\ndefaultHaipMdocIssuerX5chain = [\"\"\"$signerPem\"\"\"]\n")
        Files.write(run.resolve("mdoc.crl"), pki.crl)
        val serviceConfig = Files.readString(fixtures.resolve("issuer-service-key-attestation.conf"))
        Files.writeString(run.resolve("service.conf"), serviceConfig +
            "\nregisteredParErrorCallbacks = ${HaipIssuerMatrix.registeredCallbacks}\n" +
            "\ncrlDistribution.points = [{name = mdoc.crl, trustedCaCertificatePem = \"\"\"${pki.trustAnchorPem}\"\"\", " +
            "sourceFile = \"${run.resolve("mdoc.crl")}\"}]\n")
        LocalOAuthIdentityProvider("$base/openid4vci/external/oauth/callback").use { idp ->
            Files.writeString(run.resolve("login.conf"), """
                name = "local-test"
                authorizeUrl = "${idp.baseUrl}/authorize"
                accessTokenUrl = "${idp.baseUrl}/token"
                clientId = "issuer-api"
                clientSecret = "local-test"
                idTokenTrust {
                    issuer = "${idp.trust.issuer}"
                    jwks = ${JsonPrimitive(idp.trust.jwks)}
                }
            """.trimIndent())
            Files.writeString(run.resolve("web.conf"), "webHost = \"127.0.0.1\"\nwebPort = 7005\n")
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dconfig.file.web=${run.resolve("web.conf")}",
                "-Dconfig.file.authentication-service=${run.resolve("login.conf")}",
                "-Dconfig.file.issuer-service=${run.resolve("service.conf")}",
                "-Dconfig.file.issuer2-profiles=${run.resolve("profiles.conf")}",
                "-Dconfig.file.credential-issuer-metadata=${fixtures.resolve("credential-issuer-metadata-key-attestation.conf")}",
                "-cp", "build/install/waltid-issuer-api2/lib/*", "id.walt.issuer2.MainKt"
            ).directory(Path.of("../waltid-issuer-api2").toFile()).redirectErrorStream(true)
                .redirectOutput(run.resolve("issuer.log").toFile()).apply {
                    environment()["ISSUER2_CONFORMANCE_BASE_URL"] = base
                    environment()["ISSUER2_CONFORMANCE_HAIP"] = "true"
                    environment()["ISSUER2_CONFORMANCE_CODE_LIFETIME"] = "60"
                }.start()
            try {
                runBlocking {
                    withTimeout(1.minutes) {
                        while (runCatching { URI("$base/.well-known/openid-credential-issuer/openid4vci").toURL().readText() }.isFailure) {
                            check(process.isAlive) { "Issuer exited. See ${run.resolve("issuer.log")}" }
                            delay(300)
                        }
                    }
                    val metadata = URI("$base/.well-known/openid-credential-issuer/openid4vci").toURL().readText()
                    Files.writeString(run.resolve("metadata.json"), metadata)
                    val asMetadata = URI("$base/.well-known/oauth-authorization-server/openid4vci").toURL().readText()
                    Files.writeString(run.resolve("authorization-server.json"), asMetadata)
                    check(URI("$base/crl/mdoc.crl").toURL().readBytes().contentEquals(pki.crl))
                    val root = Files.readString(fixtures.resolve("../certs/issuer2-haip-root-ca.pem"))
                    ConformanceInterface("localhost", 8443).use { suite ->
                        HaipIssuerMatrix.run(run, "$base/openid4vci", suite, IssuerConformanceTests.clientAttesterJwks,
                            requireNotNull(IssuerConformanceTests.keyAttesterJwks), root, pki.trustAnchorPem,
                            Json.parseToJsonElement(metadata).jsonObject,
                            batchConfigured = ConfigFactory.parseString(serviceConfig).resolve().hasPath("batchCredentialIssuance"))
                    }
                }
            } finally {
                process.destroy()
                if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }
}
