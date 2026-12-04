package id.walt.policies2.vc.policies.status.validator

import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.reader.W3CStatusValueReader
import id.walt.policies2.vc.policies.status.bit.BigEndianRepresentation
import id.walt.policies2.vc.policies.status.bit.BitValueReaderFactory
import id.walt.policies2.vc.policies.status.expansion.StatusListExpansionAlgorithmFactory
import id.walt.policies2.vc.policies.status.model.StatusVerificationError
import id.walt.policies2.vc.policies.status.model.W3CEntry
import id.walt.policies2.vc.policies.status.model.W3CStatusContent
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.reader.StatusValueReader
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier

class W3CStatusValidator(
    fetcher: CredentialFetcher,
    private val reader: StatusValueReader<W3CStatusContent>,
    private val bitValueReaderFactory: BitValueReaderFactory,
    private val expansionAlgorithmFactory: StatusListExpansionAlgorithmFactory<W3CStatusContent>,
    signatureVerifier: StatusListSignatureVerifier? = null,
) : StatusValidatorBase<W3CStatusContent, W3CEntry, W3CStatusPolicyAttribute>(
    fetcher,
    reader,
    signatureVerifier = signatureVerifier,
) {

    override fun readStatusList(content: StatusListContent, entry: W3CEntry): Result<W3CStatusContent> =
        (reader as? W3CStatusValueReader)?.read(content, entry) ?: super.readStatusList(content, entry)

    override suspend fun getBitValue(
        statusList: W3CStatusContent,
        entry: W3CEntry
    ): List<Char> =
        bitValueReaderFactory.new(strategy = BigEndianRepresentation()).get(
            bitstring = statusList.list,
            idx = entry.index,
            bitSize = entry.size,
            expansionAlgorithm = expansionAlgorithmFactory.create(statusList),
        )

    override fun customValidations(
        statusList: W3CStatusContent,
        attribute: W3CStatusPolicyAttribute
    ) {
        if (!statusList.type.equals(attribute.type, ignoreCase = true)) {
            throw StatusVerificationError("Type validation failed: expected ${attribute.type}, but got ${statusList.type}")
        }
        if (!statusList.purpose.equals(attribute.purpose, ignoreCase = true)) {
            throw StatusVerificationError("Purpose validation failed: expected ${attribute.purpose}, but got ${statusList.purpose}")
        }
    }
}
