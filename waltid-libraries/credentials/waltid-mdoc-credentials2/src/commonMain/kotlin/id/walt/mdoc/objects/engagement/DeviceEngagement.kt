@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.mdoc.objects.engagement

import id.walt.cose.CoseKey
import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.MdocVersion
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborBoolean
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The holder's session key and retrieval offers for
 * [nearby sharing](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing).
 * This model covers [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) and selected
 * [edition 2 draft](https://www.iso.org/standard/91081.html) fields. Preserve the received
 * engagement bytes separately for the transcript.
 *
 * @constructor Use major version 1. For versions 1.0 and 1.1 the origin fields determine the version. A
 *   present method list must be nonempty with distinct type and version pairs. Capabilities require origin
 *   information.
 */
@Serializable(with = DeviceEngagementSerializer::class)
data class DeviceEngagement(
    /**
     * Canonical major.minor string. Use 1.0 without origin information or capabilities and 1.1 with origin
     * information.
     */
    val version: String,
    /** Session cipher suite and ephemeral public device key. */
    val security: DeviceEngagementSecurity,
    /**
     * Ways the reader can retrieve the document, or null when the engagement omits the list. Reader-owned
     * BLE hints require central-client mode alone here.
     */
    val deviceRetrievalMethods: List<DeviceRetrievalMethod>? = null,
    /** Optional origin entries in their original order. Their presence alone does not authenticate the peer. */
    val originInfos: List<CborElement>? = null,
    /** Optional session features. Check the selected protocol and runtime before advertising them. */
    val capabilities: DeviceEngagementCapabilities? = null,
    /** Additional integer fields retained as CBOR values. Keys 0, 1, 2, 5 and 6 belong to the typed fields. */
    val extensions: Map<Long, CborElement> = emptyMap(),
) {
    init {
        val parsedVersion = MdocVersion.parse(version)
        require(parsedVersion.major == 1u) { "Unsupported DeviceEngagement major version" }
        if (parsedVersion.minor <= 1u) {
            require(version == if (originInfos != null || capabilities != null) VERSION_1_1 else VERSION_1_0) {
                "DeviceEngagement version does not match its edition-2 fields"
            }
        }
        require(capabilities == null || originInfos != null) {
            "OriginInfos must be present when DeviceEngagement capabilities are present"
        }
        require(deviceRetrievalMethods == null || deviceRetrievalMethods.isNotEmpty()) {
            "DeviceRetrievalMethods must be non-empty when present"
        }
        require(deviceRetrievalMethods.orEmpty().distinctBy { it.type to it.version }.size == deviceRetrievalMethods.orEmpty().size) {
            "A DeviceRetrievalMethod type/version pair may be advertised only once"
        }
        require(deviceRetrievalMethods.orEmpty().none { method ->
            method is DeviceRetrievalMethod.Ble &&
                method.peripheralEndpoint is BlePeripheralEndpoint.Reader &&
                method.peripheralMode != null
        }) {
            "A reader-owned BLE endpoint in DeviceEngagement must select only mdoc central-client mode"
        }
        require(extensions.keys.none { it in setOf(0L, 1L, 2L, 5L, 6L) }) {
            "DeviceEngagement extension collides with a standard field"
        }
    }

    /** Version strings for the two engagement layouts produced by the wallet. */
    companion object {
        /** Layout without origin information or capabilities. */
        const val VERSION_1_0 = "1.0"
        /** Layout with origin information and optional capabilities. */
        const val VERSION_1_1 = "1.1"
    }
}

/**
 * Security parameters for establishing this session.
 *
 * @constructor Supply suite 1 and the exact encoding of an ephemeral public key. Construction checks for
 *   retained bytes and rejects a decoded key with a private scalar. Ensure the bytes encode that same
 *   public key.
 */
data class DeviceEngagementSecurity(
    /** Session cipher suite identifier. This implementation accepts 1. */
    val cipherSuite: UInt,
    /** Ephemeral device public COSE key. The engagement carries the retained bytes in a tag-24 byte string. */
    val eDeviceKey: ByteStringWrapper<CoseKey>,
) {
    init {
        require(cipherSuite == 1u) { "Unsupported DeviceEngagement cipher suite: $cipherSuite" }
        require(eDeviceKey.serialized.isNotEmpty()) { "EDeviceKey must retain its exact encoded COSE_Key bytes" }
        require(eDeviceKey.value.d == null) { "DeviceEngagement must not contain private key material" }
    }
}

/**
 * Optional features the holder advertises for this session under the [edition 2 draft](https://www.iso.org/standard/91081.html).
 *
 * @constructor Defaults omit all three flags. Supply origin information on the enclosing engagement
 *   whenever capabilities are present.
 */
data class DeviceEngagementCapabilities(
    /** Advertise session establishment during handover. False omits key 2. */
    val handoverSessionEstablishment: Boolean = false,
    /** Advertise support for reader authentication covering the whole request. False omits key 3. */
    val readerAuthAll: Boolean = false,
    /** Support for extended requests. Null omits key 4, while false sends an explicit negative answer. */
    val extendedRequests: Boolean? = null,
    /** Extra capability fields. Keys 2, 3 and 4 are reserved for the typed flags. */
    val extensions: Map<Long, CborElement> = emptyMap(),
) {
    init {
        require(extensions.keys.none { it in setOf(2L, 3L, 4L) }) {
            "DeviceEngagement capability extension collides with a standard field"
        }
    }
}

/** Known wire identifiers. Availability also depends on the method version, platform and selected profile. */
enum class DeviceRetrievalMethodType(
    /** Unsigned type identifier in the first slot of a retrieval method. */
    val code: UInt,
) {
    /** NFC retrieval with advertised command and response limits. */
    NFC(1u),
    /** Bluetooth Low Energy retrieval with one or both holder roles. */
    BLE(2u),
    /** Wi-Fi Aware retrieval. Check platform support before offering it. */
    WIFI_AWARE(3u),
    /** Provisional NFCv2 retrieval during CBOR handover. */
    NFC_V2(5u),
}

/**
 * One advertised transport, encoded as a type, method version and options value. Preserve unknown
 * alternatives when forwarding a list and select only a supported method.
 */
sealed interface DeviceRetrievalMethod {
    /** Unsigned transport identifier. Interpret it together with the method version. */
    val type: UInt
    /** Version of this transport’s options, independent of the engagement version. */
    val version: UInt

    /**
     * NFC retrieval with explicit APDU data limits.
     *
     * @constructor Advertise the maximum command and response payload sizes the holder can handle.
     */
    data class Nfc(
        /** Maximum command data in bytes, from 255 through 65,535. */
        val maximumCommandDataLength: UInt,
        /** Maximum response data in bytes, from 256 through 65,536. */
        val maximumResponseDataLength: UInt,
        /** Additional NFC options. Keys 0 and 1 carry the typed length limits. */
        val extensions: Map<UInt, CborElement> = emptyMap(),
    ) : DeviceRetrievalMethod {
        /** NFC retrieval type 1. */
        override val type: UInt = DeviceRetrievalMethodType.NFC.code
        /** Version 1 of the NFC retrieval options. */
        override val version: UInt = 1u

        init {
            require(maximumCommandDataLength in 255u..65_535u) {
                "NFC maximum command data length must be in 255..65535"
            }
            require(maximumResponseDataLength in 256u..65_536u) {
                "NFC maximum response data length must be in 256..65536"
            }
            require(extensions.keys.none { it in setOf(0u, 1u) }) {
                "NFC option extension collides with a standard field"
            }
        }
    }

    /**
     * Provisional second-edition NFC retrieval method.
     *
     * This method is used only in NFCv2 CBOR handover and never as an NDEF carrier. Its options
     * map is empty; the holder's maximum command-data size belongs to the NFCv2 application SELECT
     * response and the response size is negotiated by the APDU `Le` field.
     */
    data object NfcV2 : DeviceRetrievalMethod {
        /** provisional NFCv2 retrieval type 5. */
        override val type: UInt = DeviceRetrievalMethodType.NFC_V2.code
        /** Version 1 of the provisional NFCv2 retrieval options. */
        override val version: UInt = 1u
    }

    /**
     * Bluetooth Low Energy roles from the holder’s perspective.
     *
     * @constructor Offer at least one role. The owner of any peripheral hints must match an offered role.
     *   Device Engagement further restricts reader-owned hints to a central-only offer.
     */
    data class Ble(
        /** Holder advertises as a peripheral and serves the reader, or null to omit this role. */
        val peripheralMode: BlePeripheralMode? = null,
        /** Holder connects as a central client to the reader, or null to omit this role. */
        val centralMode: BleCentralMode? = null,
        /** Optional connection hints with explicit ownership of the advertising peripheral. */
        val peripheralEndpoint: BlePeripheralEndpoint? = null,
        /** Additional BLE options outside role flags 0 and 1, UUIDs 10 and 11, and endpoint hints 20 and 21. */
        val extensions: Map<UInt, CborElement> = emptyMap(),
    ) : DeviceRetrievalMethod {
        /** BLE retrieval type 2. */
        override val type: UInt = DeviceRetrievalMethodType.BLE.code
        /** Version 1 of the BLE retrieval options. */
        override val version: UInt = 1u

        init {
            require(peripheralMode != null || centralMode != null) { "BLE must advertise at least one role" }
            when (peripheralEndpoint) {
                is BlePeripheralEndpoint.Mdoc -> require(peripheralMode != null) {
                    "An mdoc peripheral endpoint requires mdoc peripheral-server mode"
                }
                is BlePeripheralEndpoint.Reader -> require(centralMode != null) {
                    "A reader peripheral endpoint requires mdoc central-client mode"
                }
                null -> Unit
            }
            require(extensions.keys.none { it in setOf(0u, 1u, 10u, 11u, 20u, 21u) }) {
                "BLE option extension collides with a standard field"
            }
        }
    }

    /**
     * Wi-Fi Aware connection options. Treat passphrase information as sensitive.
     *
     * @constructor Supply at least one supported-band byte. Keep the array unchanged while the method is in
     *   use.
     */
    class WifiAware(
        /** Optional passphrase information for establishing the data path. */
        val passphraseInfo: String? = null,
        /** Optional operating class used to interpret the channel number. */
        val operatingClass: UInt? = null,
        /** Optional channel hint for discovery. */
        val channelNumber: UInt? = null,
        /** Nonempty encoded band information. The instance retains the supplied byte array. */
        val supportedBands: ByteArray,
        /** Additional Wi-Fi Aware options outside keys 0 through 3. */
        val extensions: Map<UInt, CborElement> = emptyMap(),
    ) : DeviceRetrievalMethod {
        /** Wi-Fi Aware retrieval type 3. */
        override val type: UInt = DeviceRetrievalMethodType.WIFI_AWARE.code
        /** Version 1 of the Wi-Fi Aware retrieval options. */
        override val version: UInt = 1u

        init {
            require(supportedBands.isNotEmpty()) { "Wi-Fi Aware supported bands must not be empty" }
            require(extensions.keys.none { it in setOf(0u, 1u, 2u, 3u) }) {
                "Wi-Fi Aware option extension collides with a standard field"
            }
        }

        /** Compares all options, including band bytes by content. */
        override fun equals(other: Any?): Boolean = other is WifiAware &&
            passphraseInfo == other.passphraseInfo && operatingClass == other.operatingClass &&
            channelNumber == other.channelNumber && supportedBands.contentEquals(other.supportedBands) &&
            extensions == other.extensions
        /**
         * Includes the band bytes and the remaining connection options. Mutating the array can change the
         * hash.
         */
        override fun hashCode(): Int = listOf(
            passphraseInfo, operatingClass, channelNumber, supportedBands.contentHashCode(), extensions,
        ).hashCode()
    }

    /**
     * A retrieval method whose type or version the codec cannot interpret. Preserve it without assuming
     * transport support.
     *
     * @constructor Supply a positive version. Known version-1 methods require their typed alternatives.
     */
    data class Unknown(
        /** Wire type, which can be familiar even when its version is new. */
        override val type: UInt,
        /** Positive options version from the wire. */
        override val version: UInt,
        /** Original options as a CBOR value. Re-encoding can change the exact bytes. */
        val encodedOptions: CborElement,
    ) : DeviceRetrievalMethod {
        init {
            require(version > 0u) { "DeviceRetrievalMethod version must be positive" }
            require(type !in DeviceRetrievalMethodType.entries.map { it.code } || version != 1u) {
                "A supported type/version pair must use its typed retrieval method"
            }
        }
    }
}

/** Exact standalone DeviceRetrievalMethod CBOR codec for handover protocols. */
object DeviceRetrievalMethodCodec {
    fun encode(method: DeviceRetrievalMethod): ByteArray {
        require(method !is DeviceRetrievalMethod.Ble ||
            method.peripheralEndpoint !is BlePeripheralEndpoint.Reader || method.peripheralMode == null) {
            "A dual-role reader BLE offer requires the Reader Engagement codec"
        }
        return encodeUnchecked(method)
    }

    /** Encodes a method offered by the reader in provisional NFCv2 Reader Engagement. */
    fun encodeReaderEngagement(method: DeviceRetrievalMethod): ByteArray {
        require(method !is DeviceRetrievalMethod.Ble || method.peripheralEndpoint !is BlePeripheralEndpoint.Mdoc) {
            "Reader Engagement cannot contain an mdoc-owned peripheral endpoint"
        }
        return encodeUnchecked(method)
    }

    fun decode(encoded: ByteArray): DeviceRetrievalMethod = coseCompliantCbor.decodeFromByteArray(
        CborElement.serializer(),
        encoded,
    ).toRetrievalMethod()

    /**
     * Decodes a method offered by the reader in provisional NFCv2 Reader Engagement.
     * BLE option keys `20` and `21` describe the reader's peripheral endpoint in this context.
     */
    fun decodeReaderEngagement(encoded: ByteArray): DeviceRetrievalMethod = coseCompliantCbor.decodeFromByteArray(
        CborElement.serializer(),
        encoded,
    ).toRetrievalMethod(readerEngagement = true)

    private fun encodeUnchecked(method: DeviceRetrievalMethod): ByteArray = coseCompliantCbor.encodeToByteArray(
        CborElement.serializer(),
        method.toElement(),
    )
}

/**
 * BLE service selection when the holder acts as the peripheral server.
 *
 * @constructor Supply a 16-byte service UUID. The instance retains the array.
 */
class BlePeripheralMode(
    /** Service UUID the holder advertises. Keep these 16 bytes unchanged during engagement. */
    val uuid: ByteArray,
) {
    init {
        require(uuid.size == 16) { "BLE UUID must be 16 bytes" }
    }

    /** Compares the service UUID bytes within this role. */
    override fun equals(other: Any?): Boolean = other is BlePeripheralMode && uuid.contentEquals(other.uuid)
    /** Uses the UUID bytes. Mutating the array can change the hash. */
    override fun hashCode(): Int = uuid.contentHashCode()
}

/**
 * BLE service selection when the holder acts as the central client.
 *
 * @constructor Supply a 16-byte service UUID. The instance retains the array.
 */
class BleCentralMode(
    /** Service UUID the holder looks for on the reader. Keep these 16 bytes unchanged during engagement. */
    val uuid: ByteArray,
) {
    init {
        require(uuid.size == 16) { "BLE UUID must be 16 bytes" }
    }

    /** Compares the service UUID bytes within this role. */
    override fun equals(other: Any?): Boolean = other is BleCentralMode && uuid.contentEquals(other.uuid)
    /** Uses the UUID bytes. Mutating the array can change the hash. */
    override fun hashCode(): Int = uuid.contentHashCode()
}

/**
 * Ownership of the peripheral endpoint hints carried at BLE option keys `20` and `21`.
 *
 * Ordinary Device Engagement uses [Mdoc]. The provisional NFCv2 Reader Engagement profile uses
 * [Reader] when the holder is offered mdoc central-client mode. Keeping the owner in the type
 * avoids treating the same address or PSM as belonging to both peers.
 */
sealed interface BlePeripheralEndpoint {
    /** Address or channel hints for the peripheral identified by this variant. */
    val options: BlePeripheralServerOptions

    /**
     * The holder advertises the BLE peripheral.
     *
     * @constructor Associate these hints with the holder when the holder offers peripheral-server mode.
     */
    data class Mdoc(
        /** Address or channel information belonging to the holder. */
        override val options: BlePeripheralServerOptions,
    ) : BlePeripheralEndpoint

    /**
     * The reader advertises the BLE peripheral.
     *
     * @constructor Associate these hints with the reader when the holder offers central-client mode.
     */
    data class Reader(
        /** Address or channel information belonging to the reader. */
        override val options: BlePeripheralServerOptions,
    ) : BlePeripheralEndpoint
}

/**
 * Optional connection hints for one advertising peripheral.
 *
 * @constructor Supply an address, a protocol service multiplexer value, or both.
 */
class BlePeripheralServerOptions(
    /**
     * Six-byte peripheral address when available. The instance retains these bytes. Treat them as
     * identifying data.
     */
    val deviceAddress: ByteArray? = null,
    /** L2CAP protocol service multiplexer value from 1 through 65,535, or null when absent. */
    val psm: UInt? = null,
) {
    init {
        require(deviceAddress != null || psm != null) {
            "BLE peripheral-server options must contain an address or L2CAP PSM"
        }
        require(deviceAddress == null || deviceAddress.size == 6) {
            "BLE peripheral-server device address must be 6 bytes"
        }
        require(psm == null || psm in 1u..UShort.MAX_VALUE.toUInt()) {
            "BLE peripheral-server L2CAP PSM must be in 1..65535"
        }
    }

    /** Compares address bytes by content and the optional PSM by value. */
    override fun equals(other: Any?): Boolean = other is BlePeripheralServerOptions &&
        deviceAddress.contentEquals(other.deviceAddress) && psm == other.psm
    /** Uses both hints. Mutating the address can change the hash. */
    override fun hashCode(): Int = listOf(deviceAddress?.contentHashCode(), psm).hashCode()
}

/**
 * CBOR map codec for [DeviceEngagement]. Keep the original input bytes when constructing the session
 * transcript.
 */
object DeviceEngagementSerializer : KSerializer<DeviceEngagement> {
    /** Uses the generic CBOR element descriptor for the integer-keyed engagement map. */
    override val descriptor: SerialDescriptor = CborElement.serializer().descriptor

    /** Writes the typed fields and additional map entries. The ephemeral key uses its retained encoding. */
    override fun serialize(encoder: Encoder, value: DeviceEngagement) {
        val fields = linkedMapOf<CborElement, CborElement>()
        fields[CborInteger(0)] = CborString(value.version)
        fields[CborInteger(1)] = value.security.toElement()
        value.deviceRetrievalMethods?.let { methods ->
            fields[CborInteger(2)] = CborArray(methods.map(DeviceRetrievalMethod::toElement))
        }
        value.originInfos?.let { fields[CborInteger(5)] = CborArray(it) }
        value.capabilities?.let { fields[CborInteger(6)] = it.toElement() }
        value.extensions.forEach { (key, extension) -> fields[CborInteger(key)] = extension }
        encoder.encodeSerializableValue(CborElement.serializer(), CborMap(fields))
    }

    /**
     * Checks the engagement shape and constructor invariants. Unknown method versions remain opaque.
     * Malformed input can throw.
     */
    override fun deserialize(decoder: Decoder): DeviceEngagement {
        val map = decoder.decodeSerializableValue(CborElement.serializer()) as? CborMap
            ?: throw SerializationException("DeviceEngagement must be a CBOR map")
        val known = setOf(0L, 1L, 2L, 5L, 6L)
        return DeviceEngagement(
            version = map.requiredString(0),
            security = map.required(1).toSecurity(),
            deviceRetrievalMethods = map[2]?.let { element ->
                (element as? CborArray ?: throw SerializationException("DeviceRetrievalMethods must be an array"))
                    .map(CborElement::toRetrievalMethod)
            },
            originInfos = map[5]?.let { (it as? CborArray ?: throw SerializationException("OriginInfos must be an array")).toList() },
            capabilities = map[6]?.toCapabilities(),
            extensions = map.integerExtensions(known),
        )
    }
}

private fun DeviceEngagementSecurity.toElement(): CborElement = CborArray(
    listOf(
        CborInteger(cipherSuite.toULong()),
        CborByteString(eDeviceKey.serialized, 24u),
    )
)

private fun CborElement.toSecurity(): DeviceEngagementSecurity {
    val array = this as? CborArray ?: throw SerializationException("DeviceEngagement Security must be an array")
    if (array.size != 2) throw SerializationException("DeviceEngagement Security must contain two items")
    val encodedKey = (array[1] as? CborByteString)?.also {
        if (24uL !in it.tags) throw SerializationException("EDeviceKeyBytes must use CBOR tag 24")
    }?.toByteArray() ?: throw SerializationException("EDeviceKeyBytes must be a byte string")
    return DeviceEngagementSecurity(
        cipherSuite = array[0].requiredUInt(),
        eDeviceKey = ByteStringWrapper(
            value = coseCompliantCbor.decodeFromByteArray(CoseKey.serializer(), encodedKey),
            serialized = encodedKey,
        ),
    )
}

private fun DeviceEngagementCapabilities.toElement(): CborElement = CborMap(
    buildMap<CborElement, CborElement> {
        if (handoverSessionEstablishment) put(CborInteger(2), CborBoolean(true))
        if (readerAuthAll) put(CborInteger(3), CborBoolean(true))
        extendedRequests?.let { put(CborInteger(4), CborBoolean(it)) }
        extensions.forEach { (key, value) -> put(CborInteger(key), value) }
    }
)

private fun CborElement.toCapabilities(): DeviceEngagementCapabilities {
    val map = this as? CborMap ?: throw SerializationException("Capabilities must be a CBOR map")
    fun declaredTrue(key: Int): Boolean = map[key]?.let {
        (it as? CborBoolean)?.value?.also { value ->
            if (!value) throw SerializationException("Capability $key must be true when present")
        } ?: throw SerializationException("Capability $key must be a boolean")
    } ?: false
    return DeviceEngagementCapabilities(
        handoverSessionEstablishment = declaredTrue(2),
        readerAuthAll = declaredTrue(3),
        extendedRequests = map[4]?.let { (it as? CborBoolean)?.value ?: throw SerializationException("Capability 4 must be a boolean") },
        extensions = map.integerExtensions(setOf(2L, 3L, 4L)),
    )
}

private fun DeviceRetrievalMethod.toElement(): CborElement = CborArray(
    listOf(CborInteger(type.toULong()), CborInteger(version.toULong()), optionsElement())
)

private fun DeviceRetrievalMethod.optionsElement(): CborElement = when (this) {
    is DeviceRetrievalMethod.Ble -> CborMap(buildMap<CborElement, CborElement> {
        put(CborInteger(0), CborBoolean(peripheralMode != null))
        put(CborInteger(1), CborBoolean(centralMode != null))
        peripheralMode?.uuid?.let { put(CborInteger(10), CborByteString(it)) }
        centralMode?.uuid?.let { put(CborInteger(11), CborByteString(it)) }
        peripheralEndpoint?.options?.deviceAddress?.let { put(CborInteger(20), CborByteString(it)) }
        peripheralEndpoint?.options?.psm?.let { put(CborInteger(21), CborInteger(it.toULong())) }
        extensions.forEach { (key, value) -> put(CborInteger(key.toULong()), value) }
    })
    is DeviceRetrievalMethod.Nfc -> CborMap(buildMap<CborElement, CborElement> {
        put(CborInteger(0), CborInteger(maximumCommandDataLength.toULong()))
        put(CborInteger(1), CborInteger(maximumResponseDataLength.toULong()))
        extensions.forEach { (key, value) -> put(CborInteger(key.toULong()), value) }
    })
    DeviceRetrievalMethod.NfcV2 -> CborMap(emptyMap())
    is DeviceRetrievalMethod.WifiAware -> CborMap(buildMap<CborElement, CborElement> {
        passphraseInfo?.let { put(CborInteger(0), CborString(it)) }
        operatingClass?.let { put(CborInteger(1), CborInteger(it.toULong())) }
        channelNumber?.let { put(CborInteger(2), CborInteger(it.toULong())) }
        put(CborInteger(3), CborByteString(supportedBands))
        extensions.forEach { (key, value) -> put(CborInteger(key.toULong()), value) }
    })
    is DeviceRetrievalMethod.Unknown -> encodedOptions
}

private fun CborElement.toRetrievalMethod(readerEngagement: Boolean = false): DeviceRetrievalMethod {
    val array = this as? CborArray ?: throw SerializationException("DeviceRetrievalMethod must be an array")
    if (array.size != 3) throw SerializationException("DeviceRetrievalMethod must contain three items")
    val type = array[0].requiredUInt()
    val version = array[1].requiredUInt()
    return when {
        version != 1u -> DeviceRetrievalMethod.Unknown(type, version, array[2])
        type == DeviceRetrievalMethodType.NFC.code -> array[2].toNfcMethod()
        type == DeviceRetrievalMethodType.BLE.code -> array[2].toBleMethod(readerEngagement)
        type == DeviceRetrievalMethodType.WIFI_AWARE.code -> array[2].toWifiMethod()
        type == DeviceRetrievalMethodType.NFC_V2.code -> array[2].toNfcV2Method()
        else -> DeviceRetrievalMethod.Unknown(type, version, array[2])
    }
}

private fun CborElement.toBleMethod(readerEngagement: Boolean): DeviceRetrievalMethod.Ble {
    val map = this as? CborMap ?: throw SerializationException("BLE options must be a map")
    val peripheralSupported = map.requiredBoolean(0)
    val centralSupported = map.requiredBoolean(1)
    val peripheralUuid = map[10]?.requiredBytes()
    val centralUuid = map[11]?.requiredBytes()
    if (peripheralSupported != (peripheralUuid != null)) {
        throw SerializationException("BLE peripheral UUID must be present exactly when peripheral mode is supported")
    }
    if (centralSupported != (centralUuid != null)) {
        throw SerializationException("BLE central UUID must be present exactly when central mode is supported")
    }
    val peripheralOptions = if (map[20] != null || map[21] != null) {
        BlePeripheralServerOptions(map[20]?.requiredBytes(), map[21]?.requiredUInt())
    } else null
    val peripheralEndpoint = peripheralOptions?.let { options ->
        if (readerEngagement || !peripheralSupported) {
            if (!centralSupported) {
                throw SerializationException(
                    "A reader peripheral endpoint requires offered mdoc central-client mode",
                )
            }
            BlePeripheralEndpoint.Reader(options)
        } else {
            if (!peripheralSupported) {
                throw SerializationException(
                    "An mdoc peripheral endpoint requires mdoc peripheral-server mode",
                )
            }
            BlePeripheralEndpoint.Mdoc(options)
        }
    }
    return DeviceRetrievalMethod.Ble(
        peripheralMode = peripheralUuid?.let(::BlePeripheralMode),
        centralMode = centralUuid?.let(::BleCentralMode),
        peripheralEndpoint = peripheralEndpoint,
        extensions = map.unsignedExtensions(setOf(0u, 1u, 10u, 11u, 20u, 21u)),
    )
}

private fun CborElement.toNfcMethod(): DeviceRetrievalMethod.Nfc {
    val map = this as? CborMap ?: throw SerializationException("NFC options must be a map")
    return DeviceRetrievalMethod.Nfc(
        maximumCommandDataLength = map.required(0).requiredUInt(),
        maximumResponseDataLength = map.required(1).requiredUInt(),
        extensions = map.unsignedExtensions(setOf(0u, 1u)),
    )
}

private fun CborElement.toNfcV2Method(): DeviceRetrievalMethod.NfcV2 {
    this as? CborMap ?: throw SerializationException("NFCv2 options must be a map")
    return DeviceRetrievalMethod.NfcV2
}

private fun CborElement.toWifiMethod(): DeviceRetrievalMethod.WifiAware {
    val map = this as? CborMap ?: throw SerializationException("Wi-Fi Aware options must be a map")
    return DeviceRetrievalMethod.WifiAware(
        passphraseInfo = map[0]?.let { (it as? CborString)?.value ?: throw SerializationException("Passphrase info must be text") },
        operatingClass = map[1]?.requiredUInt(),
        channelNumber = map[2]?.requiredUInt(),
        supportedBands = map.required(3).requiredBytes(),
        extensions = map.unsignedExtensions(setOf(0u, 1u, 2u, 3u)),
    )
}

private fun CborMap.required(key: Int): CborElement = this[key] ?: throw SerializationException("Missing CBOR map key $key")
private fun CborMap.requiredString(key: Int): String = (required(key) as? CborString)?.value
    ?: throw SerializationException("CBOR map key $key must be text")
private fun CborMap.requiredBoolean(key: Int): Boolean = (required(key) as? CborBoolean)?.value
    ?: throw SerializationException("CBOR map key $key must be a boolean")
private fun CborElement.requiredBytes(): ByteArray = (this as? CborByteString)?.toByteArray()
    ?: throw SerializationException("Expected a CBOR byte string")
private fun CborElement.requiredUInt(): UInt = (this as? CborInteger)?.let {
    if (!it.isPositive || it.absoluteValue > UInt.MAX_VALUE.toULong()) null else it.absoluteValue.toUInt()
} ?: throw SerializationException("Expected an unsigned 32-bit CBOR integer")

private fun CborMap.integerExtensions(known: Set<Long>): Map<Long, CborElement> = entries.associateNotNull { (key, value) ->
    val integer = key as? CborInteger ?: throw SerializationException("Expected an integer CBOR map key")
    val signed = integer.toSignedLong()
    if (signed in known) null else signed to value
}

private fun CborMap.unsignedExtensions(known: Set<UInt>): Map<UInt, CborElement> =
    entries.associateNotNull { (key, value) ->
        val integer = key as? CborInteger
            ?: throw SerializationException("Retrieval option keys must be unsigned integers")
        if (!integer.isPositive || integer.absoluteValue > UInt.MAX_VALUE.toULong()) {
            throw SerializationException("Retrieval option key is outside the unsigned 32-bit range")
        }
        integer.absoluteValue.toUInt().let { if (it in known) null else it.toLong() to value }
    }.mapKeys { it.key.toUInt() }

private fun CborInteger.toSignedLong(): Long {
    require(absoluteValue <= Long.MAX_VALUE.toULong()) { "CBOR map key is outside the supported range" }
    return if (isPositive) absoluteValue.toLong() else -absoluteValue.toLong()
}

private inline fun <K, V, R> Iterable<Map.Entry<K, V>>.associateNotNull(transform: (Map.Entry<K, V>) -> Pair<Long, R>?): Map<Long, R> =
    buildMap { for (entry in this@associateNotNull) transform(entry)?.let { put(it.first, it.second) } }
