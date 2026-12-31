package id.walt.verifier.mobile

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.CredentialStatusEntry
import id.walt.credentials.status.CredentialStatusLimits
import id.walt.credentials.status.CredentialStatusResolver
import id.walt.credentials.status.StatusMeaning
import id.walt.credentials.status.code
import id.walt.credentials.status.entries
import id.walt.credentials.status.failure
import id.walt.credentials.status.hasCheckError
import id.walt.credentials.status.meaning
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.proximity.ReaderDocumentPolicy
import id.walt.mdoc.proximity.ReaderPolicies
import id.walt.mdoc.proximity.ReaderPolicyOutcome
import id.walt.policies2.vc.policies.status.signature.msoStatusListSignerAuthorizer
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.TimeoutConfiguration
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/** Reads the issuer's signed status information with the evaluator shared by the wallet and Verifier2 policies. */
internal class CredentialStatusPolicy(private val client: HttpClient? = null) : ReaderDocumentPolicy {
    override val id: String = ReaderPolicies.CREDENTIAL_STATUS

    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun verify(document: Document, issuerRoot: X509Certificate): ReaderDocumentPolicy.Decision {
        // Keep well inside the session deadline: the operator and holder are both waiting.
        val limits = CredentialStatusLimits(requestTimeout = 10.seconds, resolutionTimeout = 15.seconds)
        val fetcher = if (client == null) WebDataFetcher.direct(
            "verifier-credential-status",
            WebDataFetchingConfiguration(
                maxResponseBytes = limits.maxResponseBytes.toLong(),
                timeouts = TimeoutConfiguration(requestTimeout = limits.requestTimeout),
            ),
        ) else null
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val signed = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .encode(coseCompliantCbor.encodeToByteArray(document))
            val credential = CredentialParser.handleMdocs(signed, base64 = true).second
            return CredentialStatusResolver(
                client = client ?: requireNotNull(fetcher).httpClient,
                scope = scope,
                now = Clock.System::now,
                limits = limits,
                signerAuthorizer = msoStatusListSignerAuthorizer(InMemoryTrustStore(listOf(issuerRoot))),
            ).use { it.resolve(credential).metadata.decide() }
        } finally {
            scope.cancel()
            fetcher?.close()
        }
    }
}

private val adverse = setOf(StatusMeaning.REVOKED, StatusMeaning.INVALID, StatusMeaning.SUSPENDED)

internal fun CredentialStatus.decide(): ReaderDocumentPolicy.Decision {
    // An adverse answer stands even when another reference could not be checked.
    entries.firstNotNullOfOrNull { entry -> entry.meaning?.takeIf { it in adverse } }?.let {
        return ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.FAILED, it.name.lowercase())
    }
    return when {
        this is CredentialStatus.DiscoveryFailed -> unavailable("malformed_status")
        entries.isEmpty() -> ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.NOT_APPLICABLE, "no_status_reference")
        entries.all { it.meaning == StatusMeaning.CLEAR && !it.hasCheckError } ->
            ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.PASSED)
        else -> unavailable(entries.first { it.meaning != StatusMeaning.CLEAR || it.hasCheckError }.reason())
    }
}

private fun unavailable(detail: String) = ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.UNAVAILABLE, detail)

private fun CredentialStatusEntry.reason(): String = when (this) {
    is CredentialStatusEntry.Unsupported -> "unsupported_status"
    is CredentialStatusEntry.Malformed -> "malformed_status"
    else -> when (val cause = failure) {
        null -> "unknown_status"
        CheckFailure.Reason.TRANSPORT, CheckFailure.Reason.TIMEOUT -> "network"
        else -> cause.code.lowercase()
    }
}
