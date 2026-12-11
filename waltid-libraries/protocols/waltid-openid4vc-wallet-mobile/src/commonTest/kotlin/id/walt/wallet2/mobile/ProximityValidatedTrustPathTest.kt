package id.walt.wallet2.mobile

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.mobile.proximity.trust.ProximityCertificateRevocationResult
import id.walt.wallet2.mobile.proximity.trust.ProximityConfiguredReaderTrustEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlFetchResult
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlFetcher
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlRevocationEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlScope
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderEvidence
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderRevocationPolicy
import id.walt.wallet2.mobile.proximity.ProximityReaderRevocationState
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustAnchor
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustConfiguration
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

class ProximityValidatedTrustPathTest {
    @Test
    fun validatedScopeStopsAtSelectedAnchorAndChecksRevokedIntermediates() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        try {
            val root = ReaderCertificateProfileFixture.create(runtime, rootHasCrl = false)
            val intermediate = ReaderCertificateProfileFixture.create(runtime, parent = root)
            val leafCrl = intermediate.crl().encodeToBase64Url()
            val goodIntermediateCrl = root.crl().encodeToBase64Url()
            val revokedIntermediateCrl = root.crl(listOf(intermediate.root)).encodeToBase64Url()
            val rootDer = root.root.encodedDer.toByteArray().encodeToBase64Url()
            val intermediateDer = intermediate.root.encodedDer.toByteArray().encodeToBase64Url()
            val evidence = ProximityReaderEvidence(
                ProximityReaderAuthenticationScope.WholeRequest,
                certificateChainDerBase64Url = listOf(
                    intermediate.leaf.encodedDer.toByteArray().encodeToBase64Url(), intermediateDer
                )
            )

            suspend fun evaluate(
                anchor: String,
                revoked: Boolean,
                scope: ProximityCrlScope
            ): ProximityReaderTrustDecision {
                val crl = ProximityCrlRevocationEvaluator(
                    listOf(rootDer, intermediateDer), scope,
                    ProximityCrlFetcher { url, _ ->
                        ProximityCrlFetchResult.Available(
                            if (url.endsWith("/intermediate-crl")) {
                                if (revoked) revokedIntermediateCrl else goodIntermediateCrl
                            } else leafCrl
                        )
                    })
                return ProximityConfiguredReaderTrustEvaluator(
                    ProximityReaderTrustConfiguration(
                        trustAnchors = listOf(ProximityReaderTrustAnchor(anchor)),
                        revocationPolicy = ProximityReaderRevocationPolicy.Check(crl),
                    )
                ).evaluate(evidence)
            }
            assertEquals(
                ProximityReaderRevocationState.Good,
                evaluate(rootDer, false, ProximityCrlScope.ValidatedPath).revocation
            )
            assertEquals(
                ProximityReaderTrustState.Revoked,
                evaluate(rootDer, true, ProximityCrlScope.ValidatedPath).state
            )
            // The configured intermediate is outside the required revocation path.
            assertEquals(
                ProximityReaderRevocationState.Good,
                evaluate(intermediateDer, true, ProximityCrlScope.ValidatedPath).revocation
            )
            assertEquals(
                ProximityReaderRevocationState.Indeterminate,
                evaluate(
                    rootDer,
                    false,
                    ProximityCrlScope.ReaderCertificateAndIssuingAuthorities
                ).revocation
            )
            var rawFetches = 0
            val raw = ProximityCrlRevocationEvaluator(
                listOf(rootDer), ProximityCrlScope.ValidatedPath,
                ProximityCrlFetcher { _, _ -> rawFetches++; ProximityCrlFetchResult.Unavailable })
            assertIs<ProximityCertificateRevocationResult.Indeterminate>(raw.evaluate(evidence))
            val wrapped = ProximityConfiguredReaderTrustEvaluator(ProximityReaderTrustConfiguration(
                trustAnchors = listOf(ProximityReaderTrustAnchor(rootDer)),
                revocationPolicy = ProximityReaderRevocationPolicy.Check { raw.evaluate(it) },
            )).evaluate(evidence)
            assertEquals(ProximityReaderRevocationState.Indeterminate, wrapped.revocation)
            assertEquals(0, rawFetches)
        } finally {
            runtime.close()
        }
    }
}
