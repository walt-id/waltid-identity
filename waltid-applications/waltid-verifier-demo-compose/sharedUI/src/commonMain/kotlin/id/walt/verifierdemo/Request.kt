package id.walt.verifierdemo

import id.walt.verifier.mobile.*
import kotlin.io.encoding.Base64

internal const val MDL = "org.iso.18013.5.1.mDL"
internal const val NAMESPACE = "org.iso.18013.5.1"

internal data class DraftDocument(
    val type: String = MDL,
    val fields: List<RequestedElement> = ageCheck(),
)

internal enum class Preset(val title: String, val summary: String, val document: DraftDocument) {
    AGE("Age 18+", "Check whether the holder is 18 or older.", DraftDocument()),
    LICENCE("Driving licence", "Given name, family name and optional portrait.", DraftDocument(fields = drivingLicence())),
    PID("EU PID", "Given name and family name.", euPid()),
}

/** Custom anchors remain active independently of the demo trust switch. */
internal fun issuerRoots(bundle: String?, custom: String): List<ByteArray> = buildList {
    val bundled = bundle?.let { certificates(it).also { roots -> require(roots.isNotEmpty()) } }.orEmpty()
    for (root in bundled + certificates(custom)) {
        if (none { it.contentEquals(root) }) add(root)
    }
}

internal fun documents(drafts: List<DraftDocument>): List<RequestedDocument> {
    val documents = drafts.map { document(it.type, it.fields) }
    require(documents.isNotEmpty() && documents.distinctBy { it.docType }.size == documents.size)
    return documents
}

internal fun euPid(): DraftDocument {
    val type = "eu.europa.ec.eudi.pid.1"
    return DraftDocument(type, listOf(RequestedElement(type, "given_name"), RequestedElement(type, "family_name")))
}

internal fun ageCheck() = listOf(RequestedElement(NAMESPACE, "age_over_18"))
internal fun drivingLicence() = listOf(
    RequestedElement(NAMESPACE, "given_name"),
    RequestedElement(NAMESPACE, "family_name"),
    RequestedElement(NAMESPACE, "portrait", required = false),
)

/** Only explicit PEM blocks are accepted. Never silently discard a malformed root. */
internal fun certificates(input: String): List<ByteArray> {
    var remaining = input.trim()
    val begin = "-----BEGIN CERTIFICATE-----"
    val end = "-----END CERTIFICATE-----"
    return buildList {
        while (remaining.isNotEmpty()) {
            require(remaining.startsWith(begin) && end in remaining)
            val body = remaining.removePrefix(begin).substringBefore(end).filterNot(Char::isWhitespace)
            add(Base64.decode(body).also { require(it.isNotEmpty()) })
            remaining = remaining.substringAfter(end).trim()
        }
    }
}

internal fun document(type: String, fields: List<RequestedElement>): RequestedDocument {
    val elements = fields.map { it.copy(namespace = it.namespace.trim(), name = it.name.trim()) }
    require(type.isNotBlank() && elements.isNotEmpty())
    require(elements.all { it.namespace.isNotEmpty() && it.name.isNotEmpty() })
    require(elements.distinctBy { it.namespace to it.name }.size == elements.size)
    return RequestedDocument(type.trim(), elements)
}

internal interface ReaderKey {
    fun publicKeyPem(): String
    fun identity(chain: List<ByteArray>): ReaderIdentity
}
