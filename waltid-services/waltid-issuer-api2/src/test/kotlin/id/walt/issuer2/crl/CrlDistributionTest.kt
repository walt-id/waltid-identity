package id.walt.issuer2.crl

import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.web.modules.OpenApiModule
import id.walt.issuer2.service.crl.CrlDistributionService
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.issuer2.testsupport.installIssuer2WithConfigFiles
import id.walt.issuer2.web.installCrlDistribution
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.openApi
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.asn1.x509.CRLReason
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class CrlDistributionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun issuerModuleServesInlineSignedBytesAndStrongEtagForEveryEncoding() = testApplication {
        val ca = TestCrlAuthority(directory, Clock.System.now() - 1.seconds)
        val crl = ca.crl(BigInteger.ONE, revoked = true)
        val config = ca.config(withFile = false)
        val point = config.points.single().copy(sourceDerBase64 = Base64.getEncoder().encodeToString(crl))
        val etag = "\"${MessageDigest.getInstance("SHA-256").digest(crl).toHexString()}\""
        try {
            installIssuer2WithConfigFiles(configureServiceConfig = { it.copy(crlDistribution = config.copy(points = listOf(point))) })
            for (encoding in listOf("identity", "gzip", "deflate")) {
                val response = client.get("/crl/test.crl") { header(HttpHeaders.AcceptEncoding, encoding) }
                assertEquals(HttpStatusCode.OK, response.status)
                val disposition = ContentDisposition.parse(assertNotNull(response.headers[HttpHeaders.ContentDisposition]))
                assertEquals("attachment", disposition.disposition)
                assertEquals(point.name, disposition.parameter(ContentDisposition.Parameters.FileName))
                assertNull(response.headers[HttpHeaders.ContentEncoding])
                assertContentEquals(crl, response.body<ByteArray>())
                assertEquals(etag, response.headers[HttpHeaders.ETag])
            }
            val cached = client.get("/crl/test.crl") {
                header(HttpHeaders.AcceptEncoding, "gzip")
                header(HttpHeaders.IfNoneMatch, etag)
            }
            assertEquals(HttpStatusCode.NotModified, cached.status)
            assertEquals(etag, cached.headers[HttpHeaders.ETag])
        } finally {
            clearIssuer2TestEnvironment()
        }
    }

    @Test
    fun openApiDescribesTheConfiguredCrlDownload() = testApplication {
        application {
            install(OpenApi) { schemas { generator = OpenApiModule.createGenerator() } }
            routing { route("api.json") { openApi() } }
        }
        val config = TestCrlAuthority(directory).config(withFile = true)
        application { installCrlDistribution(config, CrlDistributionService(config, PersistenceConfiguration())) }
        val spec = Json.parseToJsonElement(client.get("/api.json").bodyAsText()).jsonObject
        val get = spec.getValue("paths").jsonObject.getValue("/crl/test.crl").jsonObject.getValue("get").jsonObject
        val condition = get.getValue("parameters").jsonArray.single { it.jsonObject["name"]?.jsonPrimitive?.content == HttpHeaders.IfNoneMatch }
        assertEquals("header", condition.jsonObject.getValue("in").jsonPrimitive.content)
        val responses = get.getValue("responses").jsonObject
        assertEquals(setOf("200", "304", "404", "503"), responses.keys)
        for (status in listOf("200", "304")) assertNotNull(responses.getValue(status).jsonObject.getValue("headers").jsonObject[HttpHeaders.ETag])
        assertNotNull(responses.getValue("200").jsonObject.getValue("headers").jsonObject[HttpHeaders.ContentDisposition])
        val schema = responses.getValue("200").jsonObject.getValue("content").jsonObject
            .getValue("application/pkix-crl").jsonObject.getValue("schema").jsonObject
        assertEquals("binary", schema.getValue("format").jsonPrimitive.content)
    }

    @Test
    fun invalidInlineCrlOrCaIsNeverServed() = runTest {
        val ca = TestCrlAuthority(directory)
        val signed = ca.crl(BigInteger.ONE)
        val encoded = Base64.getEncoder().encodeToString(signed)
        signed[signed.lastIndex] = (signed.last().toInt() xor 1).toByte()
        val config = ca.config(withFile = false)
        val point = config.points.single()
        for (invalid in listOf(
            point.copy(sourceDerBase64 = "invalid base64!"),
            point.copy(sourceDerBase64 = Base64.getEncoder().encodeToString(signed)),
            point.copy(sourceDerBase64 = encoded, trustedCaCertificatePem = "incomplete-ca-fixture"),
        )) {
            CrlDistributionService(config.copy(points = listOf(invalid)), clock = ca.clock).use { service ->
                service.refresh()
                assertNull(service.current(point.name))
            }
        }
    }

    @Test
    fun rejectsBlankCaAndConflictingCrlSources() {
        val point = TestCrlAuthority(directory).config(withFile = true).points.single()
        assertFailsWith<IllegalArgumentException> { point.copy(trustedCaCertificatePem = " ") }
        assertFailsWith<IllegalArgumentException> { point.copy(sourceDerBase64 = "another CRL") }
    }

    @Test
    fun memoryRouteRevalidatesAndExpiresTheLastVerifiedCopy() = testApplication {
        val ca = TestCrlAuthority(directory)
        val config = ca.config(withFile = true, interval = 1)
        val service = CrlDistributionService(config, clock = ca.clock)
        application { installCrlDistribution(config, service) }
        val path = "/crl/test.crl"
        assertEquals(HttpStatusCode.NotFound, client.get("/crl/unknown.crl").status)
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get(path).status)

        val first = ca.crl(BigInteger.ONE)
        Files.write(ca.source, first)
        // Let the application-owned job discover the mounted file.
        withContext(Dispatchers.IO) {
            withTimeout(10.seconds) {
                while (client.get(path).status != HttpStatusCode.OK) delay(50)
            }
        }
        val response = client.get(path)
        assertContentEquals(first, response.body<ByteArray>())
        assertEquals("application/pkix-crl", response.headers[HttpHeaders.ContentType])
        assertEquals("public, no-cache, must-revalidate, no-transform", response.headers[HttpHeaders.CacheControl])
        val etag = assertNotNull(response.headers[HttpHeaders.ETag])
        for (condition in listOf(etag, "*", "\"old\", W/$etag")) {
            assertEquals(HttpStatusCode.NotModified, client.get(path) { header(HttpHeaders.IfNoneMatch, condition) }.status)
        }

        for (bad in listOf(
            ca.crl(BigInteger.ZERO), ca.crl(BigInteger.ONE, revoked = true),
            ca.crl(BigInteger.TWO, thisUpdate = ca.start - 1.seconds), first.copyOf(20),
            ca.crl(BigInteger.TWO, revoked = true, reason = CRLReason.keyCompromise),
        )) {
            Files.write(ca.source, bad)
            service.refresh()
            assertContentEquals(first, client.get(path).body<ByteArray>())
        }
        val revoked = ca.crl(BigInteger.TWO, revoked = true)
        Files.write(ca.source, revoked)
        service.refresh()
        assertContentEquals(revoked, client.get(path) { header(HttpHeaders.IfNoneMatch, etag) }.body<ByteArray>())
        Files.delete(ca.source)
        service.refresh()
        assertContentEquals(revoked, client.get(path).body<ByteArray>())
        ca.now = ca.end
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get(path) { header(HttpHeaders.IfNoneMatch, "*") }.status)
    }
}
