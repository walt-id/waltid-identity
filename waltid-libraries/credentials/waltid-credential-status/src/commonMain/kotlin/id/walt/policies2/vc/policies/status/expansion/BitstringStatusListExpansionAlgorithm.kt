package id.walt.policies2.vc.policies.status.expansion

import id.walt.statuslist.codec.decodeBounded
import id.walt.credentials.status.CredentialStatusLimits
import id.walt.policies2.vc.policies.status.Base64UrlHandler
import id.walt.statuslist.codec.BitstringStatusListCodec

class BitstringStatusListExpansionAlgorithm(
    @Suppress("UNUSED_PARAMETER") base64UrlHandler: Base64UrlHandler? = null,
    private val maxExpandedBytes: Int = CredentialStatusLimits().maxExpandedBytes,
) : StatusListExpansionAlgorithm {
    constructor(base64UrlHandler: Base64UrlHandler?) : this(base64UrlHandler, CredentialStatusLimits().maxExpandedBytes)

    override suspend operator fun invoke(bitstring: String): ByteArray =
        BitstringStatusListCodec.decodeBounded(bitstring, maxExpandedBytes)
}
