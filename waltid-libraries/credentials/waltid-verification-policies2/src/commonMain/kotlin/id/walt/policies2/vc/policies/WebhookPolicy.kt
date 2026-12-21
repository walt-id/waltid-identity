package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.WebhookPolicyException
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.walt.webdatafetching.config.RequestConfiguration
import id.walt.webdatafetching.utils.UrlUtils
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
@SerialName("webhook")
data class WebhookPolicy(
    val url: String,

    @SerialName("basicauth_username")
    val basicAuthUsername: String? = null,
    @SerialName("basicauth_password")
    val basicAuthPassword: String? = null,

    @SerialName("bearerauth_token")
    val bearerAuthToken: String? = null,
) : CredentialVerificationPolicy2() {
    override val id = "webhook"

    companion object {
        private val web = WebDataFetcher(WebDataFetcherId.WEBHOOK_POLICY2)
    }

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> {
        val response = try {
            web.fetch<JsonElement>(
                url = UrlUtils.parseUrl(url),
                useCache = false,
                customRequestConfig = RequestConfiguration(
                    auth = when {
                        basicAuthUsername != null && basicAuthPassword != null -> RequestConfiguration.HttpAuthConfiguration.BasicAuth(
                            username = basicAuthUsername,
                            password = basicAuthPassword
                        )

                        bearerAuthToken != null -> RequestConfiguration.HttpAuthConfiguration.BearerAuth(bearerAuthToken)
                        else -> null
                    }
                )
            ) {
                method = web.dataFetcherConfiguration.request?.method?.ktorHttpMethod ?: HttpMethod.Post
                contentType(ContentType.Application.Json)
                context.getService<String>(PolicyServiceKey.VERIFICATION_SESSION_ID)?.let {
                    headers["X-Verification-Session-Id"] = it.encodeURLParameter()
                }
                setBody(credential)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            return Result.failure(IllegalArgumentException("Could not obtain a JSON response from the policy webhook", cause))
        }

        return if (response.success) Result.success(response.body)
        else Result.failure(WebhookPolicyException(response.body))

    }
}
