package id.walt.wallet2.mobile

import id.walt.credentials.formats.MdocsCredential
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet as CoreWallet
import id.walt.wallet2.mobile.digitalcredentials.StaleRegistryEntryException
import id.walt.wallet2.mobile.digitalcredentials.matchesRegistrySelection
import id.walt.wallet2.mobile.digitalcredentials.registryRecords
import id.walt.wallet2.mobile.digitalcredentials.selectedRegistryCredentials
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RegistryRecordsTest {
    @Test
    fun replacingTheCardUnderItsExistingIdChangesThePickerEntry() = runTest {
        val store = InMemoryCredentialStore()
        val wallet = CoreWallet(id = "registry-wallet", credentialStores = listOf(store))
        store.addCredential(registryMdoc("Ada"))
        val selected = wallet.registryRecords(emptyList()).single().registryEntryId
        val replacement = registryMdoc("Grace")
        store.addCredential(replacement)
        val current = wallet.registryRecords(emptyList()).single().registryEntryId
        assertNotEquals(selected, current)
        assertTrue(matchesRegistrySelection(wallet.id, current, replacement))
        assertFalse(matchesRegistrySelection(wallet.id, selected, replacement))
        assertEquals(listOf(replacement), wallet.selectedRegistryCredentials(listOf(selected), allowChangedVersion = true))
        assertFailsWith<StaleRegistryEntryException> { wallet.selectedRegistryCredentials(listOf(selected)) }
        val conflict = assertFailsWith<StaleRegistryEntryException> {
            wallet.selectedRegistryCredentials(listOf(selected, current), allowChangedVersion = true)
        }
        assertEquals(current, conflict.registryEntryId)
    }

    @Test
    fun aPathOnlyIdIdentifiesTheCardButCannotProveItsVersion() = runTest {
        val store = InMemoryCredentialStore()
        val wallet = CoreWallet(id = "registry-wallet", credentialStores = listOf(store))
        val card = registryMdoc("Ada")
        store.addCredential(card)
        val pathOnly = "dc-kvvhi0Yw1AFaKZoHYXahfxWjZ_Blm1X3"
        assertEquals(listOf(card), wallet.selectedRegistryCredentials(listOf(pathOnly), allowChangedVersion = true))
        assertFalse(matchesRegistrySelection(wallet.id, pathOnly, card))
        val malformed = wallet.registryRecords(emptyList()).single().registryEntryId.dropLast(1)
        val failure = assertFailsWith<StaleRegistryEntryException> {
            wallet.selectedRegistryCredentials(listOf(malformed), allowChangedVersion = true)
        }
        assertEquals(malformed, failure.registryEntryId)
    }
}

internal fun registryMdoc(name: String) = StoredCredential(
    id = "mdl-1",
    credential = MdocsCredential(
        credentialData = buildJsonObject { putJsonObject("org.iso.18013.5.1") { put("given_name", name) } },
        signed = null,
        docType = "org.iso.18013.5.1.mDL",
    ),
)
