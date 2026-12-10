package id.walt.mdoc.proximity

import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.elements.DeviceNameSpaces
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.*

class ReaderAuthenticationLoggingTest {
    @Test
    fun signatureMacAndInvalidMsoDoNotLogPresentationMaterial() {
        val marker = "TEST-DISCLOSURE"
        val bytes = marker.encodeToByteArray()
        val output = ByteArrayOutputStream()
        val previous = System.err
        PrintStream(output, true, Charsets.UTF_8).use { capture ->
            try {
                System.setErr(capture)
                LoggerFactory.getLogger("id.walt.mdoc").trace("capture enabled")
                HolderProtocolEngineTest().signedReaderAndDeviceSignature()
                HolderProtocolEngineTest().unsignedReaderAndDeviceMac()
                MdocCryptoHelper.buildDeviceAuthenticationBytes(
                    SessionTranscript.forQr(bytes, bytes), marker, ByteStringWrapper(DeviceNameSpaces(emptyMap())),
                )
                val invalid = IssuerSigned.fromIssuerSignedLists(emptyMap(), CoseSign1(byteArrayOf(), CoseHeaders(), bytes, byteArrayOf()))
                assertFailsWith<IllegalArgumentException> { invalid.decodeMobileSecurityObject() }
            } finally {
                System.setErr(previous)
            }
        }
        val trace = output.toString(Charsets.UTF_8)
        assertContains(trace, "capture enabled")
        assertContains(trace, "MSO decode failed")
        for (sensitive in listOf(marker, bytes.toHexString(), bytes.joinToString(), "Jane", "4a616e65", "DeviceAuthentication(")) {
            assertFalse(trace.contains(sensitive, ignoreCase = true), "Logged presentation material")
        }
    }
}
