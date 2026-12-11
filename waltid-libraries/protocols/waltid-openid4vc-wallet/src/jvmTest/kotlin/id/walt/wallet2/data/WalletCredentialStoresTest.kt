package id.walt.wallet2.data

import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalletCredentialStoresTest {
    @Test
    fun listingCanInterleaveWhileLookupAndWritesPreferTheFirstStore() = runTest {
        val receivedSecond = CompletableDeferred<Unit>()
        val primary = InMemoryCredentialStore()
        val slow = object : WalletCredentialStore by primary {
            override suspend fun listCredentials() = primary.listCredentials().onStart { receivedSecond.await() }
        }
        val secondary = InMemoryCredentialStore()
        val wallet = Wallet("test", credentialStores = listOf(slow, secondary))
        val card = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second
        wallet.addCredential(StoredCredential("same", card, label = "first"))
        assertNull(secondary.getCredential("same"))
        secondary.addCredential(StoredCredential("same", card, label = "second"))

        val listed = wallet.streamAllCredentials().onEach {
            if (it.label == "second") receivedSecond.complete(Unit)
        }.toList()
        assertEquals(listOf("second", "first"), listed.map { it.label })
        assertEquals("first", wallet.findCredential("same")?.label)
    }
}
