package id.walt.crypto.exceptions

import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertNull

class CryptoExceptionCauseTest {
    @Test
    fun providerDiagnosticsSurviveCryptoExceptionWrapping() {
        val cause = IllegalStateException("Provider diagnostic")
        listOf(
            CryptoArgumentException("message", cause), CryptoStateException("message", cause),
            KeyTypeNotSupportedException("type", cause), KeyBackendNotSupportedException("backend", cause),
            KeyTypeMissingException(cause), KeyNotFoundException(cause = cause),
            SigningException("message", cause), VerificationException("message", cause),
            MissingSignatureException("message", cause), KeyCreationFailed("message", cause),
            UnauthorizedKeyAccess("message", cause), KeyVaultUnavailable("message", cause),
        ).forEach { assertSame(cause, it.cause) }
        assertNull(SigningException("message").cause)
    }
}
