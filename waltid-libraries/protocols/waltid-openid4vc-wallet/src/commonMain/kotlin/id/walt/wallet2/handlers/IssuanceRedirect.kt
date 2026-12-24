@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import io.ktor.http.Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/** A Ktor Url can no longer distinguish scheme:/path from scheme://localhost/path. Never infer one from the other. */
internal fun Url.registeredRedirect(raw: String?): String {
    if (raw == null) return toString()
    require(this == Url("openid://") || this == Url(raw)) { "Conflicting redirect URI settings" }
    return raw
}

/**
 * Keep the released JSON field and generated schema. Only save the original spelling when
 * decoding through Ktor would change it. Other fields still use the generated serializer.
 *
 * @param delegate Generated serializer of a Wallet2 or service request with a redirectUri field.
 * @param rawRedirect Original redirect string for a request whose URL representation is lossy.
 * @param withRedirect Copies the decoded request with the original registration string.
 */
abstract class RedirectRequestSerializer<T : Any>(
    private val delegate: KSerializer<T>,
    private val rawRedirect: (T) -> String?,
    private val withRedirect: (T, String) -> T,
) : KSerializer<T> by delegate {
    override fun deserialize(decoder: Decoder): T {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        val fields = decoder.decodeJsonElement().jsonObject
        val request = decoder.json.decodeFromJsonElement(delegate, fields)
        val raw = fields["redirectUri"]?.jsonPrimitive?.contentOrNull ?: return request
        return if (Url(raw).toString() == raw) request else withRedirect(request, raw)
    }

    override fun serialize(encoder: Encoder, value: T) {
        val raw = rawRedirect(value) ?: return delegate.serialize(encoder, value)
        require(encoder is JsonEncoder) { "Exact native redirect requests require JSON" }
        val fields = encoder.json.encodeToJsonElement(delegate, value).jsonObject
        encoder.encodeJsonElement(JsonObject(fields + ("redirectUri" to JsonPrimitive(raw))))
    }
}

internal object GenerateAuthorizationUrlRequestSerializer : RedirectRequestSerializer<GenerateAuthorizationUrlRequest>(
    GenerateAuthorizationUrlRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)

internal object GenerateBatchAuthorizationUrlRequestSerializer : RedirectRequestSerializer<GenerateBatchAuthorizationUrlRequest>(
    GenerateBatchAuthorizationUrlRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)

internal object ExchangeCodeRequestSerializer : RedirectRequestSerializer<ExchangeCodeRequest>(
    ExchangeCodeRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)

internal object WalletIssuanceSessionRequestSerializer : RedirectRequestSerializer<WalletIssuanceSessionRequest>(
    WalletIssuanceSessionRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)

internal object ReceiveAuthorizedCredentialRequestSerializer : RedirectRequestSerializer<ReceiveAuthorizedCredentialRequest>(
    ReceiveAuthorizedCredentialRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)

internal object ReceiveAuthorizedCredentialsRequestSerializer : RedirectRequestSerializer<ReceiveAuthorizedCredentialsRequest>(
    ReceiveAuthorizedCredentialsRequest.generatedSerializer(), { it.rawRedirectUri }, { request, raw -> request.copy(rawRedirectUri = raw) },
)
