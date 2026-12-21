package id.walt.policies2.vc.policies.status.expansion

import id.walt.statuslist.codec.decodeBounded
import id.walt.credentials.status.CredentialStatusLimits
import id.walt.statuslist.codec.StatusList2021Codec

class StatusList2021ExpansionAlgorithm(
    private val maxExpandedBytes: Int = CredentialStatusLimits().maxExpandedBytes,
) : StatusListExpansionAlgorithm {
    override suspend operator fun invoke(bitstring: String): ByteArray =
        StatusList2021Codec.decodeBounded(bitstring, maxExpandedBytes)
}
