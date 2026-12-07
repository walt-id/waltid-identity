package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustSettings
import id.walt.wallet2.mobile.proximity.trust.ProximityStoredReaderTrustAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DemoReaderTrustSettingsTest {
    @Test
    fun `cancelled queued import cannot restore a preview and failed save retains policy`() = runTest {
        var saved = ProximityReaderTrustSettings()
        val store = object : DemoReaderTrustSettingsStore {
            override fun load() = saved
            override fun save(settings: ProximityReaderTrustSettings) { error("disk unavailable") }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = DemoReaderTrustSettingsController(store, this, dispatcher, dispatcher)
        advanceUntilIdle()
        controller.prepareImport("invalid.der", byteArrayOf(1))
        controller.cancelImport()
        advanceUntilIdle()
        assertNull(controller.state.value.pendingImport)
        assertNull(controller.state.value.error)
        controller.setReaderPolicy(ProximityReaderPolicy.RequireTrusted)
        advanceUntilIdle()
        assertEquals(saved, controller.sessionSnapshot())
        assertTrue(controller.state.value.error.orEmpty().contains("disk unavailable"))
    }

    @Test
    fun `persistent store writes and reads canonical settings`() {
        var encoded: String? = null
        val store = PersistentDemoReaderTrustSettingsStore(
            read = { encoded },
            write = { encoded = it },
        )
        val settings = ProximityReaderTrustSettings(
            readerPolicy = ProximityReaderPolicy.RequireTrusted,
        )

        store.save(settings)

        assertEquals(settings, store.load())
        assertTrue(encoded.orEmpty().contains("require_trusted"))
    }

    @Test
    fun `failed loads stay blocked after dismissal until reload or confirmed reset`() = runTest {
        var encoded = "not-json"
        val store = PersistentDemoReaderTrustSettingsStore({ encoded }, { encoded = it })
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = DemoReaderTrustSettingsController(store, this, dispatcher, dispatcher)
        controller.setReaderPolicy(ProximityReaderPolicy.AllowAnonymousOrUntrusted)
        advanceUntilIdle()
        assertTrue(controller.state.value.needsRecovery)
        controller.dismissError()
        assertFailsWith<IllegalStateException> { controller.sessionSnapshot() }
        assertEquals("not-json", encoded)
        val strict = ProximityReaderTrustSettings(readerPolicy = ProximityReaderPolicy.RequireTrusted)
        store.save(strict)
        controller.reload()
        advanceUntilIdle()
        assertEquals(strict, controller.sessionSnapshot())

        encoded = "{}"
        val recovery = DemoReaderTrustSettingsController(store, this, dispatcher, dispatcher)
        advanceUntilIdle()
        assertFailsWith<IllegalStateException> { recovery.sessionSnapshot() }
        recovery.reset()
        advanceUntilIdle()
        assertEquals(ProximityReaderTrustSettings(), recovery.sessionSnapshot())
        assertEquals(recovery.sessionSnapshot(), store.load())
    }

    @Test
    fun `a cancelled settings read keeps sessions blocked without reporting corrupt data`() = runTest {
        var cancelled = true
        val store = PersistentDemoReaderTrustSettingsStore(
            read = { if (cancelled) throw CancellationException("Interrupted") else null },
            write = { error("No write expected") },
        )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = DemoReaderTrustSettingsController(store, this, dispatcher, dispatcher)
        advanceUntilIdle()
        assertNull(controller.state.value.error)
        assertFailsWith<IllegalStateException> { controller.sessionSnapshot() }
        cancelled = false
        controller.reload()
        advanceUntilIdle()
        assertEquals(ProximityReaderTrustSettings(), controller.sessionSnapshot())
    }

    @Test
    fun `a stale controller cannot restore a removed authority`() = runTest {
        val store = InMemoryDemoReaderTrustSettingsStore(ProximityReaderTrustSettings(
            trustAnchors = listOf(ProximityStoredReaderTrustAnchor("public-certificate", "Reader CA"))
        ))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = DemoReaderTrustSettingsController(store, this, dispatcher, dispatcher)
        advanceUntilIdle()
        store.save(ProximityReaderTrustSettings())
        controller.setReaderPolicy(ProximityReaderPolicy.RequireTrusted)
        advanceUntilIdle()
        assertTrue(store.load().trustAnchors.isEmpty())
        assertFailsWith<IllegalStateException> { controller.sessionSnapshot() }
        controller.reload()
        advanceUntilIdle()
        assertEquals(store.load(), controller.sessionSnapshot())
    }

    @Test
    fun `policy removal and reset are persisted atomically`() = runTest {
        val store = InMemoryDemoReaderTrustSettingsStore(
            ProximityReaderTrustSettings(
                trustAnchors = listOf(
                    ProximityStoredReaderTrustAnchor("public-certificate", "Reader CA")
                )
            )
        )
        val controller = DemoReaderTrustSettingsController(
            store = store,
            scope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            workerDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.setReaderPolicy(ProximityReaderPolicy.RequireTrusted)
        controller.removeReaderAuthority("public-certificate")

        advanceUntilIdle()
        assertEquals(ProximityReaderPolicy.RequireTrusted, store.load().readerPolicy)
        assertTrue(store.load().trustAnchors.isEmpty())
        assertNull(controller.state.value.pendingImport)

        controller.reset()
        advanceUntilIdle()
        assertEquals(ProximityReaderTrustSettings(), store.load())
        assertEquals(store.load(), controller.sessionSnapshot())
    }
}
