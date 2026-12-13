package id.walt.verifier2.verification2

import id.walt.policies2.vp.policies.VPPolicy2.PolicyRunError
import id.walt.sdjwt.SDJwtVerificationException
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationVerificationUnavailableException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ReleasedErrorConstructorTest {
    private val diagnostic = "backend detail"
    private val cause = IllegalStateException(diagnostic)

    // A recompiled Kotlin call can silently select a different overload. Invoke both v1.3.1 JVM descriptors.
    private fun <T : Throwable> releasedConstructors(type: Class<T>): List<T> {
        val explicit = type.getConstructor(String::class.java, Throwable::class.java)
        val defaulted = type.getConstructor(
            String::class.java, Throwable::class.java, Integer.TYPE, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"),
        )
        return listOf(explicit.newInstance(diagnostic, cause), defaulted.newInstance(diagnostic, null, 2, null))
            .also { (withCause, withoutCause) ->
                assertSame(cause, withCause.cause)
                assertNull(withoutCause.cause)
            }
    }

    @Test
    fun `released SD-JWT constructors keep unclassified diagnostics private`() {
        for (failure in releasedConstructors(SDJwtVerificationException::class.java)) {
            assertEquals(diagnostic, failure.message)
            assertNull(failure.publicReason)
        }
    }

    @Test
    fun `released verifier constructors return a safe correlated failure`() {
        for (failure in releasedConstructors(PresentationVerificationUnavailableException::class.java)) {
            assertEquals("Verification temporarily unavailable (errorId=${failure.errorId})", failure.message)
        }
    }

    @Test
    fun `released policy constructor drops backend details and nested causes`() {
        val error = PolicyRunError::class.java.getConstructor(Throwable::class.java)
            .newInstance(IllegalStateException(diagnostic, cause))
        assertEquals(PolicyRunError("presentation_invalid", "Presentation policy validation failed"), error)
    }
}
