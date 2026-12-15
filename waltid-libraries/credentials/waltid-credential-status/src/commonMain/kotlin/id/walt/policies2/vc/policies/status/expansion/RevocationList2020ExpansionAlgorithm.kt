package id.walt.policies2.vc.policies.status.expansion

import id.walt.statuslist.codec.decodeBounded
import id.walt.credentials.status.CredentialStatusLimits
import id.walt.statuslist.codec.RevocationList2020Codec

class RevocationList2020ExpansionAlgorithm(
    private val maxExpandedBytes: Int = CredentialStatusLimits().maxExpandedBytes,
) : StatusListExpansionAlgorithm {
    override suspend operator fun invoke(bitstring: String): ByteArray =
        RevocationList2020Codec.decodeBounded(bitstring, maxExpandedBytes)
}
