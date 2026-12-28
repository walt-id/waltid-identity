package id.walt.ades.cbades

import id.walt.ades.cbades.cbor.Cbor
import id.walt.ades.cbades.cbor.CborItem
import id.walt.ades.cbades.cbor.asMap
import id.walt.ades.cbades.cbor.cbor
import id.walt.ades.crypto.AdesDigestAlgorithm
import id.walt.ades.crypto.AdesSigningCredentials
import id.walt.ades.model.Commitment
import id.walt.ades.model.CommitmentType
import id.walt.ades.model.SignaturePolicyIdentifier
import id.walt.ades.model.SignatureProductionPlace
import id.walt.ades.test.TestPki
import id.walt.ades.transport.AdesTransport
import id.walt.ades.tsp.Rfc3161TimestampClient
import id.walt.ades.tsp.TimeStampToken
import id.walt.ades.tsp.TimestampSource
import id.walt.ades.validation.AdesLevel
import id.walt.ades.validation.AdesValidationPolicy
import id.walt.ades.validation.CheckStatus
import id.walt.ades.validation.DocumentValidationResult
import id.walt.ades.validation.Indication
import id.walt.ades.validation.SubIndication
import id.walt.ades.validation.ValidationData
import id.walt.ades.validation.ValidationDataCollector
import id.walt.ades.validation.TimestampType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

class CbAdesTest {
    private val pki = TestPki()
    private val payload = "Homo quisque faber ipse fortunae suae".encodeToByteArray()
    private val docs = mapOf("https://example.org/a.pdf" to "document A".encodeToByteArray(), "https://example.org/b.pdf" to "document B".encodeToByteArray())

    @Test
    fun detachedDocumentRetrievalRequiresAnExplicitResolver() = runTest {
        var requests = 0
        val transport = object : AdesTransport by pki.transport {
            override suspend fun get(url: String): ByteArray {
                requests++
                return docs.getValue(url)
            }
        }
        val parameters = CbAdesSignatureParameters(detachedReferences = DetachedReferences(listOf(docs.keys.first())))
        assertFailsWith<IllegalStateException> {
            CbAdesSigner(CbAdesSigningContext(transport = transport)).signSign1(null, pki.credentials(), parameters)
        }
        assertEquals(0, requests)
        val resolver = DocumentResolver.http(transport)
        val signed = CbAdesSigner(CbAdesSigningContext(documentResolver = resolver)).signSign1(null, pki.credentials(), parameters)
        assertEquals(1, requests)
        validator.validate(signed.encode()).assertPassed(AdesLevel.B_B)
    }

    private val context = CbAdesSigningContext(
        timestampSource = Rfc3161TimestampClient(pki.tsaUrl, pki.transport),
        archiveTimestampSource = Rfc3161TimestampClient(pki.tsa2Url, pki.transport),
        transport = pki.transport,
        trustAnchors = listOf(pki.root.certificate),
        documentResolver = DocumentResolver.of(docs),
    )
    private val signer = CbAdesSigner(context)
    private val validator = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = pki.transport), DocumentResolver.of(docs))

    private suspend fun archive(message: CoseMessage.Sign1, source: TimestampSource = context.timestampSource!!): CoseMessage.Sign1 {
        val input = CbAdesImprints.arcTst(true, message.headers.protectedBytes, null, ByteArray(0), payload,
            message.signature, message.headers.uHeaders, ArcTstImprintMode.BSTR_WRAPPED)
        val token = source.timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(input))
        return message.withHeaders(message.headers.appendUHeader(UHeaderElement.of(CbAdesLabels.ARC_TST,
            CbAdesComponents.tstContainer(listOf(token)))))
    }

    @Test
    fun digestOnlySignersAreEmbeddedBeforeReturningLongTermLevels() = runTest {
        val parameters = CbAdesSignatureParameters(certificatePlacement = CertificatePlacement.NONE,
            certificateDigests = AdesDigestAlgorithm.SHA256)
        val offline = CbAdesValidator(AdesValidationPolicy(context.trustAnchors))
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            offline.validate(signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = level, certificatePlacement = parameters.certificatePlacement, certificateDigests = parameters.certificateDigests)).encode()).assertPassed(level)
            val bt = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T, certificatePlacement = parameters.certificatePlacement, certificateDigests = parameters.certificateDigests))
            val supplied = CbAdesSigner(CbAdesSigningContext(timestampSource = context.timestampSource,
                transport = pki.transport, trustAnchors = context.trustAnchors,
                additionalValidationData = ValidationData(certificates = pki.credentials().certificateChain)))
            offline.validate(supplied.augment(bt, level).encode()).assertPassed(level)
            assertFailsWith<IllegalArgumentException> { signer.augment(bt, level) }
        }
    }

    @Test
    fun existingTimestampAuthoritiesMustBeKnownBeforeCollectingLongTermEvidence() = runTest {
        val unknown = CbAdesSigner(CbAdesSigningContext(timestampSource = pki.timestampSource(pki.tsa2, includeCertificate = false)))
        val signatureOnly = unknown.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T))
        val content = unknown.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(contentTimestamp = true))
        val contentAndSignature = signer.augment(content, AdesLevel.B_T)
        val supplied = CbAdesSigner(CbAdesSigningContext(timestampSource = context.timestampSource,
            transport = pki.transport, trustAnchors = context.trustAnchors,
            additionalValidationData = ValidationData(certificates = listOf(pki.tsa2.certificate))))
        val offline = CbAdesValidator(AdesValidationPolicy(context.trustAnchors, strictTimestamps = true))
        for (input in listOf(signatureOnly, contentAndSignature)) {
            for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
                val before = pki.requests.size
                val failure = assertFailsWith<IllegalArgumentException> { signer.augment(input, level) }
                assertEquals("Timestamp signer certificate not found", failure.message)
                assertEquals(before, pki.requests.size, "Missing earlier TSA evidence must stop before requesting an archive")
                val result = offline.validate(supplied.augment(input, level).encode())
                result.assertPassed(level)
                assertTrue(result.signatures.single().timestamps.all { it.passed }, result.describe())
            }
        }
    }

    @Test
    fun aNewArchiveAuthorityIsCompletedBeforeReturningTheDocument() = runTest {
        val lt = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LT))
        val other = CbAdesSigner(CbAdesSigningContext(timestampSource = Rfc3161TimestampClient(pki.tsa2Url, pki.transport),
            transport = pki.transport, trustAnchors = context.trustAnchors))
        val lta = other.augment(lt, AdesLevel.B_LTA) as CoseMessage.Sign1
        val result = CbAdesValidator(AdesValidationPolicy(context.trustAnchors)).validate(lta.encode())
        result.assertPassed(AdesLevel.B_LTA)
        assertTrue(result.signatures.single().timestamps.all { it.passed })
        assertEquals(CbAdesLabels.VAL_DATA, lta.headers.uHeaders.last().label)
    }

    @Test
    fun longTermSigningRequiresCompleteRevocationEvidence() = runTest {
        val incomplete = CbAdesSigner(CbAdesSigningContext(timestampSource = context.timestampSource,
            trustAnchors = context.trustAnchors))
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            val failure = assertFailsWith<IllegalStateException> {
                incomplete.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = level))
            }
            assertTrue(failure.message.orEmpty().startsWith("Incomplete validation data:"))
        }
    }

    @Test
    fun detachedDocumentsAreReadOncePerSigningOperation() = runTest {
        val uri = docs.keys.first()
        for (byHash in listOf(false, true)) {
            for (multiple in listOf(false, true)) {
                var reads = 0
                val changing = CbAdesSigner(CbAdesSigningContext(timestampSource = context.timestampSource,
                    transport = context.transport, trustAnchors = context.trustAnchors,
                    documentResolver = DocumentResolver { "version-${++reads}".encodeToByteArray() }))
                for (version in 1..2) {
                    val parameters = CbAdesSignatureParameters(level = AdesLevel.B_LTA,
                        detachedReferences = DetachedReferences(listOf(uri), byHash = byHash))
                    val signed = if (multiple) changing.signSign(null, listOf(pki.credentials() to parameters,
                        pki.credentials(pki.secondSigner) to parameters))
                    else changing.signSign1(null, pki.credentials(), parameters)
                    assertEquals(version, reads)
                    val resolved = DocumentResolver.of(mapOf(uri to "version-$version".encodeToByteArray()))
                    val result = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), strictTimestamps = true), resolved)
                        .validate(signed.encode())
                    result.assertPassed(AdesLevel.B_LTA)
                }
            }
        }
    }

    private fun DocumentValidationResult.describe() = signatures.joinToString("\n") { s ->
        "${s.signatureId}: ${s.indication}/${s.subIndication} level=${s.level} " + s.checks.filter { it.status.name != "PASSED" && it.status.name != "INFO" }.joinToString { "${it.id}: ${it.message}" }
    } + documentChecks.filter { it.status.name == "FAILED" }.joinToString { it.message }

    private fun DocumentValidationResult.assertPassed(level: AdesLevel? = null) {
        assertEquals(Indication.TOTAL_PASSED, indication, describe())
        if (level != null) assertTrue(signatures.all { it.level == level }, describe())
    }

    @Test
    fun omittingTheRootRetainsASameNameRolloverIntermediate() = runTest {
        val rollover = pki.issue(pki.root.name, pki.root, ca = true)
        val leaf = pki.issue("CN=Rollover signing leaf", rollover)
        val credentials = AdesSigningCredentials(pki.credentials(leaf).key,
            listOf(leaf.certificate, rollover.certificate, pki.root.certificate))
        val signed = signer.signSign1(payload, credentials, CbAdesSignatureParameters(includeRootInChain = false))
        val chain = CbAdesComponents.parseX5chain(signed.headers.protected(CbAdesLabels.X5CHAIN))!!
        assertEquals(listOf(leaf.certificate, rollover.certificate), chain)
    }

    @Test
    fun cborRoundTripIsByteExact() {
        val item = CborItem.Map(listOf(CborItem.int(1) to CborItem.int(-7), CborItem.int(268) to CborItem.Array(listOf(ByteArray(300).cbor())), "x".cbor() to CborItem.Tag(32, "u".cbor())))
        val enc = Cbor.encode(item)
        assertContentEquals(enc, Cbor.encode(Cbor.decode(enc)))
        assertTrue(Cbor.isDeterministicallyEncoded(enc))
        assertTrue(!Cbor.isDeterministicallyEncoded(byteArrayOf(0x18, 0x01)), "non-preferred integer encoding")
    }

    @Test
    fun emptyProtectedMapsUseTheEmptyByteStringSignatureInput() = runTest {
        val empty = ByteArray(0)
        val encodedEmpty = byteArrayOf(0xa0.toByte())
        val nonempty = byteArrayOf(0xa1.toByte(), 0x18, 0x01, 0x26)
        assertContentEquals(CoseStructures.sign1ToBeSigned(empty, empty, payload),
            CoseStructures.sign1ToBeSigned(encodedEmpty, empty, payload))
        val expected = Cbor.encode(CborItem.Array(listOf("Signature".cbor(), empty.cbor(), nonempty.cbor(), empty.cbor(), payload.cbor())))
        assertContentEquals(expected, CoseStructures.signToBeSigned(encodedEmpty, nonempty, empty, payload))
        assertContentEquals(CoseStructures.signToBeSigned(nonempty, empty, empty, payload),
            CoseStructures.signToBeSigned(nonempty, encodedEmpty, empty, payload))
        val message = signer.signSign(payload, listOf(pki.credentials() to CbAdesSignatureParameters(),
            pki.credentials(pki.secondSigner) to CbAdesSignatureParameters()))
        for (protected in listOf(empty, encodedEmpty)) {
            val wire = CoseMessage.Sign(CoseHeaders(protected, message.headers.unprotected), message.payload, message.signers, message.tagged)
            validator.validate(wire.encode()).assertPassed(AdesLevel.B_B)
        }
    }

    @Test
    fun bbSign1TaggedAndUntagged() = runTest {
        for (tagged in listOf(true, false)) {
            val msg = signer.signSign1(payload, pki.credentials(), tagged = tagged)
            val bytes = msg.encode()
            assertEquals(if (tagged) 0xd2.toByte() else 0x84.toByte(), bytes[0])
            validator.validate(bytes).assertPassed(AdesLevel.B_B)
        }
    }

    @Test
    fun allSignedHeaderParameters() = runTest {
        val policyDoc = "policy document".encodeToByteArray()
        val params = CbAdesSignatureParameters(
            contentType = "text/plain",
            x5tDigest = AdesDigestAlgorithm.SHA512,
            certificateDigests = AdesDigestAlgorithm.SHA256,
            includeKid = true,
            commitments = listOf(Commitment(CommitmentType.PROOF_OF_ORIGIN.uri), Commitment(CommitmentType.PROOF_OF_APPROVAL.uri, "approved")),
            productionPlace = SignatureProductionPlace(country = "FR", locality = "Sophia Antipolis", postalCode = "06921"),
            claimedAttributes = listOf(ClaimedAttribute("text/plain", mapOf(1 to "CB-AdES plugtests participant".cbor()))),
            signaturePolicy = SignaturePolicyIdentifier.forDocument("urn:oid:1.2.3.4", policyDoc, uri = "https://example.org/policy", embedDocument = true),
            storeSignaturePolicy = true,
            contentTimestamp = true,
            criticalLabels = listOf(CbAdesLabels.X5CHAIN),
        )
        val msg = signer.signSign1(payload, pki.credentials(), params)
        val result = validator.validate(msg.encode())
        result.assertPassed(AdesLevel.B_B)
        val checks = result.signatures.single().checks.map { it.id }
        assertTrue("policy:sigPId" in checks && "cert:x5t" in checks && "cert:x5ts[0]" in checks, checks.toString())
        assertTrue(result.signatures.single().timestamps.any { it.passed }, "adoTst validated")
    }

    @Test
    fun unprotectedChainWithX5ts() = runTest {
        val msg = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(certificatePlacement = CertificatePlacement.UNPROTECTED_CHAIN, certificateDigests = AdesDigestAlgorithm.SHA256), tagged = true)
        validator.validate(msg.encode()).assertPassed()
    }

    @Test
    fun detachedSigD() = runTest {
        for (byHash in listOf(false, true)) {
            val refs = DetachedReferences(docs.keys.toList(), byHash = byHash, contentTypes = listOf("application/pdf", "application/pdf"))
            val msg = signer.signSign1(null, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA, detachedReferences = refs))
            validator.validate(msg.encode()).assertPassed(AdesLevel.B_LTA)
            val tampered = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = pki.transport),
                DocumentResolver.of(docs + ("https://example.org/b.pdf" to "evil".encodeToByteArray()))).validate(msg.encode())
            assertEquals(Indication.TOTAL_FAILED, tampered.indication, tampered.describe())
            assertEquals(if (byHash) SubIndication.HASH_FAILURE else SubIndication.SIG_CRYPTO_FAILURE, tampered.subIndication)
        }
    }

    @Test
    fun detachedOutOfBandPayload() = runTest {
        val msg = signer.signSign1(null, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T), detachedPayload = payload)
        validator.validate(msg.encode(), detachedPayload = payload).assertPassed(AdesLevel.B_T)
        val missing = validator.validate(msg.encode())
        assertEquals(SubIndication.SIGNED_DATA_NOT_FOUND, missing.subIndication, missing.describe())
    }

    @Test
    fun allLevelsAndUHeadersOrder() = runTest {
        for (level in AdesLevel.entries) {
            val msg = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = level))
            val result = validator.validate(msg.encode())
            result.assertPassed(level)
            assertEquals(level, result.signatures.single().structuralLevel)
            val labels = msg.headers.uHeaders.map { it.label }
            val expected = when (level) {
                AdesLevel.B_B -> emptyList()
                AdesLevel.B_T -> listOf(1)
                AdesLevel.B_LT -> listOf(1, 2)
                AdesLevel.B_LTA -> listOf(1, 2, 3)
            }
            assertEquals(expected, labels.take(expected.size), "uHeaders order for $level")
        }
    }

    @Test
    fun ltValDataCoversSignerAndTsaWithoutDuplicates() = runTest {
        val msg = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LT))
        val valData = CbAdesComponents.parseValData(msg.headers.uHeaders.first { it.label == CbAdesLabels.VAL_DATA }.value!!)
        val x5chain = CbAdesComponents.parseX5chain(msg.headers.protected(CbAdesLabels.X5CHAIN))!!
        assertTrue(valData.certificates.none { it in x5chain }, "no duplication of x5chain certificates (Table 14 e)")
        assertTrue(pki.ocspResponder.certificate in valData.certificates)
        assertTrue(valData.ocsps.size >= 2 && valData.crls.isNotEmpty(), "OCSP for signer + TSA and CRL for CA")
        // offline validation must succeed with embedded data only
        val offline = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate))).validate(msg.encode())
        offline.assertPassed(AdesLevel.B_LT)
    }

    @Test
    fun coseSignTwoSignersAndLta() = runTest {
        val msg = signer.signSign(payload, listOf(
            pki.credentials() to CbAdesSignatureParameters(level = AdesLevel.B_LTA, commitments = listOf(Commitment(CommitmentType.PROOF_OF_ORIGIN.uri))),
            pki.credentials(pki.secondSigner) to CbAdesSignatureParameters(level = AdesLevel.B_LTA),
        ))
        assertTrue(msg.headers.uHeaders.isEmpty(), "body layer has no uHeaders")
        val result = validator.validate(msg.encode())
        result.assertPassed(AdesLevel.B_LTA)
        assertEquals(2, result.signatures.size)
        // second archive time-stamp per signer (CB-B-LTA-5 layout: sigTst, valData, arcTst, valData, arcTst)
        val again = signer.augment(msg, AdesLevel.B_LTA) as CoseMessage.Sign
        again.signers.forEach { s ->
            val labels = s.headers.uHeaders.map { it.label }
            // The new archive authority's own status follows its arcTst; earlier material stays covered.
            assertTrue(labels == listOf(1, 2, 3, 2, 3, 2) || labels == listOf(1, 2, 3, 2, 3) || labels == listOf(1, 2, 3, 3), labels.toString())
        }
        validator.validate(again.encode()).assertPassed(AdesLevel.B_LTA)
    }

    @Test
    fun arcTstImprintModes() = runTest {
        val msg = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA))
        val arcIndex = msg.headers.uHeaders.indexOfFirst { it.label == CbAdesLabels.ARC_TST }
        val token = TimeStampToken(CbAdesComponents.parseTstContainer(msg.headers.uHeaders[arcIndex].value)!!.single())
        val wrapped = CbAdesImprints.arcTst(true, msg.headers.protectedBytes, null, ByteArray(0), payload, msg.signature, msg.headers.uHeaders.take(arcIndex))
        assertContentEquals(AdesDigestAlgorithm.SHA256.digest(wrapped), token.tstInfo.messageImprint, "default is the step 12 bstr-wrapped array")

        val legacy = CbAdesSigner(CbAdesSigningContext(context.timestampSource, transport = pki.transport, trustAnchors = listOf(pki.root.certificate), arcTstImprintMode = ArcTstImprintMode.ARRAY))
            .signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA))
        val result = validator.validate(legacy.encode())
        result.assertPassed(AdesLevel.B_LTA)
        assertTrue(result.signatures.single().checks.any { it.id == "info:arcTst-imprint" }, "array-only imprint is accepted and reported")
    }

    @Test
    fun counterSignatures() = runTest {
        val sign1 = signer.signSign1(payload, pki.credentials())
        val cs1 = signer.counterSign(sign1, SignatureLocation.Sign1, pki.credentials(pki.secondSigner))
        val nested = signer.counterSign(cs1, SignatureLocation.Sign1, pki.credentials(), nestedPath = listOf(0))
        val r = validator.validate(nested.encode())
        r.assertPassed()
        assertEquals(3, r.signatures.size, r.describe())
        assertTrue(r.signatures[1].checks.any { it.message.contains("CounterSignatureV2") }, "COSE_Sign1 target uses V2 context")
        assertTrue(r.signatures[2].checks.any { it.message.endsWith("context CounterSignature") }, "countersignature target uses v1 context")

        val multi = signer.signSign(payload, listOf(pki.credentials() to CbAdesSignatureParameters(), pki.credentials(pki.secondSigner) to CbAdesSignatureParameters()))
        val withCs = signer.counterSign(signer.counterSign(multi, SignatureLocation.Signer(0), pki.credentials(pki.secondSigner)), SignatureLocation.Signer(1), pki.credentials())
        validator.validate(withCs.encode()).assertPassed()
    }

    @Test
    fun independentlyArchivedCountersignaturesValidateTheirOwnArchive() = runTest {
        val offline = CbAdesValidator(AdesValidationPolicy(context.trustAnchors))
        for (sign1 in listOf(true, false)) {
            val base = if (sign1) signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LT))
                else signer.signSign(payload, listOf(pki.credentials() to CbAdesSignatureParameters(level = AdesLevel.B_LT)))
            val location = if (sign1) SignatureLocation.Sign1 else SignatureLocation.Signer(0)
            val tree = signer.counterSign(base, location, pki.credentials(pki.secondSigner))
            val layer = tree.layer(location)
            val element = layer.headers.uHeaders.last()
            val child = CbAdesExtraction.counterSignatures(element).single()
            val sigToken = context.timestampSource!!.timestamp(AdesDigestAlgorithm.SHA256,
                AdesDigestAlgorithm.SHA256.digest(child.signature))
            val available = CbAdesExtraction.embeddedValidationData(layer.headers)
            val childData = ValidationDataCollector(pki.transport, context.trustAnchors)
                .collect(listOf(pki.secondSigner.certificate, pki.tsa.certificate, pki.tsa2.certificate), available).requireComplete()
            val headers = child.headers.appendUHeader(UHeaderElement.of(CbAdesLabels.SIG_TST, CbAdesComponents.tstContainer(listOf(sigToken))))
                .appendUHeader(UHeaderElement.of(CbAdesLabels.VAL_DATA, CbAdesComponents.valData(childData)!!))
            // Construct the expected ETSI archive input independently, including RFC 9338 V2 other_fields.
            val items = mutableListOf((if (sign1) "CounterSignatureV2" else "CounterSignature").cbor(),
                (if (sign1) layer.bodyProtected else layer.signProtected!!).cbor(), ByteArray(0).cbor(),
                (if (sign1) payload else layer.signature).cbor())
            if (sign1) items += CborItem.Array(listOf(layer.signature.cbor()))
            items += child.signature.cbor()
            items += headers.uHeaders.map { it.encoded.cbor() }
            val imprint = Cbor.encode(Cbor.encode(CborItem.Array(items)).cbor())
            val archive = context.archiveTimestampSource!!.timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(imprint))
            val archived = child.withHeaders(headers.appendUHeader(UHeaderElement.of(CbAdesLabels.ARC_TST, CbAdesComponents.tstContainer(listOf(archive)))))
            val imported = tree.replaceHeaders(location, layer.headers.withUHeaders(layer.headers.uHeaders.dropLast(1) +
                UHeaderElement.of(CbAdesLabels.COUNTER_SIGNATURE, archived.toCbor())))
            val result = offline.validate(imported.encode())
            result.assertPassed()
            assertEquals(AdesLevel.B_LT, result.signatures[0].level, result.describe())
            val childResult = result.signatures[1]
            assertEquals(AdesLevel.B_LTA, childResult.level, result.describe())
            assertTrue(childResult.timestamps.single { it.type == TimestampType.ARCHIVE }.passed, result.describe())
        }
    }

    @Test
    fun longTermEvidenceIncludesParallelAndNestedCountersigners() = runTest {
        val third = pki.issue("CN=Third countersigner", pki.issuingCa, withRevocationInfo = true)
        val offline = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate)))
        val base = signer.signSign1(payload, pki.credentials())
        val first = signer.counterSign(base, SignatureLocation.Sign1, pki.credentials(pki.secondSigner))
        for (placement in listOf(CertificatePlacement.PROTECTED_CHAIN, CertificatePlacement.UNPROTECTED_CHAIN)) {
            for (path in listOf(emptyList(), listOf(0))) {
                val parameters = CbAdesSignatureParameters(certificatePlacement = placement, certificateDigests = AdesDigestAlgorithm.SHA256)
                val countersigned = signer.counterSign(first, SignatureLocation.Sign1, pki.credentials(third), parameters, nestedPath = path)
                for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
                    val result = offline.validate(signer.augment(countersigned, level).encode())
                    result.assertPassed()
                    assertEquals(3, result.signatures.size)
                }
            }
        }
    }

    @Test
    fun digestReferencesCanIdentifyCallerSuppliedCertificatesWithoutGrantingLongTermLevel() = runTest {
        val complete = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA))
        val external = CbAdesExtraction.embeddedValidationData(complete.headers)
        for (parameters in listOf(
            CbAdesSignatureParameters(level = AdesLevel.B_T, certificatePlacement = CertificatePlacement.NONE, x5tDigest = AdesDigestAlgorithm.SHA256),
            CbAdesSignatureParameters(level = AdesLevel.B_T, certificatePlacement = CertificatePlacement.NONE, certificateDigests = AdesDigestAlgorithm.SHA256),
        )) {
            val message = signer.signSign1(payload, pki.credentials(), parameters)
            val result = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), additionalValidationData = external))
                .validate(message.encode())
            result.assertPassed(AdesLevel.B_T)
        }
    }

    @Test
    fun augmentationFromEachLevel() = runTest {
        val bb = signer.signSign1(payload, pki.credentials())
        val t = signer.augment(bb, AdesLevel.B_T)
        validator.validate(t.encode()).assertPassed(AdesLevel.B_T)
        val lt = signer.augment(t, AdesLevel.B_LT)
        validator.validate(lt.encode()).assertPassed(AdesLevel.B_LT)
        val lta = signer.augment(lt, AdesLevel.B_LTA)
        validator.validate(lta.encode()).assertPassed(AdesLevel.B_LTA)
        val lta2 = signer.augment(lta, AdesLevel.B_LTA) as CoseMessage.Sign1
        assertEquals(2, lta2.headers.uHeaders.count { it.label == CbAdesLabels.ARC_TST })
        validator.validate(lta2.encode()).assertPassed(AdesLevel.B_LTA)
    }

    @Test
    fun negativeCases() = runTest {
        val good = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T, x5tDigest = AdesDigestAlgorithm.SHA256))

        // tampered payload -> SIG_CRYPTO_FAILURE
        val tampered = CoseMessage.Sign1(good.headers, "tampered".encodeToByteArray(), good.signature, false)
        assertEquals(SubIndication.SIG_CRYPTO_FAILURE, validator.validate(tampered.encode()).subIndication)

        // wrong x5t -> NO_SIGNING_CERTIFICATE_FOUND
        val wrongX5t = rewriteProtected(good) { entries ->
            entries.map { if (it.first == CborItem.int(CbAdesLabels.X5T)) it.first to CborItem.Array(listOf(CborItem.int(-16), ByteArray(32).cbor())) else it }
        }
        val wrongResult = validator.validate(wrongX5t.encode())
        assertEquals(SubIndication.NO_SIGNING_CERTIFICATE_FOUND, wrongResult.subIndication, wrongResult.describe())

        // missing iat -> FORMAT_FAILURE
        val noIat = rewriteProtected(good) { entries -> entries.filterNot { it.first == CborItem.int(CbAdesLabels.CWT_CLAIMS) } }
        assertEquals(SubIndication.FORMAT_FAILURE, validator.validate(noIat.encode()).subIndication)

        // unknown critical header -> FORMAT_FAILURE
        val unknownCrit = rewriteProtected(good) { it + (CborItem.int(CbAdesLabels.CRIT) to CborItem.Array(listOf(CborItem.int(999)))) + (CborItem.int(999) to "x".cbor()) }
        assertEquals(SubIndication.FORMAT_FAILURE, validator.validate(unknownCrit.encode()).subIndication)

        // revoked signer -> INDETERMINATE/REVOKED_NO_POE at B-B
        val revoked = signer.signSign1(payload, pki.credentials(pki.revokedSigner))
        assertEquals(SubIndication.REVOKED_NO_POE, validator.validate(revoked.encode()).subIndication)

        // expired signer -> OUT_OF_BOUNDS_*
        val expired = signer.signSign1(payload, pki.credentials(pki.expiredSigner))
        assertTrue(validator.validate(expired.encode()).subIndication.toString().startsWith("OUT_OF_BOUNDS"))

        // broken sigTst imprint: replace the signature time-stamp with one over different data
        val otherTs = Rfc3161TimestampClient(pki.tsaUrl, pki.transport).timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest("x".encodeToByteArray()))
        val brokenTs = good.withHeaders(good.headers.withUHeaders(listOf(UHeaderElement.of(CbAdesLabels.SIG_TST, CbAdesComponents.tstContainer(listOf(otherTs))))))
        val brokenResult = validator.validate(brokenTs.encode())
        assertTrue(brokenResult.signatures.single().timestamps.none { it.passed }, brokenResult.describe())
        brokenResult.assertPassed(AdesLevel.B_B)
        assertEquals(AdesLevel.B_T, brokenResult.signatures.single().structuralLevel)
        val strict = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = pki.transport, strictTimestamps = true)).validate(brokenTs.encode())
        assertEquals(SubIndication.HASH_FAILURE, strict.subIndication, strict.describe())
        assertEquals(null, strict.signatures.single().level)
        assertEquals(AdesLevel.B_T, strict.signatures.single().structuralLevel)
    }

    @Test
    fun failedArchiveTimestampRetainsOnlyTheValidatedLowerLevel() = runTest {
        val message = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA))
        val wrong = Rfc3161TimestampClient(pki.tsa2Url, pki.transport).timestamp(
            AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest("other".encodeToByteArray()))
        val broken = message.withHeaders(message.headers.withUHeaders(message.headers.uHeaders.map {
            if (it.label == CbAdesLabels.ARC_TST) UHeaderElement.of(CbAdesLabels.ARC_TST, CbAdesComponents.tstContainer(listOf(wrong))) else it
        }))
        val result = validator.validate(broken.encode())
        result.assertPassed(AdesLevel.B_LT)
        assertEquals(AdesLevel.B_LTA, result.signatures.single().structuralLevel)
        assertTrue(result.signatures.single().timestamps.any { it.subIndication == SubIndication.HASH_FAILURE })
    }

    @Test
    fun externalAndPostArchiveEvidenceCannotSupplyTheArchivedLevel() = runTest {
        val original = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LTA))
        val embedded = CbAdesExtraction.embeddedValidationData(original.headers)
        val certificatesOnly = CbAdesComponents.valData(ValidationData(certificates = embedded.certificates))!!
        val prefix = original.headers.uHeaders.filterNot { it.label == CbAdesLabels.ARC_TST }.map {
            if (it.label == CbAdesLabels.VAL_DATA) UHeaderElement.of(CbAdesLabels.VAL_DATA, certificatesOnly) else it
        }
        val input = CbAdesImprints.arcTst(true, original.headers.protectedBytes, null, ByteArray(0), payload,
            original.signature, prefix, ArcTstImprintMode.BSTR_WRAPPED)
        val token = context.timestampSource!!.timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest(input))
        val imported = original.withHeaders(original.headers.withUHeaders(prefix +
            UHeaderElement.of(CbAdesLabels.ARC_TST, CbAdesComponents.tstContainer(listOf(token)))))
        val external = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), additionalValidationData = embedded))
            .validate(imported.encode())
        external.assertPassed(AdesLevel.B_T)
        assertEquals(AdesLevel.B_LTA, external.signatures.single().structuralLevel)
        val late = imported.withHeaders(imported.headers.appendUHeader(
            UHeaderElement.of(CbAdesLabels.VAL_DATA, CbAdesComponents.valData(embedded)!!)))
        val offline = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate)))
        offline.validate(late.encode()).assertPassed(AdesLevel.B_LT)
        offline.validate(original.encode()).assertPassed(AdesLevel.B_LTA)
    }

    @Test
    fun everyCountersignerAndEarlierTimestampNeedsEvidenceBeforeTheArchive() = runTest {
        for (counter in listOf(false, true)) {
            val basic = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T))
            val target = if (counter) pki.secondSigner else pki.tsa2
            val extra = if (counter) signer.counterSign(basic, SignatureLocation.Sign1, pki.credentials(target)) as CoseMessage.Sign1
            else {
                val token = Rfc3161TimestampClient(pki.tsa2Url, pki.transport).timestamp(AdesDigestAlgorithm.SHA256,
                    AdesDigestAlgorithm.SHA256.digest(basic.signature))
                basic.withHeaders(basic.headers.appendUHeader(UHeaderElement.of(CbAdesLabels.SIG_TST,
                    CbAdesComponents.tstContainer(listOf(token)))))
            }
            val complete = signer.augment(extra, AdesLevel.B_LT) as CoseMessage.Sign1
            val all = CbAdesExtraction.embeddedValidationData(complete.headers)
            assertTrue(all.crls.none { it.issuer.matches(target.certificate.issuer) }, "No CRL may replace the omitted leaf OCSP response")
            val omitted = all.ocsps.filter { response -> response.responses.any { it.certId.serialNumber.contentEquals(target.certificate.serialNumber) } }
            assertEquals(1, omitted.size)
            val partial = ValidationData(all.certificates, all.crls, all.ocsps - omitted.toSet())
            val before = complete.withHeaders(complete.headers.withUHeaders(complete.headers.uHeaders.map {
                if (it.label == CbAdesLabels.VAL_DATA) UHeaderElement.of(CbAdesLabels.VAL_DATA, CbAdesComponents.valData(partial)!!) else it
            }))
            val archived = archive(before)
            val external = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate),
                additionalValidationData = ValidationData(ocsps = omitted))).validate(archived.encode())
            assertEquals(Indication.TOTAL_PASSED, external.indication, external.describe())
            assertEquals(AdesLevel.B_T, external.signatures.first().level)
            assertEquals(AdesLevel.B_LTA, external.signatures.first().structuralLevel)
            val late = archived.withHeaders(archived.headers.appendUHeader(UHeaderElement.of(CbAdesLabels.VAL_DATA,
                CbAdesComponents.valData(ValidationData(ocsps = omitted))!!)))
            val offline = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate)))
            val lateResult = offline.validate(late.encode())
            assertEquals(Indication.TOTAL_PASSED, lateResult.indication, lateResult.describe())
            assertEquals(AdesLevel.B_LT, lateResult.signatures.first().level)
            assertEquals(AdesLevel.B_LTA, lateResult.signatures.first().structuralLevel)
            val full = offline.validate(archive(complete).encode())
            assertEquals(Indication.TOTAL_PASSED, full.indication, full.describe())
            assertEquals(AdesLevel.B_LTA, full.signatures.first().level)
        }
    }

    @Test
    fun theCurrentArchiveAuthorityMayHaveItsEvidenceAppendedAfterward() = runTest {
        val complete = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_LT))
        val archived = archive(complete, Rfc3161TimestampClient(pki.tsa2Url, pki.transport))
        val available = CbAdesExtraction.embeddedValidationData(archived.headers)
        val missing = ValidationDataCollector(pki.transport, listOf(pki.root.certificate))
            .collect(listOf(pki.tsa2.certificate), available).requireComplete().minus(available)
        assertEquals(1, missing.ocsps.size)
        val document = archived.withHeaders(archived.headers.appendUHeader(UHeaderElement.of(CbAdesLabels.VAL_DATA,
            CbAdesComponents.valData(ValidationData(ocsps = missing.ocsps))!!)))
        val result = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate))).validate(document.encode())
        assertEquals(Indication.TOTAL_PASSED, result.indication, result.describe())
        assertTrue(result.signatures.single().timestamps.all { it.passed }, result.describe())
        assertEquals(AdesLevel.B_LTA, result.signatures.single().level)
    }

    @Test
    fun strictTimestampValidationRejectsRevokedTsa() = runTest {
        val message = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T))
        pki.revoke(pki.tsa, pki.now - 1.days)
        val basic = validator.validate(message.encode())
        assertEquals(Indication.TOTAL_PASSED, basic.indication, basic.describe())
        assertTrue(basic.signatures.single().timestamps.none { it.passed })
        assertEquals(AdesLevel.B_B, basic.signatures.single().level)
        assertEquals(AdesLevel.B_T, basic.signatures.single().structuralLevel)
        val strict = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = pki.transport, strictTimestamps = true))
            .validate(message.encode())
        assertEquals(Indication.TOTAL_FAILED, strict.indication, strict.describe())
        assertEquals(SubIndication.REVOKED, strict.subIndication, strict.describe())
    }

    @Test
    fun timestampOrderUsesAccuracy() = runTest {
        // CORUH CB-B-LTA-4 pattern: sigTst at T with accuracy 1s, first arcTst 0.5s earlier from a TSA without accuracy
        val now = Clock.System.now()
        val orderPki = TestPki(tsaClock = { now }, tsaAccuracySeconds = 1)
        val ctx = CbAdesSigningContext(Rfc3161TimestampClient(orderPki.tsaUrl, orderPki.transport), transport = orderPki.transport, trustAnchors = listOf(orderPki.root.certificate))
        val bt = CbAdesSigner(ctx).signSign1(payload, orderPki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T))
        orderPki.tsaClock = { now - 500.milliseconds }
        orderPki.tsaAccuracySeconds = null
        val lta = CbAdesSigner(ctx).augment(bt, AdesLevel.B_LTA)
        val orderValidator = CbAdesValidator(AdesValidationPolicy(listOf(orderPki.root.certificate), transport = orderPki.transport))
        orderValidator.validate(lta.encode()).assertPassed(AdesLevel.B_LTA)

        // without accuracy on the sigTst the archive time-stamp is provably earlier
        orderPki.tsaClock = { now }
        val btExact = CbAdesSigner(ctx).signSign1(payload, orderPki.credentials(), CbAdesSignatureParameters(level = AdesLevel.B_T))
        orderPki.tsaClock = { now - 500.milliseconds }
        val bad = orderValidator.validate(CbAdesSigner(ctx).augment(btExact, AdesLevel.B_LTA).encode())
        assertEquals(SubIndication.TIMESTAMP_ORDER_FAILURE, bad.subIndication, bad.describe())
    }

    @Test
    fun signaturePolicyFetchedFromIdUrl() = runTest {
        // ETSI CB-B-BN-7 pattern: sigPId.id is the policy URL and there is no spURI qualifier
        val policyUrl = "http://pki.test.walt.id/policy.der"
        val policyDoc = "policy document".encodeToByteArray()
        fun transportServing(doc: ByteArray) = object : AdesTransport by pki.transport {
            override suspend fun get(url: String) = if (url == policyUrl) doc else pki.transport.get(url)
        }
        val msg = signer.signSign1(payload, pki.credentials(), CbAdesSignatureParameters(signaturePolicy = SignaturePolicyIdentifier.forDocument(policyUrl, policyDoc)))

        val ok = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = transportServing(policyDoc))).validate(msg.encode())
        ok.assertPassed()
        assertTrue(ok.signatures.single().checks.any { it.id == "policy:sigPId" && it.status == CheckStatus.PASSED }, ok.describe())

        val wrong = CbAdesValidator(AdesValidationPolicy(listOf(pki.root.certificate), transport = transportServing("other".encodeToByteArray()))).validate(msg.encode())
        assertEquals(SubIndication.POLICY_PROCESSING_ERROR, wrong.subIndication, wrong.describe())
    }

    @Test
    fun revokedAfterSigTstPasses() = runTest {
        // signature time-stamped before the revocation of the signing certificate: POE makes it TOTAL-PASSED (EN 319 102-1 5.5.4 4a)
        val earlyPki = TestPki()
        earlyPki.tsaClock = { Clock.System.now() - 10.minutes }
        val ctx = CbAdesSigningContext(Rfc3161TimestampClient(earlyPki.tsaUrl, earlyPki.transport), transport = earlyPki.transport, trustAnchors = listOf(earlyPki.root.certificate))
        val msg = CbAdesSigner(ctx).signSign1(payload, earlyPki.credentials(earlyPki.secondSigner), CbAdesSignatureParameters(level = AdesLevel.B_T))
        earlyPki.revoke(earlyPki.secondSigner, Clock.System.now() - 1.minutes)
        val r = CbAdesValidator(AdesValidationPolicy(listOf(earlyPki.root.certificate), transport = earlyPki.transport)).validate(msg.encode())
        r.assertPassed(AdesLevel.B_T)
    }

    private fun rewriteProtected(msg: CoseMessage.Sign1, change: (List<Pair<CborItem, CborItem>>) -> List<Pair<CborItem, CborItem>>): CoseMessage.Sign1 {
        val m = Cbor.decode(msg.headers.protectedBytes).asMap!!
        val bytes = Cbor.encode(CborItem.Map(change(m.entries)))
        return CoseMessage.Sign1(CoseHeaders(bytes, msg.headers.unprotected), msg.payload, msg.signature, msg.tagged)
    }
}
