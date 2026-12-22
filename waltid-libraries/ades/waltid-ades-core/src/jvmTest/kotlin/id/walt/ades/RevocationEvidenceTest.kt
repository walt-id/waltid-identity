package id.walt.ades

import id.walt.ades.transport.AdesTransport
import org.bouncycastle.asn1.DERGeneralizedTime
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import id.walt.ades.crypto.AdesDigestAlgorithm
import id.walt.ades.crypto.AdesSignatureAlgorithm
import id.walt.ades.test.TestEntity
import id.walt.ades.test.TestPki
import id.walt.ades.tsp.Rfc3161TimestampClient
import id.walt.ades.validation.AdesSignatureValidator
import id.walt.ades.validation.AdesValidationPolicy
import id.walt.ades.validation.CertificateChainValidator
import id.walt.ades.validation.Indication
import id.walt.ades.validation.RevocationStatus
import id.walt.ades.validation.SubIndication
import id.walt.ades.validation.SignatureEvidence
import id.walt.ades.validation.TimestampEvidence
import id.walt.ades.validation.TimestampType
import id.walt.ades.validation.TimestampValidator
import id.walt.ades.validation.ValidationData
import id.walt.ades.validation.ValidationDataCollector
import id.walt.ades.validation.ValidationDataResolver
import id.walt.ades.x509.RevocationReason
import id.walt.ades.x509.OcspCertId
import id.walt.ades.x509.OcspResponse
import id.walt.ades.x509.X509Crl
import kotlinx.coroutines.test.runTest
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.DistributionPointName
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.IssuingDistributionPoint
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.ReasonFlags
import org.bouncycastle.cert.X509CRLHolder
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cert.ocsp.OCSPReq
import org.bouncycastle.cert.ocsp.RespID
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.toJavaInstant

class RevocationEvidenceTest {
    private val pki = TestPki()
    private val anchors = listOf(pki.root.certificate)

    @Test
    fun respectsCrlCertificateClassAndRejectsPartialReasons() = runTest {
        val resolver = ValidationDataResolver(ValidationData(), null)
        fun scoped(caOnly: Boolean = false, userOnly: Boolean = false, partial: Boolean = false): X509Crl {
            val builder = X509v2CRLBuilder(X509CRLHolder(pki.crl(pki.issuingCa)))
            builder.addExtension(Extension.issuingDistributionPoint, true,
                IssuingDistributionPoint(null, userOnly, caOnly, if (partial) ReasonFlags(ReasonFlags.keyCompromise) else null, false, false))
            return X509Crl(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(pki.issuingCa.keyPair.private)).encoded)
        }
        assertIs<RevocationStatus.Good>(resolver.crlStatus(scoped(userOnly = true), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(caOnly = true), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(partial = true), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(userOnly = true), pki.issuingCa.certificate, pki.root.certificate))
        assertIs<RevocationStatus.Good>(resolver.crlStatus(X509Crl(pki.crl(pki.issuingCa)), pki.signer.certificate, pki.issuingCa.certificate))
    }

    @Test
    fun namedCrlScopeMatchesTheCertificateAndPreservesReasonRestrictions() = runTest {
        fun scoped(issuer: TestEntity, names: GeneralNames, caOnly: Boolean = false): X509Crl {
            val builder = X509v2CRLBuilder(X509CRLHolder(pki.crl(issuer)))
            builder.addExtension(Extension.issuingDistributionPoint, true,
                IssuingDistributionPoint(DistributionPointName(names), false, caOnly, null, false, false))
            return X509Crl(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(issuer.keyPair.private)).encoded)
        }
        fun uri(url: String) = GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, url))
        val signer = pki.signer.certificate
        val url = signer.crlDistributionPoints.single()
        val crl = scoped(pki.issuingCa, uri(url))
        val resolver = ValidationDataResolver(ValidationData(), null)
        assertIs<RevocationStatus.Good>(resolver.crlStatus(crl, signer, pki.issuingCa.certificate))
        val mixedNames = GeneralNames(arrayOf(
            GeneralName(GeneralName.directoryName, X500Name("CN=Issuing CA")),
            GeneralName(GeneralName.uniformResourceIdentifier, url),
        ))
        assertIs<RevocationStatus.Good>(resolver.crlStatus(scoped(pki.issuingCa, mixedNames), signer, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(pki.issuingCa,
            GeneralNames(GeneralName(GeneralName.directoryName, X500Name("CN=Issuing CA")))), signer, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(pki.issuingCa, uri("https://other.example/ca.crl")), signer, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(pki.issuingCa, uri(url), caOnly = true), signer, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(scoped(pki.issuingCa, GeneralNames(GeneralName(GeneralName.dNSName, "test.example"))),
            signer, pki.issuingCa.certificate))
        val noPoint = pki.issue("CN=No distribution point", pki.issuingCa).certificate
        assertNull(resolver.crlStatus(crl, noPoint, pki.issuingCa.certificate))

        val mixed = pki.issue("CN=Scoped reason restrictions", pki.issuingCa, withRevocationInfo = true,
            crlReasons = listOf(ReasonFlags(ReasonFlags.keyCompromise), null)).certificate
        assertNull(resolver.crlStatus(scoped(pki.issuingCa, uri(mixed.crlDistributionPoints[0])), mixed, pki.issuingCa.certificate))
        assertIs<RevocationStatus.Good>(resolver.crlStatus(scoped(pki.issuingCa, uri(mixed.crlDistributionPoints[1])),
            mixed, pki.issuingCa.certificate))
        val wrongSource = object : AdesTransport by pki.transport {
            override suspend fun get(url: String): ByteArray = crl.encoded
        }
        assertNull(ValidationDataResolver(ValidationData(), wrongSource).fetchCrl(mixed, pki.issuingCa.certificate))

        val rootCrl = scoped(pki.root, uri(pki.issuingCa.certificate.crlDistributionPoints.single()))
        val data = ValidationData(certificates = listOf(pki.issuingCa.certificate), crls = listOf(crl, rootCrl))
        assertTrue(CertificateChainValidator(ValidationDataResolver(data, null, anchors), AdesValidationPolicy(anchors))
            .validate(signer, pki.now).passed, "Offline validation must honor named CRL scopes")
        pki.revoke(pki.signer, pki.now - 1.hours)
        assertIs<RevocationStatus.Revoked>(resolver.crlStatus(scoped(pki.issuingCa, uri(url)), signer, pki.issuingCa.certificate))
    }

    @Test
    fun embeddedCrlRetainsCompleteEvidenceAcrossMatchingDistributionPoints() = runTest {
        val url = pki.signer.certificate.crlDistributionPoints.single()
        val mixed = pki.issue("CN=Shared CRL name", pki.issuingCa, withRevocationInfo = true,
            crlReasons = listOf(ReasonFlags(ReasonFlags.keyCompromise), null), crlUrls = listOf(url, url)).certificate
        val restricted = pki.issue("CN=Restricted CRL name", pki.issuingCa, withRevocationInfo = true,
            crlReasons = listOf(ReasonFlags(ReasonFlags.keyCompromise)), crlUrls = listOf(url)).certificate
        val builder = X509v2CRLBuilder(X509CRLHolder(pki.crl(pki.issuingCa)))
        builder.addExtension(Extension.issuingDistributionPoint, true, IssuingDistributionPoint(
            DistributionPointName(GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, url))),
            false, false, null, false, false,
        ))
        val crl = X509Crl(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(pki.issuingCa.keyPair.private)).encoded)
        val data = ValidationData(certificates = listOf(pki.issuingCa.certificate),
            crls = listOf(crl, X509Crl(pki.crl(pki.root))))
        val resolver = ValidationDataResolver(data, null, anchors)
        assertIs<RevocationStatus.Good>(resolver.crlStatus(crl, mixed, pki.issuingCa.certificate))
        assertNull(resolver.crlStatus(crl, restricted, pki.issuingCa.certificate))
        assertTrue(CertificateChainValidator(resolver, AdesValidationPolicy(anchors)).validate(mixed, pki.now).passed)
        assertFalse(CertificateChainValidator(resolver, AdesValidationPolicy(anchors)).validate(restricted, pki.now).passed)
    }

    @Test
    fun delegatedResponderMustBeValidAndNotRevokedAtProduction() = runTest {
        val expired = pki.issue("CN=Expired Responder", pki.issuingCa, eku = KeyPurposeId.id_kp_OCSPSigning,
            ocspNoCheck = true, notBefore = pki.now - 30.days, notAfter = pki.now - 1.days)
        val checked = pki.issue("CN=Checked Responder", pki.issuingCa, eku = KeyPurposeId.id_kp_OCSPSigning, withRevocationInfo = true)
        val currentCrl = X509Crl(pki.crl(pki.issuingCa, pki.now - 6.days))
        assertIs<RevocationStatus.Good>(ValidationDataResolver(ValidationData(crls = listOf(currentCrl)), null)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(ValidationDataResolver(ValidationData(crls = listOf(currentCrl)), null)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate, responderFreshness = 1.hours))
        val staleCrl = X509Crl(pki.crl(pki.issuingCa, pki.now - 8.days))
        assertNull(ValidationDataResolver(ValidationData(crls = listOf(staleCrl)), null)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(ValidationDataResolver(ValidationData(crls = listOf(staleCrl)), null)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate, responderFreshness = 30.days))
        pki.requests.clear()
        assertIs<RevocationStatus.Good>(ValidationDataResolver(ValidationData(crls = listOf(staleCrl)), pki.transport)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        assertTrue(pki.requests.any { it.contains("/crl/") }, "Stale responder evidence must trigger a CRL refresh")
        val goodCrl = X509Crl(pki.crl(pki.issuingCa, pki.now - 1.hours))
        val resolver = ValidationDataResolver(ValidationData(crls = listOf(goodCrl)), null)
        assertNull(resolver.ocspStatus(response(expired), pki.signer.certificate, pki.issuingCa.certificate))
        assertIs<RevocationStatus.Good>(resolver.ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        assertNull(ValidationDataResolver(ValidationData(), null).ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        pki.revoke(checked, pki.now - 2.hours)
        assertNull(ValidationDataResolver(ValidationData(crls = listOf(staleCrl)), pki.transport)
            .ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
        val revoked = ValidationDataResolver(ValidationData(crls = listOf(X509Crl(pki.crl(pki.issuingCa)))), null)
        assertNull(revoked.ocspStatus(response(checked), pki.signer.certificate, pki.issuingCa.certificate))
    }

    @Test
    fun currentEvidenceCannotBeExpiredOrFromTheFuture() {
        val policy = AdesValidationPolicy(anchors)
        val fresh = CertificateChainValidator(ValidationDataResolver(ValidationData(), null, anchors), policy).freshAt(pki.now)
        assertTrue(fresh(RevocationStatus.Good("response", pki.now - 1.hours, pki.now + 1.hours)))
        assertFalse(fresh(RevocationStatus.Good("response", pki.now - 1.hours, pki.now - 1.hours)))
        assertFalse(fresh(RevocationStatus.Good("response", pki.now + 1.hours, pki.now + 1.days)))
        assertFalse(fresh(RevocationStatus.Good("response", pki.now - 2.days, null)))
        assertFalse(fresh(RevocationStatus.Good("response", pki.now - 7.days, pki.now + 1.days)))
        assertFalse(fresh(RevocationStatus.Revoked("response", pki.now + 2.hours, pki.now + 1.hours,
            RevocationReason.KEY_COMPROMISE)))
        assertTrue(fresh(RevocationStatus.Revoked("response", pki.now - 1.hours, pki.now + 1.hours,
            RevocationReason.KEY_COMPROMISE)))
    }

    @Test
    fun crlUpdateIntervalAllowsLongLivedEvidenceButRejectsExpiredAndFutureEvidence() = runTest {
        val oldCrl = X509Crl(pki.crl(pki.issuingCa, pki.now - 6.days))
        val rootCrl = X509Crl(pki.crl(pki.root, pki.now - 6.days))
        val data = ValidationData(certificates = listOf(pki.issuingCa.certificate), crls = listOf(oldCrl, rootCrl))
        val validator = CertificateChainValidator(ValidationDataResolver(data, null, anchors), AdesValidationPolicy(anchors))
        assertTrue(validator.validate(pki.signer.certificate, pki.now).passed,
            "An offline path must accept signed CRLs until their nextUpdate")
        val strict = CertificateChainValidator(ValidationDataResolver(data, null, anchors),
            AdesValidationPolicy(anchors, revocationFreshness = 1.hours))
        assertEquals(SubIndication.TRY_LATER, strict.validate(pki.signer.certificate, pki.now).subIndication)
        val fresh = validator.freshAt(pki.now)
        assertTrue(fresh(RevocationStatus.Good(oldCrl, oldCrl.thisUpdate, oldCrl.nextUpdate)))
        assertFalse(fresh(RevocationStatus.Good(oldCrl, pki.now - 8.days, pki.now - 1.hours)))
        assertFalse(fresh(RevocationStatus.Good(oldCrl, pki.now + 1.hours, pki.now + 7.days)))
        assertFalse(fresh(RevocationStatus.Good(oldCrl, pki.now - 6.days, null)))
        assertTrue(fresh(RevocationStatus.Good(oldCrl, pki.now - 1.hours, null)))
        assertTrue(fresh(RevocationStatus.Good(oldCrl, pki.now - 6.days, pki.now)))
        assertFalse(validator.freshAt(pki.now + 2.days)(RevocationStatus.Good(oldCrl, oldCrl.thisUpdate, oldCrl.nextUpdate)))
    }

    @Test
    fun followsAKeyRolloverWithTheSameCaName() = runTest {
        val rollover = pki.issue(pki.root.name, pki.root, ca = true)
        val leaf = pki.issue("CN=Rollover signer", rollover)
        val data = ValidationData(certificates = listOf(leaf.certificate, rollover.certificate),
            crls = listOf(X509Crl(pki.crl(rollover)), X509Crl(pki.crl(pki.root))))
        val resolver = ValidationDataResolver(data, null, anchors)
        assertEquals(listOf(leaf.certificate, rollover.certificate, pki.root.certificate), resolver.buildChains(leaf.certificate).single())
        assertTrue(CertificateChainValidator(resolver, AdesValidationPolicy(anchors)).validate(leaf.certificate, pki.now).passed)
        val collected = ValidationDataCollector(null, anchors, includeRoot = false).collect(listOf(leaf.certificate), data)
        assertTrue(collected.missing.isEmpty(), collected.missing.toString())
        assertTrue(rollover.certificate in collected.required.certificates)
        assertFalse(pki.root.certificate in collected.required.certificates)
    }

    @Test
    fun historicalRecoveryRequiresFreshIntermediateEvidenceWithAnIndependentValidTsa() = runTest {
        val time = pki.revocationTime - 1.days
        val tsaPki = TestPki(tsaClock = { time })
        val bytes = "proof".encodeToByteArray()
        val token = Rfc3161TimestampClient(tsaPki.tsaUrl, tsaPki.transport)
            .timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(bytes))
        val tsaCrls = listOf(X509Crl(tsaPki.crl(tsaPki.issuingCa, time)), X509Crl(tsaPki.crl(tsaPki.root, time)))
        for (rootCrl in listOf(null, X509Crl(pki.crl(pki.root, time - 8.days)), X509Crl(pki.crl(pki.root, time)))) {
            val evidence = SignatureEvidence("signature", emptyList(), pki.revokedSigner.certificate,
                AdesSignatureAlgorithm.ES256, true,
                certificates = listOf(pki.issuingCa.certificate, tsaPki.issuingCa.certificate),
                crls = tsaCrls + listOfNotNull(X509Crl(pki.crl(pki.issuingCa, time)), rootCrl),
                signatureTimestamps = listOf(TimestampEvidence(TimestampType.SIGNATURE, token, bytes)))
            val result = AdesSignatureValidator(AdesValidationPolicy(anchors + tsaPki.root.certificate)).validate(evidence)
            assertTrue(result.timestamps.single().passed, result.toString())
            assertEquals(rootCrl?.thisUpdate?.let { it >= time - 1.days } == true, result.isValid, result.toString())
        }
    }

    @Test
    fun unauthorizedCrlSignerProvidesNoCurrentOrHistoricalStatus() = runTest {
        val issuer = pki.issue("CN=No CRL signing", pki.root, ca = true, keyUsageBits = KeyUsage.keyCertSign)
        val leaf = pki.issue("CN=Leaf", issuer)
        val crl = X509Crl(pki.crl(issuer))
        val resolver = ValidationDataResolver(ValidationData(), null)
        assertNull(resolver.crlStatus(crl, leaf.certificate, issuer.certificate))
        for (time in listOf(pki.now, pki.now - 1.days)) {
            assertIs<RevocationStatus.Unknown>(ValidationDataResolver(
                ValidationData(crls = listOf(crl)), null,
            ).revocationStatus(leaf.certificate, issuer.certificate, time) { true })
        }
    }

    @Test
    fun certificateReasonRestrictionsPreventAnUnscopedCrlFromClaimingCompleteCoverage() = runTest {
        val keyOnly = ReasonFlags(ReasonFlags.keyCompromise)
        val otherReasons = ReasonFlags(ReasonFlags.cACompromise or ReasonFlags.affiliationChanged or ReasonFlags.superseded or
            ReasonFlags.cessationOfOperation or ReasonFlags.certificateHold or ReasonFlags.privilegeWithdrawn or ReasonFlags.aACompromise)
        for (reasons in listOf(listOf(keyOnly), listOf(keyOnly, otherReasons), listOf(keyOnly, null))) {
            val restricted = pki.issue("CN=Partial CRL reasons", pki.issuingCa, withRevocationInfo = true, crlReasons = reasons)
            val crl = X509Crl(pki.crl(pki.issuingCa))
            assertFalse(restricted.certificate.crlDistributionPointReasons.orEmpty().containsAll((1..8).toList()))
            assertNull(ValidationDataResolver(ValidationData(), null).crlStatus(crl, restricted.certificate, pki.issuingCa.certificate))
            val online = object : AdesTransport by pki.transport {
                override suspend fun get(url: String): ByteArray = crl.encoded
            }
            val result = ValidationDataResolver(ValidationData(), online).fetchCrl(restricted.certificate, pki.issuingCa.certificate)
            if (reasons.last() == null) assertIs<RevocationStatus.Good>(result) else assertNull(result)
        }
    }

    @Test
    fun collectionRefreshesAndExportsUsableCrlEvidence() = runTest {
        val signer = pki.signer.certificate
        val issuer = pki.issuingCa.certificate
        val crl = X509Crl(pki.crl(pki.issuingCa, pki.now - 1.hours))
        var downloads = 0
        val online = object : AdesTransport by pki.transport {
            override suspend fun post(url: String, contentType: String, body: ByteArray, headers: Map<String, String>): ByteArray =
                error("OCSP unavailable")

            override suspend fun get(url: String): ByteArray {
                downloads++
                return crl.encoded
            }
        }
        val data = ValidationData(certificates = listOf(issuer))
        suspend fun verifyCollection(collector: ValidationDataCollector, available: ValidationData) {
            val before = downloads
            val result = collector.collect(listOf(signer), available)
            assertTrue(downloads > before)
            assertTrue(result.missing.isEmpty(), result.missing.toString())
            val offline = ValidationDataResolver(result.required, null, listOf(issuer))
            assertTrue(CertificateChainValidator(offline, AdesValidationPolicy(listOf(issuer))).validate(signer, pki.now).passed)
        }
        verifyCollection(ValidationDataCollector(online, listOf(issuer)), data)
        verifyCollection(ValidationDataCollector(online, listOf(issuer), reuseWindow = Duration.ZERO),
            data.copy().also { it.add(crl) })

        val mixed = pki.issue("CN=Multiple distribution points", pki.issuingCa, withRevocationInfo = true,
            crlReasons = listOf(ReasonFlags(ReasonFlags.keyCompromise), null)).certificate
        val incomplete = ValidationDataCollector(online, listOf(issuer)).collect(listOf(mixed), data)
        assertTrue(incomplete.missing.isNotEmpty())
        assertTrue(incomplete.required.crls.isEmpty())
    }

    @Test
    fun collectionFallsBackOnlyToUsableEmbeddedEvidenceWhenRefreshFails() = runTest {
        val issuer = pki.issuingCa.certificate
        val signer = pki.signer.certificate
        val offline = object : AdesTransport by pki.transport {
            override suspend fun get(url: String): ByteArray = error("CRL service unavailable")
            override suspend fun post(url: String, contentType: String, body: ByteArray, headers: Map<String, String>): ByteArray =
                error("OCSP service unavailable")
        }
        val expired = X509Crl(pki.crl(pki.issuingCa, pki.now - 8.days))
        val usable = X509Crl(pki.crl(pki.issuingCa, pki.now - 1.days))
        for (transport in listOf(null, offline)) {
            val collector = ValidationDataCollector(transport, listOf(issuer))
            val incomplete = collector.collect(listOf(signer), ValidationData(crls = listOf(expired)))
            assertTrue(incomplete.missing.isNotEmpty())
            assertTrue(incomplete.required.crls.isEmpty())
            val complete = collector.collect(listOf(signer), ValidationData(crls = listOf(expired, usable)))
            assertTrue(complete.missing.isEmpty())
            assertEquals(listOf(usable), complete.required.crls)
        }
    }

    @Test
    fun collectionPreservesDelegatedResponderEvidenceAtProductionTime() = runTest {
        val issuer = pki.issuingCa.certificate
        val signer = pki.signer.certificate
        val responder = pki.issue("CN=Delegated responder", pki.issuingCa, eku = KeyPurposeId.id_kp_OCSPSigning, withRevocationInfo = true)
        val supportingCrl = X509Crl(pki.crl(pki.issuingCa, pki.now - 2.hours))
        val ocsp = response(responder, pki.now - 1.hours)
        val online = object : AdesTransport by pki.transport {
            override suspend fun post(url: String, contentType: String, body: ByteArray, headers: Map<String, String>) = ocsp.encoded
        }
        for (transport in listOf(null, online)) {
            val data = ValidationData(crls = listOf(supportingCrl))
            if (transport == null) data.add(ocsp)
            val result = ValidationDataCollector(transport, listOf(issuer)).collect(listOf(signer), data)
            assertTrue(result.missing.isEmpty(), result.missing.toString())
            assertEquals(listOf(ocsp), result.required.ocsps)
            assertTrue(result.required.contains(responder.certificate))
            assertTrue(result.required.contains(supportingCrl))
            val offline = ValidationDataResolver(result.required, null, listOf(issuer))
            assertIs<RevocationStatus.Good>(offline.ocspStatus(result.required.ocsps.single(), signer, issuer))
        }
    }

    @Test
    fun collectionRequiresEvidenceForAnOrdinarySignerWithTheNoCheckExtension() = runTest {
        val issuer = pki.issuingCa.certificate
        val signer = pki.issue("CN=Document signer", pki.issuingCa, ocspNoCheck = true).certificate
        val collector = ValidationDataCollector(null, listOf(issuer))
        assertTrue(collector.collect(listOf(signer), ValidationData()).missing.isNotEmpty())
        val crl = X509Crl(pki.crl(pki.issuingCa))
        val result = collector.collect(listOf(signer), ValidationData(crls = listOf(crl)))
        assertTrue(result.missing.isEmpty())
        assertTrue(result.required.contains(crl))
    }

    @Test
    fun collectionRecognizesASelfSignedTerminusWithoutEstablishingTrust() = runTest {
        val data = ValidationData(certificates = listOf(pki.signer.certificate, pki.issuingCa.certificate, pki.root.certificate),
            crls = listOf(X509Crl(pki.crl(pki.issuingCa)), X509Crl(pki.crl(pki.root))))
        val collected = ValidationDataCollector(null).collect(listOf(pki.signer.certificate), data)
        assertTrue(collected.missing.isEmpty(), collected.missing.toString())
        assertFalse(CertificateChainValidator(ValidationDataResolver(data, null), AdesValidationPolicy())
            .validate(pki.signer.certificate, pki.now).passed)
        val incomplete = ValidationData(certificates = listOf(pki.signer.certificate, pki.issuingCa.certificate), crls = data.crls)
        assertTrue(ValidationDataCollector(null).collect(listOf(pki.signer.certificate), incomplete).missing.isNotEmpty())
    }

    @Test
    fun timestampCmsSuppliesTheOnlyTsaRevocationRecord() = runTest {
        val bytes = "CMS-only TSA status".encodeToByteArray()
        pki.tsaClock = { pki.now }
        val baseline = ValidationData(certificates = listOf(pki.issuingCa.certificate),
            crls = listOf(X509Crl(pki.crl(pki.root))))
        val collected = ValidationDataCollector(pki.transport, anchors)
            .collect(listOf(pki.tsa.certificate), baseline.copy()).required
        val records = listOf(
            ValidationData(crls = listOf(X509Crl(pki.crl(pki.issuingCa)))),
            ValidationData(ocsps = collected.ocsps),
        )
        assertTrue(records[1].ocsps.isNotEmpty())
        for (record in records) {
            for (embedded in listOf(false, true)) {
                pki.timestampValidationData = if (embedded) record else ValidationData()
                val token = Rfc3161TimestampClient(pki.tsaUrl, pki.transport)
                    .timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(bytes))
                val chain = CertificateChainValidator(ValidationDataResolver(baseline.copy(), null, anchors), AdesValidationPolicy(anchors))
                val result = TimestampValidator(chain).validate(TimestampEvidence(TimestampType.SIGNATURE, token, bytes))
                assertEquals(embedded, result.passed, result.toString())
            }
        }
    }

    @Test
    fun timestampValidationRejectsTsaEvidenceStaleBeforeItsControlTime() = runTest {
        val bytes = "timestamp freshness".encodeToByteArray()
        pki.tsaClock = { pki.now }
        val token = Rfc3161TimestampClient(pki.tsaUrl, pki.transport)
            .timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(bytes))
        for (stale in listOf(false, true)) {
            val pool = ValidationData(certificates = listOf(pki.issuingCa.certificate), crls = listOf(
                X509Crl(pki.crl(pki.issuingCa)), X509Crl(pki.crl(pki.root, if (stale) pki.now - 8.days else pki.now)),
            ))
            val chain = CertificateChainValidator(ValidationDataResolver(pool, null, anchors), AdesValidationPolicy(anchors))
            val result = TimestampValidator(chain).validate(TimestampEvidence(TimestampType.SIGNATURE, token, bytes))
            assertEquals(!stale, result.passed, result.toString())
        }
    }

    @Test
    fun intermediateExpiryCanUseAValidHistoricalTimestamp() = runTest {
        val ca = pki.issue("CN=Short-lived CA", pki.root, ca = true, notBefore = pki.now - 30.days, notAfter = pki.now + 1.hours)
        val leaf = pki.issue("CN=Long-lived signer", ca)
        val bytes = "proof".encodeToByteArray()
        val token = Rfc3161TimestampClient(pki.tsaUrl, pki.transport).timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(bytes))
        val data = ValidationData(certificates = listOf(ca.certificate, pki.issuingCa.certificate),
            crls = listOf(X509Crl(pki.crl(ca)), X509Crl(pki.crl(pki.root))))
        val evidence = SignatureEvidence("signature", emptyList(), leaf.certificate, AdesSignatureAlgorithm.ES256, true,
            certificates = data.certificates, crls = data.crls,
            signatureTimestamps = listOf(TimestampEvidence(TimestampType.SIGNATURE, token, bytes)))
        val result = AdesSignatureValidator(AdesValidationPolicy(anchors, validationTime = pki.now + 2.hours, transport = pki.transport)).validate(evidence)
        assertTrue(result.isValid, result.toString())
        assertTrue(result.timestamps.single().passed)
    }

    @Test
    fun staleOnlineOcspFallsBackToAFreshCrl() = runTest {
        val stale = response(pki.ocspResponder, pki.now - 2.days).encoded
        val requests = mutableListOf<String>()
        val online = object : AdesTransport by pki.transport {
            override suspend fun post(url: String, contentType: String, body: ByteArray, headers: Map<String, String>): ByteArray {
                requests += "ocsp"
                return stale
            }
            override suspend fun get(url: String): ByteArray {
                requests += "crl"
                return pki.transport.get(url)
            }
        }
        val resolver = ValidationDataResolver(ValidationData(), online)
        val fresh = CertificateChainValidator(resolver, AdesValidationPolicy(anchors)).freshAt(pki.now)
        val result = resolver.revocationStatus(pki.signer.certificate, pki.issuingCa.certificate, pki.now, fresh = fresh)
        assertIs<X509Crl>(assertIs<RevocationStatus.Good>(result).source)
        assertTrue(requests.indexOf("crl") > requests.indexOf("ocsp"))
    }

    @Test
    fun postExpiryCrlAbsenceRequiresRetentionEvidence() = runTest {
        val expired = pki.expiredSigner.certificate
        val crl = X509Crl(pki.crl(pki.issuingCa))
        val resolver = ValidationDataResolver(ValidationData(), null)
        assertNull(resolver.crlStatus(crl, expired, pki.issuingCa.certificate))
        val builder = X509v2CRLBuilder(X509CRLHolder(crl.encoded))
        builder.addExtension(ASN1ObjectIdentifier("2.5.29.60"), false,
            DERGeneralizedTime(Date.from((expired.notAfter - 1.days).toJavaInstant())))
        val retained = X509Crl(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(pki.issuingCa.keyPair.private)).encoded)
        assertIs<RevocationStatus.Good>(resolver.crlStatus(retained, expired, pki.issuingCa.certificate))
        val historical = X509Crl(pki.crl(pki.issuingCa, expired.notAfter - 1.hours))
        assertIs<RevocationStatus.Good>(resolver.crlStatus(historical, expired, pki.issuingCa.certificate))
    }

    private suspend fun response(responder: TestEntity, produced: Instant = pki.now): OcspResponse {
        val request = OCSPReq(OcspResponse.request(OcspCertId.of(pki.signer.certificate, pki.issuingCa.certificate)))
        val builder = BasicOCSPRespBuilder(RespID(responder.holder.subject))
        builder.addResponse(request.requestList.single().certID, CertificateStatus.GOOD,
            Date.from(produced.toJavaInstant()), Date.from((produced + 1.days).toJavaInstant()))
        return OcspResponse(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(responder.keyPair.private),
            arrayOf(responder.holder), Date.from(produced.toJavaInstant())).encoded)
    }
}
