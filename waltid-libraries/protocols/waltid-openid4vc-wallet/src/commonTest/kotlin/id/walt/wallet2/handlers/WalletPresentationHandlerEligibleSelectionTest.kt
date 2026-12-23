package id.walt.wallet2.handlers

import id.walt.credentials.formats.W3C11
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.meta.NoMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.sdjwt.metadata.type.MetadataIntegrity
import id.walt.sdjwt.metadata.type.TypeMetadataFixture
import id.walt.wallet2.consent.PaymentConsentFixture
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialInventory
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.toCredentialSummary
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletPresentationHandlerEligibleSelectionTest {

    @Test
    fun statusReviewConstructionAndMeteringShareLegacyFallbackAndOptionsPrecedence() {
        val options = listOf(PresentationCredentialSelection("pid", "preferred"))
        val legacy = mapOf("pid" to listOf("first", "second"), "licence" to listOf("third"))
        assertEquals(options, resolveSelectedCredentialOptions(options, emptyMap()))
        assertEquals(options, resolveSelectedCredentialOptions(options, legacy))
        assertEquals(listOf(PresentationCredentialSelection("pid", "first"), PresentationCredentialSelection("pid", "second"),
            PresentationCredentialSelection("licence", "third")), resolveSelectedCredentialOptions(emptyList(), legacy))
    }

    /**
     * Credential Manager evaluates each registry entry independently, so two same-format
     * credentials both appear even when DCQL defaults to `multiple=false`. Rematching the
     * whole store would keep only the first hit. Restricting candidates to the selected
     * credential must keep that one presentable.
     */
    @Test
    fun selectFromStoresKeepsTheEligibleMatchWhenMultipleIsFalse() = runTest {
        val wallet = Wallet(
            id = "eligible-selection",
            credentialStores = listOf(
                object : WalletCredentialStore by InMemoryCredentialStore() {
                    override suspend fun listCredentials() = error("A selected ID must not enumerate other stores")
                }.also { it.addCredential(storedCredential("pid-1")) },
                InMemoryCredentialStore().also { it.addCredential(storedCredential("pid-2")) },
            ),
        )
        val query = DcqlQuery(
            credentials = listOf(
                CredentialQuery(
                    id = "pid",
                    format = CredentialFormat.JWT_VC_JSON,
                    meta = NoMeta,
                )
            )
        )

        val rematched = selectFromStores(
            wallet = wallet,
            query = query,
            useWalletCredentialIds = true,
            eligibleCredentialIds = setOf("pid-2"),
        )

        assertEquals(
            "pid-2",
            rematched.getValue("pid").single().credential.id,
        )
    }

    @Test
    fun interactiveMatchesKeepRecordOrderAndAutomaticMatchingUsesTheFirst() = runTest {
        val store = object : WalletCredentialStore by InMemoryCredentialStore(), WalletCredentialInventory {
            override suspend fun credentialSummaries() = listCredentialsAsList().reversed().map { it.toCredentialSummary() }
        }
        store.addCredential(storedCredential("a"))
        store.addCredential(storedCredential("b"))
        val wallet = Wallet("custom-order", credentialStores = listOf(store))
        val query = DcqlQuery(listOf(CredentialQuery("pid", CredentialFormat.JWT_VC_JSON, meta = NoMeta)))

        for (ids in listOf(null, setOf("b", "a"))) {
            val matches = selectFromStores(
                wallet, query, useWalletCredentialIds = true, eligibleCredentialIds = ids,
            )
            assertEquals(listOf("a", "b"), matches.getValue("pid").map { it.credential.id })
        }
        assertEquals(listOf("a"), selectPresentableFromStores(wallet, query).getValue("pid").map { it.credential.id })
    }

    @Test
    fun malformedMetadataNeighbourDoesNotBlockAHealthyExactTypeMatch() = runTest {
        val fixture = PaymentConsentFixture.create()
        try {
            val healthy = StoredCredential("healthy", fixture.credential())
            val malformed = listOf("https://issuer.example/legacy", "https://issuer.example/vct").mapIndexed { index, vct ->
                StoredCredential("legacy-$index", fixture.credential(buildJsonObject {
                    put("vct", vct); put("vct#integrity", "")
                }))
            }
            val store = InMemoryCredentialStore().also {
                malformed.forEach { credential -> it.addCredential(credential) }
                it.addCredential(healthy)
            }
            val query = DcqlQuery(credentials = listOf(CredentialQuery(
                id = "payment", format = CredentialFormat.DC_SD_JWT,
                meta = SdJwtVcMeta(vctValues = listOf("https://issuer.example/vct")),
            )))
            val matches = selectFromStores(
                wallet = Wallet(id = "mixed-metadata", credentialStores = listOf(store)),
                query = query, useWalletCredentialIds = true,
            )
            assertEquals(listOf("healthy"), matches.getValue("payment").map { it.credential.id })
            val discovery = selectFromSnapshot(
                Wallet(id = "mixed-metadata", credentialStores = listOf(store)), query, malformed, useWalletCredentialIds = true,
            )
            assertFalse(discovery.completeDiscovery(query, malformed))
        } finally { fixture.close() }
    }

    @Test
    fun unavailableTypeMetadataLeavesOnlyTheUnmatchedParentUndecided() = runTest { withContext(Dispatchers.Default) {
        val fixture = PaymentConsentFixture.create()
        var attempted = false
        fixture.onMetadataRequest = {
            attempted = true
            error("Metadata service unavailable")
        }
        try {
            val card = StoredCredential("card", fixture.credential())
            val wallet = Wallet("discovery", credentialStores = listOf(InMemoryCredentialStore()))
            val exact = CredentialQuery("exact", CredentialFormat.DC_SD_JWT,
                meta = SdJwtVcMeta(vctValues = listOf("https://issuer.example/vct")))
            val parent = exact.copy(id = "parent", meta = SdJwtVcMeta(vctValues = listOf("https://types.example/parent")))
            val stored = listOf(card)
            suspend fun discover(query: DcqlQuery) = selectFromSnapshot(
                wallet, query, stored, useWalletCredentialIds = true,
                metadataHttpClient = fixture.client,
            )
            val exactQuery = DcqlQuery(listOf(exact))
            assertTrue(discover(exactQuery).completeDiscovery(exactQuery, stored))
            assertFalse(attempted)
            val both = DcqlQuery(listOf(exact, parent))
            val result = discover(both)
            assertTrue(attempted)
            assertEquals(setOf("exact"), result.matches.keys)
            assertFalse(result.completeDiscovery(both, stored))
        } finally { fixture.close() }
    } }

    @Test
    fun unavailableW3cContextKeepsACompactTypeMatchButCannotExcludeAnExpandedType() = runTest {
        val stored = storedCredential("degree")
        val card = stored.copy(credential = (stored.credential as W3C11).copy(credentialData = buildJsonObject {
            put("@context", "https://issuer.example/degree-context")
            put("type", "Degree")
        }))
        val compact = CredentialQuery("degree", CredentialFormat.JWT_VC_JSON, meta = JwtVcJsonMeta(listOf(listOf("Degree"))))
        val expanded = compact.copy(id = "expanded", meta = JwtVcJsonMeta(listOf(listOf("https://example.org/Degree"))))
        val query = DcqlQuery(listOf(compact, expanded))
        val wallet = Wallet("discovery", credentialStores = listOf(InMemoryCredentialStore()))
        val discovery = selectFromSnapshot(wallet, query, listOf(card), useWalletCredentialIds = true)
        assertEquals(setOf("degree"), discovery.matches.keys)
        assertFalse(discovery.completeDiscovery(query, listOf(card)))
    }

    @Test
    fun rewritingConflictingClaimFiltersLeavesDiscoveryIncomplete() = runTest {
        val first = ClaimsQuery(pathStrings = listOf("credentialSubject", "given_name"), values = listOf(JsonPrimitive("Ada")))
        val conflicting = first.copy(values = listOf(JsonPrimitive("Grace")))
        val pid = CredentialQuery("pid", CredentialFormat.JWT_VC_JSON, meta = NoMeta, claims = listOf(first, conflicting))
        val query = DcqlQuery(listOf(pid))
        val wallet = Wallet("discovery", credentialStores = listOf(InMemoryCredentialStore()))
        val stored = listOf(storedCredential("card"))
        val selection = selectFromSnapshot(wallet, query, stored, useWalletCredentialIds = true)
        assertEquals(listOf(first), selection.matches.getValue("pid").single().originalQuery.claims)
        assertFalse(selection.completeDiscovery(query, stored))
    }

    @Test
    fun discoveryContactsTheTypeChainOnlyWhenNeededAndReusesPinnedBytes() = runTest { withContext(Dispatchers.Default) {
        val fixture = PaymentConsentFixture.create()
        val leaf = "https://issuer.example/leaf"
        val parent = "https://types.example/sca-user"
        try {
            fixture.documents["/leaf"] = TypeMetadataFixture.LEAF
            fixture.documents["/sca-user"] = TypeMetadataFixture.PARENT
            fixture.documents["/sca"] = TypeMetadataFixture.ROOT
            val unrelatedType = "https://other.example/unrelated"
            fixture.documents["/unrelated"] = """{"vct":"$unrelatedType"}"""
            val unrelated = StoredCredential("unrelated", fixture.credential(buildJsonObject { put("vct", unrelatedType) }))
            val card = StoredCredential("card", fixture.credential(buildJsonObject {
                put("vct", leaf)
                put("vct#integrity", TypeMetadataFixture.LEAF_PIN)
            }))
            suspend fun discover(type: String, vararg credentials: StoredCredential) {
                val store = InMemoryCredentialStore()
                credentials.forEach { store.addCredential(it) }
                val matches = selectFromStores(
                    Wallet("discovery", credentialStores = listOf(store)),
                    DcqlQuery(listOf(CredentialQuery("type", CredentialFormat.DC_SD_JWT,
                        meta = SdJwtVcMeta(vctValues = listOf(type))))),
                    useWalletCredentialIds = true, metadataHttpClient = fixture.client,
                )
                assertEquals("card", matches.getValue("type").single().credential.id)
            }
            discover(leaf, card)
            assertTrue(fixture.requestUrls.isEmpty())
            discover(parent, card, unrelated)
            assertEquals(listOf(leaf, parent, "https://types.example/sca", unrelatedType), fixture.requestUrls)
            val cached = card.withTypeMetadata(fixture.client)
            fixture.requestUrls.clear()
            discover(parent, cached)
            assertTrue(fixture.requestUrls.isEmpty())
        } finally { fixture.close() }
    } }

    @Test
    fun invalidParentPinOrDocumentIdentityCannotHideAHealthyMatchOrGrantAncestry() = runTest { withContext(Dispatchers.Default) {
        val fixture = PaymentConsentFixture.create()
        val leaf = "https://issuer.example/leaf"
        val parent = "https://types.example/sca-user"
        val wrongIdentity = """{"vct":"https://wrong.example/type"}"""
        try {
            for (wrongDocument in listOf(false, true)) {
                fixture.requestUrls.clear()
                fixture.documents["/leaf"] = if (wrongDocument) wrongIdentity else TypeMetadataFixture.LEAF
                fixture.documents["/sca-user"] = TypeMetadataFixture.PARENT + " "
                val invalid = StoredCredential("invalid", fixture.credential(buildJsonObject {
                    put("vct", leaf)
                    put("vct#integrity", if (wrongDocument) MetadataIntegrity.sha256(wrongIdentity.encodeToByteArray())
                        else TypeMetadataFixture.LEAF_PIN)
                }))
                val healthy = StoredCredential("healthy", fixture.credential(buildJsonObject { put("vct", parent) }))
                val store = InMemoryCredentialStore().also {
                    it.addCredential(invalid)
                    it.addCredential(healthy)
                }
                val matches = selectFromStores(
                    Wallet("invalid-chain", credentialStores = listOf(store)),
                    DcqlQuery(listOf(CredentialQuery("parent", CredentialFormat.DC_SD_JWT,
                        meta = SdJwtVcMeta(vctValues = listOf(parent)), multiple = true))),
                    useWalletCredentialIds = true, metadataHttpClient = fixture.client,
                )
                assertEquals(listOf("healthy"), matches.getValue("parent").map { it.credential.id })
                assertEquals(if (wrongDocument) listOf(leaf) else listOf(leaf, parent), fixture.requestUrls)
            }
        } finally { fixture.close() }
    } }

    @Test
    fun cancellationDuringMetadataResolutionStopsWalletSelection() = runTest { withContext(Dispatchers.Default) {
        val fixture = PaymentConsentFixture.create()
        var attempted = false
        fixture.onMetadataRequest = {
            attempted = true
            throw CancellationException("Metadata selection cancelled")
        }
        try {
            val store = InMemoryCredentialStore().also {
                it.addCredential(StoredCredential("resolving", fixture.credential()))
                it.addCredential(StoredCredential("healthy", fixture.credential(buildJsonObject {
                    put("vct", "https://types.example/parent")
                })))
            }
            assertFailsWith<CancellationException> {
                selectFromStores(
                    Wallet("cancelled-metadata", credentialStores = listOf(store)),
                    DcqlQuery(listOf(CredentialQuery("parent", CredentialFormat.DC_SD_JWT,
                        meta = SdJwtVcMeta(vctValues = listOf("https://types.example/parent"))))),
                    metadataHttpClient = fixture.client,
                )
            }
            assertTrue(attempted)
        } finally { fixture.close() }
    } }

    private fun storedCredential(id: String): StoredCredential = StoredCredential(
        id = id,
        credential = W3C11(
            credentialData = buildJsonObject {
                put("credentialSubject", buildJsonObject { put("given_name", "Ada") })
            },
            issuer = "https://issuer.example",
            subject = "did:example:holder",
            signature = JwtCredentialSignature("signature", buildJsonObject {}),
            signed = "issuer.jwt.signature",
        ),
    )
}
