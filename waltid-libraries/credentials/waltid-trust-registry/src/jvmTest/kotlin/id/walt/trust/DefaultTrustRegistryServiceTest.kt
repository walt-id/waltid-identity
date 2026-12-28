package id.walt.trust

import id.walt.trust.model.*
import id.walt.trust.service.DefaultTrustRegistryService
import id.walt.trust.service.withTrustListServer
import id.walt.trust.store.InMemoryTrustStore
import id.walt.trust.utils.HashUtils
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class DefaultTrustRegistryServiceTest {

    @Test
    fun `resolves leaf to registry root when root is omitted from presented chain`() = runTest {
        val chain = TestCertificates.createChain()
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        assertTrue(service.loadSourceFromContent(
            "root",
            lote(chain.root),
            options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
        ).success)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(chain.leaf)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertTrue(decision.evidence.any { it.type == "CERTIFICATE_PATH" })
        assertEquals(
            TestCertificates.derBase64(chain.root),
            decision.evidence.singleOrNull { it.type == "DIRECT_ISSUING_CA" }?.value,
        )
    }

    @Test
    fun `rejects leaf when registry contains unrelated root`() = runTest {
        val credentialChain = TestCertificates.createChain("Credential")
        val unrelated = TestCertificates.createChain("Unrelated")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        assertTrue(service.loadSourceFromContent(
            "root",
            lote(unrelated.root),
            options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
        ).success)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(credentialChain.leaf)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.NOT_TRUSTED, decision.decision)
    }

    @Test
    fun `a leaf pinned in the registry supplies no issuing CA`() = runTest {
        val chain = TestCertificates.createChain()
        val decision = loteService(chain.leaf).resolveCertificateChain(
            listOf(TestCertificates.pem(chain.leaf)), Clock.System.now(),
        )
        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertTrue(decision.evidence.none { it.type == "DIRECT_ISSUING_CA" })
    }

    @Test
    fun `resolves leaf presented with its registry root`() = runTest {
        val chain = TestCertificates.createChain()
        val service = loteService(chain.root)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(chain.leaf), TestCertificates.pem(chain.root)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertTrue(decision.evidence.any { it.type == "CERTIFICATE_PATH" })
    }

    @Test
    fun `rejects unrelated leaf presented with the registry root`() = runTest {
        val chain = TestCertificates.createChain("Credential")
        val attacker = TestCertificates.createChain("Attacker")
        val service = loteService(chain.root)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(attacker.leaf), TestCertificates.pem(chain.root)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.NOT_TRUSTED, decision.decision)
    }

    @Test
    fun `rejects expired leaf registered by exact certificate`() = runTest {
        val chain = TestCertificates.createChain("Expired")
        val service = loteService(chain.leaf)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(chain.leaf)),
            instant = Clock.System.now() + 2.days
        )

        assertEquals(TrustDecisionCode.NOT_TRUSTED, decision.decision)
    }

    @Test
    fun `fingerprint-only leaf is trusted by exact match`() = runTest {
        val chain = TestCertificates.createChain("Pinned")
        val service = fingerprintOnlyService(chain.leaf)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(chain.leaf), TestCertificates.pem(chain.root)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertTrue(decision.warnings.any { it.contains("exact certificate match") })
    }

    @Test
    fun `fingerprint-only root is trusted only for a leaf it issued`() = runTest {
        val chain = TestCertificates.createChain("Fingerprint")
        val attacker = TestCertificates.createChain("Attacker")
        val service = fingerprintOnlyService(chain.root)

        suspend fun resolve(vararg certificates: X509Certificate) = service.resolveCertificateChain(
            certificateChainPemOrDer = certificates.map(TestCertificates::pem),
            instant = Clock.System.now()
        ).decision

        assertEquals(TrustDecisionCode.TRUSTED, resolve(chain.leaf, chain.root))
        assertEquals(TrustDecisionCode.NOT_TRUSTED, resolve(attacker.leaf, chain.root))
    }

    @Test
    fun `fingerprint-only root does not trust an expired leaf it issued`() = runTest {
        val chain = TestCertificates.createChain("Expired", leafNotAfter = java.time.Instant.now().minusSeconds(1))
        val service = fingerprintOnlyService(chain.root)

        val decision = service.resolveCertificateChain(
            certificateChainPemOrDer = listOf(TestCertificates.pem(chain.leaf), TestCertificates.pem(chain.root)),
            instant = Clock.System.now()
        )

        assertEquals(TrustDecisionCode.NOT_TRUSTED, decision.decision)
    }

    @Test
    fun `fingerprint-only intermediate is trusted only for a leaf it issued`() = runTest {
        val chain = TestCertificates.createChainWithIntermediate("Intermediate")
        val attacker = TestCertificates.createChain("Attacker")
        val service = fingerprintOnlyService(chain.intermediate)

        suspend fun resolve(vararg certificates: X509Certificate) = service.resolveCertificateChain(
            certificateChainPemOrDer = certificates.map(TestCertificates::pem),
            instant = Clock.System.now()
        ).decision

        assertEquals(TrustDecisionCode.TRUSTED, resolve(chain.leaf, chain.intermediate))
        assertEquals(TrustDecisionCode.NOT_TRUSTED, resolve(attacker.leaf, chain.intermediate))
    }

    @Test
    fun `validates compact JWS LoTE with independently pinned signer`() = runTest {
        val signer = TestCertificates.createChain("Source Signer")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val signedLote = compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private)

        val result = service.loadSourceFromContent(
            sourceId = "signed-lote",
            content = signedLote,
            options = SourceLoadOptions(
                acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
                trustedSignerCertificates = listOf(TestCertificates.derBase64(signer.root))
            )
        )

        assertTrue(result.success, result.error)
        val source = service.listSources().first()
        assertEquals(AuthenticityState.AUTHENTICATED, source.assurance.authenticityState)
        assertTrue(source.assurance.accepted)
        assertEquals("JWS_COMPACT", source.metadata["signatureFormat"])
        assertNotNull(source.metadata["signerCertificateSha256"])
    }

    @Test
    fun `routes signed LoTE JSON that mentions TSL element names to the JSON parser`() = runTest {
        val signer = TestCertificates.createChain("LoTE Publisher")
        val json = lote(signer.root, operatorName = "TrustServiceStatusList Publisher")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "signed-lote",
            content = compactJws(json, signer.root, signer.rootKeyPair.private),
            options = SourceLoadOptions(SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        assertTrue(result.success, result.error)
        assertEquals(TrustListFormat.ETSI_TS_119_602_JSON, service.listSources().first().format)
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    fun `loads and refreshes a compact JWS LoTE from a URL with a pinned signer`() = runBlocking {
        val signer = TestCertificates.createChain("URL Source Signer")
        val body = compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private)
        withTrustListServer("\uFEFF$body\r\n", "application/jwt") { url ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            val strict = SourceLoadOptions(acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED)

            val options = strict.copy(trustedSignerCertificates = listOf(TestCertificates.derBase64(signer.root)))
            val loaded = service.loadSourceFromUrl("pid", url, options)
            assertTrue(loaded.success, loaded.error)
            assertEquals(1, loaded.entitiesLoaded)
            assertEquals(AuthenticityState.AUTHENTICATED, loaded.assurance?.authenticityState)
            assertEquals(TrustListFormat.ETSI_TS_119_602_JSON, service.listSources().first().format)

            val rejected = service.loadSourceFromUrl("pid", "$url?replacement", strict)
            assertEquals(SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED, rejected.errorCode)

            val refreshed = service.refreshSource("pid")
            assertTrue(refreshed.success, refreshed.error)
            assertEquals(AuthenticityState.AUTHENTICATED, refreshed.assurance?.authenticityState)
            assertEquals(url, service.listSources().first().sourceUrl)
        }
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    fun `a background refresh of a compact JWS LoTE skips it unchanged, stores a newer one and refuses an older one`() = runBlocking {
        val signer = TestCertificates.createChain("URL Source Signer")
        fun signed(sequence: Int) = compactJws(lote(signer.root, sequence = sequence), signer.root, signer.rootKeyPair.private)
        val served = AtomicReference(signed(1))
        withTrustListServer({ served.get() }, "application/jwt") { url ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            val options = SourceLoadOptions(
                acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
                trustedSignerCertificates = listOf(TestCertificates.derBase64(signer.root))
            )
            val loaded = service.loadSourceFromUrl("pid", url, options)
            assertTrue(loaded.success, loaded.error)

            val unchanged = service.refreshSourceFromUrl("pid", url, options, skipUnchanged = true)
            assertTrue(unchanged.success && unchanged.unchanged, "the same signed list is not loaded again: $unchanged")

            served.set(signed(2))
            val newer = service.refreshSourceFromUrl("pid", url, options, skipUnchanged = true)
            assertTrue(newer.success && !newer.unchanged, "a newer signed list is stored: $newer")
            assertEquals(AuthenticityState.AUTHENTICATED, newer.assurance?.authenticityState)
            assertEquals("2", service.listSources().first().sequenceNumber)

            served.set(signed(1))
            val older = service.refreshSourceFromUrl("pid", url, options, skipUnchanged = true)
            assertEquals(SourceLoadErrorCode.SOURCE_NOT_NEWER, older.errorCode, "the sequence number inside the JWS orders it: $older")
            assertEquals("2", service.listSources().first().sequenceNumber)
        }
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    fun `an unchanged list whose signer certificate expired since it was stored is refused, not skipped`() = runBlocking {
        val signer = TestCertificates.createChain("Expiring Source Signer", leafNotAfter = java.time.Instant.now().minusSeconds(1))
        val expired = compactJws(lote(signer.root), signer.leaf, signer.leafKeyPair.private)
        val options = SourceLoadOptions(
            acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
            trustedSignerCertificates = listOf(TestCertificates.derBase64(signer.root))
        )
        withTrustListServer(expired, "application/jwt") { url ->
            val store = InMemoryTrustStore()
            val service = DefaultTrustRegistryService(store)
            // The same list as stored while its signer was still valid: same URL, bytes and admission settings. The
            // admission settings come from a list the root signs itself, loaded under the same options.
            val probe = service.loadSourceFromContent(
                "probe", compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private), null, options
            )
            assertTrue(probe.success, probe.error)
            val admittedEarlier = assertNotNull(store.getSource("probe")).copy(
                sourceId = "pid",
                sourceUrl = url,
                displayName = "admitted while its signer was valid",
                metadata = store.getSource("probe")!!.metadata +
                    (DefaultTrustRegistryService.CONTENT_SHA256_METADATA_KEY to HashUtils.sha256Hex(expired.encodeToByteArray()))
            )
            store.replaceSourceData(admittedEarlier, emptyList(), emptyList(), emptyList())

            val refresh = service.refreshSourceFromUrl("pid", url, options, skipUnchanged = true)

            assertEquals(SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED, refresh.errorCode, "the expired signer is checked again: $refresh")
            assertTrue(!refresh.success && !refresh.unchanged, "$refresh")
            assertEquals(admittedEarlier, store.getSource("pid"), "the stored list stays")
        }
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    fun `allow unsigned never falls back to the payload of a tampered JWS`() = runBlocking {
        val signer = TestCertificates.createChain("URL Source Signer")
        val signed = compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private)
        val changed = compactJws(lote(signer.root, operatorName = "Changed"), signer.root, signer.rootKeyPair.private)
        val tampered = changed.substringBeforeLast('.') + "." + signed.substringAfterLast('.')
        withTrustListServer(tampered, "application/json") { url ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            val options = SourceLoadOptions(acceptancePolicy = SourceAcceptancePolicy.ALLOW_UNSIGNED)
            val result = service.loadSourceFromUrl("pid", url, options)
            assertEquals(SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED, result.errorCode)
            assertEquals(null, service.listSources().firstOrNull())
        }
    }

    @Test
    fun `rejects compact JWS LoTE without configured signer trust`() = runTest {
        val signer = TestCertificates.createChain("Untrusted Source Signer")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "signed-lote",
            content = compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private),
            options = SourceLoadOptions()
        )

        assertEquals(false, result.success)
        assertTrue(result.error.orEmpty().contains("trusted signer certificate"))
    }

    @Test
    fun `valid signature policy verifies compact JWS without claiming signer trust`() = runTest {
        val signer = TestCertificates.createChain("Integrity Signer")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "integrity-only",
            content = compactJws(lote(signer.root), signer.root, signer.rootKeyPair.private),
            options = SourceLoadOptions(SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        assertTrue(result.success, result.error)
        assertEquals(AuthenticityState.INTEGRITY_VERIFIED, result.assurance?.authenticityState)
        assertEquals(SignerTrust.NOT_EVALUATED, result.assurance?.signerTrust)
        assertEquals(true, result.assurance?.accepted)
    }

    @Test
    fun `reports parsing failure separately from valid compact JWS integrity`() = runTest {
        val signer = TestCertificates.createChain("Malformed Payload Signer")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "malformed-payload",
            content = compactJws("{not-json}", signer.root, signer.rootKeyPair.private),
            options = SourceLoadOptions(SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        assertEquals(false, result.success)
        assertEquals(SourceLoadErrorCode.PARSE_FAILED, result.errorCode)
        assertEquals(SignatureStatus.VALID, result.assurance?.signatureStatus)
        assertEquals(AuthenticityState.INTEGRITY_VERIFIED, result.assurance?.authenticityState)
        assertEquals(false, result.assurance?.accepted)
    }

    @Test
    fun `rejects XML inside a compact JWS LoTE envelope`() = runTest {
        val signer = TestCertificates.createChain("XML Source Signer")
        val xml = requireNotNull(javaClass.getResource("/sample-tl.xml")).readText()
        val signedXml = compactJws(xml, signer.root, signer.rootKeyPair.private)
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val policies = listOf(
            SourceLoadOptions(trustedSignerCertificates = listOf(TestCertificates.derBase64(signer.root))),
            SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNVERIFIED)
        )

        for (options in policies) {
            val result = service.loadSourceFromContent("signed-xml", signedXml, options = options)
            assertEquals(SourceLoadErrorCode.UNKNOWN_FORMAT, result.errorCode, options.acceptancePolicy.name)
        }
        assertEquals(null, service.listSources().firstOrNull())
    }

    @Test
    fun `fail closed policy rejects unsigned source without activating it`() = runTest {
        val chain = TestCertificates.createChain("Unsigned")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "unsigned",
            content = lote(chain.root),
            options = SourceLoadOptions()
        )

        assertEquals(false, result.success)
        assertEquals(SourceLoadErrorCode.SOURCE_NOT_ACCEPTED, result.errorCode)
        assertEquals(SignatureStatus.NOT_PRESENT, result.assurance?.signatureStatus)
        assertEquals(false, result.assurance?.accepted)
        assertEquals(null, service.listSources().firstOrNull())
    }

    @Test
    fun `explicit unsigned policy admits source and permits resolution`() = runTest {
        val chain = TestCertificates.createChain("Explicit Unsigned")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())

        val result = service.loadSourceFromContent(
            sourceId = "unsigned",
            content = lote(chain.root),
            options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
        )
        val decision = service.resolveByProviderId("https://example.org/ListOfTrustedEntities/test-root", Clock.System.now())

        assertTrue(result.success, result.error)
        assertEquals(AuthenticityState.UNVERIFIED, result.assurance?.authenticityState)
        assertEquals(true, result.assurance?.accepted)
        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertEquals(true, decision.sourceAssurance.accepted)
    }

    @Test
    fun `saved PID provider IDs survive list reordering and never move to another provider`() = runTest {
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val root = TestCertificates.createChain("Provider service").root
        val north = "North" to "NTRAT-100"
        val south = "South" to "Shared trading name"
        val east = "East" to "Shared trading name"

        suspend fun refresh(vararg providers: Pair<String, String?>, certificate: X509Certificate = root) {
            val result = service.loadSourceFromContent("pid-list", lote(certificate, mapOf(*providers), annexD = true),
                options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
            assertTrue(result.success, result.error)
        }
        suspend fun resolve(id: String) = service.resolveByProviderId(id, Clock.System.now())

        refresh(north, south)
        val northId = service.listTrustedEntities().first { it.legalName == north.first }.entityId
        val southId = service.listTrustedEntities().first { it.legalName == south.first }.entityId
        for (providers in listOf(listOf(south, north), listOf(east, south, north))) {
            refresh(*providers.toTypedArray())
            for ((id, name) in listOf(northId to north.first, southId to south.first)) {
                val saved = resolve(id)
                assertEquals(TrustDecisionCode.TRUSTED, saved.decision)
                assertEquals(name, saved.matchedEntity?.legalName)
            }
        }

        refresh(south)
        assertEquals(TrustDecisionCode.NOT_TRUSTED, resolve(northId).decision)
        assertEquals(south.first, resolve(southId).matchedEntity?.legalName)
        refresh(north, south, certificate = TestCertificates.createChain("Rotated service").root)
        assertEquals(north.first, resolve(northId).matchedEntity?.legalName)
        assertEquals(TrustDecisionCode.NOT_TRUSTED, resolve(southId).decision)

        val duplicate = service.loadSourceFromContent(
            "pid-list", lote(root, mapOf(north, "Another provider" to north.second), annexD = true),
            options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED),
        )
        assertEquals(SourceLoadErrorCode.PARSE_FAILED, duplicate.errorCode)
        assertEquals(north.first, resolve(northId).matchedEntity?.legalName)
    }

    @Test
    fun `one provider using one CA for both PID roles resolves issuance in either service order`() = runTest {
        val chain = TestCertificates.createChain("Dual role provider")
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val issuance = "http://uri.etsi.org/19602/SvcType/PID/Issuance"
        val revocation = "http://uri.etsi.org/19602/SvcType/PID/Revocation"
        val presented = listOf(TestCertificates.derBase64(chain.leaf))
        for (roles in listOf(listOf(issuance, revocation), listOf(revocation, issuance))) {
            val loaded = service.loadSourceFromContent("pid-list", lote(chain.root, serviceTypes = roles),
                options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
            assertTrue(loaded.success, loaded.error)
            for (requested in listOf(null, revocation)) {
                val decision = service.resolveCertificateChain(presented, Clock.System.now(), expectedServiceType = requested)
                assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
                assertEquals(requested ?: issuance, decision.matchedService?.serviceType)
            }
        }
    }

    @Test
    fun `resolution rejects persisted data from a source that was not admitted`() = runTest {
        val store = InMemoryTrustStore()
        store.upsertSource(
            TrustSource(
                sourceId = "unaccepted",
                sourceFamily = SourceFamily.LOTE,
                displayName = "Unaccepted source",
                assurance = SourceAssurance(
                    signatureStatus = SignatureStatus.NOT_PRESENT,
                    signerTrust = SignerTrust.NOT_APPLICABLE,
                    authenticityState = AuthenticityState.UNVERIFIED,
                    acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
                    accepted = false
                )
            )
        )
        store.upsertEntities(
            listOf(TrustedEntity("provider", "unaccepted", TrustedEntityType.PID_PROVIDER, "Provider"))
        )
        store.upsertServices(
            listOf(TrustedService("provider::service", "unaccepted", "provider", "PID_PROVIDER", TrustStatus.GRANTED))
        )

        val decision = DefaultTrustRegistryService(store)
            .resolveByProviderId("provider", Clock.System.now())

        assertEquals(TrustDecisionCode.NOT_TRUSTED, decision.decision)
        assertTrue(decision.evidence.any { it.type == "SOURCE_NOT_ACCEPTED" })
    }

    private suspend fun loteService(certificate: X509Certificate) =
        DefaultTrustRegistryService(InMemoryTrustStore()).apply {
            assertTrue(loadSourceFromContent(
                "root",
                lote(certificate),
                options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
            ).success)
        }

    /** A source that registers [certificate] by SHA-256 fingerprint only, without its DER. */
    private suspend fun fingerprintOnlyService(certificate: X509Certificate): DefaultTrustRegistryService {
        val store = InMemoryTrustStore()
        store.upsertSource(
            TrustSource(
                sourceId = "fingerprints",
                sourceFamily = SourceFamily.LOTE,
                displayName = "Fingerprint-only source",
                assurance = SourceAssurance(acceptancePolicy = SourceAcceptancePolicy.ALLOW_UNSIGNED, accepted = true)
            )
        )
        store.upsertEntities(
            listOf(TrustedEntity("provider", "fingerprints", TrustedEntityType.PID_PROVIDER, "Provider"))
        )
        store.upsertServices(
            listOf(TrustedService("provider::service", "fingerprints", "provider", "PID_PROVIDER", TrustStatus.GRANTED))
        )
        store.upsertIdentities(
            listOf(
                ServiceIdentity(
                    identityId = "provider::certificate",
                    sourceId = "fingerprints",
                    entityId = "provider",
                    serviceId = "provider::service",
                    certificateSha256Hex = HashUtils.computeCertificateSha256(TestCertificates.derBase64(certificate))
                )
            )
        )
        return DefaultTrustRegistryService(store)
    }

    private fun lote(
        root: X509Certificate,
        providers: Map<String, String?> = mapOf("Test Root" to null),
        serviceTypes: List<String> = listOf("http://uri.etsi.org/TrstSvc/Svctype/CA/QC"),
        annexD: Boolean = false,
        operatorName: String = "Test Operator",
        sequence: Int = 1,
    ): String = buildJsonObject {
        put("LoTE", buildJsonObject {
            put("ListAndSchemeInformation", buildJsonObject {
                put("LoTEVersionIdentifier", JsonPrimitive(1))
                put("LoTESequenceNumber", JsonPrimitive(sequence))
                put("LoTEType", JsonPrimitive("http://uri.etsi.org/19602/LoTEType/EUPIDProvidersList"))
                if (annexD) put("StatusDeterminationApproach", JsonPrimitive("http://uri.etsi.org/19602/PIDProvidersList/StatusDetn/EU"))
                put("SchemeOperatorName", buildJsonArray { add(multilingual(operatorName)) })
                put("SchemeTerritory", JsonPrimitive("AT"))
                put("ListIssueDateTime", JsonPrimitive("2026-01-01T00:00:00Z"))
                put("NextUpdate", JsonPrimitive("2099-01-01T00:00:00Z"))
            })
            put("TrustedEntitiesList", JsonArray(providers.map { (name, registration) ->
                buildJsonObject {
                    put("TrustedEntityInformation", buildJsonObject {
                        put("TEName", buildJsonArray { add(multilingual(name)) })
                        if (registration != null) put("TETradeName", buildJsonArray { add(multilingual(registration)) })
                        put("TEAddress", buildJsonObject {
                            put("TEPostalAddress", buildJsonArray {
                                add(buildJsonObject {
                                    put("lang", JsonPrimitive("en"))
                                    put("StreetAddress", JsonPrimitive("Example street 1"))
                                    put("Locality", JsonPrimitive("Vienna"))
                                    put("Country", JsonPrimitive("AT"))
                                })
                            })
                            put("TEElectronicAddress", buildJsonArray {
                                add(buildJsonObject {
                                    put("lang", JsonPrimitive("en"))
                                    put("uriValue", JsonPrimitive("https://example.org"))
                                })
                            })
                        })
                        put("TEInformationURI", buildJsonArray {
                            add(buildJsonObject {
                                put("lang", JsonPrimitive("en"))
                                put("uriValue", JsonPrimitive("https://example.org/ListOfTrustedEntities/test-root"))
                            })
                        })
                    })
                    put("TrustedEntityServices", JsonArray(serviceTypes.map { serviceType ->
                        buildJsonObject {
                            put("ServiceInformation", buildJsonObject {
                                put("ServiceName", buildJsonArray { add(multilingual("Test CA")) })
                                put("ServiceDigitalIdentity", buildJsonObject {
                                    put("X509Certificates", buildJsonArray {
                                        add(buildJsonObject {
                                            put("val", JsonPrimitive(TestCertificates.derBase64(root)))
                                        })
                                    })
                                })
                                put("ServiceTypeIdentifier", JsonPrimitive(serviceType))
                                put("ServiceStatus", JsonPrimitive("http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted"))
                            })
                        }
                    }))
                }
            }))
        })
    }.toString()

    private fun multilingual(value: String) = buildJsonObject {
        put("lang", JsonPrimitive("en"))
        put("value", JsonPrimitive(value))
    }

    private fun compactJws(
        payload: String,
        signerCertificate: X509Certificate,
        privateKey: java.security.PrivateKey
    ): String {
        val urlEncoder = Base64.getUrlEncoder().withoutPadding()
        val certificateDer = TestCertificates.derBase64(signerCertificate)
        val thumbprint = urlEncoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(signerCertificate.encoded)
        )
        val header = buildJsonObject {
            put("alg", JsonPrimitive("ES256"))
            put("x5c", buildJsonArray { add(JsonPrimitive(certificateDer)) })
            put("x5t#S256", JsonPrimitive(thumbprint))
        }.toString()
        val headerPart = urlEncoder.encodeToString(header.toByteArray(StandardCharsets.UTF_8))
        val payloadPart = urlEncoder.encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$headerPart.$payloadPart"
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(privateKey)
            update(signingInput.toByteArray(StandardCharsets.US_ASCII))
            sign()
        }
        return "$signingInput.${urlEncoder.encodeToString(signature)}"
    }
}
