package id.walt.ades.jades

import id.walt.ades.test.CommonSigningFixture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class DetachedContentResolverTest {
    @Test
    fun ordinaryLookupFailureFallsBack() = runTest {
        val expected = "document".encodeToByteArray()
        val resolver = DetachedContentResolver.chain(
            DetachedContentResolver { error("unavailable") },
            DetachedContentResolver { expected },
        )
        assertContentEquals(expected, resolver.resolve("urn:document"))
    }

    @Test
    fun cancelledLookupDoesNotTryAnotherResolver() = runTest {
        var fallbackCalled = false
        val resolver = DetachedContentResolver.chain(
            DetachedContentResolver { throw CancellationException("cancelled") },
            DetachedContentResolver { fallbackCalled = true; ByteArray(0) },
        )
        assertFailsWith<CancellationException> { resolver.resolve("urn:document") }
        assertFalse(fallbackCalled)
    }

    @Test
    fun cancelledDetachedLookupDoesNotReturnValidationResult() = runTest {
        val signed = JadesSigner(CommonSigningFixture.credentials()).sign(
            ByteArray(0),
            JadesSignatureParameters(sigD = SigDParameters(listOf(DetachedObject("urn:document", byteArrayOf(1))))),
        )
        val validator = JadesValidator(contentResolver = DetachedContentResolver { throw CancellationException("cancelled") })
        assertFailsWith<CancellationException> { validator.validate(signed) }
    }
}
