package id.waltid.openid4vp.wallet.presentation

import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class RegistrationDeadlineTest {
    @Test
    fun `late HTTP outcomes survive expiry while a prepared callback still expires`() = runTest {
        val expiresAt = Instant.fromEpochSeconds(1_800_000_000)
        for (transmission in listOf(true, false, null)) {
            var now = expiresAt - 1.seconds
            val clock = object : Clock { override fun now(): Instant = now }
            suspend fun complete() = withRegistrationValidity(expiresAt, clock,
                checkAfter = { result: WalletPresentResult -> result.transmissionSuccess == null }) {
                now = expiresAt
                WalletPresentResult(transmissionSuccess = transmission, getUrl = "https://verifier.example/callback")
            }
            if (transmission == null) assertFailsWith<IllegalArgumentException> { complete() }
            else assertEquals(transmission, complete().transmissionSuccess)
        }
    }


    @Test
    fun `status refresh cannot extend the registration lifetime`() = runTest {
        val expiresAt = Instant.fromEpochSeconds(1_800_000_000)
        var now = expiresAt - 1.seconds
        val clock = object : Clock { override fun now(): Instant = now }
        assertFailsWith<IllegalArgumentException> {
            withRegistrationValidity(expiresAt, clock, recheckStatus = { now = expiresAt }) {
                error("Expired registration must fail before signing")
            }
        }
    }

    @Test
    fun `the retained deadline is exclusive and preserves the host review guard`() = runTest {
        val expiresAt = Instant.fromEpochSeconds(1_800_000_000)
        var now = expiresAt - 1.seconds
        val clock = object : Clock { override fun now(): Instant = now }
        var hostChecks = 0
        withContext(PresentationReviewGuard { hostChecks++ }) {
            assertEquals("presentation", withRegistrationValidity(expiresAt, clock) { "presentation" })
            val checked = hostChecks
            assertFailsWith<IllegalArgumentException> {
                withRegistrationValidity(expiresAt, clock) {
                    now = expiresAt
                    requireCurrentPresentationReview()
                    error("No signature may be produced at the deadline")
                }
            }
            assertEquals(true, hostChecks > checked)
            assertFailsWith<IllegalArgumentException> {
                withRegistrationValidity(expiresAt, clock) { error("An expired retry must fail before signing") }
            }
        }
    }
}
