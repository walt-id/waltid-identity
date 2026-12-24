package id.walt.commons.web.plugins

import io.github.smiley4.ktorswaggerui.swaggerUI
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SwaggerBundleTest {
    @Test
    fun `Swagger routes serve the patched bundled sanitizer without a CDN`() = testApplication {
        application { routing { route("/swagger") { swaggerUI("/api.json") } } }
        assertEquals(HttpStatusCode.OK, client.get("/swagger/index.html").status)
        val bundle = client.get("/swagger/swagger-ui-bundle.js")
        assertEquals(HttpStatusCode.OK, bundle.status)
        val version = assertNotNull(Regex("DOMPurify\\.version=\"(\\d+)\\.(\\d+)\\.(\\d+)\"").find(bundle.bodyAsText()))
        val (major, minor, patch) = version.groupValues.drop(1).map(String::toInt)
        assertTrue(major > 3 || major == 3 && (minor > 4 || minor == 4 && patch >= 17), version.value)
        assertEquals(HttpStatusCode.OK, client.get("/swagger/swagger-ui.css").status)
        assertEquals(HttpStatusCode.OK, client.get("/swagger/oauth2-redirect.html").status)
    }
}
