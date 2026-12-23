package id.walt.openid4vci.mdoc

import id.walt.credentials.issuance.issuanceMappingEvaluator
import id.walt.mdoc.issuance.MdocValidityPolicy
import id.walt.mdoc.issuance.MsoDataMapping
import kotlin.time.Clock
import kotlin.time.Instant

@Deprecated("Use id.walt.mdoc.issuance.MsoData")
typealias MsoData = id.walt.mdoc.issuance.MsoData

@Deprecated("Use id.walt.mdoc.issuance.ResolvedMsoValidity")
typealias ResolvedMsoValidity = id.walt.mdoc.issuance.ResolvedMsoValidity

@Deprecated("Use id.walt.mdoc.issuance.MsoValidUntilSource")
typealias MsoValidUntilSource = id.walt.mdoc.issuance.MsoValidUntilSource

@Deprecated("Use id.walt.mdoc.issuance.MsoDataMapping")
object MsoValidityResolver {
    suspend fun resolve(
        msoData: MsoData?,
        signed: Instant = Clock.System.now(),
        fallbackValidUntil: Instant? = null,
        clock: Clock = Clock.System,
        requireExpectedUpdateWithinWindow: Boolean = false,
    ): ResolvedMsoValidity = MsoDataMapping.resolve(
        msoData, signed, fallbackValidUntil, MdocValidityPolicy(
            requireExpectedUpdateWithinWindow = requireExpectedUpdateWithinWindow,
        ),
    ) { issuanceMappingEvaluator(clock)(it) }
}
