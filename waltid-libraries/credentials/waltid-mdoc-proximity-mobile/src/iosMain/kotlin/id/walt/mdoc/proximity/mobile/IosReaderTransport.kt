@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.proximity.ProximityConnection
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.CoreNFC.NFCErrorDomain
import platform.CoreNFC.NFCISO7816APDU
import platform.CoreNFC.NFCReaderSessionInvalidationErrorSessionTimeout
import platform.CoreNFC.NFCReaderSessionInvalidationErrorSystemIsBusy
import platform.CoreNFC.NFCPollingISO14443
import platform.CoreNFC.NFCTagProtocol
import platform.CoreNFC.NFCTagReaderSession
import platform.CoreNFC.NFCTagReaderSessionDelegateProtocol
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** CoreBluetooth and Core NFC tag reader. The host supplies usage descriptions and TAG entitlement. */
public class IosReaderTransport : ReaderTransport {
    override suspend fun unavailableReason(nfc: Boolean, central: Boolean, peripheral: Boolean): ProximityError? {
        if (nfc) nfcProblem()?.let { return it }
        if (usageMissing("NSBluetoothAlwaysUsageDescription")) {
            return ProximityError.Capability("ble_configuration_missing", "The app must declare Bluetooth usage")
        }
        return IosBleProximityTransportFactory().capability(readerRoles(central, peripheral)).problem()
    }

    override suspend fun readNfc(central: Boolean, peripheral: Boolean): ReaderEngagement = withContext(Dispatchers.Main) {
        nfcProblem()?.let { throw ProximityException(it) }
        val delegate = ReaderTagDelegate()
        val session = NFCTagReaderSession(NFCPollingISO14443, delegate, null)
        session.alertMessage = "Start NFC sharing in the wallet. Hold the phones together until the checkmark appears."
        session.beginSession()
        try {
            val exchange = async { delegate.exchange(session, central, peripheral) }
            select {
                exchange.onAwait {
                    session.alertMessage = "Wallet connected. Separate the phones and continue over Bluetooth."
                    it
                }
                delegate.invalidated.onAwait { throw it }
            }
        } finally {
            session.invalidateSession()
        }
    }

    override suspend fun connect(
        engagement: ReaderEngagement,
        central: Boolean,
        peripheral: Boolean,
    ): ProximityConnection {
        val endpoint = engagement.endpoint(central, peripheral)
        return connectReader { scope ->
            withContext(Dispatchers.Main) {
                when (endpoint.role) {
                    BlePlatformRole.CENTRAL_CLIENT -> IosBleCentralRole(endpoint.uuid, null, false, scope)
                    BlePlatformRole.PERIPHERAL_SERVER -> IosBlePeripheralRole.create(endpoint.uuid, false, scope, engagement.ident)
                }
            }
        }
    }
}

private fun usageMissing(key: String): Boolean =
    (NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String).isNullOrBlank()

private fun nfcProblem(): ProximityError? {
    if (!NFCTagReaderSession.readingAvailable) {
        return ProximityError.Capability("nfc_unavailable", "Core NFC tag reading is unavailable on this device")
    }
    val aids = NSBundle.mainBundle.objectForInfoDictionaryKey(
        "com.apple.developer.nfc.readersession.iso7816.select-identifiers",
    ) as? List<*>
    if (usageMissing("NFCReaderUsageDescription") || aids.orEmpty().none { (it as? String).equals("D2760000850101", true) }) {
        return ProximityError.Capability("nfc_configuration_missing", "The app must declare NFC usage and the NDEF application identifier")
    }
    return null
}

private fun nfcFailure() = ProximityException(
    ProximityError.Transport("nfc_interrupted", "NFC reading stopped. Try again with one wallet in range."),
)

private class ReaderTagDelegate : NSObject(), NFCTagReaderSessionDelegateProtocol {
    val invalidated = CompletableDeferred<ProximityException>()
    private val detected = CompletableDeferred<NFCTagProtocol>()

    @ObjCSignatureOverride
    override fun tagReaderSession(session: NFCTagReaderSession, didInvalidateWithError: NSError) {
        val code = didInvalidateWithError.takeIf { it.domain == NFCErrorDomain }?.code
        invalidated.complete(when (code) {
            NFCReaderSessionInvalidationErrorSystemIsBusy ->
                ProximityException(ProximityError.Transport("nfc_busy", "The NFC reader is busy"))
            NFCReaderSessionInvalidationErrorSessionTimeout ->
                ProximityException(ProximityError.Transport("nfc_timeout", "NFC reading timed out"))
            else -> nfcFailure()
        })
    }

    @ObjCSignatureOverride
    override fun tagReaderSession(session: NFCTagReaderSession, didDetectTags: List<*>) {
        val tag = didDetectTags.singleOrNull() as? NFCTagProtocol
        if (tag == null) detected.completeExceptionally(nfcFailure()) else detected.complete(tag)
    }

    suspend fun exchange(session: NFCTagReaderSession, central: Boolean, peripheral: Boolean): ReaderEngagement {
        val tag = detected.await()
        val iso = tag.asNFCISO7816Tag() ?: throw nfcFailure()
        suspendCancellableCoroutine<Unit> { continuation ->
            session.connectToTag(tag) { error ->
                if (error != null) continuation.resumeWithException(nfcFailure()) else continuation.resume(Unit)
            }
        }
        return ReaderNfcHandover { command ->
            suspendCancellableCoroutine { continuation ->
                iso.sendCommandAPDU(NFCISO7816APDU(data = command.toNSData())) { data, sw1, sw2, error ->
                    if (error != null) continuation.resumeWithException(nfcFailure())
                    else continuation.resume((data?.toByteArray() ?: byteArrayOf()) + byteArrayOf(sw1.toByte(), sw2.toByte()))
                }
            }
        }.read(central, peripheral)
    }
}
