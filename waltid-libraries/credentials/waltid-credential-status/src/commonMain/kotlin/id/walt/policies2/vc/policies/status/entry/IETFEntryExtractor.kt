package id.walt.policies2.vc.policies.status.entry

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import kotlinx.serialization.json.JsonElement

class IETFEntryExtractor(
    private val mdocExtractor: EntryExtractor,
) : EntryExtractor {
    override fun extract(data: DigitalCredential): JsonElement? {
        if (data is MdocsCredential) return mdocExtractor.extract(data)
        return data.statusClaims()["status"].requireIetfStatusClaim(data.statusAudience())
    }
}
