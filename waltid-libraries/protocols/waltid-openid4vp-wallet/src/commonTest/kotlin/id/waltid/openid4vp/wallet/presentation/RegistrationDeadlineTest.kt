package id.waltid.openid4vp.wallet.presentation

import id.walt.verifier.openid.models.authorization.AuthorizationRequest

import id.waltid.openid4vp.wallet.releaseCheck

import kotlin.test.assertSame

import kotlinx.coroutines.currentCoroutineContext

import id.walt.crypto2.providers.GenerateSoftwareKeyRequest

import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders

import id.walt.crypto2.keys.EcCurve

import id.walt.crypto2.keys.KeySpec

import id.walt.crypto2.keys.KeyUsage

import id.walt.crypto2.keys.KeyId

import id.walt.crypto2.CryptoRuntime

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
    @Test
    fun `registration status checks retain the reviewed payment signer`() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val key = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            id = KeyId("reviewed-payment"), spec = KeySpec.Ec(EcCurve.P256),
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        val signer = requireNotNull(key.capabilities.signer)
        var paymentChecks = 0
        val guard = PresentationReviewGuard(mdocPaymentSigner = { selected ->
            assertSame(key, selected)
            paymentChecks++
            signer
        }, checkIdTokenSubject = {}) {}
        withContext(guard) {
            withRegistrationValidity(Clock.System.now() + 60.seconds) {
                val retained = requireNotNull(currentCoroutineContext()[PresentationReviewGuard])
                assertSame(signer, retained.paymentKey(key).capabilities.signer)
            }
        }
        assertEquals(1, paymentChecks)
    }

    @Test
    fun `response handoff is capped by registration even without request expiry`() = runTest {
        val registrationExpiry = Instant.fromEpochSeconds(1_800_000_000)
        val clock = object : Clock { override fun now() = registrationExpiry - 1.seconds }
        for (requestExpiry in listOf(null, registrationExpiry.epochSeconds + 60)) {
            withRegistrationValidity(registrationExpiry, clock) {
                val checkRelease = AuthorizationRequest(expiresAt = requestExpiry).releaseCheck(clock)
                assertEquals(registrationExpiry, checkRelease())
            }
        }
    }

}
