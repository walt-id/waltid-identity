package id.walt.policies2.vc.policies.status.reader

import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.statusStringValues
import id.walt.credentials.status.w3cStatusListType
import id.walt.policies2.vc.policies.status.Values
import kotlinx.coroutines.CancellationException
import id.walt.credentials.status.fail
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.model.W3CEntry
import id.walt.policies2.vc.policies.status.model.StatusVerificationError
import id.walt.policies2.vc.policies.status.content.ContentParser
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import id.walt.policies2.vc.policies.status.model.W3CStatusContent
import id.walt.policies2.vc.policies.status.reader.format.FormatMatcher
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

class W3CStatusValueReader(
    formatMatcher: FormatMatcher,
    private val parser: ContentParser<String, JsonObject>,
) : JwtStatusValueReaderBase<W3CStatusContent>(formatMatcher, parser) {

    // Preserve the released single-purpose helper model while projecting an authenticated list's
    // one-or-more purposes onto this exact reference. Debug status messages never become UI labels.
    fun read(content: StatusListContent, entry: W3CEntry): Result<W3CStatusContent> = try {
        val payload = parser.parse((content as? StatusListContent.Text)?.content ?: fail(CheckFailure.Reason.UNSUPPORTED_PROOF))
        val vc = payload["vc"] as? JsonObject ?: payload
        val subject = vc["credentialSubject"] as? JsonObject ?: fail(CheckFailure.Reason.INVALID_LIST)
        val type = w3cStatusListType(entry.type)
        if (type !in statusStringValues(subject["type"])) throw StatusVerificationError("Type validation failed: expected $type")
        val purposes = if (type == Values.REVOCATION_LIST_2020 && subject["statusPurpose"] == null) listOf("revocation")
            else statusStringValues(subject["statusPurpose"])
        if (entry.purpose !in purposes) throw StatusVerificationError("Purpose validation failed: expected ${entry.purpose}")
        subject["statusSize"]?.let {
            val size = it as? JsonPrimitive ?: fail(CheckFailure.Reason.INVALID_LIST)
            if (size.isString || size.intOrNull != entry.size) fail(CheckFailure.Reason.INVALID_LIST)
        }
        val encoded = subject["encodedList"] as? JsonPrimitive ?: fail(CheckFailure.Reason.INVALID_LIST)
        if (!encoded.isString || encoded.content.isBlank()) fail(CheckFailure.Reason.INVALID_LIST)
        Result.success(W3CStatusContent(type, entry.purpose, encoded.content))
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (cause: Throwable) { Result.failure(cause) }

    override fun parseStatusList(payload: JsonObject): W3CStatusContent {
        val credentialSubject = (payload["vc"]?.jsonObject ?: payload)["credentialSubject"]?.jsonObject!!
        return jsonModule.decodeFromJsonElement<W3CStatusContent>(credentialSubject)
    }
}
