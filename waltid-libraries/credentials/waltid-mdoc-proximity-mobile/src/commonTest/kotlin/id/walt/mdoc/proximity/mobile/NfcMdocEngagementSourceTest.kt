@file:OptIn(
    ExperimentalCoroutinesApi::class,
    ExperimentalSerializationApi::class,
    ExperimentalUnsignedTypes::class,
)

package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import id.walt.cose.coseCompliantCbor
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralEndpoint
import id.walt.mdoc.objects.engagement.BlePeripheralServerOptions
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethodCodec
import id.walt.mdoc.proximity.EngagementContext
import id.walt.mdoc.proximity.FakeProximityLoopback
import id.walt.mdoc.proximity.FakeTransportProvider
import id.walt.mdoc.proximity.MdocDeviceEngagementFactory
import id.walt.mdoc.proximity.MdocEngagementCoordinator
import id.walt.mdoc.proximity.MdocEngagementMode
import id.walt.mdoc.proximity.MdocEngagementPreparationContext
import id.walt.mdoc.proximity.MdocProximityLimits
import id.walt.mdoc.proximity.MdocProximityProfile
import id.walt.mdoc.proximity.MdocSessionCapabilities
import id.walt.mdoc.proximity.MdocSessionHandover
import id.walt.mdoc.proximity.PreparedTransport
import id.walt.mdoc.proximity.ProximityCapability
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ProximityTransportKind
import id.walt.mdoc.proximity.ProximityTransportProvider
import id.walt.mdoc.proximity.ReaderSelectedTransportOffer
import id.walt.mdoc.proximity.ReaderSelectedTransportProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

class NfcMdocEngagementSourceTest {
    @Test
    fun `NFC configuration bytes cannot change while host capability is suspended`() = runTest {
        withKey { key ->
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val platform = object : NfcHostPlatformAdapter by FakeNfcPlatform() {
                override suspend fun capability(): NfcHostAvailability {
                    entered.complete(Unit)
                    resume.await()
                    return NfcHostAvailability.Available
                }
            }
            val bytes = byteArrayOf(7)
            val extensions = linkedMapOf<UInt, CborElement>(9u to CborByteString(bytes))
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrOnly,
                    qrRetrieval = DeviceRetrievalMethod.Nfc(255u, 256u, extensions)),
                platform, emptyList(),
            )
            val pending = async { source.prepare(context(key), this) }
            entered.await()
            bytes.fill(0)
            extensions.clear()
            resume.complete(Unit)
            val prepared = pending.await()
            val expected = MdocDeviceEngagementFactory().create(
                key,
                listOf(DeviceRetrievalMethod.Nfc(255u, 256u,
                    mapOf(9u to CborByteString(byteArrayOf(7))))),
                context(key).engagementContext.copy(engagementMode = MdocEngagementMode.Qr),
                context(key).capabilities,
            )
            assertEquals(expected.qrPayload, prepared.readiness.qrPayload)
            prepared.close(ProximityCloseReason.COMPLETED)
        }
    }

    @Test
    fun `optional QR provider failure retains the prepared direct NFC route`() = runTest {
        withKey { key ->
            val loopback = FakeProximityLoopback.create()
            val failedQr = object : ProximityTransportProvider by FakeTransportProvider(
                DeviceRetrievalMethod.Ble(centralMode = BleCentralMode(ByteArray(16))), loopback.holder,
            ) {
                override suspend fun prepare(context: EngagementContext, sessionScope: CoroutineScope): PreparedTransport {
                    throw ProximityException(ProximityError.Capability("radio_lost", "Radio became unavailable"))
                }
            }
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(255u, 256u)),
                FakeNfcPlatform(), emptyList(), listOf(failedQr),
            )
            val prepared = MdocEngagementCoordinator().prepare(listOf(source), context(key), this)
            assertEquals(setOf(MdocEngagementMode.Nfc), prepared.sources.single().modes)
            assertNull(prepared.readiness.qrPayload)
            assertEquals(setOf(ProximityTransportKind.NFC), prepared.readiness.availableTransports)
            prepared.sources.single().close(ProximityCloseReason.COMPLETED)
            loopback.holder.close(ProximityCloseReason.COMPLETED)
        }
    }


    @Test
    fun `independent Wi-Fi endpoints bind the winning key and transcript despite QR waiting first`() = runTest {
        for (qrWins in listOf(false, true)) for (connectionBeforeHandover in listOf(false, true)) {
            withKey { nfcKey -> withKey { qrKey ->
                val nfc = FakeNfcPlatform()
                val radio = EngagementWifiPlatform()
                val factory = MdocDeviceEngagementFactory()
                val nfcBytes = factory.encodeEDeviceKeyBytes(nfcKey)
                val qrBytes = factory.encodeEDeviceKeyBytes(qrKey)
                fun provider(bytes: ByteString) = DefaultWifiAwareProximityTransportProvider(
                    WifiAwareProximityTransportConfiguration(bytes), radio,
                )
                val source = NfcMdocEngagementSource(
                    NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static)),
                    nfc, listOf(provider(nfcBytes)), listOf(provider(qrBytes)), qrDeviceKey = qrKey,
                )
                val coordinator = MdocEngagementCoordinator()
                val prepared = coordinator.prepare(listOf(source), context(nfcKey), this)
                val selection = async { coordinator.awaitWinner(prepared) }
                runCurrent()
                val nfcEndpoint = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(nfcBytes))
                val qrEndpoint = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(qrBytes))
                assertEquals(2, radio.endpoints.size)
                assertEquals(1, qrEndpoint.awaitCount)
                assertEquals(0, nfcEndpoint.awaitCount)
                val winnerEndpoint = if (qrWins) qrEndpoint else nfcEndpoint
                if (connectionBeforeHandover) winnerEndpoint.connected.complete(winnerEndpoint.raw)
                // Keep both engagement candidates prepared while the reader obtains exact Hs.
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(selectFile(0xe104)))
                val file = NfcResponseApdu.decode(nfc.router.process(readBinary(0, 65_536)).toByteArray()).data.toByteArray()
                val exactSelect = file.copyOfRange(2, file.size)
                if (!connectionBeforeHandover) winnerEndpoint.connected.complete(winnerEndpoint.raw)
                val engaged = selection.await().engaged
                assertSame(if (qrWins) qrKey else nfcKey, engaged.eDeviceKey)
                if (qrWins) {
                    assertEquals(MdocSessionHandover.Qr, engaged.sessionHandover)
                    val expected = factory.create(qrKey, listOf(DeviceRetrievalMethod.WifiAware(
                        supportedBands = byteArrayOf(0x04),
                    )), context(qrKey).engagementContext.copy(engagementMode = MdocEngagementMode.Qr), context(qrKey).capabilities)
                    assertContentEquals(expected.engagement.encodedCopy(), engaged.deviceEngagement.toByteArray())
                } else {
                    assertContentEquals(exactSelect, assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover).handoverSelect.toByteArray())
                    val record = NfcHandoverCodec.validateSelect(exactSelect).carriers.single().auxiliaryRecords.single()
                    assertContentEquals(record.payload.toByteArray(), engaged.deviceEngagement.toByteArray())
                }
                val loser = if (qrWins) nfcEndpoint else qrEndpoint
                assertEquals(listOf(ProximityCloseReason.LOST_RACE), loser.closeReasons)
                assertTrue(winnerEndpoint.closeReasons.isEmpty())
                assertFalse(winnerEndpoint.raw.closed)
                prepared.sources.single().close(ProximityCloseReason.COMPLETED)
                assertEquals(listOf(ProximityCloseReason.COMPLETED), winnerEndpoint.closeReasons)
                assertTrue(winnerEndpoint.raw.closed)
            } }
        }
    }

    @Test
    fun `reader-selected NFC Wi-Fi keeps its own endpoint key and exact transcript while QR waits`() = runTest {
        val profiles = listOf(NfcMdocEngagementProfile.Negotiated,
            NfcMdocEngagementProfile.ProvisionalV2(NfcV2MaximumCommandDataLength(65_536)))
        for (profile in profiles) withKey { nfcKey -> withKey { qrKey ->
            val nfc = FakeNfcPlatform()
            val radio = EngagementWifiPlatform()
            val factory = MdocDeviceEngagementFactory()
            val nfcBytes = factory.encodeEDeviceKeyBytes(nfcKey)
            val qrBytes = factory.encodeEDeviceKeyBytes(qrKey)
            fun provider(bytes: ByteString) = DefaultWifiAwareProximityTransportProvider(
                WifiAwareProximityTransportConfiguration(bytes), radio)
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(profile)),
                nfc, listOf(provider(nfcBytes)), listOf(provider(qrBytes)), qrDeviceKey = qrKey)
            val coordinator = MdocEngagementCoordinator()
            val prepared = coordinator.prepare(listOf(source), context(nfcKey), this)
            val selection = async { coordinator.awaitWinner(prepared) }
            runCurrent()
            val qr = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(qrBytes))
            assertEquals(1, qr.awaitCount)
            assertEquals(1, radio.endpoints.size)
            val exactRequest: ByteArray
            val exactSelect: ByteArray
            if (profile is NfcMdocEngagementProfile.ProvisionalV2) {
                exactRequest = v2Request(DeviceRetrievalMethod.NfcV2,
                    DeviceRetrievalMethod.WifiAware(supportedBands = byteArrayOf(0x14)))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(select(MdocNfcAid.NFC_V2)))
                val response = nfc.router.process(envelope(NfcDo53.encode(exactRequest)))
                assertStatus(NfcStatusWord.SUCCESS, response)
                exactSelect = NfcDo53.decode(NfcResponseApdu.decode(response.toByteArray()).data.toByteArray(), 4096)
            } else {
                val template = NfcMdocCarrierCodec.encode(DeviceRetrievalMethod.WifiAware(
                    "12345678", supportedBands = byteArrayOf(0x14)), ByteString(byteArrayOf(0x57)),
                    emptyList(), NfcMdocActor.HOLDER)
                // Pinned NAN Carrier fields: mandatory cipher offer, then supported bands; no holder secret.
                val reader = template.copy(carrierRecord = template.carrierRecord.copy(
                    payload = ByteString(byteArrayOf(2, 1, 1, 2, 4, 0x14))))
                exactRequest = NfcHandoverCodec.encodeRequest(listOf(reader))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(selectFile(0xe104)))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(updateBinary(0, withNlen(serviceSelect()))))
                assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(updateBinary(0, withNlen(exactRequest))))
                val file = NfcResponseApdu.decode(nfc.router.process(readBinary(0, 65_536)).toByteArray()).data.toByteArray()
                exactSelect = file.copyOfRange(2, file.size)
            }
            val endpoint = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(nfcBytes))
            endpoint.connected.complete(endpoint.raw)
            val engaged = selection.await().engaged
            assertSame(nfcKey, engaged.eDeviceKey)
            assertEquals(MdocEngagementMode.Nfc, engaged.engagementMode)
            val handover = engaged.sessionHandover
            val selected = if (profile is NfcMdocEngagementProfile.ProvisionalV2) {
                val exact = assertIs<MdocSessionHandover.ProvisionalNfcV2>(handover)
                assertContentEquals(exactRequest, exact.handoverRequest.toByteArray())
                assertContentEquals(exactSelect, exact.handoverSelect.toByteArray())
                val map = coseCompliantCbor.decodeFromByteArray<CborMap>(exactSelect)
                val methods = assertIs<CborArray>(assertIs<CborMap>(map[CborInteger(0)])[CborInteger(2)])
                DeviceRetrievalMethodCodec.decode(coseCompliantCbor.encodeToByteArray(CborElement.serializer(), methods.single()))
            } else {
                val exact = assertIs<MdocSessionHandover.NfcConnection>(handover)
                assertContentEquals(exactRequest, exact.handoverRequest!!.toByteArray())
                assertContentEquals(exactSelect, exact.handoverSelect.toByteArray())
                NfcMdocCarrierCodec.decode(NfcHandoverCodec.validateSelect(exactSelect).carriers.single(), NfcMdocActor.HOLDER)
            }
            val wifi = assertIs<DeviceRetrievalMethod.WifiAware>(selected)
            assertEquals(WifiAwareProtocol.derivePassphrase(nfcBytes), wifi.passphraseInfo)
            assertContentEquals(byteArrayOf(0x04), wifi.supportedBands)
            assertEquals(listOf(ProximityCloseReason.LOST_RACE), qr.closeReasons)
            val request = byteArrayOf(1, 2, 3)
            endpoint.raw.input.send("POST /mdoc HTTP/1.1\r\nHost: [fe80::1]\r\nContent-Type: application/cbor\r\nContent-Length: 3\r\n\r\n".encodeToByteArray() + request)
            assertContentEquals(request, engaged.connection.receive()!!.toByteArray())
            engaged.connection.send(ByteString(byteArrayOf(9)))
            runCurrent()
            assertEquals(1, endpoint.awaitCount)
            assertTrue(endpoint.raw.writes.single().last() == 9.toByte())
            assertFalse(endpoint.raw.closed)
            prepared.sources.single().close(ProximityCloseReason.COMPLETED)
            assertEquals(listOf(ProximityCloseReason.COMPLETED), endpoint.closeReasons)
        } }
    }

    @Test
    fun `optional QR preparation failure retains the prepared NFC Wi-Fi endpoint`() = runTest {
        withKey { nfcKey -> withKey { qrKey ->
            val nfc = FakeNfcPlatform()
            val radio = EngagementWifiPlatform(maximumPublications = 1)
            val factory = MdocDeviceEngagementFactory()
            suspend fun provider(key: Key) = DefaultWifiAwareProximityTransportProvider(
                WifiAwareProximityTransportConfiguration(factory.encodeEDeviceKeyBytes(key)), radio,
            )
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static)),
                nfc, listOf(provider(nfcKey)), listOf(provider(qrKey)), qrDeviceKey = qrKey,
            )
            val coordinator = MdocEngagementCoordinator()
            val prepared = coordinator.prepare(listOf(source), context(nfcKey), this)
            assertEquals(setOf(MdocEngagementMode.Nfc), prepared.sources.single().modes)
            assertNull(prepared.readiness.qrPayload)
            val selection = async { coordinator.awaitWinner(prepared) }
            runCurrent()
            assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
            assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(selectFile(0xe104)))
            assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(readBinary(0, 65_536)))
            val endpoint = radio.endpoints.values.single()
            endpoint.connected.complete(endpoint.raw)
            val engaged = selection.await().engaged
            assertSame(nfcKey, engaged.eDeviceKey)
            assertEquals(MdocEngagementMode.Nfc, engaged.engagementMode)
            assertTrue(endpoint.closeReasons.isEmpty())
            prepared.sources.single().close(ProximityCloseReason.COMPLETED)
            assertEquals(listOf(ProximityCloseReason.COMPLETED), endpoint.closeReasons)
        } }
    }

    @Test
    fun `concurrent Wi-Fi cancellation failure and success close both endpoints and allow restart`() = runTest {
        for (outcome in listOf("cancel-before-handover", "cancel-after-handover", "qr-failure", "both-success")) {
            withKey { nfcKey -> withKey { qrKey ->
                val nfc = FakeNfcPlatform()
                val radio = EngagementWifiPlatform()
                val factory = MdocDeviceEngagementFactory()
                val nfcBytes = factory.encodeEDeviceKeyBytes(nfcKey)
                val qrBytes = factory.encodeEDeviceKeyBytes(qrKey)
                fun provider(bytes: ByteString) = DefaultWifiAwareProximityTransportProvider(
                    WifiAwareProximityTransportConfiguration(bytes), radio,
                )
                val source = NfcMdocEngagementSource(
                    NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static)),
                    nfc, listOf(provider(nfcBytes)), listOf(provider(qrBytes)), qrDeviceKey = qrKey,
                )
                val coordinator = MdocEngagementCoordinator()
                val prepared = coordinator.prepare(listOf(source), context(nfcKey), this)
                val selection = async { coordinator.awaitWinner(prepared) }
                runCurrent()
                val qr = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(qrBytes))
                val endpoint = radio.endpoints.getValue(WifiAwareProtocol.deriveServiceName(nfcBytes))
                if (outcome != "cancel-before-handover") {
                    assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
                    assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(selectFile(0xe104)))
                    assertStatus(NfcStatusWord.SUCCESS, nfc.router.process(readBinary(0, 65_536)))
                    runCurrent()
                    assertEquals(1, endpoint.awaitCount)
                }
                if (outcome.startsWith("cancel")) {
                    selection.cancelAndJoin()
                } else {
                    if (outcome == "qr-failure") qr.connected.completeExceptionally(IllegalStateException("reader left"))
                    else qr.connected.complete(qr.raw)
                    endpoint.connected.complete(endpoint.raw)
                    val engaged = selection.await().engaged
                    if (outcome == "qr-failure") assertSame(nfcKey, engaged.eDeviceKey)
                    prepared.sources.single().close(ProximityCloseReason.COMPLETED)
                }
                for (publisher in radio.endpoints.values) {
                    assertEquals(1, publisher.closeReasons.size)
                    assertTrue(publisher.raw.closed)
                    assertTrue(publisher.awaitCount <= 1)
                }
            } }
        }
    }

    private class EngagementWifiPlatform(private val maximumPublications: Int = 2) : WifiAwarePlatformAdapter {
        val endpoints = linkedMapOf<String, EngagementWifiPublisher>()
        override suspend fun capability() = WifiAwareProximityAvailability.Available
        override suspend fun preparePublisher(
            serviceName: String, passphrase: String, sessionScope: CoroutineScope,
        ): WifiAwarePreparedPlatformPublisher {
            if (endpoints.size >= maximumPublications) throw ProximityException(
                ProximityError.Capability("wifi_capacity", "No publication slot remains"),
            )
            return EngagementWifiPublisher().also {
            check(endpoints.put(serviceName, it) == null) { "Concurrent engagements cannot advertise the same service identity" }
            }
        }
    }

    private class EngagementWifiPublisher : WifiAwarePreparedPlatformPublisher {
        override val supportedBands = WifiAwareSupportedBands.fromBytes(byteArrayOf(0x04))
        val connected = CompletableDeferred<WifiAwareRawConnection>()
        val closeReasons = mutableListOf<ProximityCloseReason>()
        var awaitCount = 0
        val raw = EngagementWifiRawConnection()
        class EngagementWifiRawConnection : WifiAwareRawConnection {
            private val closure = CompletableDeferred<ProximityCloseReason>()
            override suspend fun awaitClosed(): ProximityCloseReason = closure.await()
            var closed = false
            val input = Channel<ByteArray>(1)
            val writes = mutableListOf<ByteArray>()
            override suspend fun read(maximumBytes: Int): ByteArray? = input.receiveCatching().getOrNull()
            override suspend fun write(bytes: ByteArray) { writes += bytes.copyOf() }
            override fun close(reason: ProximityCloseReason) { closed = true; closure.complete(reason); input.close() }
        }
        override suspend fun awaitConnection(): WifiAwareRawConnection {
            check(++awaitCount == 1)
            return connected.await()
        }
        override fun close(reason: ProximityCloseReason) {
            if (closeReasons.isNotEmpty()) return
            closeReasons += reason
            connected.cancel()
            raw.close(reason)
        }
    }

    @Test
    fun `NFC source retains both provider lists while platform capability is suspended`() = runTest {
        withKey { key ->
            val native = FakeNfcPlatform()
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val platform = object : NfcHostPlatformAdapter by native {
                override suspend fun capability(): NfcHostAvailability {
                    entered.complete(Unit)
                    resume.await()
                    return NfcHostAvailability.Available
                }
            }
            val method = DeviceRetrievalMethod.Ble(centralMode = BleCentralMode("1234567812344abc92341234567890ab".hexToByteArray()))
            val nfcLoopback = FakeProximityLoopback.create()
            val qrLoopback = FakeProximityLoopback.create()
            val nfcProviders = mutableListOf(FakeTransportProvider(method, nfcLoopback.holder))
            val qrProviders = mutableListOf(FakeTransportProvider(method, qrLoopback.holder))
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static)),
                platform, nfcProviders, qrProviders,
            )
            val pending = async { source.prepare(context(key), this) }
            entered.await()
            nfcProviders.clear()
            qrProviders.clear()
            (source.modes as MutableSet).clear()
            resume.complete(Unit)
            val prepared = pending.await()
            assertEquals(setOf(MdocEngagementMode.Qr, MdocEngagementMode.Nfc), prepared.modes)
            (prepared.modes as MutableSet).clear()
            assertNotNull(prepared.readiness.qrPayload)
            val engaged = prepared.awaitConnection()
            assertEquals(MdocEngagementMode.Qr, engaged.engagementMode)
            assertEquals(MdocSessionHandover.Qr, engaged.sessionHandover)
            assertEquals(qrLoopback.holder, engaged.connection)
            assertNull(nfcLoopback.reader.receive())
            prepared.close(ProximityCloseReason.COMPLETED)
            assertNull(qrLoopback.reader.receive())
        }
    }

    @Test
    fun `NFC processors use the narrower protocol session-message limit`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val prepared = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.QrOnly,
                    qrRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                alternateTransportProviders = emptyList(),
            ).prepare(
                context(
                    key = key,
                    limits = MdocProximityLimits(maximumSessionMessageBytes = 16),
                    maximumMessageBytes = 4_096,
                ),
                this,
            )

            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.DATA_TRANSFER)))
            assertStatus(
                NfcStatusWord.WRONG_DATA,
                platform.router.process(envelope(NfcDo53.encode(ByteArray(17)))),
            )

            prepared.close(ProximityCloseReason.CANCELLED)
        }
    }

    @Test
    fun `source applies the configured handover limit to negotiated NDEF`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                alternateTransportProviders = emptyList(),
            )
            val prepared = source.prepare(
                context(
                    key,
                    MdocProximityLimits(
                        maximumEngagementOrHandoverBytes = 512,
                        maximumSessionMessageBytes = 4096,
                    ),
                ),
                this,
            )

            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(selectFile(0xe104)))
            val file = NfcResponseApdu.decode(platform.router.process(readBinary(0, 65_536)).toByteArray()).data.toByteArray()
            val message = NdefMessage.decode(file.copyOfRange(2, file.size))
            val parameters = assertNotNull(NfcTnepCodec.parseServiceParameter(message.records.single()))

            assertEquals(512u.toUShort(), parameters.maximumNdefSize)
            prepared.close(ProximityCloseReason.CANCELLED)
        }
    }

    @Test
    fun `field loss fails a pending NFC engagement immediately`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val prepared = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                emptyList(),
            ).prepare(context(key), this)
            supervisorScope {
                val selection = async { prepared.awaitConnection() }

                platform.router.deactivate(ProximityCloseReason.PEER_DISCONNECTED)

                val failure = assertFailsWith<ProximityException> { selection.await() }
                assertEquals("nfc_engagement_deactivated", failure.error.code)
            }
            prepared.close(ProximityCloseReason.CANCELLED)
        }
    }

    @Test
    fun `field loss releases direct NFC retrieval after static handover`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val prepared = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                emptyList(),
            ).prepare(context(key), this)
            supervisorScope {
                val selection = async { prepared.awaitConnection() }

                assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
                assertStatus(NfcStatusWord.SUCCESS, platform.router.process(selectFile(0xe104)))
                platform.router.process(readBinary(0, 65_536))
                platform.router.deactivate(ProximityCloseReason.PEER_DISCONNECTED)

                val failure = assertFailsWith<ProximityException> { selection.await() }
                assertEquals("nfc_retrieval_closed", assertIs<ProximityError.Transport>(failure.error).code)
            }
            prepared.close(ProximityCloseReason.CANCELLED)
        }
    }

    @Test
    fun `combined source routes a direct retrieval selection without NDEF to the QR transcript`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                    qrRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                alternateTransportProviders = emptyList(),
                qrTransportProviders = emptyList(),
            )
            val prepared = source.prepare(context(key), this)
            assertEquals(setOf(MdocEngagementMode.Qr, MdocEngagementMode.Nfc), prepared.modes)
            assertNotNull(prepared.readiness.qrPayload)

            val selection = async { prepared.awaitConnection() }
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.DATA_TRANSFER)))
            assertStatus(
                NfcStatusWord.CONDITIONS_NOT_SATISFIED,
                platform.router.process(select(MdocNfcAid.NDEF_APPLICATION)),
            )
            val engaged = selection.await()

            assertEquals(MdocEngagementMode.Qr, engaged.engagementMode)
            assertEquals(MdocSessionHandover.Qr, engaged.sessionHandover)
            assertEquals(platform.router.retrievalConnection, engaged.connection)
            assertEquals(emptyList(), platform.closeReasons)
            prepared.close(ProximityCloseReason.COMPLETED)
            assertEquals(listOf(ProximityCloseReason.COMPLETED), platform.closeReasons)
        }
    }

    @Test
    fun `readiness reports a transport available when any prepared path can use it`() = runTest {
        withKey { key ->
            val method = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode(
                    "1234567812344abc92341234567890ab".hexToByteArray(),
                ),
            )
            val availableLoopback = FakeProximityLoopback.create()
            val unavailableLoopback = FakeProximityLoopback.create()
            val unavailable = ProximityError.Capability(
                "fake_runtime_unavailable",
                "The fake transport is unavailable on the NFC engagement path",
            )
            val prepared = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                    qrRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                FakeNfcPlatform(),
                alternateTransportProviders = listOf(
                    FakeTransportProvider(
                        method,
                        unavailableLoopback.holder,
                        ProximityCapability(
                            implemented = true,
                            profilePermitted = true,
                            runtimeAvailable = false,
                            unavailableReason = unavailable,
                        ),
                    )
                ),
                qrTransportProviders = listOf(
                    FakeTransportProvider(method, availableLoopback.holder),
                ),
            ).prepare(context(key), this)

            assertEquals(
                setOf(ProximityTransportKind.NFC, ProximityTransportKind.BLE),
                prepared.readiness.availableTransports,
            )
            assertNull(prepared.readiness.unavailableTransports[ProximityTransportKind.BLE])

            prepared.close(ProximityCloseReason.CANCELLED)
            assertNull(availableLoopback.reader.receive())
        }
    }

    @Test
    fun `combined source routes retrieval after NDEF handover to the NFC transcript`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.QrAndNfc(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                    qrRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                alternateTransportProviders = emptyList(),
                qrTransportProviders = emptyList(),
            )
            val prepared = source.prepare(context(key), this)
            val selection = async { prepared.awaitConnection() }

            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(selectFile(0xe104)))
            val ndefFile = NfcResponseApdu.decode(
                platform.router.process(readBinary(0, 65_536)).toByteArray()
            ).data.toByteArray()
            val exactSelect = ndefFile.copyOfRange(2, ndefFile.size)
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.DATA_TRANSFER)))
            val engaged = selection.await()

            assertEquals(MdocEngagementMode.Nfc, engaged.engagementMode)
            assertContentEquals(
                exactSelect,
                assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover).handoverSelect.toByteArray(),
            )
            assertEquals(emptyList(), platform.closeReasons)
            prepared.close(ProximityCloseReason.COMPLETED)
            assertEquals(listOf(ProximityCloseReason.COMPLETED), platform.closeReasons)
        }
    }

    @Test
    fun `static handover owns exact Hs and selects same-field conventional retrieval`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                emptyList(),
            )
            val prepared = source.prepare(context(key), this)
            val router = platform.router
            val selection = async { prepared.awaitConnection() }

            assertStatus(NfcStatusWord.SUCCESS, router.process(select(MdocNfcAid.NDEF_APPLICATION)))
            assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(0xe104)))
            val ndefFile = NfcResponseApdu.decode(router.process(readBinary(0, 65_536)).toByteArray()).data.toByteArray()
            val handoverSelect = ndefFile.copyOfRange(2, ndefFile.size)
            val carrier = NfcHandoverCodec.validateSelect(handoverSelect).carriers.single()
            assertEquals(ByteString("nfc".encodeToByteArray()), carrier.carrierRecord.identifier)
            assertEquals(carrier.carrierRecord.identifier, carrier.alternative.carrierDataReference)
            assertFalse(router.canCompleteHandoverOnFieldLoss())
            assertStatus(NfcStatusWord.SUCCESS, router.process(select(MdocNfcAid.DATA_TRANSFER)))

            val engaged = selection.await()
            val handover = assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover)
            assertContentEquals(handoverSelect, handover.handoverSelect.toByteArray())
            assertEquals(null, handover.handoverRequest)
            assertEquals(router.retrievalConnection, engaged.connection)
            prepared.close(ProximityCloseReason.COMPLETED)
        }
    }

    @Test
    fun `NFCv2 selects its distinct method and retains exact CBOR handover bytes`() = runTest {
        withKey { key ->
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(
                        NfcMdocEngagementProfile.ProvisionalV2(NfcV2MaximumCommandDataLength(65_536))
                    ),
                ),
                platform,
                emptyList(),
            )
            val prepared = source.prepare(context(key), this)
            val router = platform.router
            assertStatus(NfcStatusWord.SUCCESS, router.process(select(MdocNfcAid.NFC_V2)))
            val exactRequest = v2Request()
            val response = router.process(envelope(NfcDo53.encode(exactRequest)))

            val engaged = prepared.awaitConnection()
            val handover = assertIs<MdocSessionHandover.ProvisionalNfcV2>(engaged.sessionHandover)
            assertContentEquals(exactRequest, handover.handoverRequest.toByteArray())
            val exactSelect = NfcDo53.decode(
                NfcResponseApdu.decode(response.toByteArray()).data.toByteArray(),
                maximumSessionMessageBytes = 4096,
            )
            assertContentEquals(exactSelect, handover.handoverSelect.toByteArray())
            val selectMap = coseCompliantCbor.decodeFromByteArray<CborMap>(exactSelect)
            val engagement = selectMap[CborInteger(0)] as CborMap
            val methods = engagement[CborInteger(2)] as CborArray
            assertEquals(1, methods.size)
            assertEquals(
                DeviceRetrievalMethod.NfcV2,
                DeviceRetrievalMethodCodec.decode(
                    coseCompliantCbor.encodeToByteArray(CborElement.serializer(), methods.single())
                ),
            )
            assertEquals(router.nfcV2Connection, engaged.connection)
            prepared.close(ProximityCloseReason.COMPLETED)
        }
    }

    @Test
    fun `NFCv2 prepares a reader-selected alternate and binds its exact method into handover`() = runTest {
        withKey { key ->
            val readerMethod = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode(
                    "e4eaff772b042453451a6c2abf52f590".hexToByteArray(),
                ),
                peripheralEndpoint = BlePeripheralEndpoint.Reader(
                    BlePeripheralServerOptions(psm = 0x81u),
                ),
            )
            val loopback = FakeProximityLoopback.create()
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(
                        NfcMdocEngagementProfile.ProvisionalV2(NfcV2MaximumCommandDataLength(65_536))
                    ),
                ),
                platform,
                listOf(FakeTransportProvider(readerMethod, loopback.holder)),
            )
            val prepared = source.prepare(context(key), this)
            assertEquals(
                setOf(ProximityTransportKind.NFC, ProximityTransportKind.BLE),
                prepared.readiness.availableTransports,
            )

            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NFC_V2)))
            val exactRequest = v2Request(DeviceRetrievalMethod.NfcV2, readerMethod)
            val response = platform.router.process(envelope(NfcDo53.encode(exactRequest)))
            val engaged = prepared.awaitConnection()

            assertEquals(ProximityTransportKind.NFC, engaged.connection.kind, "Selected BLE has not conveyed a message")
            assertEquals(emptyList(), platform.closeReasons)
            val handover = assertIs<MdocSessionHandover.ProvisionalNfcV2>(engaged.sessionHandover)
            assertContentEquals(exactRequest, handover.handoverRequest.toByteArray())
            val exactSelect = NfcDo53.decode(
                NfcResponseApdu.decode(response.toByteArray()).data.toByteArray(),
                maximumSessionMessageBytes = 4096,
            )
            val selectMap = coseCompliantCbor.decodeFromByteArray<CborMap>(exactSelect)
            val engagement = selectMap[CborInteger(0)] as CborMap
            val methods = engagement[CborInteger(2)] as CborArray
            assertEquals(
                readerMethod,
                DeviceRetrievalMethodCodec.decode(
                    coseCompliantCbor.encodeToByteArray(CborElement.serializer(), methods.single())
                ),
            )

            val firstRequest = byteArrayOf(1, 2, 3)
            val firstNfcExchange = async {
                platform.router.process(envelope(NfcDo53.encode(firstRequest)))
            }
            assertContentEquals(firstRequest, engaged.connection.receive()!!.toByteArray())
            assertEquals(ProximityTransportKind.NFC, engaged.connection.kind)
            val firstResponse = ByteString(byteArrayOf(4, 5, 6))
            engaged.connection.send(firstResponse)
            assertContentEquals(
                firstResponse.toByteArray(),
                NfcDo53.decode(
                    NfcResponseApdu.decode(firstNfcExchange.await().toByteArray()).data.toByteArray(),
                    maximumSessionMessageBytes = 4096,
                ),
            )
            assertEquals(firstResponse, loopback.reader.receive())

            loopback.reader.send(ByteString(firstRequest))
            val secondRequest = ByteString(byteArrayOf(7, 8, 9))
            val next = async { engaged.connection.receive() }
            loopback.reader.send(secondRequest)
            assertEquals(secondRequest, next.await())

            val secondResponse = ByteString(byteArrayOf(10, 11))
            engaged.connection.send(secondResponse)
            assertEquals(secondResponse, loopback.reader.receive())
            val duplicateNfcExchange = async {
                platform.router.process(envelope(NfcDo53.encode(secondRequest.toByteArray())))
            }
            assertContentEquals(
                secondResponse.toByteArray(),
                NfcDo53.decode(
                    NfcResponseApdu.decode(duplicateNfcExchange.await().toByteArray()).data.toByteArray(),
                    maximumSessionMessageBytes = 4096,
                ),
            )

            prepared.close(ProximityCloseReason.COMPLETED)
            assertEquals(
                listOf(ProximityCloseReason.COMPLETED),
                platform.closeReasons,
            )
        }
    }

    @Test
    fun productionReaderAndHolderAgreeOnNegotiatedHandoverForBothGattRoles() = runTest {
        withKey { key ->
            for (readerCentral in listOf(true, false)) {
                val uuid = BleServiceUuid.parse("00112233-4455-6677-8899-aabbccddeeff")
                val radio = FakePlatform()
                val roles = if (readerCentral) BleMdocRoles.PeripheralServer(uuid) else BleMdocRoles.CentralClient(uuid)
                val provider = DefaultBleProximityTransportProvider(
                    BleProximityTransportConfiguration(roles = roles, eDeviceKeyBytes = ByteString(ByteArray(32))),
                    radio,
                )
                val platform = FakeNfcPlatform()
                val source = NfcMdocEngagementSource(
                    NfcMdocEngagementConfiguration(
                        NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                        conventionalRetrieval = null,
                    ),
                    platform,
                    listOf(provider),
                )
                val prepared = source.prepare(context(key), this)
                try {
                    val holder = async { prepared.awaitConnection() }
                    val reader = ReaderNfcHandover { platform.router.process(it).toByteArray() }
                        .read(central = readerCentral, peripheral = !readerCentral)
                    val role = if (readerCentral) radio.peripheral else radio.central
                    role.connection.complete(FakeRawConnection(BleRawBearer.GATT, 23))
                    assertEquals(reader.handover, holder.await().sessionHandover)
                    assertEquals(readerCentral, reader.methods.single().peripheralMode != null)
                } finally {
                    prepared.close(ProximityCloseReason.COMPLETED)
                }
            }
        }
    }

    @Test
    fun `negotiated handover prepares only the reader-selected bearer and retains exact Hs and Hr`() = runTest {
        withKey { key ->
            val bleReady = CompletableDeferred<Unit>()
            val readerMethod = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode(
                    "e4eaff772b042453451a6c2abf52f590".hexToByteArray(),
                ),
                peripheralEndpoint = BlePeripheralEndpoint.Reader(
                    BlePeripheralServerOptions(psm = 0x81u),
                ),
            )
            val loopback = FakeProximityLoopback.create()
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                listOf(FakeTransportProvider(readerMethod, loopback.holder, connectionReady = bleReady)),
            )
            val prepared = source.prepare(context(key), this)
            val router = platform.router
            val selection = async { prepared.awaitConnection() }
            val readerCarrier = NfcMdocCarrierCodec.encode(
                readerMethod,
                ByteString("0".encodeToByteArray()),
                emptyList(),
                NfcMdocActor.READER,
            )
            val exactRequest = NfcHandoverCodec.encodeRequest(listOf(readerCarrier))

            router.stageNegotiatedSelect(exactRequest)
            val staged = NfcResponseApdu.decode(router.process(readBinary(0, 65_536)).toByteArray()).data.toByteArray()
            val exactSelect = staged.copyOfRange(2, staged.size)
            // NFC was available, but the reader selected BLE and left the field before it connected.
            runCurrent()
            assertFalse(selection.isCompleted)
            assertTrue(router.canCompleteHandoverOnFieldLoss())
            router.deactivate(ProximityCloseReason.HANDOVER_COMPLETED)
            bleReady.complete(Unit)
            val engaged = selection.await()

            assertEquals(loopback.holder, engaged.connection)
            assertEquals(
                listOf(ProximityCloseReason.HANDOVER_COMPLETED),
                platform.closeReasons,
            )
            val handover = assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover)
            assertContentEquals(exactRequest, handover.handoverRequest!!.toByteArray())
            assertContentEquals(exactSelect, handover.handoverSelect.toByteArray())
            val selectedCarrier = NfcHandoverCodec.validateSelect(exactSelect).carriers.single()
            assertFailsWith<IllegalArgumentException> {
                NfcMdocCarrierCodec.decode(selectedCarrier, NfcMdocActor.HOLDER)
            }
            assertEquals(
                readerMethod,
                NfcMdocCarrierCodec.decode(
                    selectedCarrier,
                    NfcMdocActor.HOLDER,
                    readerMethod.centralMode!!.uuid,
                ),
            )
            prepared.close(ProximityCloseReason.COMPLETED)
            assertEquals(
                listOf(ProximityCloseReason.HANDOVER_COMPLETED),
                platform.closeReasons,
            )
        }
    }

    @Test
    fun `BLE ready between Hs reads cannot finish handover before the final response is sent`() = runTest {
        withKey { key ->
            val method = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode("e4eaff772b042453451a6c2abf52f590".hexToByteArray()),
            )
            val carrier = NfcMdocCarrierCodec.encode(
                method, ByteString("0".encodeToByteArray()), emptyList(), NfcMdocActor.READER,
            )
            val request = NfcHandoverCodec.encodeRequest(listOf(carrier))
            for (loseField in listOf(false, true)) {
                val bleReady = CompletableDeferred<Unit>()
                val loopback = FakeProximityLoopback.create()
                val platform = FakeNfcPlatform()
                val prepared = NfcMdocEngagementSource(
                    NfcMdocEngagementConfiguration(
                        NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                        conventionalRetrieval = null,
                    ),
                    platform,
                    listOf(FakeTransportProvider(method, loopback.holder, connectionReady = bleReady)),
                ).prepare(context(key), this)
                val router = platform.router
                val selection = async { runCatching { prepared.awaitConnection() } }
                router.stageNegotiatedSelect(request)
                assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, 16)))
                runCurrent()
                bleReady.complete(Unit)
                runCurrent()
                assertTrue(platform.closeReasons.isEmpty())
                assertFalse(selection.isCompleted)

                if (loseField) {
                    assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(0xe103)))
                    assertFalse(router.canCompleteHandoverOnFieldLoss())
                    router.deactivate(ProximityCloseReason.PEER_DISCONNECTED)
                    val failure = assertFailsWith<ProximityException> { selection.await().getOrThrow() }
                    assertEquals("nfc_engagement_deactivated", failure.error.code)
                    assertTrue(platform.closeReasons.isEmpty())
                    prepared.close(ProximityCloseReason.PEER_DISCONNECTED)
                    assertEquals(ProximityCloseReason.PEER_DISCONNECTED, loopback.holder.awaitClosed())
                } else {
                    val last = router.processForDelivery(readBinary(16, 65_536))
                    assertStatus(NfcStatusWord.SUCCESS, last.bytes)
                    runCurrent()
                    assertTrue(platform.closeReasons.isEmpty())
                    last.delivered()
                    assertSame(loopback.holder, selection.await().getOrThrow().connection)
                    prepared.close(ProximityCloseReason.COMPLETED)
                    assertEquals(listOf(ProximityCloseReason.HANDOVER_COMPLETED), platform.closeReasons)
                }
            }
        }
    }

    private suspend fun NfcHostApduRouter.stageNegotiatedSelect(request: ByteArray) {
        assertStatus(NfcStatusWord.SUCCESS, process(select(MdocNfcAid.NDEF_APPLICATION)))
        assertStatus(NfcStatusWord.SUCCESS, process(selectFile(0xe104)))
        assertStatus(NfcStatusWord.SUCCESS, process(updateBinary(0, withNlen(serviceSelect()))))
        assertStatus(NfcStatusWord.SUCCESS, process(updateBinary(0, withNlen(request))))
    }

    @Test
    fun `negotiated handover skips an undecodable carrier and selects the reader's BLE offer`() = runTest {
        withKey { key ->
            // A Multipaz reader's Handover Request, as written to the NDEF file: BLE (both roles,
            // with iso.org:18013:chbleoptions) and NFC data transfer, whose iso.org:18013:nfc
            // record carries only its version byte.
            val exactRequest = (
                "91022248721591020263729c0411020a616301013001056368626c65510206616301036e666300" +
                    "1a2015016170706c69636174696f6e2f766e642e626c7565746f6f74682e6c652e6f6f6230" +
                    "021c02110706b83640cb12df18311c80476b349cbd1c1a080569736f2e6f72673a3138303133" +
                    "3a6368626c656f7074696f6e736368626c65a30018ce01f502f55c11010369736f2e6f72673a" +
                    "31383031333a6e66636e666301"
                ).hexToByteArray()
            val (bleCarrier, nfcCarrier) = NfcHandoverCodec.validateRequest(exactRequest).carriers
            assertFailsWith<IllegalArgumentException> { NfcMdocCarrierCodec.decodeReaderOffer(nfcCarrier) }
            assertNegotiatedBleSelection(key, exactRequest, bleCarrier)
        }
    }

    @Test
    fun `negotiated handover selects BLE when a Wi-Fi Aware carrier contains invalid UTF-8`() = runTest {
        withKey { key ->
            val bleCarrier = NfcMdocCarrierCodec.encode(
                DeviceRetrievalMethod.Ble(
                    centralMode = BleCentralMode("1234567812344abc92341234567890ab".hexToByteArray()),
                    peripheralEndpoint = BlePeripheralEndpoint.Reader(BlePeripheralServerOptions(psm = 0x81u)),
                ),
                ByteString("0".encodeToByteArray()),
                emptyList(),
                NfcMdocActor.READER,
            )
            val wifiCarrier = NfcMdocCarrierCodec.encode(
                DeviceRetrievalMethod.WifiAware("12345678", supportedBands = byteArrayOf(0x14)),
                ByteString("wifi".encodeToByteArray()),
                emptyList(),
                NfcMdocActor.HOLDER,
            )
            // Supported cipher suite, followed by an invalid UTF-8 passphrase.
            val malformedWifi = wifiCarrier.copy(
                carrierRecord = wifiCarrier.carrierRecord.copy(
                    payload = ByteString(byteArrayOf(2, 1, 1, 3, 3, 0xc3.toByte(), 0x28)),
                ),
            )
            val exactRequest = NfcHandoverCodec.encodeRequest(listOf(malformedWifi, bleCarrier))
            val resolvedBle = NfcHandoverCodec.validateRequest(exactRequest).carriers.last()
            assertNegotiatedBleSelection(key, exactRequest, resolvedBle)
        }
    }

    private suspend fun CoroutineScope.assertNegotiatedBleSelection(
        key: Key,
        exactRequest: ByteArray,
        bleCarrier: NfcResolvedCarrier,
    ) {
        val readerMethod = assertIs<ReaderSelectedTransportOffer.Method>(
            NfcMdocCarrierCodec.decodeReaderOffer(bleCarrier)
        ).value
        val loopback = FakeProximityLoopback.create()
        val platform = FakeNfcPlatform()
        val source = NfcMdocEngagementSource(
            NfcMdocEngagementConfiguration(
                NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                conventionalRetrieval = null,
            ),
            platform,
            listOf(FakeTransportProvider(readerMethod, loopback.holder)),
        )
        val prepared = source.prepare(context(key), this)
        val router = platform.router
        val selection = async { prepared.awaitConnection() }

        router.stageNegotiatedSelect(exactRequest)
        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, 65_536)))
        val engaged = selection.await()

        assertEquals(loopback.holder, engaged.connection)
        val handover = assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover)
        assertContentEquals(exactRequest, assertNotNull(handover.handoverRequest).toByteArray())
        val selected = NfcHandoverCodec.validateSelect(handover.handoverSelect.toByteArray()).carriers.single()
        assertEquals(ByteString("0".encodeToByteArray()), selected.carrierRecord.identifier)
        prepared.close(ProximityCloseReason.COMPLETED)
    }

    @Test
    fun `negotiated handover bounds alternate preparation and falls back to offered NFC retrieval`() = runTest {
        withKey { key ->
            val readerMethod = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode(
                    "1234567812344abc92341234567890ab".hexToByteArray(),
                ),
            )
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Negotiated),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                ),
                platform,
                listOf(HangingReaderSelectedProvider(readerMethod)),
            )
            val prepared = source.prepare(context(key), this)
            val selection = async { prepared.awaitConnection() }
            val exactRequest = NfcHandoverCodec.encodeRequest(
                listOf(
                    NfcMdocCarrierCodec.encode(
                        readerMethod,
                        ByteString("0".encodeToByteArray()),
                        emptyList(),
                        NfcMdocActor.READER,
                    ),
                    NfcMdocCarrierCodec.encode(
                        DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                        ByteString("nfc".encodeToByteArray()),
                        emptyList(),
                        NfcMdocActor.READER,
                    ),
                )
            )

            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NDEF_APPLICATION)))
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(selectFile(0xe104)))
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(updateBinary(0, withNlen(serviceSelect()))))
            val beforeSelection = testScheduler.currentTime
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(updateBinary(0, withNlen(exactRequest))))
            assertEquals(2_000, testScheduler.currentTime - beforeSelection)
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.DATA_TRANSFER)))

            val engaged = selection.await()
            assertEquals(ProximityTransportKind.NFC, engaged.connection.kind)
            val selected = NfcHandoverCodec.validateSelect(
                assertIs<MdocSessionHandover.NfcConnection>(engaged.sessionHandover).handoverSelect.toByteArray()
            )
            val carrier = selected.carriers.single()
            assertEquals(ByteString("nfc".encodeToByteArray()), carrier.carrierRecord.identifier)
            assertEquals(carrier.carrierRecord.identifier, carrier.alternative.carrierDataReference)
            assertEquals(
                DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                NfcMdocCarrierCodec.decode(carrier, NfcMdocActor.HOLDER),
            )
            prepared.close(ProximityCloseReason.COMPLETED)
        }
    }

    @Test
    fun `NFCv2 bounds alternate preparation and retains its same-channel fallback`() = runTest {
        withKey { key ->
            val readerMethod = DeviceRetrievalMethod.Ble(
                centralMode = BleCentralMode(
                    "1234567812344abc92341234567890ab".hexToByteArray(),
                ),
            )
            val platform = FakeNfcPlatform()
            val source = NfcMdocEngagementSource(
                NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(
                        NfcMdocEngagementProfile.ProvisionalV2(NfcV2MaximumCommandDataLength(65_536))
                    ),
                ),
                platform,
                listOf(HangingReaderSelectedProvider(readerMethod)),
            )
            val prepared = source.prepare(context(key), this)
            assertStatus(NfcStatusWord.SUCCESS, platform.router.process(select(MdocNfcAid.NFC_V2)))
            val beforeSelection = testScheduler.currentTime
            val response = platform.router.process(
                envelope(NfcDo53.encode(v2Request(DeviceRetrievalMethod.NfcV2, readerMethod)))
            )
            assertEquals(2_000, testScheduler.currentTime - beforeSelection)

            val engaged = prepared.awaitConnection()
            assertEquals(platform.router.nfcV2Connection, engaged.connection)
            val exactSelect = NfcDo53.decode(
                NfcResponseApdu.decode(response.toByteArray()).data.toByteArray(),
                maximumSessionMessageBytes = 4096,
            )
            val selectMap = coseCompliantCbor.decodeFromByteArray<CborMap>(exactSelect)
            val engagement = selectMap[CborInteger(0)] as CborMap
            val methods = engagement[CborInteger(2)] as CborArray
            assertEquals(
                DeviceRetrievalMethod.NfcV2,
                DeviceRetrievalMethodCodec.decode(
                    coseCompliantCbor.encodeToByteArray(CborElement.serializer(), methods.single())
                ),
            )
            prepared.close(ProximityCloseReason.COMPLETED)
        }
    }

    @Test
    fun `platform capability and preparation failures are normalized without raw diagnostics`() = runTest {
        withKey { key ->
            val configuration = NfcMdocEngagementConfiguration(
                    NfcMdocEngagementScope.NfcOnly(NfcMdocEngagementProfile.Static),
                    conventionalRetrieval = DeviceRetrievalMethod.Nfc(65_535u, 65_536u),
                )
            val capabilityFailure = assertFailsWith<ProximityException> {
                NfcMdocEngagementSource(
                    configuration,
                    FakeNfcPlatform(capabilityFailure = IllegalStateException("private capability detail")),
                    emptyList(),
                ).prepare(context(key), this)
            }
            assertEquals("nfc_capability_check_failed", capabilityFailure.error.code)
            assertEquals(
                "NFC host-card presentation capability could not be determined",
                capabilityFailure.error.message,
            )

            val preparationFailure = assertFailsWith<ProximityException> {
                NfcMdocEngagementSource(
                    configuration,
                    FakeNfcPlatform(prepareFailure = IllegalStateException("private preparation detail")),
                    emptyList(),
                ).prepare(context(key), this)
            }
            assertEquals("nfc_host_prepare_failed", preparationFailure.error.code)
            assertEquals(
                "NFC host-card presentation could not be prepared",
                preparationFailure.error.message,
            )

            val unavailablePreparation = assertFailsWith<ProximityException> {
                NfcMdocEngagementSource(
                    configuration,
                    FakeNfcPlatform(
                        prepareUnavailable = NfcHostAvailability.Unavailable(
                            "nfc_session_already_active",
                            "An NFC card presentation is already active",
                        )
                    ),
                    emptyList(),
                ).prepare(context(key), this)
            }
            assertEquals("nfc_session_already_active", unavailablePreparation.error.code)
            assertEquals("An NFC card presentation is already active", unavailablePreparation.error.message)

            val loopback = FakeProximityLoopback.create()
            assertFailsWith<ProximityException> {
                NfcMdocEngagementSource(
                    configuration,
                    FakeNfcPlatform(prepareFailure = IllegalStateException("private preparation detail")),
                    listOf(
                        FakeTransportProvider(
                            DeviceRetrievalMethod.Ble(
                                centralMode = BleCentralMode(
                                    "1234567812344abc92341234567890ab".hexToByteArray(),
                                )
                            ),
                            loopback.holder,
                        )
                    ),
                ).prepare(context(key), this)
            }
            assertNull(loopback.reader.receive())
        }
    }

    private suspend fun <T> withKey(block: suspend (Key) -> T): T {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val key = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                KeyId("nfc-engagement-test"),
                KeySpec.Ec(EcCurve.P256),
                setOf(KeyUsage.KEY_AGREEMENT),
            )
        )
        return try {
            block(key)
        } finally {
            key.capabilities.deleter?.delete()
            runtime.close()
        }
    }

    private fun context(
        key: Key,
        limits: MdocProximityLimits = MdocProximityLimits(maximumSessionMessageBytes = 4096),
        maximumMessageBytes: Int = 4096,
    ): MdocEngagementPreparationContext {
        val profile = MdocProximityProfile.ISO_18013_5_ED2_DIS_2026
        return MdocEngagementPreparationContext(
            key,
            EngagementContext(profile, maximumMessageBytes, MdocEngagementMode.Nfc),
            MdocSessionCapabilities.forSession(profile, key, emptySet()),
            limits,
        )
    }

    private fun v2Request(vararg methods: DeviceRetrievalMethod): ByteArray {
        val requested = methods.takeIf { it.isNotEmpty() } ?: arrayOf(DeviceRetrievalMethod.NfcV2)
        val methodElements = requested.map { method ->
            coseCompliantCbor.decodeFromByteArray<CborElement>(
                DeviceRetrievalMethodCodec.encodeReaderEngagement(method),
            )
        }
        return coseCompliantCbor.encodeToByteArray(
            CborElement.serializer(),
            CborMap(
                mapOf(
                    CborInteger(0) to CborMap(
                        mapOf(CborInteger(2) to CborArray(methodElements))
                    )
                )
            ),
        )
    }

    private fun serviceSelect(): ByteArray = NdefMessage(
        listOf(
            NdefRecord(
                NdefTypeNameFormat.WELL_KNOWN,
                ByteString("Ts".encodeToByteArray()),
                payload = ByteString(
                    byteArrayOf(NfcTnepCodec.CONNECTION_HANDOVER_SERVICE.length.toByte()) +
                        NfcTnepCodec.CONNECTION_HANDOVER_SERVICE.encodeToByteArray(),
                ),
            )
        )
    ).encode()

    private fun withNlen(message: ByteArray): ByteArray =
        byteArrayOf((message.size ushr 8).toByte(), message.size.toByte()) + message

    private fun select(aid: ByteString): ByteArray = NfcCommandApdu(
        0u,
        0xa4u,
        0x04u,
        if (aid == MdocNfcAid.DATA_TRANSFER) 0x0cu else 0u,
        aid,
    ).encode()

    private fun selectFile(identifier: Int): ByteArray = NfcCommandApdu(
        0u,
        0xa4u,
        0u,
        0x0cu,
        ByteString(byteArrayOf((identifier ushr 8).toByte(), identifier.toByte())),
    ).encode()

    private fun readBinary(offset: Int, length: Int): ByteArray = NfcCommandApdu(
        0u, 0xb0u, (offset ushr 8).toUByte(), offset.toUByte(), expectedResponseDataLength = length,
    ).encode()

    private fun updateBinary(offset: Int, data: ByteArray): ByteArray = NfcCommandApdu(
        0u, 0xd6u, (offset ushr 8).toUByte(), offset.toUByte(), ByteString(data),
    ).encode()

    private fun envelope(payload: ByteArray): ByteArray = NfcCommandApdu(
        0u, 0xc3u, 0u, 0u, ByteString(payload), expectedResponseDataLength = 65_536,
    ).encode()

    private fun assertStatus(expected: UShort, response: ByteString) {
        assertEquals(expected, NfcResponseApdu.decode(response.toByteArray()).statusWord)
    }

    private class FakeNfcPlatform(
        private val capabilityFailure: Throwable? = null,
        private val prepareFailure: Throwable? = null,
        private val prepareUnavailable: NfcHostAvailability.Unavailable? = null,
    ) : NfcHostPlatformAdapter {
        lateinit var router: NfcHostApduRouter
        val closeReasons = mutableListOf<ProximityCloseReason>()
        override suspend fun capability(): NfcHostAvailability {
            capabilityFailure?.let { throw it }
            return NfcHostAvailability.Available
        }

        override suspend fun prepare(
            router: NfcHostApduRouter,
            sessionScope: CoroutineScope,
        ): NfcHostPreparation {
            prepareFailure?.let { throw it }
            prepareUnavailable?.let { return NfcHostPreparation.Unavailable(it) }
            this.router = router
            return NfcHostPreparation.Ready(
                object : PreparedNfcHostSession {
                    private var closed = false

                    override suspend fun close(reason: ProximityCloseReason) {
                        if (closed) return
                        closed = true
                        closeReasons += reason
                    }
                }
            )
        }
    }

    private class HangingReaderSelectedProvider(
        private val method: DeviceRetrievalMethod,
    ) : ReaderSelectedTransportProvider {
        override val kind: ProximityTransportKind = ProximityTransportKind.BLE

        override suspend fun capability(context: EngagementContext): ProximityCapability =
            ProximityCapability(true, true, true, sessionSelected = true)

        override suspend fun prepare(
            context: EngagementContext,
            sessionScope: CoroutineScope,
        ): PreparedTransport = awaitCancellation()

        override fun acceptsReaderOffer(offer: ReaderSelectedTransportOffer): Boolean =
            offer is ReaderSelectedTransportOffer.Method && offer.value == method

        override suspend fun prepareReaderSelected(
            offer: ReaderSelectedTransportOffer,
            context: EngagementContext,
            sessionScope: CoroutineScope,
        ): PreparedTransport = awaitCancellation()
    }
}
