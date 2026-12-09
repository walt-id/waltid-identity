package id.walt.wallet2.mobile.issuance

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.walletprovider.WalletProviderHttpClient
import id.walt.wallet2.walletprovider.walletProviderVerificationKey
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.attestation.HttpWalletAttestationProvider
import id.waltid.openid4vci.wallet.attestation.WalletAttestationProvider
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

internal class IssuanceProviders(
    configuration: WalletProviderConfig?,
    private val keyAttestation: (suspend (String) -> KeyAttestationDecision)?,
    attestationConfig: WalletAttestationConfig?,
    attestationProvider: WalletAttestationProvider?,
    providedHttpClient: HttpClient?,
) {
    private val ownedClient = if (providedHttpClient == null && (configuration != null || attestationConfig != null)) {
        HttpClient {
            followRedirects = false
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
    } else null

    private val client = configuration?.let { config ->
        WalletProviderHttpClient(
            baseUrl = config.baseUrl,
            servicePath = config.servicePath,
            bearerToken = config.bearerToken,
            hostHeader = config.hostHeader,
            composition = config.composition.wireValue,
            httpClient = providedHttpClient ?: requireNotNull(ownedClient),
            verificationKeyFromJwt = { jwt ->
                walletProviderVerificationKey(jwt) { pem ->
                    X509CertificateUtil.parseCertificatePem(pem)
                        .restoreSubjectPublicKey(CryptoRuntime(defaultSoftwareKeyProviders()))
                }
            },
        )
    }

    private val keyProvider = client.takeUnless { configuration?.composition == WalletProviderConfig.Composition.WalletInstance }

    fun configure(wallet: Wallet) {
        if (keyAttestation == null) {
            keyProvider?.let(wallet::attachKeyAttestationProvider)
        } else {
            wallet.attachKeyAttestationProviderResolver { issuer ->
                when (val choice = keyAttestation.invoke(issuer)) {
                    is KeyAttestationDecision.Custom -> choice.provider
                    KeyAttestationDecision.WalletProvider -> keyProvider
                    KeyAttestationDecision.Reject -> throw IllegalArgumentException("The key attestation policy rejected this issuer")
                }
            }
        }
    }

    val canDelegateKeys get() = keyAttestation != null && keyProvider != null

    val attestationAssembler: ClientAttestationAssembler? = when {
        client != null && configuration?.composition != WalletProviderConfig.Composition.Key ->
            ClientAttestationAssembler(client)
        attestationProvider != null -> ClientAttestationAssembler(attestationProvider)
        attestationConfig != null -> ClientAttestationAssembler(
            HttpWalletAttestationProvider(
                baseUrl = attestationConfig.baseUrl,
                attesterPath = attestationConfig.attesterPath,
                bearerToken = attestationConfig.bearerToken,
                hostHeader = attestationConfig.hostHeader,
                httpClient = providedHttpClient ?: requireNotNull(ownedClient),
            )
        )
        else -> null
    }

    fun close() { ownedClient?.close() }
}
