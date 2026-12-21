package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DemoTransactionDataProfilesTest {
    @Test
    fun deployedProfilesAreUsedWithoutLocalAdditions() = runTest {
        val type = "org.waltid.transaction-data.account-access"
        val result = DemoWalletConfig().resolveDemoTransactionDataProfiles { setOf(type, "unknown") }
        assertEquals(listOf(type), result.profiles.map { it.type })
        assertNull(result.warning)
    }

    @Test
    fun unavailableProfilesDoNotEnableLocalPaymentTypes() = runTest {
        val result = DemoWalletConfig().resolveDemoTransactionDataProfiles { error("unavailable") }
        assertEquals(emptyList(), result.profiles)
        assertNotNull(result.warning)
    }

    @Test
    fun cancellationIsPropagatedInsteadOfBecomingAnUnavailableProfileResult() = runTest {
        val cancellation = assertFailsWith<CancellationException> {
            DemoWalletConfig().resolveDemoTransactionDataProfiles {
                throw CancellationException("foreground refresh superseded")
            }
        }

        assertEquals("foreground refresh superseded", cancellation.message)
    }
}
