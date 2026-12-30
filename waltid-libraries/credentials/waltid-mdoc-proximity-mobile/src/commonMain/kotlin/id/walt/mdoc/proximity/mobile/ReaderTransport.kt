@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.mdoc.proximity.mobile

import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.validateMdocCbor
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.MdocProximityLimits
import id.walt.mdoc.proximity.MdocSessionHandover
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityConnection
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ReaderResponseConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.decodeFromByteArray
import kotlin.io.encoding.Base64

/** Reader-side conventional engagement and BLE GATT. All role flags describe the reader. */
public interface ReaderTransport {
    /** Checks all requested facilities without enabling a radio or requesting permission. */
    public suspend fun unavailableReason(nfc: Boolean, central: Boolean, peripheral: Boolean): ProximityError?

    /** Holds the NFC field only through static or negotiated handover. Cancel to release it early. */
    public suspend fun readNfc(central: Boolean, peripheral: Boolean): ReaderEngagement

    /** Run in the session coroutine and close the returned connection in its finally block. */
    public suspend fun connect(engagement: ReaderEngagement, central: Boolean, peripheral: Boolean): ProximityConnection
}

/** Byte-preserving reader input. NFC endpoints come from the selected NDEF carriers. */
public class ReaderEngagement internal constructor(
    private val encoded: ByteString,
    /** How the engagement was received. The session transcript includes it exactly. */
    public val handover: MdocSessionHandover,
    carriers: List<DeviceRetrievalMethod.Ble>? = null,
) {
    /** Copy of the original CBOR engagement bytes. */
    public val deviceEngagement: ByteArray get() = encoded.toByteArray()

    internal val methods: List<DeviceRetrievalMethod.Ble>
    internal val ident: ByteArray

    init {
        MdocProximityLimits().requireEngagementOrHandover(encoded)
        val bytes = deviceEngagement
        validateMdocCbor(bytes)
        val engagement = coseCompliantCbor.decodeFromByteArray<DeviceEngagement>(bytes)
        val security = engagement.security
        require(security.cipherSuite == 1u && security.eDeviceKey.value.d == null) { "Unsupported device security" }
        val tagged = coseCompliantCbor.encodeToByteArray(
            CborElement.serializer(), CborByteString(security.eDeviceKey.serialized, 24u),
        )
        ident = BleIdent.derive(ByteString(tagged))
        methods = carriers ?: engagement.deviceRetrievalMethods.orEmpty().filterIsInstance<DeviceRetrievalMethod.Ble>()
    }

    /** Create an engagement from holder input. */
    public companion object {
        /** Decode a holder-displayed mdoc URI. The transcript always uses its original CBOR. */
        public fun fromQr(payload: String): ReaderEngagement {
            require(payload.length in 6..(5 + 4 * ((MdocProximityLimits().maximumEngagementOrHandoverBytes + 2) / 3)))
            require(payload.startsWith("mdoc:", ignoreCase = true))
            val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(payload.substring(5))
            return ReaderEngagement(ByteString(bytes), MdocSessionHandover.Qr)
        }
    }
}

internal fun readerRoles(central: Boolean, peripheral: Boolean): BleMdocRoleSelection = when {
    central && peripheral -> BleMdocRoleSelection.DUAL
    central -> BleMdocRoleSelection.CENTRAL_CLIENT
    peripheral -> BleMdocRoleSelection.PERIPHERAL_SERVER
    else -> throw IllegalArgumentException("Select at least one BLE reader role")
}

internal fun BleProximityAvailability.problem(): ProximityError? =
    (this as? BleProximityAvailability.Unavailable)?.let { ProximityError.Capability(it.code, it.message) }

internal data class ReaderEndpoint(val role: BlePlatformRole, val uuid: BleServiceUuid)

// The holder listens on every advertised role. Pick one before START so dual-role peers cannot
// each accept a different connection. This also avoids scanning for our own static NFC advertisement.
internal fun ReaderEngagement.endpoint(central: Boolean, peripheral: Boolean): ReaderEndpoint {
    if (central) methods.firstNotNullOfOrNull { it.peripheralMode }?.let {
        return ReaderEndpoint(BlePlatformRole.CENTRAL_CLIENT, BleServiceUuid.fromBytes(it.uuid))
    }
    if (peripheral) methods.firstNotNullOfOrNull { it.centralMode }?.let {
        return ReaderEndpoint(BlePlatformRole.PERIPHERAL_SERVER, BleServiceUuid.fromBytes(it.uuid))
    }
    throw ProximityException(ProximityError.Capability("ble_no_common_role", "No compatible BLE role was offered"))
}

internal suspend fun connectReader(
    prepare: suspend (CoroutineScope) -> BlePreparedPlatformRole,
): ProximityConnection {
    val role = prepare(CoroutineScope(currentCoroutineContext()))
    try {
        val connection = BleMessageConnection(
            role.awaitConnection(), MdocProximityLimits().maximumSessionMessageBytes, reader = true,
        )
        return object : ReaderResponseConnection, ProximityConnection by connection {
            override suspend fun receiveResponse(onFirstFragment: () -> Unit): ByteString? =
                connection.receiveResponse(onFirstFragment)

            override suspend fun close(reason: ProximityCloseReason) {
                try {
                    connection.close(reason)
                } finally {
                    role.close(reason)
                }
            }
        }
    } catch (failure: Throwable) {
        role.close(ProximityCloseReason.CANCELLED)
        throw failure
    }
}
