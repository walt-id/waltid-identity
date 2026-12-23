package id.walt.mdoc.issuance

import id.walt.certificate.x509.X509Certificate
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class MsoDataTest {
    private val json = Json { explicitNulls = true }

    @Test
    fun `merges override fields onto profile msoData`() {
        val profile = MsoData(validFrom = "<timestamp>", validUntil = "<timestamp-in:365d>")
        val merged = profile.merge(MsoData(expectedUpdate = "<timestamp-in:180d>"))

        assertEquals("<timestamp>", merged.validFrom)
        assertEquals("<timestamp-in:365d>", merged.validUntil)
        assertEquals("<timestamp-in:180d>", merged.expectedUpdate)
    }

    @Test
    fun `omitted override fields inherit profile values`() {
        val profile = MsoData(validFrom = "<timestamp>", validUntil = "<timestamp-in:30d>", expectedUpdate = "<timestamp-in:10d>")
        val merged = profile.merge(MsoData(validFrom = "<timestamp-in:1d>"))

        assertEquals("<timestamp-in:1d>", merged.validFrom)
        assertEquals("<timestamp-in:30d>", merged.validUntil)
        assertEquals("<timestamp-in:10d>", merged.expectedUpdate)
    }

    @Test
    fun `rejects blank and whitespace override fields`() {
        val profile = MsoData(validUntil = "<timestamp-in:30d>")
        assertFailsWith<IllegalArgumentException> { profile.merge(MsoData(validUntil = "")) }
        assertFailsWith<IllegalArgumentException> { profile.merge(MsoData(validFrom = "  ")) }
        assertFailsWith<IllegalArgumentException> { profile.merge(MsoData(expectedUpdate = "\t")) }
    }

    @Test
    fun `json null expectedUpdate clears the profile value`() {
        val profile = MsoData(validUntil = "<timestamp-in:30d>", expectedUpdate = "<timestamp-in:10d>")
        val override = json.decodeFromString<MsoData>("""{"expectedUpdate":null}""")
        val merged = profile.merge(override)

        assertEquals("<timestamp-in:30d>", merged.validUntil)
        assertNull(merged.expectedUpdate)
        assertFalse(merged.expectedUpdateCleared)
    }

    @Test
    fun `json null validUntil inherits rather than clearing`() {
        val profile = MsoData(validUntil = "<timestamp-in:30d>")
        val override = json.decodeFromString<MsoData>("""{"validUntil":null}""")
        val merged = profile.merge(override)
        assertEquals("<timestamp-in:30d>", merged.validUntil)
    }

    @Test
    fun `json blank validUntil is rejected`() {
        assertFailsWith<Exception> {
            json.decodeFromString<MsoData>("""{"validUntil":""}""")
        }
        assertFailsWith<Exception> {
            json.decodeFromString<MsoData>("""{"validFrom":" "}""")
        }
    }

    @Test
    fun `fallback is unused when validUntil is omitted from a merge`() {
        val profile = MsoData(validUntil = "<timestamp-in:30d>")
        val merged = profile.merge(MsoData(expectedUpdate = "<timestamp-in:10d>"))
        assertEquals("<timestamp-in:30d>", merged.validUntil)
    }

    @Test
    fun `offer checks known time bounds and defers external data functions`() = runTest {
        val now = Instant.parse("2026-09-01T12:00:00Z")
        val clock = object : Clock {
            override fun now() = now
        }
        val end = Instant.parse("2026-09-02T12:00:00Z")
        val signer = X509Certificate.Validity(now, end)
        val policy = MdocValidityPolicy(roundTimestampFunctions = true)
        val external = "<webhook:https://example.invalid/validity>"
        for (expiry in listOf(end.epochSeconds.toString(), "<timestamp-in:1d>", "<timestamp-ebsi-in:1d>", external)) {
            MsoDataMapping.validateOfferValidity(MsoData(validFrom = external, validUntil = expiry), signer, clock, policy)
        }
        // A wallet redeeming at 11:00 the following day can receive a credential valid from midnight to noon.
        val laterWindow = MsoData(validFrom = "2026-09-02T00:00:00Z", validUntil = "<timestamp-in:1h>")
        MsoDataMapping.validateOfferValidity(laterWindow, signer, clock, policy)
        assertFailsWith<MdocValidityWindowException> {
            MsoDataMapping.validateOfferValidity(MsoData(validUntil = "<timestamp-in:2d>"), signer, clock, policy)
        }
    }

    @Test
    fun `an expiry beyond the signer boundary is rejected before rounding or truncation`() = runTest {
        val signed = Instant.parse("2026-09-01T12:00:00Z")
        val end = Instant.parse("2026-09-03T15:00:00Z")
        val later = Instant.fromEpochSeconds(end.epochSeconds, 1)
        val policy = MdocValidityPolicy(roundTimestampFunctions = true)
        val expressionError = assertFailsWith<IllegalArgumentException> {
            MsoDataMapping.resolve(MsoData(validUntil = "<timestamp-in:2d>"), signed, end, policy, end) {
                JsonPrimitive(later.toString())
            }
        }
        val fallbackError = assertFailsWith<IllegalArgumentException> {
            MsoDataMapping.resolve(MsoData(), signed, later, policy, end) { error("No expression to evaluate") }
        }
        for (error in listOf(expressionError, fallbackError)) assertTrue("notAfter" in error.message.orEmpty())
    }
}
