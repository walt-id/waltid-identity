package id.walt.credentials.issuance

import id.walt.mdoc.issuance.MdocValidityPolicy
import id.walt.mdoc.issuance.MsoData
import id.walt.mdoc.issuance.ResolvedMsoValidity
import kotlin.time.Clock
import kotlin.time.Instant

@Deprecated("Use id.walt.mdoc.issuance.MsoDataMapping")
object MsoDataMapping {
    suspend fun resolve(
        msoData: MsoData?,
        signed: Instant = Clock.System.now(),
        fallbackValidUntil: Instant? = null,
        clock: Clock = Clock.System,
        requireExpectedUpdateWithinWindow: Boolean = false,
        roundTimestampFunctions: Boolean = false,
    ): ResolvedMsoValidity = id.walt.mdoc.issuance.MsoDataMapping.resolve(
        msoData, signed, fallbackValidUntil,
        MdocValidityPolicy(roundTimestampFunctions, requireExpectedUpdateWithinWindow),
    ) { issuanceMappingEvaluator(clock)(it) }
}
