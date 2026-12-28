package id.walt.ades.jades

import id.walt.ades.crypto.AdesDigestAlgorithm
import id.walt.ades.model.Commitment
import id.walt.ades.model.CommitmentType
import id.walt.ades.model.SignaturePolicyIdentifier
import id.walt.ades.model.SignatureProductionPlace
import id.walt.ades.test.TestEntity
import id.walt.ades.test.TestPki
import id.walt.ades.transport.AdesTransport
import id.walt.ades.tsp.Rfc3161TimestampClient
import id.walt.ades.validation.AdesLevel
import id.walt.ades.validation.AdesValidationPolicy
import id.walt.ades.validation.CheckStatus
import id.walt.ades.validation.DocumentValidationResult
import id.walt.ades.validation.Indication
import id.walt.ades.validation.SubIndication
import id.walt.ades.validation.ValidationData
import id.walt.ades.validation.ValidationDataCollector
import id.walt.ades.x509.X509Crl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class JadesTest {
    private val pki = TestPki()
    private val payload = """{"hello":"JAdES","n":42}""".encodeToByteArray()
    private val tsa = Rfc3161TimestampClient(pki.tsaUrl, pki.transport)
    private val collector = ValidationDataCollector(pki.transport, listOf(pki.root.certificate))

    @Test
    fun longTermSigningRequiresCompleteRevocationEvidence() = runTest {
        val incomplete = JadesSigner(pki.credentials(), tsa, ValidationDataCollector(null, listOf(pki.root.certificate)))
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            val failure = assertFailsWith<IllegalStateException> {
                incomplete.sign(payload, JadesSignatureParameters(level = level))
            }
            assertTrue(failure.message.orEmpty().startsWith("Incomplete validation data:"))
        }
    }

    private val online = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate), transport = pki.transport)
    private val offline = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate))

    private suspend fun signer(entity: TestEntity = pki.signer, resolver: DetachedContentResolver? = null) =
        JadesSigner(pki.credentials(entity), tsa, collector, resolver)

    private fun DocumentValidationResult.describe() = signatures.joinToString("\n") { s ->
        "${s.signatureId}: ${s.indication}/${s.subIndication} level=${s.level}\n  " + s.checks.joinToString("\n  ") { "${it.status} ${it.id}: ${it.message}" }
    } + documentChecks.joinToString("\n")

    private fun assertPassed(result: DocumentValidationResult, level: AdesLevel? = null) {
        assertEquals(Indication.TOTAL_PASSED, result.indication, result.describe())
        if (level != null) assertEquals(level, result.signatures.first().level, result.describe())
        assertTrue(result.signatures.all { s -> s.checks.none { it.status == CheckStatus.FAILED } }, result.describe())
    }

    private fun header(jws: String, index: Int = 0) = JadesDocument.parse(jws).signatures[index].protectedHeader

    @Test
    fun compactBaselineB() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(serialization = JadesSerialization.COMPACT, contentType = "application/json"))
        assertEquals(3, jws.split('.').size)
        val h = header(jws)
        assertEquals("ES256", h.string("alg"))
        assertNotNull(h.string(JadesHeaders.X5T_S256))
        assertNotNull(h[JadesHeaders.IAT])
        assertNull(h[JadesHeaders.SIG_T])
        assertNull(h[JadesHeaders.CRIT])
        assertPassed(JadesValidator(online).validate(jws), AdesLevel.B_B)
        // offline without revocation data: the signature itself is fine but the certificate status is unknown
        assertEquals(SubIndication.TRY_LATER, JadesValidator(offline).validate(jws).subIndication)
    }

    @Test
    fun flattenedAndGeneralSerializationWithParallelSignature() = runTest {
        val jws = signer().sign(payload)
        assertTrue(jws.trim().startsWith("{") && "\"signature\"" in jws)
        assertPassed(JadesValidator(online).validate(jws), AdesLevel.B_B)

        val general = signer(pki.secondSigner).addSignature(jws, parameters = JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(general)
        assertEquals(JadesSerialization.JSON_GENERAL, doc.serialization)
        assertEquals(2, doc.signatures.size)
        val result = JadesValidator(online).validate(general)
        assertPassed(result)
        assertEquals(listOf(AdesLevel.B_B, AdesLevel.B_T), result.signatures.map { it.level })
        assertEquals(pki.secondSigner.certificate, result.signatures[1].signingCertificate)
    }

    @Test
    fun baselineT() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val sig = JadesDocument.parse(jws).signatures.single()
        assertEquals(listOf(JadesHeaders.SIG_TST), sig.etsiU.map { it.name })
        assertTrue(sig.etsiU.single().isBase64Url)
        val result = JadesValidator(online).validate(jws)
        assertPassed(result, AdesLevel.B_T)
        assertTrue(result.signatures.single().timestamps.single().passed)
    }

    @Test
    fun baselineLtValidatesOffline() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val names = JadesDocument.parse(jws).signatures.single().etsiU.map { it.name }
        assertEquals(JadesHeaders.SIG_TST, names.first())
        assertTrue(JadesHeaders.R_VALS in names, names.toString())
        val result = JadesValidator(offline).validate(jws)
        assertPassed(result, AdesLevel.B_LT)
    }

    @Test
    fun baselineLtaValidatesOffline() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LTA))
        val names = JadesDocument.parse(jws).signatures.single().etsiU.map { it.name }
        assertTrue(JadesHeaders.ARC_TST in names, names.toString())
        val result = JadesValidator(offline).validate(jws)
        assertPassed(result, AdesLevel.B_LTA)
        assertEquals(2, result.signatures.single().timestamps.count { it.passed })
    }

    @Test
    fun augmentationFromCompactBToLta() = runTest {
        val s = signer()
        val bb = s.sign(payload, JadesSignatureParameters(serialization = JadesSerialization.COMPACT))
        val augmenter = JadesAugmenter(tsa, collector)

        val bt = augmenter.augment(bb, AdesLevel.B_T)
        assertTrue(bt.startsWith("{"), "compact signatures become flattened JSON")
        assertPassed(JadesValidator(online).validate(bt), AdesLevel.B_T)
        assertEquals(bt, augmenter.augment(bt, AdesLevel.B_T), "augmenting to the current level is a no-op")

        val blt = augmenter.augment(bt, AdesLevel.B_LT)
        assertPassed(JadesValidator(offline).validate(blt), AdesLevel.B_LT)

        val blta = augmenter.augment(blt, AdesLevel.B_LTA)
        assertPassed(JadesValidator(offline).validate(blta), AdesLevel.B_LTA)

        // archive time-stamp renewal
        val blta2 = s.augment(blta, AdesLevel.B_LTA)
        val sig = JadesDocument.parse(blta2).signatures.single()
        assertEquals(2, sig.components(JadesHeaders.ARC_TST).size)
        assertTrue(sig.etsiU.subList(0, JadesDocument.parse(blta).signatures.single().etsiU.size).map { it.encoded } ==
            JadesDocument.parse(blta).signatures.single().etsiU.map { it.encoded }, "existing etsiU elements are preserved verbatim")
        val result = JadesValidator(offline).validate(blta2)
        assertPassed(result, AdesLevel.B_LTA)
        assertEquals(3, result.signatures.single().timestamps.count { it.passed })
    }

    @Test
    fun certificateOnlyLongTermDataIsCompletedOrRejected() = runTest {
        val bt = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val document = JadesDocument.parse(bt)
        val signature = document.signatures.single()
        val certificates = EtsiUComponent.create(JadesHeaders.X_VALS, JadesComponents.xVals(pki.credentials().certificateChain),
            EtsiUIncorporation.BASE64URL)
        val partial = document.withSignature(0, signature.withEtsiU(signature.etsiU + certificates)).serialize()
        val unavailable = JadesAugmenter(tsa, ValidationDataCollector(null, listOf(pki.root.certificate)))
        assertFailsWith<IllegalStateException> { unavailable.augment(partial, AdesLevel.B_LT) }
        val completed = JadesAugmenter(tsa, collector).augment(partial, AdesLevel.B_LT)
        assertPassed(JadesValidator(offline).validate(completed), AdesLevel.B_LT)
        assertEquals(certificates.encoded, JadesDocument.parse(completed).signatures.single().components(JadesHeaders.X_VALS).single().encoded)
    }

    @Test
    fun archivalIncludesTheFullCountersignatureTree() = runTest {
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val direct = signer(pki.secondSigner).counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_T))
        // Start the nested case with the direct countersigner already covered.
        val doc = JadesDocument.parse(JadesAugmenter(tsa, collector).augment(direct, AdesLevel.B_LT))
        val root = doc.signatures.single()
        val counter = JadesDocument.parse(root.components(JadesHeaders.C_SIG).single().value)
        val third = pki.issue("CN=Nested JAdES signer", pki.issuingCa, withRevocationInfo = true)
        val nested = signer(third).counterSign(counter.serialize(), JadesSignatureParameters(level = AdesLevel.B_T))
        val tree = doc.withSignature(0, root.withEtsiU(root.etsiU.map {
            if (it.name == JadesHeaders.C_SIG) EtsiUComponent.create(it.name,
                JadesEncoding.parseObject(nested), EtsiUIncorporation.BASE64URL) else it
        })).serialize()
        for ((input, count) in listOf(direct to 2, tree to 3)) {
            val before = pki.requests.size
            assertFailsWith<IllegalStateException> {
                JadesAugmenter(tsa, ValidationDataCollector(null, listOf(pki.root.certificate))).augment(input, AdesLevel.B_LTA)
            }
            assertEquals(before, pki.requests.size, "Incomplete countersigner evidence must stop before timestamping")
            val lt = JadesAugmenter(tsa, collector).augment(input, AdesLevel.B_LT)
            val completed = JadesDocument.parse(lt).signatures.single()
            val added = completed.etsiU.last()
            assertEquals(JadesHeaders.ANY_VAL_DATA, added.name)
            val records = ValidationData()
            JadesComponents.readValidationVals(added.value, records, mutableListOf())
            assertTrue(records.ocsps.isNotEmpty())
            val external = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true,
                additionalValidationData = ValidationData(ocsps = records.ocsps)))
            assertPassed(external.validate(input), AdesLevel.B_T)
            assertPassed(JadesValidator(offline).validate(lt), AdesLevel.B_LT)

            val augmented = JadesAugmenter(tsa, collector).augment(input, AdesLevel.B_LTA)
            val result = JadesValidator(offline).validate(augmented)
            assertPassed(result)
            assertEquals(count, result.signatures.size)
            assertEquals(AdesLevel.B_LTA, result.signatures.first().level)
        }
    }

    @Test
    fun parentLtRequiresTheCountersignatureTimestampAuthorityStatus() = runTest {
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val counterSigner = JadesSigner(pki.credentials(pki.secondSigner), pki.timestampSource(pki.tsa2), collector)
        val tree = counterSigner.counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(tree)
        val root = doc.signatures.single()
        val existing = JadesComponents.embeddedValidationData(root)
        val counterData = collector.collect(listOf(pki.secondSigner.certificate), existing).requireComplete().minus(existing)
        val records = EtsiUComponent.create(JadesHeaders.ANY_VAL_DATA,
            JadesComponents.validationVals(counterData)!!, EtsiUIncorporation.BASE64URL)
        val withSigner = doc.withSignature(0, root.withEtsiU(root.etsiU + records)).serialize()
        val tsaData = collector.collect(listOf(pki.tsa2.certificate), existing).requireComplete().minus(existing)
        val external = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true, additionalValidationData = tsaData))
        val result = external.validate(withSigner)
        assertPassed(result, AdesLevel.B_T)
        assertTrue(result.signatures.last().timestamps.single().passed)
        val completed = JadesAugmenter(tsa, collector).augment(withSigner, AdesLevel.B_LT)
        assertPassed(JadesValidator(offline).validate(completed), AdesLevel.B_LT)
    }

    @Test
    fun aLongTermChildProvidesEmbeddedEvidenceToItsTimestampedParent() = runTest {
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val tree = signer(pki.secondSigner).counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_LT))
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            val augmented = JadesAugmenter(tsa, collector).augment(tree, level)
            val result = JadesValidator(offline).validate(augmented)
            assertPassed(result)
            assertEquals(2, result.signatures.size)
            assertEquals(level, result.signatures.first().level)
            assertEquals(AdesLevel.B_LT, result.signatures.last().level)
        }
    }

    @Test
    fun childTimestampCmsSuppliesSharedTsaStatusForStrictOfflineValidation() = runTest {
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val tsaData = collector.collect(listOf(pki.tsa.certificate), ValidationData()).requireComplete()
        assertTrue(tsaData.ocsps.isNotEmpty())
        pki.timestampValidationData = ValidationData(ocsps = tsaData.ocsps)
        val tree = signer(pki.secondSigner).counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_T))
        pki.timestampValidationData = ValidationData()
        val strict = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true))
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            val augmented = JadesAugmenter(tsa, collector).augment(tree, level)
            val root = JadesDocument.parse(augmented).signatures.single()
            assertTrue(JadesComponents.embeddedValidationData(root).ocsps.none { it in tsaData.ocsps },
                "The child's CMS is the only embedded source of the shared TSA's OCSP response")
            val result = strict.validate(augmented)
            assertPassed(result, level)
            assertEquals(2, result.signatures.size)
            assertTrue(result.signatures.all { it.timestamps.isNotEmpty() && it.timestamps.all { timestamp -> timestamp.passed } }, result.describe())
        }
    }

    @Test
    fun unreadableCountersignatureKeepsTheParentAndValidSiblingResults() = runTest {
        val tree = signer(pki.secondSigner).counterSign(signer().sign(payload))
        val doc = JadesDocument.parse(tree)
        val root = doc.signatures.single()
        val general = buildJsonObject { put("signatures", JsonArray(listOf(JsonPrimitive("not-an-object")))) }
        for (value in listOf(JsonPrimitive("not-a-JWS"), general)) {
            val bad = EtsiUComponent.create(JadesHeaders.C_SIG, value, EtsiUIncorporation.BASE64URL)
            val result = JadesValidator(online).validate(doc.withSignature(0, root.withEtsiU(root.etsiU + bad)).serialize())
            assertEquals(3, result.signatures.size)
            assertTrue(result.signatures.take(2).all { it.isValid }, result.describe())
            assertEquals(SubIndication.FORMAT_FAILURE, result.signatures.last().subIndication)
            assertTrue(result.signatures.last().checks.any { it.id == "format:cSig" && it.status == CheckStatus.FAILED })
        }
    }

    @Test
    fun completeTstVdAndChildRevocationRecordsEstablishLongTermLevels() = runTest {
        val data = ValidationData(crls = listOf(X509Crl(pki.crl(pki.root)), X509Crl(pki.crl(pki.issuingCa))))
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(parent)
        val root = doc.signatures.single()
        val tstVd = EtsiUComponent.create(JadesHeaders.TST_VD, JadesComponents.validationVals(data)!!, EtsiUIncorporation.BASE64URL)
        val withTstVd = doc.withSignature(0, root.withEtsiU(root.etsiU + tstVd)).serialize()
        val tree = JadesDocument.parse(signer(pki.secondSigner).counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_T)))
        val treeRoot = tree.signatures.single()
        val component = treeRoot.components(JadesHeaders.C_SIG).single()
        val child = JadesDocument.parse(component.value)
        val revocation = EtsiUComponent.create(JadesHeaders.R_VALS,
            JadesComponents.rVals(data.crls, emptyList()), EtsiUIncorporation.BASE64URL)
        val changedChild = child.withSignature(0, child.signatures.single().withEtsiU(child.signatures.single().etsiU + revocation))
        val withChildRecords = tree.withSignature(0, treeRoot.withEtsiU(treeRoot.etsiU.map {
            if (it === component) EtsiUComponent.create(JadesHeaders.C_SIG, JadesEncoding.parseObject(changedChild.serialize()), EtsiUIncorporation.BASE64URL) else it
        })).serialize()
        val strict = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true))
        for (input in listOf(withTstVd, withChildRecords)) {
            for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
                val augmented = JadesAugmenter(tsa, collector).augment(input, level)
                val result = strict.validate(augmented)
                assertPassed(result, level)
                assertTrue(result.signatures.all { it.timestamps.all { timestamp -> timestamp.passed } }, result.describe())
            }
        }
        val incomplete = doc.withSignature(0, root.withEtsiU(root.etsiU + EtsiUComponent.create(JadesHeaders.TST_VD,
            JadesComponents.validationVals(ValidationData(crls = data.crls.take(1)))!!, EtsiUIncorporation.BASE64URL))).serialize()
        val callerCompleted = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true, additionalValidationData = data))
        for (input in listOf(parent, incomplete)) assertPassed(callerCompleted.validate(input), AdesLevel.B_T)
    }

    @Test
    fun archiveMustCoverSignerAndCountersignerStatus() = runTest {
        val parent = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val direct = signer(pki.secondSigner).counterSign(parent, JadesSignatureParameters(level = AdesLevel.B_T))
        val tree = JadesAugmenter(tsa, collector).augment(direct, AdesLevel.B_LT)
        for ((input, name) in listOf(parent to JadesHeaders.R_VALS, tree to JadesHeaders.ANY_VAL_DATA)) {
            val doc = JadesDocument.parse(input)
            val signature = doc.signatures.single()
            val status = signature.components(name).single()
            assertArchiveCoverage(doc, signature.etsiU - status, status)
        }
    }

    private suspend fun assertArchiveCoverage(doc: JadesDocument, other: List<EtsiUComponent>, status: EtsiUComponent) {
        val signature = doc.signatures.single()
        val strict = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true))
        // Issue a fresh timestamp for each placement so both imprints verify.
        for (covered in listOf(true, false)) {
            val prefix = if (covered) other + status else other
            val imprint = JadesImprints.archiveTimestampInput(doc.payloadSegment!!.encodeToByteArray(), signature, prefix, null)!!
            val alg = AdesDigestAlgorithm.SHA256
            val token = tsa.timestamp(alg, alg.digest(imprint))
            val archive = EtsiUComponent.create(JadesHeaders.ARC_TST,
                JadesComponents.tstContainer(listOf(token)), EtsiUIncorporation.BASE64URL)
            val items = if (covered) prefix + archive else prefix + archive + status
            val result = strict.validate(doc.withSignature(0, signature.withEtsiU(items)))
            assertPassed(result, if (covered) AdesLevel.B_LTA else AdesLevel.B_LT)
            assertEquals(AdesLevel.B_LTA, result.signatures.first().structuralLevel)
            val timestamps = result.signatures.first().timestamps
            assertEquals(2 + other.count { it.name == JadesHeaders.ARC_TST }, timestamps.count { it.passed })
        }
    }

    @Test
    fun archiveAuthorityStatusCanFollowTheArchiveButMustBeEmbeddedForLta() = runTest {
        val lt = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val augmenter = JadesAugmenter(pki.timestampSource(pki.tsa2), collector)
        val archived = augmenter.augment(lt, AdesLevel.B_LTA, options = JadesAugmentationOptions(archiveTimestampValidationData = false))
        val doc = JadesDocument.parse(archived)
        val root = doc.signatures.single()
        val existing = JadesComponents.embeddedValidationData(root)
        val added = collector.collect(listOf(pki.tsa2.certificate), existing).requireComplete().minus(existing)
        assertTrue(added.ocsps.isNotEmpty())
        val external = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true, additionalValidationData = added))
        val result = external.validate(doc)
        assertPassed(result, AdesLevel.B_LT)
        assertEquals(AdesLevel.B_LTA, result.signatures.single().structuralLevel)
        assertEquals(2, result.signatures.single().timestamps.count { it.passed })

        val status = EtsiUComponent.create(JadesHeaders.TST_VD, JadesComponents.validationVals(added)!!, EtsiUIncorporation.BASE64URL)
        val strict = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true))
        assertPassed(strict.validate(doc.withSignature(0, root.withEtsiU(root.etsiU + status))), AdesLevel.B_LTA)

        // A new countersignature needs a renewal. The old TSA's status must now precede that renewal.
        val tree = signer(pki.secondSigner).counterSign(archived, JadesSignatureParameters(level = AdesLevel.B_LT))
        val renewed = JadesDocument.parse(tree)
        assertArchiveCoverage(renewed, renewed.signatures.single().etsiU, status)
    }

    @Test
    fun aNewArchiveAuthorityMustBeIdentifiableWhenItsValidationDataIsRequested() = runTest {
        val lt = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LT))
        val augmenter = JadesAugmenter(pki.timestampSource(pki.tsa2, includeCertificate = false), collector)
        val failure = assertFailsWith<IllegalArgumentException> { augmenter.augment(lt, AdesLevel.B_LTA) }
        assertEquals("Archive timestamp signer certificate not found", failure.message)
        val doc = JadesDocument.parse(lt)
        val root = doc.signatures.single()
        val certificate = EtsiUComponent.create(JadesHeaders.ANY_VAL_DATA,
            JadesComponents.validationVals(ValidationData(certificates = listOf(pki.tsa2.certificate)))!!, EtsiUIncorporation.BASE64URL)
        val known = doc.withSignature(0, root.withEtsiU(root.etsiU + certificate)).serialize()
        val result = JadesValidator(AdesValidationPolicy(offline.trustAnchors, strictTimestamps = true))
            .validate(augmenter.augment(known, AdesLevel.B_LTA))
        assertPassed(result, AdesLevel.B_LTA)
        assertTrue(result.signatures.single().timestamps.all { it.passed }, result.describe())
    }

    @Test
    fun partialLongTermComponentsRemainUniqueDuringCompletionAndRefresh() = runTest {
        val bt = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(bt)
        val onlySigner = EtsiUComponent.create(JadesHeaders.X_VALS, JadesComponents.xVals(listOf(pki.signer.certificate)), EtsiUIncorporation.BASE64URL)
        val oldCrl = EtsiUComponent.create(JadesHeaders.R_VALS,
            JadesComponents.rVals(listOf(X509Crl(pki.crl(pki.issuingCa, pki.now - 30.minutes))), emptyList()), EtsiUIncorporation.BASE64URL)
        val partial = doc.withSignature(0, doc.signatures.single().withEtsiU(doc.signatures.single().etsiU + listOf(onlySigner, oldCrl))).serialize()
        for (level in listOf(AdesLevel.B_LT, AdesLevel.B_LTA)) {
            val completed = JadesAugmenter(tsa, collector).augment(partial, level)
            val signature = JadesDocument.parse(completed).signatures.single()
            assertEquals(onlySigner.encoded, signature.components(JadesHeaders.X_VALS).single().encoded)
            assertEquals(oldCrl.encoded, signature.components(JadesHeaders.R_VALS).single().encoded)
            assertTrue(signature.components(JadesHeaders.ANY_VAL_DATA).isNotEmpty())
            assertPassed(JadesValidator(offline).validate(completed), level)
        }
    }

    @Test
    fun detachedPayloadWithoutSigD() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(detached = true, level = AdesLevel.B_LTA))
        assertTrue(JadesDocument.parse(jws).isDetached)
        assertPassed(JadesValidator(offline).validate(jws, detachedPayload = payload), AdesLevel.B_LTA)
        assertEquals(SubIndication.SIGNED_DATA_NOT_FOUND, JadesValidator(offline).validate(jws).subIndication)
        assertEquals(SubIndication.SIG_CRYPTO_FAILURE, JadesValidator(offline).validate(jws, detachedPayload = "other".encodeToByteArray()).subIndication)
    }

    @Test
    fun detachedSigDObjectIdByUriHash() = runTest {
        val a = DetachedObject("http://docs.test.walt.id/a.txt", "document A".encodeToByteArray(), "text/plain")
        val b = DetachedObject("urn:test:b", "document B".encodeToByteArray())
        val jws = signer().signDetached(SigDParameters(listOf(a, b)), JadesSignatureParameters(level = AdesLevel.B_LTA))
        val h = header(jws)
        val sigD = h.obj(JadesHeaders.SIG_D)!!
        assertEquals(JadesHeaders.MECHANISM_OBJECT_ID_BY_URI_HASH, sigD.string("mId"))
        assertEquals("S256", sigD.string("hashM"))
        assertEquals(listOf("text/plain", ""), sigD.array("ctys")!!.strings())
        assertTrue(JsonPrimitive(JadesHeaders.SIG_D) in h.array(JadesHeaders.CRIT)!!)
        assertTrue(JadesDocument.parse(jws).isDetached)

        assertPassed(JadesValidator(offline).validate(jws, detachedObjects = listOf(a, b)), AdesLevel.B_LTA)

        val tampered = DetachedObject(b.uri, "document B'".encodeToByteArray())
        val bad = JadesValidator(offline).validate(jws, detachedObjects = listOf(a, tampered))
        assertEquals(Indication.TOTAL_FAILED, bad.indication, bad.describe())
        assertEquals(SubIndication.HASH_FAILURE, bad.subIndication)

        assertEquals(SubIndication.SIGNED_DATA_NOT_FOUND, JadesValidator(offline).validate(jws, detachedObjects = listOf(a)).subIndication)
    }

    @Test
    fun detachedSigDObjectIdByUriUnencodedRetrievedViaTransport() = runTest {
        val docUrl = "http://docs.test.walt.id/contract.txt"
        val content = "contract text".encodeToByteArray()
        val transport = object : AdesTransport by pki.transport {
            override suspend fun get(url: String): ByteArray = if (url == docUrl) content else pki.transport.get(url)
        }
        val jws = JadesSigner(pki.credentials(), tsa, collector, DetachedContentResolver.http(transport)).signDetached(
            SigDParameters(listOf(DetachedObject(docUrl, content)), SigDMechanism.OBJECT_ID_BY_URI),
            JadesSignatureParameters(level = AdesLevel.B_LTA, base64UrlPayload = false),
        )
        val h = header(jws)
        assertEquals(false, h[JadesHeaders.B64]!!.jsonPrimitive.content.toBoolean())
        assertEquals(setOf("sigD", "b64"), h.array(JadesHeaders.CRIT)!!.strings()!!.toSet())

        val policy = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate), transport = transport)
        val missing = JadesValidator(policy).validate(jws)
        assertEquals(SubIndication.SIGNED_DATA_NOT_FOUND, missing.subIndication)
        assertPassed(JadesValidator(policy, DetachedContentResolver.http(transport)).validate(jws), AdesLevel.B_LTA)
        assertEquals(SubIndication.SIGNED_DATA_NOT_FOUND, JadesValidator(offline).validate(jws).subIndication)
        val wrong = JadesValidator(offline, DetachedContentResolver.of(mapOf(docUrl to "forged".encodeToByteArray()))).validate(jws)
        assertEquals(Indication.TOTAL_FAILED, wrong.indication)
    }

    @Test
    fun unencodedAttachedPayload() = runTest {
        val jws = signer().sign("plain text payload".encodeToByteArray(), JadesSignatureParameters(base64UrlPayload = false, level = AdesLevel.B_LTA))
        assertEquals("plain text payload", JadesDocument.parse(jws).payloadSegment)
        assertPassed(JadesValidator(offline).validate(jws), AdesLevel.B_LTA)
    }

    @Test
    fun clearEtsiUIncorporation() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LTA, etsiUIncorporation = EtsiUIncorporation.CLEAR))
        val sig = JadesDocument.parse(jws).signatures.single()
        assertTrue(sig.etsiU.none { it.isBase64Url })
        assertEquals(JadesHeaders.CANON_JCS, sig.components(JadesHeaders.ARC_TST).single().value.jsonObject.string("canonAlg"))
        assertNull(sig.components(JadesHeaders.SIG_TST).single().value.jsonObject["canonAlg"])
        assertPassed(JadesValidator(offline).validate(jws), AdesLevel.B_LTA)
        assertPassed(JadesValidator(offline).validate(JadesSigner(pki.credentials(), tsa, collector).augment(jws, AdesLevel.B_LTA)), AdesLevel.B_LTA)
    }

    @Test
    fun signedPropertiesAndPolicy() = runTest {
        val policyDoc = "signature policy document".encodeToByteArray()
        val policy = SignaturePolicyIdentifier.forDocument("1.2.3.4.5", policyDoc, uri = "http://policy.test.walt.id/p.pdf", embedDocument = true)
        val params = JadesSignatureParameters(
            level = AdesLevel.B_T,
            commitments = listOf(Commitment(CommitmentType.PROOF_OF_APPROVAL.uri, "approved")),
            productionPlace = SignatureProductionPlace(country = "AT", locality = "Vienna"),
            signerAttributes = JadesSignerAttributes.claimedRoles("CEO"),
            signaturePolicy = policy,
            contentTimestamp = true,
            signingTimeHeader = SigningTimeHeader.SIG_T,
            certificateReference = CertificateReference.SigX5ts(AdesDigestAlgorithm.SHA384),
            criticalHeaders = listOf(JadesHeaders.SIG_T, JadesHeaders.SR_CMS),
        )
        val jws = signer().sign(payload, params)
        val h = header(jws)
        assertEquals(CommitmentType.PROOF_OF_APPROVAL.uri, h.array(JadesHeaders.SR_CMS)!!.first().jsonObject.obj("commId")!!.string("id"))
        assertEquals("AT", h.obj(JadesHeaders.SIG_PL)!!.string("addressCountry"))
        assertEquals("urn:oid:1.2.3.4.5", h.obj(JadesHeaders.SIG_PID)!!.obj("id")!!.string("id"))
        assertEquals("S384", h.array(JadesHeaders.SIG_X5TS)!!.first().jsonObject.string("digAlg"))
        assertTrue(h.string(JadesHeaders.SIG_T)!!.matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ")))
        assertNotNull(h[JadesHeaders.ADO_TST])
        assertEquals(JadesHeaders.SIG_PST, JadesDocument.parse(jws).signatures.single().etsiU.first().name)

        val result = JadesValidator(online).validate(jws)
        assertPassed(result, AdesLevel.B_T)
        val sig = result.signatures.single()
        assertEquals(2, sig.timestamps.count { it.passed }, result.describe())
        assertNotNull(sig.claimedSigningTime)
        assertTrue(sig.checks.any { it.id == "policy" && it.status == CheckStatus.PASSED })

        // a different policy document in sigPSt
        val doc = JadesDocument.parse(jws)
        val s0 = doc.signatures.single()
        val forged = s0.withEtsiU(listOf(EtsiUComponent.create(JadesHeaders.SIG_PST, buildJsonObject { put("sigPolDoc", JadesEncoding.b64url("other".encodeToByteArray())) }, EtsiUIncorporation.BASE64URL)) + s0.etsiU.drop(1))
        val bad = JadesValidator(online).validate(doc.withSignature(0, forged).serialize())
        assertEquals(SubIndication.POLICY_PROCESSING_ERROR, bad.subIndication, bad.describe())
    }

    @Test
    fun x5tOReferenceWithoutChain() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(
            certificateReference = CertificateReference.X5tO(AdesDigestAlgorithm.SHA512), includeCertificateChain = false, ianaDigestNames = true,
        ))
        val h = header(jws)
        assertEquals("sha-512", h.obj(JadesHeaders.X5T_O)!!.string("digAlg"))
        assertNull(h[JadesHeaders.X5C])
        // the signing certificate is neither embedded nor a trust anchor
        assertEquals(SubIndication.NO_SIGNING_CERTIFICATE_FOUND, JadesValidator(online).validate(jws).subIndication)
        val withCert = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate, pki.signer.certificate), transport = pki.transport)
        assertPassed(JadesValidator(withCert).validate(jws))
        val supplied = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate), transport = pki.transport,
            additionalValidationData = ValidationData(certificates = pki.credentials().certificateChain))
        assertPassed(JadesValidator(supplied).validate(jws))
        // augmentation with the certificate passed explicitly embeds it in xVals
        val lt = JadesSigner(pki.credentials(), tsa, collector).augment(jws, AdesLevel.B_LT)
        assertPassed(JadesValidator(offline).validate(lt), AdesLevel.B_LT)
    }

    @Test
    fun counterSignature() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val counterSigned = signer(pki.secondSigner).counterSign(jws, JadesSignatureParameters(level = AdesLevel.B_T))
        val sig = JadesDocument.parse(counterSigned).signatures.single()
        assertEquals(listOf(JadesHeaders.SIG_TST, JadesHeaders.C_SIG), sig.etsiU.map { it.name })
        val result = JadesValidator(online).validate(counterSigned)
        assertPassed(result)
        assertEquals(2, result.signatures.size)
        assertEquals(pki.secondSigner.certificate, result.signatures[1].signingCertificate)
        assertEquals(AdesLevel.B_T, result.signatures[1].level)

        // a counter signature over a different signature value fails
        val other = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val misplaced = JadesDocument.parse(other).let { d ->
            d.withSignature(0, d.signatures.single().withEtsiU(d.signatures.single().etsiU + sig.components(JadesHeaders.C_SIG)))
        }.serialize()
        val bad = JadesValidator(online).validate(misplaced)
        assertEquals(Indication.TOTAL_FAILED, bad.signatures[1].indication, bad.describe())
    }

    @Test
    fun tamperedPayloadFails() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(jws)
        val tampered = JadesDocument(JadesEncoding.b64url("""{"hello":"tampered"}""".encodeToByteArray()), doc.signatures, doc.serialization).serialize()
        val result = JadesValidator(online).validate(tampered)
        assertEquals(Indication.TOTAL_FAILED, result.indication)
        assertEquals(SubIndication.SIG_CRYPTO_FAILURE, result.subIndication)

        val compact = signer().sign(payload, JadesSignatureParameters(serialization = JadesSerialization.COMPACT))
        val parts = compact.split('.')
        val forged = listOf(parts[0], JadesEncoding.b64url("x".encodeToByteArray()), parts[2]).joinToString(".")
        assertEquals(SubIndication.SIG_CRYPTO_FAILURE, JadesValidator(online).validate(forged).subIndication)
    }

    @Test
    fun wrongSigningCertificateReference() = runTest {
        val wrong = JadesEncoding.b64url(pki.secondSigner.certificate.digest())
        val jws = signer().sign(payload, JadesSignatureParameters(additionalProtectedHeaders = buildJsonObject { put(JadesHeaders.X5T_S256, wrong) }))
        val result = JadesValidator(online).validate(jws)
        assertEquals(Indication.INDETERMINATE, result.indication, result.describe())
        assertEquals(SubIndication.NO_SIGNING_CERTIFICATE_FOUND, result.subIndication)
        assertTrue(result.signatures.single().errors.any { it.id == "x509:signing-certificate-reference" })
    }

    @Test
    fun revokedAndExpiredSigners() = runTest {
        val revoked = signer(pki.revokedSigner).sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val r = JadesValidator(online).validate(revoked)
        assertFalse(r.isValid)
        assertEquals(SubIndication.REVOKED_NO_POE, r.subIndication, r.describe())

        val expired = signer(pki.expiredSigner).sign(payload)
        val e = JadesValidator(online).validate(expired)
        assertFalse(e.isValid)
        assertEquals(Indication.INDETERMINATE, e.indication, e.describe())
    }

    @Test
    fun brokenSignatureTimestampImprint() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T))
        val doc = JadesDocument.parse(jws)
        val badToken = tsa.timestamp(AdesDigestAlgorithm.SHA256, AdesDigestAlgorithm.SHA256.digest("something else".encodeToByteArray()))
        val sig = doc.signatures.single()
        val broken = doc.withSignature(0, sig.withEtsiU(listOf(
            EtsiUComponent.create(JadesHeaders.SIG_TST, JadesComponents.tstContainer(listOf(badToken)), EtsiUIncorporation.BASE64URL),
        ))).serialize()

        val lenient = JadesValidator(online).validate(broken)
        val ts = lenient.signatures.single().timestamps.single()
        assertEquals(SubIndication.HASH_FAILURE, ts.subIndication)
        assertTrue(lenient.signatures.single().warnings.any { it.id.startsWith("timestamp:") }, lenient.describe())

        val strict = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate), transport = pki.transport, strictTimestamps = true)
        val result = JadesValidator(strict).validate(broken)
        assertEquals(Indication.TOTAL_FAILED, result.indication, result.describe())
        assertEquals(SubIndication.HASH_FAILURE, result.subIndication)
    }

    @Test
    fun modifiedEtsiUBreaksArchiveTimestamp() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_LTA))
        val doc = JadesDocument.parse(jws)
        val sig = doc.signatures.single()
        val extra = EtsiUComponent.create(JadesHeaders.ANY_VAL_DATA, JadesComponents.validationVals(
            ValidationData(listOf(pki.tsa2.certificate)),
        )!!, EtsiUIncorporation.BASE64URL)
        val items = sig.etsiU.toMutableList().also { it.add(1, extra) }
        val strict = AdesValidationPolicy(trustAnchors = listOf(pki.root.certificate), strictTimestamps = true)
        val result = JadesValidator(strict).validate(doc.withSignature(0, sig.withEtsiU(items)).serialize())
        assertEquals(SubIndication.HASH_FAILURE, result.subIndication, result.describe())
    }

    @Test
    fun unknownCriticalHeaderIsFormatFailure() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(additionalProtectedHeaders = buildJsonObject {
            put("acme", 1)
            put(JadesHeaders.CRIT, JsonArray(listOf(JsonPrimitive("acme"))))
        }))
        val result = JadesValidator(online).validate(jws)
        assertEquals(Indication.TOTAL_FAILED, result.indication)
        assertEquals(SubIndication.FORMAT_FAILURE, result.subIndication)
        assertPassed(JadesValidator(online, understoodCriticalHeaders = setOf("acme")).validate(jws))
    }

    @Test
    fun formatChecks() = runTest {
        // sigD with an attached payload and without sigD in crit
        val sigD = buildJsonObject {
            put("mId", JadesHeaders.MECHANISM_OBJECT_ID_BY_URI)
            put("pars", JsonArray(listOf(JsonPrimitive("urn:x"))))
        }
        val bad = signer().sign(payload, JadesSignatureParameters(additionalProtectedHeaders = buildJsonObject { put(JadesHeaders.SIG_D, sigD) }))
        val r = JadesValidator(online).validate(bad)
        assertEquals(SubIndication.FORMAT_FAILURE, r.subIndication)
        assertTrue(r.signatures.single().errors.count { it.id.startsWith("format:") } >= 2, r.describe())

        assertEquals(Indication.TOTAL_FAILED, JadesValidator(online).validate("not a jws").indication)

        // missing claimed signing time
        val noTime = signer().sign(payload, JadesSignatureParameters(additionalProtectedHeaders = buildJsonObject { put(JadesHeaders.IAT, "yesterday") }))
        assertEquals(SubIndication.FORMAT_FAILURE, JadesValidator(online).validate(noTime).subIndication)
    }

    @Test
    fun timestampOrderAndClaimedTime() = runTest {
        val jws = signer().sign(payload, JadesSignatureParameters(level = AdesLevel.B_T, signingTime = Clock.System.now() - 5.minutes))
        val result = JadesValidator(online).validate(jws)
        assertPassed(result, AdesLevel.B_T)
        val sig = result.signatures.single()
        assertTrue(sig.bestSignatureTime <= sig.validationTime)
        assertEquals(header(jws)[JadesHeaders.IAT]!!.jsonPrimitive.content.toLong(), sig.claimedSigningTime!!.epochSeconds)
    }

    @Test
    fun canonicalization() {
        val json = JadesEncoding.json.parseToJsonElement("""{"b":[1,2.5,"x\n"],"a":{"z":true,"y":null},"€":1e2}""")
        assertEquals("""{"a":{"y":null,"z":true},"b":[1,2.5,"x\n"],"€":100}""", JadesEncoding.canonicalize(json))
        assertEquals(2, JadesEncoding.json.parseToJsonElement("[1,2]").jsonArray.size)
    }
}
