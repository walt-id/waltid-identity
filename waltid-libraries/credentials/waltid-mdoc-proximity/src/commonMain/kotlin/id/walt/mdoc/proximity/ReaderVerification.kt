@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.cose.Cose
import id.walt.cose.CoseHeaders
import id.walt.cose.coseCompliantCbor
import id.walt.cose.validateCborStructure
import id.walt.crypto2.keys.Key
import id.walt.mdoc.crypto.MdocCrypto
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.verification.*
import kotlinx.coroutines.CancellationException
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
): ReaderResult {
    val invalid = ReaderResult(ReaderVerdict.INVALID, emptyList(), "response")
    val presented = response.documents.orEmpty()
    val errors = response.documentErrors.orEmpty().flatMap { it.keys }
    val types = presented.map { it.docType } + errors
    if (types.distinct().size != types.size || types.any { type -> requests.none { it.docType == type } }) return invalid
    val now = Clock.System.now()
    val (current, inactive) = roots.partition { now in it.data.validity.notBefore..it.data.validity.notAfter }
    var incomplete = false
    val results = try {
        requests.map { request ->
            val supplied = presented.singleOrNull { it.docType == request.docType }
            // The shared verifier consumes conventional Document. Embedded signed byte strings
            // retain their original encoding across the edition-2 envelope conversion.
            val document = supplied?.let {
                coseCompliantCbor.decodeFromByteArray<Document>(coseCompliantCbor.encodeToByteArray(it))
            }
            val proof = document?.let { authenticate(it, transcript, readerKey, current, inactive) }
            val disclosed = document?.disclosures().orEmpty()
            val elements = request.elements.map { field ->
                val key = field.namespace to field.name
                val refused = request.docType in errors || document?.errors?.get(field.namespace)?.containsKey(field.name) == true
                val value = disclosed[key]
                require(!refused || value == null)
                if (field.required && value == null) incomplete = true
                value ?: ReaderElementResult(field.namespace, field.name, if (refused) "refused" else "missing", null)
            }
            ReaderDocumentResult(request.docType, proof?.trusted == true, proof?.method.orEmpty(), elements)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: InvalidProof) {
        return invalid.copy(failedCheck = failure.check)
    } catch (_: Exception) {
        // Never expose partially verified claims if any document fails authentication.
        return invalid.copy(failedCheck = "disclosure")
    }
    val verdict = when {
        presented.isEmpty() -> ReaderVerdict.DECLINED
        results.any { it.authentication.isNotEmpty() && !it.trusted } -> ReaderVerdict.UNTRUSTED
        incomplete -> ReaderVerdict.INCOMPLETE
        else -> ReaderVerdict.VERIFIED
    }
    return ReaderResult(verdict, results)
}

private class InvalidProof(val check: String) : Exception()

private inline fun <T> checked(name: String, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    // Native ASN.1 decoding can throw a direct Throwable. Preserve runtime errors.
    if (failure is Error) throw failure
    throw InvalidProof(name)
}

private data class Proof(val method: String, val trusted: Boolean)

private suspend fun authenticate(
    document: Document,
    transcript: SessionTranscript,
    readerKey: Key,
    current: List<X509Certificate>,
    inactive: List<X509Certificate>,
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
    checked("mso_validity") { MdocVerifier.verifyMso(mso) }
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
    suspend fun chainsTo(anchors: List<X509Certificate>) = anchors.isNotEmpty() &&
        X509CertificateUtil.validateCertificateChain(chain, InMemoryTrustStore(anchors)).valid

    val trusted = chainsTo(current)
    // Match the invalid-chain outcome of an expired or future root included on the wire.
    // Ignore unrelated inactive roots so an application can provision rollovers in advance.
    if (!trusted && chainsTo(inactive)) throw InvalidProof("issuer_authentication")
    return Proof(method, trusted)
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
