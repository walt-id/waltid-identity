package id.walt.mdoc.proximity.mobile

import android.app.Activity
import android.bluetooth.BluetoothManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import id.walt.mdoc.proximity.ProximityConnection
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.IOException

/** Activity-scoped reader. The host grants Bluetooth permissions and keeps the activity resumed for NFC. */
public class AndroidReaderTransport(private val activity: Activity) : ReaderTransport {
    override suspend fun unavailableReason(nfc: Boolean, central: Boolean, peripheral: Boolean): ProximityError? {
        if (nfc && NfcAdapter.getDefaultAdapter(activity)?.isEnabled != true) {
            return ProximityError.Capability("nfc_unavailable", "Enable NFC on a device with NFC reader support")
        }
        return AndroidBleProximityTransportFactory(activity).capability(readerRoles(central, peripheral)).problem()
    }

    override suspend fun readNfc(central: Boolean, peripheral: Boolean): ReaderEngagement = withContext(Dispatchers.Main) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: throw ProximityException(
            ProximityError.Capability("nfc_unavailable", "This device has no NFC adapter"),
        )
        val detected = Channel<Tag>(capacity = 1)
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        adapter.enableReaderMode(activity, { detected.trySend(it) }, flags, null)
        try {
            var engagement: ReaderEngagement? = null
            while (engagement == null) {
                val tag = IsoDep.get(detected.receive()) ?: throw ProximityException(
                    ProximityError.Transport("nfc_wrong_tag", "Present a wallet supporting NFC handover"),
                )
                // Closing IsoDep unblocks native transceive even when the IO thread ignores interruption.
                engagement = BlockingSocket(tag).use { channel ->
                    try {
                        channel.run { it.connect() }
                    } catch (_: IOException) {
                        // Android may lose the first field while the holder chooses a wallet.
                        return@use null
                    }
                    ReaderNfcHandover { command -> channel.run { it.transceive(command) } }.readTap(central, peripheral)
                }
            }
            engagement
        } finally {
            detected.cancel()
            adapter.disableReaderMode(activity)
        }
    }

    override suspend fun connect(
        engagement: ReaderEngagement,
        central: Boolean,
        peripheral: Boolean,
    ): ProximityConnection {
        val endpoint = engagement.endpoint(central, peripheral)
        val context = activity.applicationContext
        val manager = requireNotNull(context.getSystemService(BluetoothManager::class.java))
        val adapter = requireNotNull(manager.adapter)
        return connectReader { scope ->
            when (endpoint.role) {
                BlePlatformRole.CENTRAL_CLIENT -> AndroidBleCentralRole(context, adapter, endpoint.uuid, null, false, scope)
                BlePlatformRole.PERIPHERAL_SERVER -> AndroidBlePeripheralRole.create(
                    context, manager, adapter, endpoint.uuid, false, scope, engagement.ident,
                )
            }
        }
    }
}
