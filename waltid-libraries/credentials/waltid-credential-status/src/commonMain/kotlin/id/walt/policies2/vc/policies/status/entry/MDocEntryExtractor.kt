package id.walt.policies2.vc.policies.status.entry

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.mdoc.objects.mso.Status
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.IdentifierListEntry
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

class MDocEntryExtractor : EntryExtractor {
    companion object {
        private val json = Json
    }

    override fun extract(data: DigitalCredential): JsonElement? {
        val mDoc = data as? MdocsCredential ?: return null
        val statusListInfo = mDoc.documentMso.status.requireEvaluableStatusList(mDoc.statusAudience())
            ?: return null
        return json.encodeToJsonElement(createEntry(statusListInfo))
    }

    fun extractIdentifierList(data: MdocsCredential): IdentifierListEntry? =
        data.documentMso.status?.identifierList?.let { IdentifierListEntry(ByteString(it.id), it.uri.string) }

    private fun createEntry(info: Status.StatusListInfo): IETFEntry =
        IETFEntry(statusList = IETFEntry.StatusListField(index = info.index, uri = info.uri.string))
}
