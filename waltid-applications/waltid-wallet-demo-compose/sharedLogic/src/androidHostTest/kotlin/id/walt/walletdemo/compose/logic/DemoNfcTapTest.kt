package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustSettings
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DemoNfcTapTest {
    private val ready = WalletDemoUiState(
        access = WalletAccessState(auth = WalletAuthState.Unlocked),
        session = WalletSessionState.Ready("", "", "", WalletDemoSigningProtection.None, emptyList()),
    )
    private val trust = DemoReaderTrustSettingsUiState(ProximityReaderTrustSettings())

    @Test
    fun waitsForUnlockBootstrapAndTrustThenConsumesOnlyTheLatestTapOnce() {
        val taps = DemoNfcTap { 0L }
        taps.request()
        val old = requireNotNull(taps.requests.value)
        taps.request()
        val tap = requireNotNull(taps.requests.value)
        assertFalse(taps.consume(old, ready, trust))
        assertFalse(taps.consume(tap, ready.copy(access = WalletAccessState()), trust))
        assertFalse(taps.consume(tap, ready.copy(session = WalletSessionState.Bootstrapping), trust))
        assertFalse(taps.consume(tap, ready, trust.copy(load = ReaderSettingsLoad.Loading)))
        assertTrue(taps.consume(tap, ready, trust))
        assertFalse(taps.consume(tap, ready, trust))
    }

    @Test
    fun abandonedAndConflictingTapsCannotStartSharingLater() {
        var now = 0L
        val taps = DemoNfcTap { now }
        taps.request()
        now = 60_001L
        assertFalse(taps.consume(requireNotNull(taps.requests.value), ready, trust))
        taps.request()
        val tap = requireNotNull(taps.requests.value)
        assertFalse(taps.consume(tap, ready, trust.copy(load = ReaderSettingsLoad.RecoveryRequired)))
        assertFalse(taps.consume(tap, ready, trust))
        taps.request()
        val duringImport = requireNotNull(taps.requests.value)
        assertFalse(taps.consume(duringImport, ready, trust.copy(importInProgress = true)))
        assertFalse(taps.consume(duringImport, ready, trust))
    }
}
