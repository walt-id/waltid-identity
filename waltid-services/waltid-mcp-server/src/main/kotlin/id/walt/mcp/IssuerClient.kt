package id.walt.mcp

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

/** The parts of an Issuer API 2 profile that are safe and useful to show a model; subject data is left out. */
@Serializable
data class ProfileSummary(
    val profileId: String,
    val name: String,
    val credentialConfigurationId: String,
    val issuerDid: String? = null,
)

/** A failure whose message may be shown to the MCP client. */
class ServiceException(message: String, cause: Throwable? = null) : Exception(message, cause)

class IssuerClient(private val http: HttpClient, baseUrl: String) {
    private val baseUrl = baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun listProfiles(): List<ProfileSummary> {
        val response = try {
            http.get("$baseUrl/issuer2/profiles")
        } catch (e: IOException) {
            throw ServiceException("Cannot reach Issuer API 2 at $baseUrl. Is it running?", e)
        }
        if (!response.status.isSuccess()) {
            throw ServiceException("Issuer API 2 answered HTTP ${response.status.value} when listing profiles.")
        }
        return try {
            json.decodeFromString(response.bodyAsText())
        } catch (e: IllegalArgumentException) {
            throw ServiceException("Issuer API 2 at $baseUrl returned an unexpected profile list.", e)
        }
    }
}
