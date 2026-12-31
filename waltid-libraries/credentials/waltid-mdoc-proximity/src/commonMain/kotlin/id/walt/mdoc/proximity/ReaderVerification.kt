@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.dn.DistinguishedName
import id.walt.certificate.x509.validation.IssuerSelection
import id.walt.certificate.x509.validation.IssuerSelector
import id.walt.cose.Cose
import id.walt.cose.CoseHeaders
import id.walt.cose.coseCompliantCbor
import id.walt.cose.validateCborStructure
import id.walt.crypto2.keys.Key
import id.walt.mdoc.crypto.MdocCrypto
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.mso.MobileSecurityObject
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.verification.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.cbor.CborBoolean
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.time.Clock

internal suspend fun verifyReaderResponse(
    response: DeviceResponse,
    requests: List<ReaderDocumentRequest>,
    transcript: SessionTranscript,
    readerKey: Key,
    roots: List<X509Certificate>,
    policies: ReaderPolicies = ReaderPolicies(),
    onStatusCheck: () -> Unit = {},
): ReaderResult {
    val invalid = ReaderResult(ReaderVerdict.INVALID, emptyList(), "response")
    val presented = response.documents.orEmpty()
    val errors = response.documentErrors.orEmpty().flatMap { it.keys }
    val types = presented.map { it.docType } + errors
    if (types.distinct().size != types.size || types.any { type -> requests.none { it.docType == type } }) return invalid
    val now = Clock.System.now()
    val (current, inactive) = roots.partition { now in it.data.validity.notBefore..it.data.validity.notAfter }
    var incomplete = false
    val policyResults = mutableListOf<ReaderPolicyResult>()
    val accepted = mutableListOf<Pair<Document, X509Certificate?>>()
    val results = try {
        val evaluated = requests.map { request ->
            val supplied = presented.singleOrNull { it.docType == request.docType }
            // The shared verifier consumes conventional Document. Embedded signed byte strings
            // retain their original encoding across the edition-2 envelope conversion.
            val document = supplied?.let {
                coseCompliantCbor.decodeFromByteArray<Document>(coseCompliantCbor.encodeToByteArray(it))
            }
            val proof = document?.let { authenticate(it, transcript, readerKey, current, inactive, policies, policyResults) }
            if (document != null) accepted += document to proof?.root
            val disclosed = document?.disclosures().orEmpty()
            val requestedAges = request.docType == MDL_TYPE && request.elements.any { mdlAgeThreshold(it.namespace, it.name) != null }
            val ageProofs = if (requestedAges) verifiedAgeProofs(disclosed.values) else emptyList()
            val elements = request.elements.map { field ->
                val key = field.namespace to field.name
                val refused = request.docType in errors || document?.errors?.get(field.namespace)?.containsKey(field.name) == true
                val threshold = if (request.docType == MDL_TYPE) mdlAgeThreshold(field.namespace, field.name) else null
                require(!refused || disclosed[key] == null)
                val value = when {
                    refused -> null
                    threshold != null -> ageProofs.answer(field, threshold)
                    else -> disclosed[key]
                }
                if (field.required && value == null) incomplete = true
                value ?: ReaderElementResult(field.namespace, field.name, if (refused) "refused" else "missing", null)
            }
            ReaderDocumentResult(request.docType, proof?.root != null, proof?.method.orEmpty(), elements)
        }
        // These policies can use the network. Run them only once all local checks have passed.
        policies.runAdditional(accepted, policyResults, onStatusCheck)
        evaluated
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: InvalidProof) {
        return invalid.copy(failedCheck = failure.check, policies = policyResults.toList())
    } catch (_: Exception) {
        // Never expose partially verified claims if any document fails authentication.
        return invalid.copy(failedCheck = "disclosure", policies = policyResults.toList())
    }
    val verdict = when {
        presented.isEmpty() -> ReaderVerdict.DECLINED
        results.any { it.authentication.isNotEmpty() && !it.trusted } -> ReaderVerdict.UNTRUSTED
        policyResults.any { it.outcome == ReaderPolicyOutcome.UNAVAILABLE } -> ReaderVerdict.INDETERMINATE
        incomplete -> ReaderVerdict.INCOMPLETE
        else -> ReaderVerdict.VERIFIED
    }
    return ReaderResult(verdict, results, policies = policyResults.toList())
}

private data class AgeProof(val threshold: Int, val value: Boolean, val field: ReaderElementResult)

private fun verifiedAgeProofs(fields: Collection<ReaderElementResult>): List<AgeProof> = checked("age_attestation") {
    val proofs = fields.mapNotNull { field ->
        val threshold = mdlAgeThreshold(field.namespace, field.name) ?: return@mapNotNull null
        require(field.source == "issuer")
        val value = coseCompliantCbor.decodeFromByteArray<CborElement>(requireNotNull(field.valueCbor))
        AgeProof(threshold, (value as CborBoolean).value, field)
    }
    val highestTrue = proofs.filter { it.value }.maxOfOrNull { it.threshold }
    val lowestFalse = proofs.filterNot { it.value }.minOfOrNull { it.threshold }
    require(highestTrue == null || lowestFalse == null || highestTrue < lowestFalse)
    proofs
}

private fun List<AgeProof>.answer(request: ReaderElementRequest, threshold: Int): ReaderElementResult? {
    val proof = filter { it.value && it.threshold >= threshold }.minByOrNull { it.threshold }
        ?: filter { !it.value && it.threshold <= threshold }.maxByOrNull { it.threshold }
        ?: return null
    return ReaderElementResult(request.namespace, request.name, "issuer", proof.field.valueCbor, proof.field.name, proof.value)
}

private class InvalidProof(val check: String, val detail: String? = null) : Exception()

private inline fun <T> checked(name: String, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    // Native ASN.1 decoding can throw a direct Throwable. Preserve runtime errors.
    if (failure is Error) throw failure
    throw InvalidProof(name, (failure as? DocumentSignerCertificateException)?.checks?.joinToString(", "))
}

private class Proof(val method: String, val root: X509Certificate?)

private suspend fun authenticate(
    document: Document,
    transcript: SessionTranscript,
    readerKey: Key,
    current: List<X509Certificate>,
    inactive: List<X509Certificate>,
    policies: ReaderPolicies,
    policyResults: MutableList<ReaderPolicyResult>,
): Proof {
    val chain = checked("issuer_authentication") {
        val supplied = verifyIssuerAuthentication(document).certificateChain
        // Verify links within the supplied chain even when the issuer is unknown.
        // Only the independent anchor check below can establish trust.
        if (supplied.size > 1) {
            require(X509CertificateUtil.validateCertificateChain(supplied, supplied.last()).valid)
        }
        supplied
    }
    val mso = document.issuerSigned.decodeMobileSecurityObject()
    checked("mso") {
        mso.precheck()
        require(MdocCrypto.isSupportedDigest(mso.digestAlgorithm))
    }
    checked("issuer_digests") { verifyIssuerSignedItemDigests(document, mso) }
    checked("device_authorization") { MdocVerifier.verifyDeviceKeyAuthorization(document, mso) }
    val signed = requireNotNull(document.deviceSigned)
    val mac = signed.deviceAuth.deviceMac
    val method = checked("device_authentication") {
        if (mac == null) {
            verifyDeviceAuthentication(document, mso, transcript)
            "DeviceSignature"
        } else {
            // COSE_Mac0 carries its protected map in an opaque byte string, outside the
            // response guard. The only critical parameter this profile processes is alg.
            validateCborStructure(mac.protected)
            val headers = coseCompliantCbor.decodeFromByteArray<CoseHeaders>(mac.protected)
            require(mac.unprotected.criticalHeaders == null)
            require(headers.criticalHeaders == null || headers.criticalHeaders == listOf(Cose.HeaderLabel.ALG))
            require(MdocCrypto.verifyDeviceMac(
                MdocCryptoHelper.buildDeviceAuthenticationBytes(transcript, document.docType, signed.namespaces),
                mac,
                MdocCryptoHelper.buildSessionTranscriptBytes(transcript),
                readerKey,
                mso.deviceKeyInfo.deviceKey,
            ))
            "DeviceMac"
        }
    }
    suspend fun anchor(roots: List<X509Certificate>): X509Certificate? {
        val top = chain.last()
        val candidates = roots.filter { it.data.subjectDn == top.data.issuerDn }
        val services = X509CertificateUtil.services
        val selected = IssuerSelector(services.cryptoRuntime, services.signatureValidator).select(top, candidates)
        val root = (selected as? IssuerSelection.Selected)?.issuer
            ?: roots.singleOrNull { selected == IssuerSelection.NotFound && it.encodedDer == top.encodedDer }
        return root?.takeIf { X509CertificateUtil.validateCertificateChain(chain, it).valid }
    }

    val matched = anchor(current)
    if (matched == null && anchor(inactive) != null) throw InvalidProof("issuer_authentication")
    policies.runLocal(document, mso, chain, matched, policyResults)
    return Proof(method, matched)
}

/** Report every local policy, then reject the document if any of them failed. */
private suspend fun ReaderPolicies.runLocal(
    document: Document,
    mso: MobileSecurityObject,
    chain: List<X509Certificate>,
    matched: X509Certificate?,
    results: MutableList<ReaderPolicyResult>,
) {
    var failed: String? = null
    suspend fun run(id: String, check: String, enabled: Boolean, block: suspend () -> Boolean) {
        val (outcome, detail) = if (!enabled) ReaderPolicyOutcome.SKIPPED to "disabled" else try {
            checked(check) { if (block()) ReaderPolicyOutcome.PASSED else ReaderPolicyOutcome.NOT_APPLICABLE } to null
        } catch (failure: InvalidProof) {
            if (failed == null) failed = failure.check
            ReaderPolicyOutcome.FAILED to failure.detail
        }
        results += ReaderPolicyResult(document.docType, id, outcome, detail)
    }
    run(ReaderPolicies.CERTIFICATE_PROFILE, "certificate_profile", certificateProfile) {
        verifyMdocCertificateProfile(document) != null
    }
    run(ReaderPolicies.DOCUMENT_VALIDITY, "mso_validity", documentValidity) {
        MdocVerifier.verifyMso(mso)
        true
    }
    run(ReaderPolicies.ISSUER_JURISDICTION, "issuer_jurisdiction", issuerJurisdiction) {
        verifyJurisdiction(document, chain, matched)
        true
    }
    failed?.let { throw InvalidProof(it) }
}

private suspend fun ReaderPolicies.runAdditional(
    documents: List<Pair<Document, X509Certificate?>>,
    results: MutableList<ReaderPolicyResult>,
    onStatusCheck: () -> Unit,
) {
    var failed: String? = null
    val trusted = documents.all { (_, root) -> root != null }
    for ((document, root) in documents) for (policy in additional) {
        val decision = if (!trusted || root == null) {
            // Never follow references chosen by an issuer the application does not trust.
            ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.SKIPPED, "issuer_not_trusted")
        } else {
            if (policy.id == ReaderPolicies.CREDENTIAL_STATUS) onStatusCheck()
            try {
                policy.verify(document, root)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (failure is Error) throw failure
                ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.UNAVAILABLE, "error")
            }
        }
        if (decision.outcome == ReaderPolicyOutcome.FAILED && failed == null) failed = policy.id
        results += ReaderPolicyResult(document.docType, policy.id, decision.outcome, decision.detail)
    }
    failed?.let { throw InvalidProof(it) }
}

private fun verifyJurisdiction(document: Document, chain: List<X509Certificate>, matched: X509Certificate?) {
    val signer = chain.first().jurisdiction()
    val authority = matched ?: chain.last().takeIf { chain.size > 1 }
    authority?.jurisdiction()?.let {
        require(it.country == signer.country && (it.state == null || it.state == signer.state))
    }
    if (document.docType != MDL_TYPE) return
    document.issuerSigned.namespaces?.get(MDL_NAMESPACE)?.entries.orEmpty().forEach { item ->
        when (item.value.elementIdentifier) {
            "issuing_country" -> require((item.value.elementValue as? CborString)?.value == signer.country)
            "issuing_jurisdiction" -> if (signer.state != null) {
                require((item.value.elementValue as? CborString)?.value == signer.state)
            }
        }
    }
}

private data class Jurisdiction(val country: String, val state: String?)

private fun X509Certificate.jurisdiction(): Jurisdiction {
    val attributes = DistinguishedName.ofString(data.subjectDn).rdnList.flatten().groupBy { it.type.oid }
    val country = attributes.getValue("2.5.4.6").single().value
    require(country.length == 2 && country.all { it in 'A'..'Z' })
    return Jurisdiction(country, attributes["2.5.4.8"]?.single()?.value)
}

private fun Document.disclosures(): Map<Pair<String, String>, ReaderElementResult> = buildMap {
    fun add(namespace: String, name: String, source: String, value: CborElement) {
        val field = ReaderElementResult(namespace, name, source, coseCompliantCbor.encodeToByteArray(CborElement.serializer(), value))
        require(put(namespace to name, field) == null) { "Ambiguous disclosure" }
    }
    issuerSigned.namespaces.orEmpty().forEach { (namespace, items) ->
        items.entries.forEach { add(namespace, it.value.elementIdentifier, "issuer", it.value.elementValue) }
    }
    val exact = requireNotNull(deviceSigned).namespaces.serialized
    val namespaces = coseCompliantCbor.decodeFromByteArray<CborElement>(exact) as CborMap
    namespaces.entries.forEach { (namespace, fields) ->
        (fields as CborMap).entries.forEach { (name, value) ->
            add((namespace as CborString).value, (name as CborString).value, "device", value)
        }
    }
}
