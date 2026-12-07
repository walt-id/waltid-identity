@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.mdoc.proximity.mobile

import platform.CoreBluetooth.CBCentralManagerStatePoweredOff
import platform.CoreBluetooth.CBCentralManagerStatePoweredOn
import platform.CoreBluetooth.CBCentralManagerStateResetting
import platform.CoreBluetooth.CBCentralManagerStateUnauthorized
import platform.CoreBluetooth.CBCentralManagerStateUnsupported
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosBluetoothAvailabilityTest {
    @Test
    fun onlyPoweredOffSuggestsTurningOnBluetooth() {
        assertNull(bluetoothUnavailable(CBCentralManagerStatePoweredOn))
        assertEquals("ble_powered_off", bluetoothUnavailable(CBCentralManagerStatePoweredOff)?.code)
        assertEquals("ble_unsupported", bluetoothUnavailable(CBCentralManagerStateUnsupported)?.code)
        assertEquals("ble_permission_denied", bluetoothUnavailable(CBCentralManagerStateUnauthorized)?.code)
        assertEquals("ble_state_unknown", bluetoothUnavailable(CBCentralManagerStateResetting)?.code)
    }
}
