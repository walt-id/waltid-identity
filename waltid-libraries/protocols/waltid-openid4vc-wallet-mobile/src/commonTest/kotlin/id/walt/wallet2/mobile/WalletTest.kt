@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import kotlinx.io.IOException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.CancellationException
import io.ktor.client.plugins.HttpRequestTimeoutException
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialsConfiguration
import id.walt.wallet2.mobile.issuance.IssuanceHolderBinding
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseKey
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.cose.toCoseSigner
import id.walt.cose.toCoseVerifier
import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.MdocsExamples
import id.walt.credentials.examples.SdJwtExamples
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.formats.W3C11
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as ManagedKeyMaterial
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.iso18013.annexc.AnnexCResponseVerifier
import id.walt.iso18013.annexc.AnnexCTranscriptBuilder
import id.walt.crypto2.keys.Signer
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.wallet2.mobile.proximity.ProximityReaderRevocationState
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.dcapi.DCAPIEncryptionInfo
import id.walt.mdoc.objects.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.deviceretrieval.DeviceRequestInfo
import id.walt.mdoc.objects.deviceretrieval.ReaderAuthenticationPayloads
import id.walt.mdoc.objects.deviceretrieval.UseCase
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.readertrust.MdocReaderAuthenticationTrustEvaluator
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.wallet2.mobile.digitalcredentials.AnnexCReaderPolicy
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderCertificatePathState
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.openid4vci.offers.CROSS_DEVICE_CREDENTIAL_OFFER_URL
import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.ClientIdX509TrustRegistry
import id.walt.openid4vp.clientidprefix.prefixes.OpenIdFederation
import id.walt.openid4vp.clientidprefix.prefixes.RedirectUri
import id.walt.openid4vp.clientidprefix.prefixes.Unsupported
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.data.WalletKeyInfo
import id.walt.wallet2.data.WalletPublicKeyMaterial
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.handlers.AtomicWalletIssuanceSessionStore
import id.walt.wallet2.handlers.WalletIssuanceGrant
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import id.walt.wallet2.handlers.WalletIssuanceSessionRecordKind
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.mobile.digitalcredentials.AnnexCDocumentRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCRawRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCSubmission
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationTarget
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.DisabledCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntryDisplay
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialFormat
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialReaderAuthentication
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.digitalcredentials.StaleRegistryEntryException
import id.walt.wallet2.mobile.digitalcredentials.versionedRegistryId
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.mobile.identity.WalletKeyType
import id.walt.wallet2.mobile.identity.toKeySpec
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.WalletAttestationConfig
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.walt.wallet2.mobile.presentation.ClientIdentificationMethod
import id.walt.wallet2.mobile.presentation.MetadataDisplay
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationCredentialRequirement
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.disclosureDisposition
import id.walt.wallet2.mobile.presentation.PresentationDisclosure
import id.walt.wallet2.mobile.presentation.PresentationErrorCode
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PartialPresentationRequest
import id.walt.wallet2.mobile.presentation.PresentationRequest
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationRequestAuthentication
import id.walt.wallet2.mobile.presentation.PresentationResponseEncryption
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.mobile.presentation.VerifierMetadata
import id.walt.wallet2.mobile.presentation.toPresentationResult
import id.walt.wallet2.mobile.presentation.toPresentationRequestAuthentication
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.x509.GenericX509CertificateBuilder
import id.walt.x509.GenericX509CertificateProfileData
import id.walt.x509.X509DistinguishedName
import id.walt.x509.X509KeyUsage
import id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.RequestObjectAuthentication
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class WalletTest {
    @Test
    fun localReadAndDeleteFailuresKeepTheirCauseAndLeaveTheInventoryAuthoritative() = runTest {
        val records = InMemoryCredentialStore()
        val (_, credential) = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2)
        records.addCredential(StoredCredential(id = "pid", credential = credential))
        val diskError = IOException("private store diagnostic")
        var readFailure: Exception? = diskError
        var deletes = 0
        val store = object : WalletCredentialStore by records {
            override suspend fun listCredentials(): Flow<StoredCredential> = flow {
                readFailure?.let { throw it }
                emitAll(records.listCredentials())
            }

            override suspend fun removeCredential(id: String): Boolean {
                deletes++
                records.removeCredential(id)
                throw diskError
            }
        }
        val registry = RecordingMetadataRegistry()
        val wallet = Wallet("local-failure", InMemoryPolicyAwareWalletKeyStore(), InMemoryDidStore(), store, credentialRegistry = registry)
        val read = assertFailsWith<CredentialStoreAccessException> { wallet.credentials() }
        assertTrue(generateSequence(read.cause) { it.cause }.any { it === diskError })
        assertEquals(WalletFailure.storage, WalletFailure.classify(read))
        assertFalse(read.message.orEmpty().contains("private store diagnostic"))
        assertEquals(WalletFailure.storage, WalletFailure.classify(
            assertFailsWith<CredentialStoreAccessException> { wallet.credentialsWithStatus() },
        ))
        assertFailsWith<CredentialStoreAccessException> { wallet.credentialSummaries() }
        val refresh = assertFailsWith<CredentialStoreAccessException> { wallet.refreshDigitalCredentialRegistration() }
        assertTrue(generateSequence(refresh.cause) { it.cause }.any { it === diskError })
        assertEquals(WalletFailure.storage, WalletFailure.classify(refresh))
        assertTrue(registry.replacements.isEmpty())

        readFailure = null
        assertEquals(1, wallet.refreshDigitalCredentialRegistration().entryCount)
        val cancelled = CancellationException("cancelled read")
        readFailure = cancelled
        assertFailsWith<CancellationException> { wallet.refreshDigitalCredentialRegistration() }
        assertEquals("pid", registry.replacements.single().second.single().credentialId)
        assertEquals(1, wallet.digitalCredentialRegistration.value?.entryCount)
        val cancellation = assertFailsWith<CancellationException> { wallet.credentials() }
        assertTrue(generateSequence<Throwable>(cancellation) { it.cause }.any { it === cancelled })
        readFailure = null
        assertEquals(listOf("pid"), wallet.credentials().map { it.id })
        val deletion = assertFailsWith<CredentialStoreAccessException> { wallet.deleteCredential("pid") }
        assertTrue(generateSequence(deletion.cause) { it.cause }.any { it === diskError })
        assertEquals(WalletFailure.storage, WalletFailure.classify(deletion))
        assertTrue(wallet.credentials().isEmpty())
        assertEquals(1, deletes)
        wallet.close()
    }

    @Test
    fun startIssuanceClassifiesOfferAndMetadataReadsWithoutConsumingOrStoringAnything() = runTest {
        val marker = "private-discovery-data"
        val reference = URLBuilder(CROSS_DEVICE_CREDENTIAL_OFFER_URL).apply {
            parameters.append("credential_offer_uri", "$MOCK_ISSUER/offer?code=$marker")
        }.buildString()
        val keys = InMemoryPolicyAwareWalletKeyStore().apply {
            addCrypto2Key(CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("discovery"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))))
        }
        var mode = WalletFailure.network
        var entered = CompletableDeferred<Unit>()
        var reads = 0
        val http = HttpClient(MockEngine { request ->
            assertEquals(io.ktor.http.HttpMethod.Get, request.method)
            reads++
            when (mode) {
                WalletFailure.network -> throw IOException(marker)
                WalletFailure.timeout -> throw HttpRequestTimeoutException(request.url.toString(), 1L)
                WalletFailure.remoteResponse -> respond(marker, HttpStatusCode.Forbidden)
                WalletFailure.cancelled -> { entered.complete(Unit); awaitCancellation() }
                else -> jsonResponse("""{"private":"$marker"}""")
            }
        }) { install(ContentNegotiation) { json() } }
        val records = RecordingIssuanceSessionStore()
        val credentials = InMemoryCredentialStore()
        val wallet = Wallet("discovery", keys, InMemoryDidStore(), credentials, issuanceSessionStore = records, issuanceHttpClient = http)
        for (offer in listOf(CredentialOfferInput.Uri(reference), CredentialOfferInput.InlineJson(preAuthorizedOfferJson()))) {
            for (expected in listOf(WalletFailure.network, WalletFailure.timeout, WalletFailure.remoteResponse, WalletFailure.invalidInput)) {
                mode = expected
                val before = reads
                val failure = assertFailsWith<Exception> { wallet.startIssuance(IssuanceRequest(offer)) }
                assertEquals(expected, WalletFailure.classify(failure))
                assertFalse(failure.message.orEmpty().contains(marker))
                assertEquals(before + 1, reads)
            }
            mode = WalletFailure.cancelled
            entered = CompletableDeferred()
            val request = async { wallet.startIssuance(IssuanceRequest(offer)) }
            entered.await()
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
        }
        assertTrue(records.list().isEmpty())
        assertTrue(credentials.listCredentialsAsList().isEmpty())
        wallet.close()
        http.close()
    }

    @Test
    fun reviewCollectionsAndOfferDiagnosticsPreserveTheirBoundaries() {
        val inner = mutableListOf("identity")
        val outer = mutableListOf<List<String>>(inner)
        val requirement = PresentationCredentialRequirement(outer)
        inner.clear()
        outer.clear()
        assertEquals(listOf(listOf("identity")), requirement.options)
        assertFalse(CredentialOfferInput.InlineJson("private-offer").toString().contains("private-offer"))
        assertFalse(CredentialOfferInput.Uri("private-offer").toString().contains("private-offer"))
    }

    @Test
    fun failedCloseEndsObservationAndRejectsNewWorkButCleanupCanBeRetried() = runTest {
        var attempts = 0
        val wallet = Wallet(
            walletId = "close-retry",
            keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(),
            credentialStore = InMemoryCredentialStore(),
            persistenceOwner = WalletPersistenceOwner(
                close = { if (++attempts == 1) error("Driver close failed") },
                openForDeletion = { error("Close must preserve wallet data") },
            ),
        )
        val collecting = async { wallet.events.toList() }
        testScheduler.runCurrent()
        assertEquals("Driver close failed", assertFailsWith<IllegalStateException> { wallet.close() }.message)
        assertTrue(collecting.await().isEmpty())
        assertTrue(wallet.events.toList().isEmpty())
        assertFailsWith<WalletClosedException> { wallet.listDeferredIssuance() }
        wallet.close()
        wallet.close()
        assertEquals(2, attempts)
    }

    @Test
    fun onlyExplicitRegistrationCanPublishAndDisabledReopensCanWithdraw() = runTest {
        val native = RecordingMetadataRegistry()
        assertSame(native, DigitalCredentialsConfiguration(CredentialRegistrationTarget.Platform).resolveRegistry { native })
        assertSame(native, DigitalCredentialsConfiguration(native).resolveRegistry { error("Unexpected platform access") })
        var opens = 0
        var notifications = 0
        val disabled = DigitalCredentialsConfiguration().resolveRegistry { opens++; native }
        val store = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
        val wallet = Wallet(walletId = "disabled", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = disabled,
            onDigitalCredentialRegistryChanged = { notifications++ })
        assertIs<CredentialRegistrationResult.Unavailable>(wallet.refreshDigitalCredentialRegistration())
        assertTrue(wallet.deleteCredential("mdl-1"))
        assertNull(wallet.digitalCredentialRegistration.value)
        assertEquals(0, opens)
        assertEquals(0, notifications)
        assertEquals(CredentialRegistrationResult.Applied(0), wallet.withdrawDigitalCredentialRegistration())
        assertEquals(1, opens)
        assertTrue(native.replacements.single().second.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawalSerializesWithRefreshStopsFuturePublicationAndCanRetryWithoutDeletingCards() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
        val writes = mutableListOf<Pair<String, Int>>()
        var published = emptyList<String>()
        var creations = 0
        val registry = object : CredentialRegistry {
            override val capabilities = UnavailableCredentialRegistry.capabilities
            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult {
                writes += registryId to records.size
                if (writes.size == 1) gate.await()
                if (writes.size == 2) error("Removal failed")
                published = records.map { it.credentialId }
                return CredentialRegistrationResult.Applied(records.size)
            }
            override suspend fun registerCreationOptions(): CredentialRegistrationResult {
                creations++
                return CredentialRegistrationResult.Applied(1)
            }
        }
        val wallet = Wallet(walletId = "withdraw", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = registry)
        val first = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        val withdrawal = async { wallet.withdrawDigitalCredentialRegistration() }
        val queued = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        assertEquals(1, writes.size)
        gate.complete(Unit)
        assertEquals(CredentialRegistrationResult.Applied(1), first.await())
        assertEquals(CredentialRegistrationResult.Unavailable("The platform could not remove the credential registration."), withdrawal.await())
        assertIs<CredentialRegistrationResult.Unavailable>(queued.await())
        assertEquals(withdrawal.await(), wallet.digitalCredentialRegistration.value)
        assertEquals(listOf("mdl-1"), published)
        assertEquals(CredentialRegistrationResult.Applied(0), wallet.withdrawDigitalCredentialRegistration())
        assertTrue(published.isEmpty())
        assertNotNull(store.getCredential("mdl-1"))
        assertTrue(wallet.deleteCredential("mdl-1"))
        assertEquals(CredentialRegistrationResult.Applied(0), wallet.digitalCredentialRegistration.value)
        assertEquals(listOf(1, 0, 0), writes.map { it.second })
        assertEquals(1, writes.map { it.first }.distinct().size)
        assertEquals(1, creations)
    }

    @Test
    fun deletingClosedStorageRespectsWithdrawalAndReportsCleanupOnTheOriginalHandle() = runTest {
        for (alreadyWithdrawn in listOf(true, false)) {
            val registry = RecordingMetadataRegistry()
            val store = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
            var notifications = 0
            fun open(owner: WalletPersistenceOwner?) = Wallet(
                walletId = "closed", keyStore = InMemoryPolicyAwareWalletKeyStore(),
                didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = registry,
                onDigitalCredentialRegistryChanged = { notifications++ }, persistenceOwner = owner,
            )
            val wallet = open(WalletPersistenceOwner(close = {}, openForDeletion = { open(null) }))
            if (alreadyWithdrawn) wallet.withdrawDigitalCredentialRegistration()
            wallet.close()
            wallet.deleteLocalData()
            assertNull(store.getCredential("mdl-1"))
            assertTrue(registry.replacements.single().second.isEmpty())
            assertEquals(if (alreadyWithdrawn) 0 else 1, notifications)
            assertEquals(CredentialRegistrationResult.Applied(0), wallet.digitalCredentialRegistration.value)
        }
    }

    @Test
    fun existingIssuanceHolderBindingsSnapshotTheInput() {
        val key = IssuanceHolderBinding("wallet-key")
        val source = mutableListOf(key)
        val existing = IssuanceHolders.Existing(source)
        source.clear()
        assertEquals(listOf(key), existing.bindings)
        assertFailsWith<IllegalArgumentException> { IssuanceHolders.Existing(source) }
    }


    @Test
    fun closeAndDeletionRejectActiveKeyCreationWithoutClosingTheWallet() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val keys = InMemoryPolicyAwareWalletKeyStore()
        var creations = 0
        val wallet = Wallet(
            walletId = "busy-delete", keyStore = keys, didStore = InMemoryDidStore(),
            credentialStore = InMemoryCredentialStore(),
            generateAndPersistHolderKey = { _, _ ->
                started.complete(Unit)
                release.await()
                CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(GenerateSoftwareKeyRequest(
                    KeyId("holder-${creations++}"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                )).also { keys.addCrypto2Key(it) }
            },
        )
        val creation = async { wallet.createIssuanceHolderKeys(1) }
        started.await()
        assertFailsWith<WalletStorageInUseException> { wallet.close() }
        assertFailsWith<WalletStorageInUseException> { wallet.deleteLocalData() }
        assertTrue(wallet.credentials().isEmpty())
        release.complete(Unit)
        assertEquals(1, creation.await().size)
        wallet.deleteLocalData()
        assertTrue(keys.listKeys().toList().isEmpty())
        assertFailsWith<WalletClosedException> { wallet.createIssuanceHolderKeys(1) }
        assertEquals(1, creations)
    }

    @Test
    fun cancellationBeforeDeletionKeepsWalletOpen() = runTest {
        var erased = false
        val wallet = Wallet(
            walletId = "cancel-before-delete", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = InMemoryCredentialStore(),
            deleteLocalPersistence = { erased = true },
        )
        launch {
            currentCoroutineContext().cancel()
            wallet.deleteLocalData()
        }.join()
        assertFalse(erased)
        assertTrue(wallet.credentials().isEmpty())
        wallet.close()
    }

    @Test
    fun admittedDeletionSurvivesCancellationAndRunsCleanupOnce() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cleanups = 0
        val wallet = Wallet(
            walletId = "cancel-delete", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = InMemoryCredentialStore(),
            deleteLocalPersistence = {
                started.complete(Unit)
                release.await()
                cleanups++
            },
        )
        val deletion = launch { wallet.deleteLocalData() }
        started.await()
        deletion.cancel()
        assertFailsWith<WalletClosedException> { wallet.credentials() }
        release.complete(Unit)
        deletion.join()
        wallet.deleteLocalData()
        assertEquals(1, cleanups)
    }

    @Test
    fun partialStoreDeletionStaysClosedAndRetryRemovesTheRemainingMaterial() = runTest {
        val keys = InMemoryPolicyAwareWalletKeyStore()
        keys.addCrypto2Key(CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId("holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )))
        val backingDids = InMemoryDidStore()
        backingDids.addDid(WalletDidEntry("did:key:holder", JsonObject(emptyMap())))
        var didRemovalAttempts = 0
        var persistenceDeletes = 0
        val dids = object : WalletDidStore by backingDids {
            override suspend fun removeDid(did: String): Boolean {
                if (++didRemovalAttempts == 1) error("DID store unavailable")
                return backingDids.removeDid(did)
            }
        }
        val wallet = Wallet(
            walletId = "partial-delete", keyStore = keys, didStore = dids,
            credentialStore = InMemoryCredentialStore(), deleteLocalPersistence = { persistenceDeletes++ },
        )
        assertFailsWith<IllegalStateException> { wallet.deleteLocalData() }
        assertTrue(keys.listKeys().toList().isEmpty())
        assertEquals(1, backingDids.listDids().toList().size)
        assertEquals(0, persistenceDeletes)
        assertFailsWith<WalletClosedException> { wallet.credentials() }
        wallet.deleteLocalData()
        assertTrue(backingDids.listDids().toList().isEmpty())
        assertEquals(1, persistenceDeletes)
    }

    @Test
    fun failedPersistenceDeletionClosesTheWalletAndRetriesWithoutReadingClosedStores() = runTest {
        var persistenceClosed = false
        var deletionAttempts = 0
        val backing = InMemoryCredentialStore()
        val credentials = object : WalletCredentialStore by backing {
            override suspend fun listCredentials(): Flow<StoredCredential> {
                check(!persistenceClosed) { "Database driver is closed" }
                return backing.listCredentials()
            }
        }
        val wallet = Wallet(
            walletId = "delete-retry", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = credentials,
            deleteLocalPersistence = {
                persistenceClosed = true
                if (++deletionAttempts == 1) error("Database file deletion failed")
            },
        )
        assertFailsWith<IllegalStateException> { wallet.deleteLocalData() }
        val closed = assertFailsWith<WalletClosedException> { wallet.credentials() }
        assertEquals(WalletFailure.walletClosed, WalletFailure.classify(closed))
        wallet.deleteLocalData()
        wallet.deleteLocalData()
        assertEquals(2, deletionAttempts)
    }

    @Test
    fun cancelledBatchKeyCreationCleansUpEvenWhenProviderReturnsAfterCancellation() = runTest {
        val keyStore = InMemoryPolicyAwareWalletKeyStore()
        val didStore = InMemoryDidStore()
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        val existing = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId("existing"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        keyStore.addCrypto2Key(existing)
        var generated = 0
        val wallet = Wallet(
            walletId = "cancel-batch", keyStore = keyStore, didStore = didStore,
            credentialStore = InMemoryCredentialStore(),
            generateAndPersistHolderKey = { _, _ ->
                runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                    KeyId("batch-${generated++}"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                )).also {
                    keyStore.addCrypto2Key(it)
                    currentCoroutineContext().cancel()
                }
            },
        )
        val operation = launch { wallet.createIssuanceHolderKeys(3) }
        operation.join()
        assertTrue(operation.isCancelled)
        assertEquals(1, generated)
        assertEquals(listOf("existing"), keyStore.listKeys().toList().map { it.keyId })
        assertTrue(didStore.listDids().toList().isEmpty())
    }

    @Test
    fun explicitBatchKeyCreationUsesConfiguredPolicyAndCleansUpPartialFailure() = runTest {
        for (failThird in listOf(false, true)) {
            val keyStore = InMemoryPolicyAwareWalletKeyStore()
            val didStore = InMemoryDidStore()
            val policies = mutableListOf<KeyUseAuthorizationPolicy>()
            var generated = 0
            val wallet = Wallet(
                walletId = "batch-keys", keyStore = keyStore, didStore = didStore,
                credentialStore = InMemoryCredentialStore(),
                generateAndPersistHolderKey = { _, policy ->
                    if (failThird && generated == 2) error("Third key generation failed")
                    policies += policy
                    CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
                        GenerateSoftwareKeyRequest(KeyId("batch-${generated++}"), KeySpec.Ec(EcCurve.P256),
                            setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
                    ).also { keyStore.addCrypto2Key(it) }
                },
            )
            if (failThird) {
                assertFailsWith<IllegalStateException> { wallet.createIssuanceHolderKeys(3, didMethod = "key") }
                assertTrue(keyStore.listKeys().toList().isEmpty())
                assertTrue(didStore.listDids().toList().isEmpty())
            } else {
                val created = wallet.createIssuanceHolderKeys(5, didMethod = "key", keyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None)
                assertEquals(5, created.map { it.keyId }.distinct().size)
                assertEquals(5, didStore.listDids().toList().size)
                assertTrue(policies.all { it == KeyUseAuthorizationPolicy.None })
            }
        }
    }



    @Test
    fun presentationErrorCodesMatchOAuthAndOpenId4VpValues() {
        assertEquals(
            listOf(
                "access_denied",
                "invalid_request",
                "invalid_client",
                "invalid_scope",
                "unauthorized_client",
                "unsupported_response_type",
                "server_error",
                "temporarily_unavailable",
                "vp_formats_not_supported",
                "invalid_request_uri_method",
                "invalid_transaction_data",
                "wallet_unavailable",
            ),
            PresentationErrorCode.entries.map { it.errorCode },
        )
    }

    @Test
    fun walletConfigurationUsesStableDefaults() {
        val config = WalletConfiguration()
        assertEquals("default", config.walletId)
        for (id in listOf(" ", "two/accounts", "two\\accounts", "account\u0000other")) {
            assertFailsWith<IllegalArgumentException> { config.copy(walletId = id) }
        }
        assertNull(config.issuance.attestation)
        assertNull(config.issuance.walletProvider)
        assertNull(config.issuance.metadataTrustResolver)
        assertEquals(platformPreferredLocales(), config.preferredLocales)
        assertTrue(config.copy(preferredLocales = emptyList()).preferredLocales.isEmpty())
        assertTrue(config.presentation.transactionDataProfiles.isEmpty())
        assertTrue(config.presentation.paymentCredentialIssuers.isEmpty())
        assertNull(config.presentation.verifierTrust.x509TrustAnchors)
        assertIs<DatabaseKeySource.Managed>(config.persistence.databaseKeySource)
        assertEquals(null, config.persistence.credentialStore)
        assertEquals(null, config.persistence.didStore)
    }

    @Test
    fun authenticatedInvalidRequestRetainsBothFailuresWhenResponseChannelIsUnusable() = runTest {
        val verifierKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("validation-verifier"), spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            ),
        )
        val publicKey = Jwk.parse(requireNotNull(verifierKey.capabilities.publicKeyExporter)
            .exportPublicKey().toPublicJwk(verifierKey.spec))
        val wallet = walletWithTrust(ClientIdTrustConfiguration(preRegisteredClients = mapOf(
            "verifier2" to ClientMetadata(jwks = ClientMetadata.Jwks(listOf(publicKey))),
        )))
        val jwt = CompactJws.sign(
            buildJsonObject {
                put("client_id", "verifier2")
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
                put("response_type", "vp_token")
                put("response_mode", "fragment")
            }.toString().encodeToByteArray(),
            key = verifierKey, algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject { put("typ", "oauth-authz-req+jwt") },
        )
        val url = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", jwt)
        }.buildString()
        val failure = assertFailsWith<UnsafePresentationErrorResponseException> {
            wallet.previewPresentation(url)
        }
        assertEquals("invalid_request", failure.error.code.code)
        assertEquals("Authorization Request nonce is required", failure.error.message)
        assertEquals(
            "Authorization Request redirect_uri is required; an error response cannot be sent safely",
            failure.responseSafetyFailure.message,
        )
    }

    @Test
    fun defaultTrustConfigurationRejectsUnknownPreRegisteredVerifier() = runTest {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        val requestUrl = preRegisteredRequestUrl(verifierKey)
        val wallet = Wallet(
            walletId = "default-trust-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "unused-key", keyType = "Ed25519")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:unused", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(),

        )

        val failure = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            wallet.previewPresentation(requestUrl)
        }

        assertEquals(ClientIdError.PreRegisteredClientNotFound("verifier2"), failure.clientIdError)
    }

    @Test
    fun explicitTrustConfigurationAuthenticatesPreRegisteredVerifier() = runTest {
        val verifierKey = JWKKey.generate(KeyType.Ed25519)
        for (clientId in listOf("verifier2", "https://verifier.example/registered")) {
            val requestUrl = preRegisteredRequestUrl(verifierKey, clientId)
            val wallet = walletWithTrust(
                ClientIdTrustConfiguration(
                    preRegisteredClients = mapOf(
                        clientId to ClientMetadata(
                            clientName = "Registered verifier",
                            jwks = ClientMetadata.Jwks(
                                listOf(
                                    JsonObject(
                                        verifierKey.getPublicKey().exportJWKObject() +
                                            ("kid" to JsonPrimitive(verifierKey.getKeyId())),
                                    ),
                                ),
                            ),
                        )
                    ),
                )
            )

            val preview = assertIs<PresentationPreviewResult.Invalid>(
                wallet.previewPresentation(requestUrl)
            )

            assertEquals(clientId, preview.request.clientId)
            assertEquals("Registered verifier", preview.request.verifierMetadata?.display?.name)
            assertEquals(true, preview.request.verifierMetadata?.fromRegistration)
            assertEquals(PresentationErrorCode.invalidRequest, preview.errorCode)
            val authentication = assertIs<PresentationRequestAuthentication.Authenticated>(
                preview.request.requestAuthentication,
            )
            assertEquals(Url(requestUrl).parameters["request"], authentication.compactRequestObject)
            assertEquals("EdDSA", authentication.algorithm)
            assertEquals(verifierKey.getKeyId(), authentication.keyId)
            assertEquals(ClientIdentificationMethod.PRE_REGISTERED, authentication.clientIdentificationMethod)
            assertFalse(authentication.compactRequestObject in authentication.toString())
            assertFalse(assertNotNull(authentication.keyId) in authentication.toString())
            assertFalse(clientId in preview.request.toString())
            assertFalse(preview.request.responseUri in preview.request.toString())
        }
    }

    @Test
    fun unsupportedAuthenticatedClientIdFailsClosed() {
        val destination = "https://verifier.example/callback"
        for (client in listOf(
            Unsupported(prefix = "unsupported", rawValue = "unsupported:verifier"),
            RedirectUri(Url(destination), "redirect_uri:$destination"),
            OpenIdFederation(destination, "openid_federation:$destination"),
        )) {
            val resolved = ResolvedAuthorizationRequest.AuthenticatedRequestObject(
                authorizationRequest = AuthorizationRequest(clientId = client.rawValue),
                requestObject = "header.payload.signature",
                authentication = RequestObjectAuthentication(clientId = client, algorithm = "ES256", keyId = null),
            )
            assertFailsWith<IllegalStateException> { resolved.toPresentationRequestAuthentication() }
        }
    }

    @Test
    fun configurationCapturesSelectionsAndTrustAcrossDerivation() {
        val profile = TransactionDataProfile("example.transaction", "{}")
        val profiles = mutableListOf(profile)
        val redirects = mutableListOf("https://verifier.example/response")
        val clients = mutableMapOf("registered" to ClientMetadata(redirectUris = redirects))
        val registry = ClientIdX509TrustRegistry(
            evaluator = { error("Reading configuration must not evaluate verifier trust") },
            requireAuthenticatedSource = true,
        )
        val locales = mutableListOf("de-AT")
        val original = WalletConfiguration(
            presentation = PresentationConfiguration(
                verifierTrust = ClientIdTrustConfiguration(preRegisteredClients = clients, x509TrustRegistry = registry),
                transactionDataProfiles = profiles,
            ),
            preferredLocales = locales,
        )
        val derived = original.copy(walletId = "second")
        profiles.clear()
        redirects.clear()
        clients.clear()
        locales.clear()

        assertSame(registry, derived.presentation.verifierTrust.x509TrustRegistry)
        assertEquals(listOf("de-AT"), derived.preferredLocales)
        assertSame(profile, original.presentation.transactionDataProfiles.single())
        assertEquals(setOf("example.transaction"), derived.presentation.transactionRegistry.types)
        assertEquals(listOf("https://verifier.example/response"), derived.presentation.verifierTrust.preRegisteredClients["registered"]?.redirectUris)
        val replacement = original.copy(presentation = PresentationConfiguration(transactionDataProfiles = listOf(
            TransactionDataProfile(profile.type, "{}", "Replacement"),
        )))
        assertEquals("Replacement", replacement.presentation.transactionDataProfiles.single().displayName)
        assertEquals("example.transaction", original.presentation.transactionDataProfiles.single().displayName)
    }

    @Test
    fun rejectsAmbiguousProfilesAndInvalidEndpointsDuringConstructionOrCopy() {
        val profile = TransactionDataProfile("example.transaction", "{}")
        assertFailsWith<IllegalArgumentException> { PresentationConfiguration(transactionDataProfiles = listOf(profile, profile)) }
        assertFailsWith<IllegalArgumentException> {
            PresentationConfiguration(transactionDataProfiles = listOf(TransactionDataProfile(TransactionDataProfile.payment().type, "{}")))
        }
        val valid = WalletConfiguration(
            issuance = IssuanceConfiguration(attestation = WalletAttestationConfig("https://issuer.example", "attest", "sentinel")),
        )
        assertFailsWith<IllegalArgumentException> { valid.copy(walletId = " ") }
        assertFailsWith<IllegalArgumentException> { valid.copy(issuance = valid.issuance.copy(attestation = valid.issuance.attestation!!.copy(baseUrl = "relative"))) }
        assertFailsWith<IllegalArgumentException> { valid.copy(issuance = valid.issuance.copy(attestation = valid.issuance.attestation!!.copy(baseUrl = "https://issuer.example:99999"))) }
        assertFailsWith<IllegalArgumentException> { valid.copy(issuance = valid.issuance.copy(attestation = valid.issuance.attestation!!.copy(attesterPath = "tenant?query"))) }
        assertFailsWith<IllegalArgumentException> { valid.copy(issuance = valid.issuance.copy(attestation = valid.issuance.attestation!!.copy(hostHeader = "bad host"))) }
        assertFalse("sentinel" in valid.issuance.attestation.toString())
        val provider = WalletProviderConfig("https://provider.example", "org.service")
        assertEquals("WalletProviderConfig(composition=WalletInstanceAndKey)", provider.toString())
    }

    @Test
    fun persistenceCanCombineProvidedDatabaseKeyWithCredentialAndDidStoreOverrides() {
        val didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap())))
        val credentialStore = RecordingCredentialStore()
        val databaseKeyProvider = RecordingDatabaseKeyProvider()

        val persistence = WalletPersistence(
            databaseKeySource = DatabaseKeySource.Provided(databaseKeyProvider),
            credentialStore = { credentialStore },
            didStore = { didStore },
        )

        assertSame(databaseKeyProvider, assertIs<DatabaseKeySource.Provided>(persistence.databaseKeySource).provider)
        assertSame(credentialStore, persistence.credentialStore?.invoke("primary"))
        assertSame(didStore, persistence.didStore?.invoke("primary"))
    }

    @Test
    fun deleteWalletRemovesEntriesFromActiveStores() = runTest {
        val keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1"))
        val didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap())))
        val credentialStore = RecordingCredentialStore()
        val issuanceSessionStore = RecordingIssuanceSessionStore(
            WalletIssuanceSessionRecord(
                id = "active:session-1",
                sessionId = "session-1",
                kind = WalletIssuanceSessionRecordKind.ACTIVE_SESSION,
                payload = "<encrypted>",
                updatedAtEpochMilliseconds = 1L,
            ),
            WalletIssuanceSessionRecord(
                id = "deferred:credential-1",
                sessionId = "session-1",
                kind = WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL,
                payload = "<encrypted>",
                updatedAtEpochMilliseconds = 2L,
            ),
        )
        val wallet = Wallet(
            walletId = "custom-wallet",
            keyStore = keyStore,
            didStore = didStore,
            credentialStore = credentialStore,
            issuanceSessionStore = issuanceSessionStore,

        )

        wallet.deleteLocalData()

        assertEquals(listOf("custom-key"), keyStore.removedKeyIds)
        assertEquals(listOf("did:key:custom"), didStore.removedDids)
        assertEquals(emptyList(), credentialStore.removedCredentialIds)
        assertTrue(issuanceSessionStore.records.isEmpty())
        assertFailsWith<IllegalStateException> {
            wallet.startIssuance(IssuanceRequest(
                offer = CredentialOfferInput.InlineJson(preAuthorizedOfferJson()),
            ))
        }
    }

    @Test
    fun walletKeyTypeMapsToInternalKeySpec() {
        assertEquals(KeySpec.Edwards(EdwardsCurve.ED25519), WalletKeyType.Ed25519.toKeySpec())
        assertEquals(KeySpec.Ec(EcCurve.SECP256K1), WalletKeyType.secp256k1.toKeySpec())
        assertEquals(KeySpec.Ec(EcCurve.P256), WalletKeyType.secp256r1.toKeySpec())
        assertEquals(KeySpec.Ec(EcCurve.P384), WalletKeyType.secp384r1.toKeySpec())
        assertEquals(KeySpec.Ec(EcCurve.P521), WalletKeyType.secp521r1.toKeySpec())
        assertEquals(KeySpec.Rsa(2048), WalletKeyType.RSA.toKeySpec())
        assertEquals(KeySpec.Rsa(3072), WalletKeyType.RSA3072.toKeySpec())
        assertEquals(KeySpec.Rsa(4096), WalletKeyType.RSA4096.toKeySpec())
    }

    @Test
    fun walletSessionEventsMapExhaustivelyToWalletEvents() {
        assertEquals(WalletEvent.entries.toSet(), WalletSessionEvent.entries.mapNotNull { event ->
            event.toWalletEvent()?.also { assertEquals(event.name, it.identifier) }
        }.toSet())

        assertEquals(WalletEventPhase.Issuance, WalletEvent.IssuanceOfferResolved.phase)
        assertEquals(WalletEventStatus.Progress, WalletEvent.IssuanceOfferResolved.status)
        assertEquals(WalletEventPhase.Presentation, WalletEvent.PresentationCompleted.phase)
        assertEquals(WalletEventStatus.Completed, WalletEvent.PresentationCompleted.status)
        assertEquals(WalletEventStatus.Failed, WalletEvent.IssuanceFailed.status)
    }

    @Test
    fun presentationCredentialRequirementsRejectEmptyCombinations() {
        assertFailsWith<IllegalArgumentException> {
            PresentationCredentialRequirement(emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            PresentationCredentialRequirement(listOf(emptyList()))
        }
        assertFailsWith<IllegalArgumentException> {
            PresentationCredentialRequirement(listOf(listOf(" ")))
        }
    }

    @Test
    fun presentationOutputModelsRejectMissingCredentialQueryIds() {
        assertFailsWith<IllegalArgumentException> {
            PresentationCredentialOption(
                queryId = " ",
                credential = CredentialSummary(
                    id = "credential-1",
                    format = "vc+sd-jwt",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            presentationTransactionData(credentialQueryIds = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            presentationTransactionData(credentialQueryIds = listOf(" "))
        }
    }

    @Test
    fun presentationRequestInfoRequiresClientIdAndNonce() {
        assertFailsWith<IllegalArgumentException> {
            presentationRequestInfo(clientId = " ")
        }
        assertFailsWith<IllegalArgumentException> {
            presentationRequestInfo(nonce = " ")
        }
    }

    @Test
    fun presentationRequestContextRequiresClientIdButAllowsMissingNonce() {
        assertFailsWith<IllegalArgumentException> {
            PartialPresentationRequest(
                clientId = " ",
                verifierMetadata = null,
                requestAuthentication = PresentationRequestAuthentication.Unauthenticated,
                responseUri = "https://verifier.example/response",
                state = null,
                nonce = null,
                responseEncryption = PresentationResponseEncryption.NotRequired,
            )
        }

        val context = PartialPresentationRequest(
            clientId = "https://verifier.example",
            verifierMetadata = null,
            requestAuthentication = PresentationRequestAuthentication.Unauthenticated,
            responseUri = "https://verifier.example/response",
            state = null,
            nonce = null,
            responseEncryption = PresentationResponseEncryption.NotRequired,
        )
        assertEquals("https://verifier.example", context.clientId)
        assertEquals(null, context.nonce)
    }

    @Test
    fun presentationDisclosuresRejectImpossibleSelectableStates() {
        assertFailsWith<IllegalArgumentException> {
            presentationDisclosure(selectivelyDisclosable = false, required = false, selectable = true)
        }
        assertFailsWith<IllegalArgumentException> {
            presentationDisclosure(selectivelyDisclosable = true, required = true, selectable = true)
        }
    }

    @Test
    fun presentationResultCarriesVerifierResponseAsJsonString() {
        val result = WalletPresentResult(
            transmissionSuccess = true,
            httpStatus = 200,
            verifierResponse = buildJsonObject { put("accepted", true) },
            redirectTo = "wallet://return",
        ).toPresentationResult()
        assertIs<PresentationResult.Acknowledged>(result)

        assertEquals("""{"accepted":true}""", result.verifierResponseJson)
        assertEquals("wallet://return", result.redirectUrl)
    }

    @Test
    fun presentationResultPreservesFrontChannelResponseArtifacts() {
        val responseUrl = WalletPresentResult(getUrl = "https://verifier.example/callback?error=access_denied")
            .toPresentationResult()
        val formPost = WalletPresentResult(formPostHtml = "<form></form>").toPresentationResult()

        assertEquals(
            PresentationResult.OpenUrl(
                "https://verifier.example/callback?error=access_denied"
            ),
            responseUrl,
        )
        assertEquals(PresentationResult.SubmitForm("<form></form>"), formPost)
    }

    @Test
    fun presentationResultHonorsExplicitFailedTransmission() {
        assertEquals(PresentationResult.Unconfirmed(null), WalletPresentResult(transmissionSuccess = false).toPresentationResult())
        assertEquals(PresentationResult.Unconfirmed(200), WalletPresentResult(transmissionSuccess = false, httpStatus = 200).toPresentationResult())
        val result = WalletPresentResult(
            transmissionSuccess = false,
            httpStatus = 500,
            verifierResponse = buildJsonObject { put("error", "server_error") },
        ).toPresentationResult()

        assertEquals(
            PresentationResult.HttpError(500, """{"error":"server_error"}"""),
            result,
        )
    }

    @Test
    fun presentationResultRejectsIncompatibleCoreArtifacts() {
        assertFailsWith<IllegalArgumentException> {
            WalletPresentResult(
                getUrl = "https://verifier.example/callback",
                formPostHtml = "<form></form>",
            ).toPresentationResult()
        }
        assertFailsWith<IllegalArgumentException> {
            WalletPresentResult(transmissionSuccess = true).toPresentationResult()
        }
    }

    @Test
    fun credentialsExposeStoredCredentialDataAsJsonString() = runTest {
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "credential-1",
                credential = SdJwtCredential(
                    dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
                    credentialData = buildJsonObject {
                        put("given_name", "Ada")
                    },
                    issuer = "https://issuer.example",
                    subject = "did:key:subject",
                    signature = null,
                    signed = null,
                ),
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "custom-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

        )

        val credential = wallet.credentials().single()

        assertEquals("credential-1", credential.id)
        assertEquals("dc+sd-jwt", credential.format)
        assertEquals("https://issuer.example", credential.issuer)
        assertEquals("did:key:subject", credential.subject)
        assertEquals("PID", credential.label)
        assertEquals("""{"given_name":"Ada"}""", credential.credentialDataJson)
    }

    @Test
    fun credentialsExposeResolvedSdJwtClaimsWhenDisclosuresAreAvailable() = runTest {
        val (_, parsedCredential) = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2)
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "credential-sd-jwt",
                credential = parsedCredential,
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "custom-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

        )

        val displayData = displayJson.parseToJsonElement(wallet.credentials().single().credentialDataJson).jsonObject

        assertEquals("Inga", displayData["given_name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Silverstone", displayData["family_name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("1991-11-06", displayData["birthdate"]?.jsonPrimitive?.contentOrNull)
        assertFalse(displayData.containsKey("_sd"), "resolved SD-JWT display data should not expose digest commitments as the primary content")
    }

    @Test
    fun presentationRequestOmitsVerifierAndSessionDataFromDiagnostics() {
        val request = presentationRequestInfo().copy(state = "private-state")
        val diagnostic = request.toString()
        assertFalse(request.clientId in diagnostic)
        assertFalse(request.responseUri in diagnostic)
        assertFalse(request.nonce in diagnostic)
        assertFalse("private-state" in diagnostic)
    }

    @Test
    fun mdocIdentityRegistrationPreservesOpaqueIdsWithoutDisplayOrClaimData() = runTest {
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "mdl-1",
                credential = MdocsCredential(
                    credentialData = buildJsonObject {
                        put("org.iso.18013.5.1", buildJsonObject { put("given_name", "Ada") })
                    },
                    signed = null,
                    docType = "org.iso.18013.5.1.mDL",
                ),
                label = "My driving licence",
            ),
            StoredCredential(
                id = "pid-1",
                credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
            ),
        )
        suspend fun records(projection: RegistryProjection, walletId: String = "projection-wallet"):
            Pair<String, List<RegistryEntry>> {
            val registry = RecordingMetadataRegistry()
            Wallet(
                walletId = walletId,
                keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
                didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
                credentialStore = credentialStore,
                credentialRegistry = registry,
                registrationProjection = projection,
            ).refreshDigitalCredentialRegistration()
            return registry.replacements.single()
        }

        val full = records(RegistryProjection.Full)
        val minimal = records(RegistryProjection.MdocIdentity)
        assertEquals(2, full.second.size)
        val fullMdoc = full.second.single { it.format == DigitalCredentialFormat.MDOC }
        assertTrue(fullMdoc.fields.isNotEmpty())
        assertEquals(full.first, minimal.first)
        assertEquals(
            fullMdoc.copy(
                registryEntryId = "dc-A-bY3UAfwF68v8gbeKvUxpyYMWmpqfOT",
                fields = emptyList(),
                display = RegistryEntryDisplay(""),
            ),
            minimal.second.single(),
        )
        assertEquals(minimal, records(RegistryProjection.MdocIdentity))
        assertFalse(minimal.second.single().registryEntryId.contains("mdl-1"))
        assertFalse(
            minimal.second.single().registryEntryId ==
                records(RegistryProjection.MdocIdentity, "other-wallet").second.single().registryEntryId,
        )
    }

    @Test
    fun statusSelectionRequiresPresentIdsAndCollapsesDuplicates() = runTest {
        val store = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
        val wallet = Wallet("status-selection", InMemoryPolicyAwareWalletKeyStore(), InMemoryDidStore(), store)
        try {
            assertFailsWith<IllegalArgumentException> { wallet.refreshCredentialStatuses(emptyList()) }
            assertFailsWith<IllegalArgumentException> { wallet.refreshCredentialStatuses(listOf("mdl-1", "missing")) }
            val selected = wallet.refreshCredentialStatuses(listOf("mdl-1", "mdl-1")).single()
            assertEquals("mdl-1", selected.reference.credentialId)
            assertEquals(selected, wallet.refreshCredentialStatuses().single())
        } finally { wallet.close() }
    }

    @Test
    fun statusObservationPropagatesReadFailureAndCanRestartAfterUnlock() = runTest {
        val backing = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
        var locked = true
        val store = object : WalletCredentialStore by backing {
            override suspend fun listCredentials(): Flow<StoredCredential> {
                if (locked) throw IllegalStateException("Store locked")
                return backing.listCredentials()
            }
        }
        val wallet = Wallet("status-access", InMemoryPolicyAwareWalletKeyStore(), InMemoryDidStore(), store)
        try {
            val failure = assertFailsWith<IllegalStateException> { wallet.credentialStatuses.toList() }
            assertEquals("Store locked", failure.message)
            locked = false
            assertEquals("mdl-1", wallet.credentialStatuses.first().credentials.single().reference.credentialId)
        } finally { wallet.close() }
    }

    @Test
    fun interruptedDeletionCanReconcileWithoutDeletingAReplacement() = runTest {
        for (duringPublish in listOf(true, false)) {
            val entered = CompletableDeferred<Unit>()
            suspend fun interrupt() {
                if (entered.complete(Unit)) awaitCancellation()
            }
            val published = RecordingMetadataRegistry()
            val registry = object : CredentialRegistry by published {
                override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult {
                    if (duringPublish) interrupt()
                    return published.replace(registryId, records)
                }
            }
            val store = InMemoryCredentialStore().also { it.addCredential(registryMdoc("Ada")) }
            val wallet = Wallet(walletId = "interrupted-delete", keyStore = InMemoryPolicyAwareWalletKeyStore(),
                didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = registry,
                onDigitalCredentialRegistryChanged = { if (!duringPublish) interrupt() })
            try {
                val deletion = async { wallet.deleteCredential("mdl-1") }
                entered.await()
                deletion.cancelAndJoin()
                assertNull(wallet.credentialWithStatus("mdl-1"))
                assertTrue(wallet.credentialStatusSnapshot().credentials.isEmpty())
                assertFalse(wallet.deleteCredential("missing"))
                assertTrue(published.replacements.last().second.isEmpty())
                store.addCredential(registryMdoc("Grace"))
                assertEquals(1, wallet.refreshDigitalCredentialRegistration().entryCount)
                assertNotNull(wallet.credentialWithStatus("mdl-1"))
            } finally { wallet.close() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun overlappingRefreshAndDeletionPublishCurrentSnapshotsInOrder() = runTest {
        val gate = CompletableDeferred<Unit>()
        val published = RecordingMetadataRegistry()
        var calls = 0
        val registry = object : CredentialRegistry by published {
            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult {
                if (++calls == 1) gate.await()
                return published.replace(registryId, records)
            }
        }
        val store = InMemoryCredentialStore().also { it.addCredential(StoredCredential(id = "pid-1",
            credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second)) }
        val wallet = Wallet(walletId = "ordered-registration", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = registry)
        val first = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        val deletion = async { wallet.deleteCredential("pid-1") }
        val next = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        assertNull(store.getCredential("pid-1"))
        assertEquals(1, calls)
        gate.complete(Unit)
        first.await()
        assertTrue(deletion.await())
        assertEquals(0, next.await().entryCount)
        assertEquals(listOf(1, 0, 0), published.replacements.map { it.second.size })
        assertEquals(0, wallet.digitalCredentialRegistration.value?.entryCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun completedReplacementRemainsObservableWhenCancellationPrecedesCreation() = runTest {
        val gate = CompletableDeferred<Unit>()
        val published = RecordingMetadataRegistry()
        var calls = 0
        var creationCalls = 0
        val registry = object : CredentialRegistry by published {
            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult {
                if (++calls == 1) withContext(NonCancellable) { gate.await() }
                return published.replace(registryId, records)
            }
            override suspend fun registerCreationOptions(): CredentialRegistrationResult {
                creationCalls++
                return CredentialRegistrationResult.Applied(1)
            }
        }
        val wallet = Wallet(walletId = "cancelled-registration", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = RecordingCredentialStore(), credentialRegistry = registry)
        val first = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        first.cancel()
        gate.complete(Unit)
        first.join()
        assertTrue(first.isCancelled)
        assertEquals(CredentialRegistrationResult.Applied(0), wallet.digitalCredentialRegistration.value)
        assertEquals(0, creationCalls)
        wallet.deleteLocalData()
        assertEquals(0, wallet.digitalCredentialRegistration.value?.entryCount)
    }

    @Test
    fun cancellationKeepsTheLastCompletedPresentationReplacement() = runTest {
        val creating = CompletableDeferred<Unit>()
        val replacing = CompletableDeferred<Unit>()
        val published = RecordingMetadataRegistry()
        val registry = object : CredentialRegistry by published {
            override suspend fun replace(
                registryId: String,
                records: List<RegistryEntry>,
            ): CredentialRegistrationResult {
                if (creating.isCompleted) {
                    replacing.complete(Unit)
                    awaitCancellation()
                }
                return published.replace(registryId, records)
            }

            override suspend fun registerCreationOptions(): CredentialRegistrationResult {
                creating.complete(Unit)
                awaitCancellation()
            }
        }
        val wallet = Wallet(
            walletId = "registration-cancellation",
            keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(),
            credentialStore = RecordingCredentialStore(),
            credentialRegistry = registry,
        )
        val first = launch { wallet.refreshDigitalCredentialRegistration() }
        creating.await()
        val expected = CredentialRegistrationResult.Applied(0)
        assertEquals(expected, wallet.digitalCredentialRegistration.value)
        first.cancelAndJoin()
        assertEquals(expected, wallet.digitalCredentialRegistration.value)

        val next = launch { wallet.refreshDigitalCredentialRegistration() }
        replacing.await()
        next.cancelAndJoin()
        assertEquals(1, published.replacements.size)
        assertEquals(expected, wallet.digitalCredentialRegistration.value)
        wallet.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationWhileReadingTheSnapshotPreventsPlatformPublication() = runTest {
        val gate = CompletableDeferred<Unit>()
        val registry = RecordingMetadataRegistry()
        val store = object : WalletCredentialStore by RecordingCredentialStore() {
            override suspend fun listCredentials(): Flow<StoredCredential> {
                withContext(NonCancellable) { gate.await() }
                return emptyList<StoredCredential>().asFlow()
            }
        }
        val wallet = Wallet(walletId = "cancelled-snapshot", keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(), credentialStore = store, credentialRegistry = registry)
        val refresh = async { wallet.refreshDigitalCredentialRegistration() }
        runCurrent()
        refresh.cancel()
        gate.complete(Unit)
        refresh.join()
        assertTrue(registry.replacements.isEmpty())
        assertNull(wallet.digitalCredentialRegistration.value)
    }

    @Test
    fun digitalCredentialRegistryUsesStableOpaqueMetadataAndExcludesSdJwtInfrastructureClaims() = runTest {
        val registry = RecordingMetadataRegistry()
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "credential-sensitive-local-id",
                credential = SdJwtCredential(
                    dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
                    credentialData = buildJsonObject {
                        put("vct", "https://credentials.example/pid")
                        put("iss", "https://issuer.example")
                        put("given_name", "Ada")
                    },
                    issuer = "https://issuer.example",
                    subject = "did:key:subject",
                    signature = null,
                    signed = null,
                ),
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
        )

        wallet.refreshDigitalCredentialRegistration()
        wallet.refreshDigitalCredentialRegistration()

        assertEquals(2, registry.replacements.size)
        assertEquals(registry.replacements[0], registry.replacements[1])
        val record = registry.replacements.last().second.single()
        assertFalse(record.registryEntryId.contains("credential-sensitive-local-id"))
        assertEquals("https://credentials.example/pid", record.type)
        assertEquals(listOf(listOf("given_name")), record.fields.map { it.path })
        assertFalse(record.fields.any { it.path.singleOrNull() == "iss" })
        assertFalse(record.fields.single().selectivelyDisclosable)
        assertNull(record.display.iconPng)
        assertTrue(record.display.cardArt.imageUris.isEmpty())
        assertNull(record.display.cardArt.backgroundColor)
    }

    @Test
    fun digitalCredentialRegistryMarksOnlySdJwtDisclosureLocationsAsSelectable() = runTest {
        val registry = RecordingMetadataRegistry()
        val (_, credential) = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2)
        val sdJwt = assertIs<SdJwtCredential>(credential)
        // The parser leaves this declaration in the resolved claims. The registry must omit it.
        assertTrue(sdJwt.credentialData.containsKey("_sd_alg"))
        val selectivelyDisclosablePaths = requireNotNull(sdJwt.disclosures)
            .mapNotNull { disclosure ->
                disclosure.location?.mapNotNull { component -> component.jsonPrimitive.contentOrNull }
            }
            .toSet()
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "pid-1",
                credential = credential,
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-disclosures-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
        )

        wallet.refreshDigitalCredentialRegistration()

        val fields = registry.replacements.single().second.single().fields
        assertTrue(fields.any { it.selectivelyDisclosable })
        fields.forEach { field ->
            assertEquals(field.path in selectivelyDisclosablePaths, field.selectivelyDisclosable)
        }
        // Every claim this fixture carries beyond the infrastructure claims is disclosable, so the
        // presence of a non-disclosable field would mean an infrastructure claim leaked through.
        assertEquals(
            setOf(listOf("sub"), listOf("given_name"), listOf("family_name"), listOf("birthdate")),
            fields.map { it.path }.toSet(),
        )
    }

    @Test
    fun digitalCredentialRegistryMarksArrayDisclosuresAtTheirContainingClaimPath() = runTest {
        val registry = RecordingMetadataRegistry()
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "pid-1",
                credential = SdJwtCredential(
                    dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
                    credentialData = buildJsonObject {
                        put("vct", "https://credentials.example/pid")
                        put("given_name", "Ada")
                        put("nationalities", buildJsonArray { add(JsonPrimitive("AT")) })
                    },
                    disclosures = listOf(
                        SdJwtSelectiveDisclosure(
                            salt = "c2FsdA",
                            name = null,
                            value = JsonPrimitive("AT"),
                            location = listOf(JsonPrimitive("nationalities"), JsonPrimitive(0)),
                        ),
                    ),
                    // A disclosable array element is carried as `{"...": digest}` inside the array
                    // rather than in an `_sd` array, so no `disclosables` entry describes it.
                    disclosables = emptyMap(),
                    originalCredentialData = buildJsonObject {
                        put("vct", "https://credentials.example/pid")
                        put("given_name", "Ada")
                        put("nationalities", buildJsonArray {
                            add(buildJsonObject { put("...", "kGVzdGRpZ2VzdA") })
                        })
                    },
                    issuer = "https://issuer.example",
                    subject = "did:key:subject",
                    signature = null,
                    signed = null,
                ),
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-array-disclosure-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
        )

        wallet.refreshDigitalCredentialRegistration()

        // The array is registered as one leaf, so an index-addressed disclosure must mark that leaf
        // rather than a shortened path that matches nothing.
        val fields = registry.replacements.single().second.single().fields
        assertEquals(
            mapOf(listOf("given_name") to false, listOf("nationalities") to true),
            fields.associate { it.path to it.selectivelyDisclosable },
        )
    }

    @Test
    fun digitalCredentialRegistryKeepsStructuredMdocElementsAtNamespaceElementPaths() = runTest {
        val registry = RecordingMetadataRegistry()
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "mdl-1",
                credential = MdocsCredential(
                    credentialData = buildJsonObject {
                        put("org.iso.18013.5.1", buildJsonObject {
                            put("given_name", "Ada")
                            put("driving_privileges", buildJsonArray {
                                add(buildJsonObject {
                                    put("vehicle_category_code", "B")
                                })
                            })
                        })
                    },
                    signed = null,
                    docType = "org.iso.18013.5.1.mDL",
                ),
                label = "mDL",
            )
        )
        val wallet = Wallet(
            walletId = "mdoc-registry-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
        )

        wallet.refreshDigitalCredentialRegistration()

        val fields = registry.replacements.single().second.single().fields
        assertEquals(
            listOf(
                listOf("org.iso.18013.5.1", "given_name"),
                listOf("org.iso.18013.5.1", "driving_privileges"),
            ),
            fields.map { it.path },
        )
        assertTrue(fields.all { it.path.size == 2 })
    }

    @Test
    fun failedRegistrySynchronizationIsReportedWithoutFailingTheCommittedWalletOperation() = runTest {
        val registry = FailingMetadataRegistry(IllegalStateException("Credential Manager rejected the registry"))
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "pid-1",
                credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-failure-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
        )

        // The store removed the credential, so the deletion stands even though the projection of it did not.
        assertTrue(wallet.deleteCredential("pid-1"))
        assertEquals(listOf("pid-1"), credentialStore.removedCredentialIds)
        val reported = assertNotNull(wallet.digitalCredentialRegistration.value)
        assertFalse(reported.available)
        assertEquals("The platform could not register the stored credentials.", reported.reason)

        // Retrying re-publishes current wallet state rather than requiring another wallet operation.
        val retried = wallet.refreshDigitalCredentialRegistration()
        assertFalse(retried.available)
        assertEquals(2, registry.replaceCalls)
    }

    /**
     * The issuance counterpart of the deletion case above: a registry that rejects the projection must
     * not turn a stored credential into [WalletIssuanceOutcome.Failed], leaving the wallet holding a
     * credential the application was told it never received.
     */
    @Test
    fun failedRegistrySynchronizationDoesNotTurnStoredIssuanceIntoFailedIssuance() = runTest {
        val registry = FailingMetadataRegistry(IllegalStateException("Credential Manager rejected the registry"))
        val credentialStore = InMemoryCredentialStore()
        val wallet = issuanceWallet("issuance-registry-failure-wallet", mockIssuer(), credentialStore, registry)

        val session = wallet.startIssuance(
            IssuanceRequest(
                offer = CredentialOfferInput.Uri(preAuthorizedOfferUrl()),
            )
        )
        val outcome = assertIs<WalletIssuanceOutcome.Stored>((session as IssuanceSession.PreAuthorized).accept(clientId = "eudiw-abca"))

        // The credential is in the wallet and reported as issued, both of which the registry cannot revoke.
        val storedId = outcome.credentialIds.single()
        assertNotNull(credentialStore.getCredential(storedId))
        assertEquals(listOf(storedId), wallet.credentials().map { it.id })

        // The projection failure is observable, but only where a stale projection is reported.
        assertEquals(1, registry.replaceCalls)
        val reported = assertNotNull(wallet.digitalCredentialRegistration.value)
        assertFalse(reported.available)
        assertEquals("The platform could not register the stored credentials.", reported.reason)
    }

    @Test
    fun preAuthorizedIssuanceStoresAndNotifiesForUriAndInlineOffers() = runTest {
        val offers = listOf(
            CredentialOfferInput.Uri(preAuthorizedOfferUrl()),
            CredentialOfferInput.InlineJson(preAuthorizedOfferJson()),
        )
        for (offer in offers) {
            val notifications = mutableListOf<String>()
            val wallet = issuanceWallet("issuance-wallet", mockIssuer(notifications))
            try {
                val session = wallet.startIssuance(IssuanceRequest(offer = offer))
                assertEquals(WalletIssuanceGrant.PRE_AUTHORIZED_CODE, session.offer.grant)
                val result = assertIs<IssuanceSession.PreAuthorized>(session).accept(clientId = "eudiw-abca")
                val stored = assertIs<WalletIssuanceOutcome.Stored>(result)
                assertEquals(listOf(wallet.credentials().single().id), stored.credentialIds)
                assertEquals(listOf("credential_accepted"), notifications)
            } finally {
                wallet.close()
            }
        }
    }

    @Test
    fun optionalNotificationNeverPromptsForProtectedDpopSigning() = runTest {
        for (policy in listOf(KeyUseAuthorizationPolicy.BiometricCurrentSet, KeyUseAuthorizationPolicy.None)) {
            val notifications = mutableListOf<String>()
            var signatures = 0
            val wallet = issuanceWallet("dpop", mockIssuer(notifications, dpop = true), policy = policy, onSign = { signatures++ })
            try {
                val session = wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(preAuthorizedOfferUrl())))
                val outcome = assertIs<IssuanceSession.PreAuthorized>(session).accept(clientId = "eudiw-abca")
                val stored = assertIs<WalletIssuanceOutcome.Stored>(outcome)
                assertEquals(listOf(wallet.credentials().single().id), stored.credentialIds)
                // Token and credential DPoP are required. This issuer requests no holder proof.
                val interactive = policy != KeyUseAuthorizationPolicy.None
                assertEquals(if (interactive) 2 else 3, signatures)
                assertEquals(if (interactive) emptyList() else listOf("credential_accepted"), notifications)
            } finally {
                wallet.close()
            }
        }
    }

    @Test
    fun issuanceRequestRejectsBlankOffer() {
        assertFailsWith<IllegalArgumentException> {
            CredentialOfferInput.Uri("")
        }
        assertFailsWith<IllegalArgumentException> {
            CredentialOfferInput.InlineJson("   ")
        }
    }

    /**
     * A credential-set change has to *request host reconciliation*, not merely re-publish a projection.
     *
     * On iOS this registry writes a desired state into a shared container, while Apple's
     * `IdentityDocumentProviderRegistrationStore` is writable only by the host app, so a changed
     * projection alone does not make the platform offer the credential.
     */
    @Test
    fun aCredentialSetChangeAsksTheHostToReconcileThePlatformRegistrations() = runTest {
        val registry = RecordingMetadataRegistry()
        val reconciliationRequests = mutableListOf<Int>()
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "pid-1",
                credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-notification-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
            // How many projections had been published when the host was notified, which proves the
            // notification follows the publish rather than racing it.
            onDigitalCredentialRegistryChanged = { reconciliationRequests += registry.replacements.size },
        )

        assertTrue(wallet.deleteCredential("pid-1"))
        assertEquals(listOf(1), reconciliationRequests, "deletion has to ask the host to reconcile, once")

        // The direct retry entry point is not a credential-set change: it is the host's own way of
        // re-publishing, so notifying there would call the host back into itself.
        wallet.refreshDigitalCredentialRegistration()
        assertEquals(listOf(1), reconciliationRequests)
    }

    /**
     * The host is told even when publishing the desired state failed, because an earlier projection may
     * still be pending; and since the credential change is already committed, a host that throws must
     * not turn a completed deletion into a failed one.
     */
    @Test
    fun theHostIsAskedToReconcileEvenWhenPublishingFailedAndItsOwnFailureIsContained() = runTest {
        val registry = FailingMetadataRegistry(IllegalStateException("Registry rejected the projection"))
        var reconciliationRequests = 0
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "pid-1",
                credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
                label = "PID",
            )
        )
        val wallet = Wallet(
            walletId = "registry-notification-failure-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

            credentialRegistry = registry,
            onDigitalCredentialRegistryChanged = {
                reconciliationRequests++
                throw IllegalStateException("IdentityDocumentServices is unavailable")
            },
        )

        assertTrue(wallet.deleteCredential("pid-1"))
        assertEquals(listOf("pid-1"), credentialStore.removedCredentialIds)
        assertEquals(1, reconciliationRequests)
        assertFalse(assertNotNull(wallet.digitalCredentialRegistration.value).available)
    }

    @Test
    fun successfulPresentationRegistrationSurvivesCreationAndNotificationFailures() = runTest {
        val published = RecordingMetadataRegistry()
        val registry = object : CredentialRegistry by published {
            override suspend fun registerCreationOptions(): CredentialRegistrationResult =
                CredentialRegistrationResult.Unavailable("Creation unavailable")
        }
        var notified = false
        val store = InMemoryCredentialStore()
        store.addCredential(StoredCredential(id = "pid-1",
            credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second))
        val wallet = Wallet(
            walletId = "presentation-registration",
            keyStore = InMemoryPolicyAwareWalletKeyStore(),
            didStore = InMemoryDidStore(),
            credentialStore = store,
            credentialRegistry = registry,
            onDigitalCredentialRegistryChanged = {
                notified = true
                error("Host unavailable")
            },
        )
        assertTrue(wallet.deleteCredential("pid-1"))
        assertTrue(notified)
        assertTrue(assertNotNull(wallet.digitalCredentialRegistration.value).available)
        assertEquals(0, wallet.refreshDigitalCredentialRegistration().entryCount)
    }

    @Test
    fun unavailableRegistrySurfacesItsReasonWithoutThrowing() = runTest {
        val registry = FailingMetadataRegistry()
        val wallet = Wallet(
            walletId = "registry-unavailable-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(),

            credentialRegistry = registry,
        )

        val result = wallet.refreshDigitalCredentialRegistration()

        assertFalse(result.available)
        assertEquals("Registry is unavailable", result.reason)
        assertEquals(result, wallet.digitalCredentialRegistration.value)
    }

    @Test
    fun annexCRechecksTheReviewedReaderBeforeAnySignature() = runTest {
        val trusted = ProximityReaderTrustDecision(
            ProximityReaderTrustState.Trusted, ProximityReaderCertificatePathState.Valid, displayName = "Reviewed reader",
        )
        val untrusted = ProximityReaderTrustDecision(ProximityReaderTrustState.ValidButUntrusted)
        val revoked = ProximityReaderTrustDecision(
            ProximityReaderTrustState.Revoked, ProximityReaderCertificatePathState.Valid, ProximityReaderRevocationState.Revoked,
        )
        var decision: ProximityReaderTrustDecision? = trusted
        var signatures = 0
        val wallet = annexCWalletWithMdlAndHolderKey(
            "annex-reader-change",
            AnnexCReaderPolicy.AllowUntrusted { decision ?: error("Trust service unavailable") },
        ) { signatures++ }
        val request = AnnexCRequest(
            wallet.parseAnnexCDeviceRequest(SIGNED_READER_REQUEST), "https://verifier.example",
            rawRequest = AnnexCRawRequest(SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO),
        )
        suspend fun review(): AnnexCSubmission {
            val preview = wallet.previewAnnexCPresentation(request)
            return AnnexCSubmission(
                preview.requestId, preview.verifiedOrigin, SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO,
                listOf(preview.credentialOptions.single().selection),
            )
        }
        for (changed in listOf(untrusted, trusted.copy(displayName = "Different reader"), revoked, null)) {
            val reviewed = review()
            decision = changed
            assertFailsWith<IllegalArgumentException> { wallet.submitAnnexCPresentation(reviewed) }
            decision = trusted
            assertFailsWith<IllegalArgumentException> { wallet.submitAnnexCPresentation(reviewed) }
            assertEquals(0, signatures)
        }
        wallet.submitAnnexCPresentation(review())
        assertEquals(1, signatures)
    }

    @Test
    fun annexCDismissalCancelsAnAdmittedRequestAndSignerFailureRequiresFreshConsent() = runTest {
        var entered = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        var suspendTrust = false
        var attempts = 0
        val wallet = annexCWalletWithMdlAndHolderKey("annex-dismiss", AnnexCReaderPolicy.AllowUntrusted {
            if (suspendTrust) {
                entered.complete(Unit)
                release.await()
            }
            ProximityReaderTrustDecision(ProximityReaderTrustState.ValidButUntrusted)
        }) {
            if (++attempts == 1) error("Lost the signing result")
        }
        suspend fun review(): AnnexCSubmission {
            val preview = wallet.previewAnnexCPresentation(AnnexCRequest(
                wallet.parseAnnexCDeviceRequest(SIGNED_READER_REQUEST), "https://verifier.example",
                rawRequest = AnnexCRawRequest(SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO),
            ))
            return AnnexCSubmission(
                preview.requestId, preview.verifiedOrigin, SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO,
                listOf(preview.credentialOptions.single().selection),
            )
        }

        val dismissed = review()
        suspendTrust = true
        val pending = async { runCatching { wallet.submitAnnexCPresentation(dismissed) } }
        entered.await()
        wallet.discardAnnexCPreview(dismissed.requestId)
        release.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertFailsWith<IllegalStateException> { wallet.submitAnnexCPresentation(dismissed) }
        assertEquals(0, attempts)

        val lost = review()
        assertFails { wallet.submitAnnexCPresentation(lost) }
        assertFailsWith<IllegalArgumentException> { wallet.submitAnnexCPresentation(lost) }
        assertEquals(1, attempts)
        val fresh = review()
        val selected = fresh.selectedCredentialOptions.toMutableList()
        entered = CompletableDeferred()
        release = CompletableDeferred()
        val submitted = async { wallet.submitAnnexCPresentation(fresh.copy(selectedCredentialOptions = selected)) }
        entered.await()
        selected.clear()
        release.complete(Unit)
        submitted.await()
        assertFailsWith<IllegalStateException> { wallet.submitAnnexCPresentation(fresh) }
        assertEquals(2, attempts)
        wallet.close()
    }

    @Test
    @OptIn(ExperimentalUnsignedTypes::class)
    fun annexCExcludesOnlyChoicesThatWouldHideSignedValuesInReview() = runTest {
        val ambiguous = CborArray(listOf(CborMap(mapOf(
            CborInteger(1) to CborString("first"), CborString("1") to CborString("second"),
        ))))
        val wallet = annexCWalletWithMdlAndHolderKey("annex-ambiguous", givenName = ambiguous)
        try {
            fun request(field: String) = DeviceRequest(
                docType = "org.iso.18013.5.1.mDL",
                requestedElements = mapOf("org.iso.18013.5.1" to listOf(field)),
                intentToRetain = false,
            ).encodeToBase64Url()
            suspend fun preview(field: String) = wallet.previewAnnexCPresentation(
                AnnexCRequest(wallet.parseAnnexCDeviceRequest(request(field)), "https://verifier.example"),
            )
            assertFailsWith<IllegalArgumentException> { preview("given_name") }
            val allowed = preview("family_name")
            assertEquals("Lovelace", allowed.credentialOptions.single().disclosures.single().displayValue)
            wallet.discardAnnexCPreview(allowed.requestId)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun annexCReviewsSignedValuesAndRejectsReplacementOfALaterSelectionBeforeSigning() = runTest {
        var signatures = 0
        val store = InMemoryCredentialStore()
        val wallet = annexCWalletWithMdlAndHolderKey("annex-changed-card", store = store) { signatures++ }
        val original = requireNotNull(store.getCredential("mdl-1"))
        val second = original.copy(id = "second", credential = (original.credential as MdocsCredential).copy(
            credentialData = buildJsonObject {
                put("org.iso.18013.5.1", buildJsonObject { put("given_name", "Stale") })
            },
        ))
        store.addCredential(second)
        val document = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST).docRequests.single().copy(readerAuth = null)
        val request = DeviceRequest(DeviceRequest.VERSION, listOf(document, document))
        val legacy = wallet.parseAnnexCDeviceRequest(request.encodeToBase64Url())
        assertTrue(legacy.documents.none { it.mandatory })
        val raw = request.copy(
            version = DeviceRequest.VERSION_WITH_SIGNING,
            deviceRequestInfo = ByteStringWrapper(DeviceRequestInfo(listOf(UseCase(true, documentSets = listOf(listOf(0u, 1u)))))),
        ).encodeToBase64Url()
        val parsed = AnnexCRequest(wallet.parseAnnexCDeviceRequest(raw), "https://verifier.example")
        val onlyFirst = versionedRegistryId("annex-changed-card", original)
        val restricted = wallet.previewAnnexCPresentation(parsed.copy(selectedRegistryEntryIds = listOf(onlyFirst)))
        assertEquals(listOf(original.id, original.id), restricted.credentialOptions.map { it.credential.id })
        wallet.discardAnnexCPreview(restricted.requestId)
        assertFailsWith<StaleRegistryEntryException> {
            wallet.previewAnnexCPresentation(parsed.copy(selectedRegistryEntryIds = listOf(onlyFirst, "obsolete")))
        }
        val preview = wallet.previewAnnexCPresentation(parsed)
        assertEquals(2, preview.credentialRequirements.size)
        val firstChoice = preview.credentialOptions.first { it.queryId.startsWith("0:") && it.credential.id == original.id }
        val laterChoice = preview.credentialOptions.first { it.queryId.startsWith("1:") && it.credential.id == second.id }
        assertEquals("""["org.iso.18013.5.1","given_name"]""", laterChoice.disclosures.single().path)
        assertEquals("Ada", laterChoice.disclosures.single().displayValue)
        val successful = wallet.previewAnnexCPresentation(parsed)
        val both = AnnexCSubmission(
            successful.requestId, successful.verifiedOrigin, raw, READER_ENCRYPTION_INFO,
            listOf(firstChoice.selection, laterChoice.selection),
        )
        val competing = preview.credentialOptions.single { it.queryId == firstChoice.queryId && it.credential.id == second.id }
        assertFailsWith<IllegalArgumentException> {
            wallet.submitAnnexCPresentation(both.copy(selectedCredentialOptions = both.selectedCredentialOptions + competing.selection))
        }
        assertEquals(0, signatures)
        wallet.submitAnnexCPresentation(both)
        assertEquals(2, signatures)
        store.removeCredential(second.id)
        store.addCredential(second.copy(label = "Replaced"))
        val failure = assertFailsWith<IllegalArgumentException> {
            wallet.submitAnnexCPresentation(AnnexCSubmission(
                preview.requestId, preview.verifiedOrigin, raw, READER_ENCRYPTION_INFO,
                listOf(firstChoice.selection, laterChoice.selection),
            ))
        }
        assertTrue(failure.message.orEmpty().contains("changed after consent"))
        assertEquals(2, signatures)
        wallet.close()
    }

    @Test
    fun annexCDeferredTrustRequiresAnExplicitPolicyAndTheReportedChain() = runTest {
        val origin = "https://verifier.example"
        val raw = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val unsigned = raw.copy(docRequests = raw.docRequests.map { it.copy(readerAuth = null) }).encodeToBase64Url()
        val disabled = annexCWalletWithMdlAndHolderKey("annex-disabled", policy = null)
        val parsed = disabled.parseAnnexCDeviceRequest(SIGNED_READER_REQUEST)
        assertFailsWith<IllegalArgumentException> { disabled.previewAnnexCPresentation(AnnexCRequest(parsed, origin)) }

        var trusted = false
        var signatures = 0
        val wallet = annexCWalletWithMdlAndHolderKey("annex-deferred-trust", AnnexCReaderPolicy.RequireTrusted {
            if (trusted) ProximityReaderTrustDecision(ProximityReaderTrustState.Trusted, ProximityReaderCertificatePathState.Valid)
            else ProximityReaderTrustDecision(ProximityReaderTrustState.ValidButUntrusted)
        }) { signatures++ }
        val chain = listOf(listOf(Base64.decode(READER_CERTIFICATE_BASE64).encodeToBase64Url()))
        suspend fun submit(request: String, chains: List<List<String>>) {
            val preview = wallet.previewAnnexCPresentation(AnnexCRequest(parsed.copy(readerCertificateChains = chains), origin))
            assertEquals(DigitalCredentialReaderAuthentication.PendingRawRequest, preview.readerAuthentication)
            wallet.submitAnnexCPresentation(AnnexCSubmission(
                preview.requestId, origin, request, READER_ENCRYPTION_INFO, listOf(preview.credentialOptions.single().selection),
            ))
        }
        assertFailsWith<IllegalArgumentException> { submit(unsigned, emptyList()) }
        assertFailsWith<IllegalArgumentException> { submit(SIGNED_READER_REQUEST, chain) }
        trusted = true
        assertFailsWith<IllegalArgumentException> { submit(SIGNED_READER_REQUEST, emptyList()) }
        assertFailsWith<IllegalArgumentException> { submit(SIGNED_READER_REQUEST, listOf(listOf("other"))) }
        assertEquals(0, signatures)
        submit(SIGNED_READER_REQUEST, chain)
        assertEquals(1, signatures)
    }

    @Test
    fun annexCDeferredReviewBindsRetentionAndRequirementsAndEncryptsOnlySelectedElements() = runTest {
        var signatures = 0
        val wallet = annexCWalletWithMdlAndHolderKey("annex-deferred-documents") { signatures++ }
        val namespace = "org.iso.18013.5.1"
        val type = "$namespace.mDL"
        fun doc(name: String, retain: Boolean) = DeviceRequest(
            docType = type, requestedElements = mapOf(namespace to listOf(name)), intentToRetain = retain,
        ).docRequests.single()
        val docs = listOf(doc("given_name", true), doc("family_name", false))
        val required = UseCase(true, documentSets = listOf(listOf(0u)))
        val optional = UseCase(false, documentSets = listOf(listOf(1u)))
        fun encode(cases: List<UseCase>) = DeviceRequest(
            DeviceRequest.VERSION_WITH_SIGNING, docs, deviceRequestInfo = ByteStringWrapper(DeviceRequestInfo(cases)),
        ).encodeToBase64Url()
        val raw = encode(listOf(required, optional))
        val parsed = wallet.parseAnnexCDeviceRequest(raw)
        assertEquals(listOf(true, false), parsed.documents.map { it.mandatory })
        assertEquals(mapOf("given_name" to true), parsed.documents.first().intentToRetain.getValue(namespace))
        val origin = "https://verifier.example"
        val recipient = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId("reader-recipient"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT)),
        )
        val encryption = DCAPIEncryptionInfo(
            nonce = ByteArray(16) { it.toByte() },
            recipientPublicKey = (recipient.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
        ).encodeToBase64Url()
        val mutableFields = mutableMapOf("given_name" to true)
        val callerDocuments = parsed.documents.toMutableList()
        callerDocuments[0] = callerDocuments.first().copy(intentToRetain = mapOf(namespace to mutableFields))
        val preview = wallet.previewAnnexCPresentation(AnnexCRequest(
            parsed.copy(documents = callerDocuments, readerCertificateChains = emptyList()), origin,
        ))
        mutableFields["given_name"] = false
        callerDocuments.clear()
        assertTrue(preview.parsedRequest.documents.first().intentToRetain.getValue(namespace).getValue("given_name"))
        val (first, second) = preview.credentialOptions
        assertEquals(listOf(listOf(first.queryId)), preview.credentialRequirements.single().options)
        assertEquals(listOf(true, false), preview.credentialOptions.map { it.disclosures.single().intentToRetain })
        val submission = AnnexCSubmission(preview.requestId, origin, raw, encryption, listOf(first.selection))
        val retentionChanged = DeviceRequest.decodeFromBase64Url(raw)
            .copy(docRequests = listOf(doc("given_name", false), docs.last())).encodeToBase64Url()
        val unsupported = listOf(
            encode(listOf(required.copy(documentSets = listOf(listOf(0u), listOf(1u))))),
            encode(listOf(optional.copy(documentSets = listOf(listOf(0u, 1u))))),
            encode(listOf(required, required)),
            encode(listOf(required)),
        )
        for (changed in unsupported + retentionChanged + encode(listOf(required, optional.copy(mandatory = true)))) {
            assertFailsWith<IllegalArgumentException> {
                wallet.submitAnnexCPresentation(submission.copy(deviceRequestBase64Url = changed))
            }
        }
        for (invalid in listOf(emptyList(), listOf(second.selection), listOf(first.selection, first.selection),
            listOf(first.selection, second.selection.copy(queryId = "unknown")))) {
            assertFailsWith<IllegalArgumentException> {
                wallet.submitAnnexCPresentation(submission.copy(selectedCredentialOptions = invalid))
            }
        }
        assertEquals(0, signatures)
        val response = wallet.submitAnnexCPresentation(submission)
        assertEquals(1, signatures)
        val encrypted = displayJson.parseToJsonElement(response.dataJson).jsonObject.getValue("response").jsonPrimitive.content
        val plaintext = AnnexCResponseVerifier.decryptToDeviceResponse(encrypted, encryption, origin, recipient)
        val returned = coseCompliantCbor.decodeFromByteArray(DeviceResponse.serializer(), plaintext).documents!!.single()
        assertEquals(type, returned.docType)
        val namespaces = returned.issuerSigned.namespaces!!
        assertEquals(setOf(namespace), namespaces.keys)
        assertEquals("given_name", namespaces.getValue(namespace).entries.single().value.elementIdentifier)

        val next = wallet.previewAnnexCPresentation(AnnexCRequest(parsed.copy(readerCertificateChains = emptyList()), origin))
        val both = wallet.submitAnnexCPresentation(submission.copy(
            requestId = next.requestId, selectedCredentialOptions = listOf(second.selection, first.selection),
        ))
        val sealed = displayJson.parseToJsonElement(both.dataJson).jsonObject.getValue("response").jsonPrimitive.content
        val opened = AnnexCResponseVerifier.decryptToDeviceResponse(sealed, encryption, origin, recipient)
        val returnedNames = coseCompliantCbor.decodeFromByteArray(DeviceResponse.serializer(), opened).documents!!.map {
            it.issuerSigned.namespaces!!.getValue(namespace).entries.single().value.elementIdentifier
        }
        assertEquals(listOf("given_name", "family_name"), returnedNames)
        assertEquals(3, signatures)
        wallet.close()
    }

    @Test
    fun annexCParserPreservesRetentionAndPreviewRejectsParsedRawMismatchBeforeConsent() = runTest {
        val wallet = annexCWalletWithMdl("annex-c-wallet")
        fun raw(type: String) = DeviceRequest(
            docType = type,
            requestedElements = mapOf("org.iso.18013.5.1" to listOf("given_name", "family_name")),
        ).encodeToBase64Url()

        val mdl = "org.iso.18013.5.1.mDL"
        val parsed = wallet.parseAnnexCDeviceRequest(raw(mdl))
        assertEquals(mdl, parsed.documents.single().docType)
        assertEquals(mapOf("family_name" to false, "given_name" to false), parsed.documents.single().intentToRetain.values.single())

        fun request(rawType: String) = AnnexCRequest(
            parsedRequest = parsed,
            verifiedOrigin = "https://verifier.example",
            rawRequest = AnnexCRawRequest(raw(rawType), READER_ENCRYPTION_INFO),
        )
        val preview = wallet.previewAnnexCPresentation(request(mdl))
        wallet.discardAnnexCPreview(preview.requestId)
        assertFailsWith<IllegalArgumentException> {
            wallet.previewAnnexCPresentation(request("eu.europa.ec.eudi.pid.1"))
        }
    }

    @Test
    fun annexCRequestReadsTheDcApiEnvelopeAndRefusesAnIncompleteOrForeignOne() = runTest {
        val wallet = Wallet(
            walletId = "annex-c-envelope-wallet",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "custom-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(),

        )
        val deviceRequest = DeviceRequest(
            docType = "org.iso.18013.5.1.mDL",
            requestedElements = mapOf("org.iso.18013.5.1" to listOf("given_name")),
        ).encodeToBase64Url()
        fun envelope(protocol: String, dataJson: String) = DigitalCredentialRequest(
            protocol = protocol,
            dataJson = dataJson,
            verifiedOrigin = "https://verifier.example",
            selectedRegistryEntryIds = listOf("entry-1"),
        )

        val request = wallet.annexCRequest(
            envelope(
                DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                """{"deviceRequest":"$deviceRequest","encryptionInfo":"encryption-info"}""",
            )
        )

        assertEquals(deviceRequest, request.rawRequest?.deviceRequestBase64Url)
        assertEquals("encryption-info", request.rawRequest?.encryptionInfoBase64Url)
        assertEquals("https://verifier.example", request.verifiedOrigin)
        assertEquals(listOf("entry-1"), request.selectedRegistryEntryIds)
        assertEquals("org.iso.18013.5.1.mDL", request.parsedRequest.documents.single().docType)
        // Both raw fields are mandatory: a half-populated Annex C request would otherwise reach the
        // engine as Apple's pre-consent shape and be previewed without reader authentication.
        assertFailsWith<IllegalArgumentException> {
            wallet.annexCRequest(
                envelope(
                    DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                    """{"deviceRequest":"$deviceRequest"}""",
                )
            )
        }
        assertFailsWith<IllegalArgumentException> {
            wallet.annexCRequest(
                envelope(
                    DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                    """{"deviceRequest":"$deviceRequest","encryptionInfo":"encryption-info"}""",
                )
            )
        }
    }

    @Test
    fun annexCReaderAuthenticationUsesVerifierTranscriptBuildsResponseAndRejectsTampering() = runTest {
        val origin = "https://verifier.example"
        val readerCertificate = Base64.decode(READER_CERTIFICATE_BASE64)
        // The pre-signed request avoids platform-specific private-key imports; the assertion below prevents fixture drift.
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val signature = requireNotNull(signedRequest.docRequests.single().readerAuth)
        val readerKey = JWKKey.importFromDerCertificate(readerCertificate).getOrThrow()
        assertTrue(
            signature.verifyDetached(
                readerKey.toCoseVerifier(),
                ReaderAuthenticationPayloads.forDocument(
                    sessionTranscript = AnnexCTranscriptBuilder.buildSessionTranscript(READER_ENCRYPTION_INFO, origin),
                    itemsRequest = signedRequest.docRequests.single().itemsRequest,
                ),
            ),
            "Fixture must use the verifier's exact ISO 18013-7 Annex C transcript",
        )
        // A managed crypto2 key, not an imported private JWK: Android's software provider only
        // accepts RSA private JWK material, so importing this Ed25519 key would fail there.
        val holderSigner = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder-key"),
                spec = KeySpec.Edwards(EdwardsCurve.ED25519),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val holderKeyId = holderSigner.id.value
        val holderKeyStore = PreloadedKeyStore(
            WalletKeyInfo(keyId = holderKeyId, keyType = "Ed25519"),
            managedKey = holderSigner,
        )
        val registry = RecordingMetadataRegistry()
        val mdl = annexCBoundMdl(holderSigner, holderKeyStore)
        val wallet = Wallet(
            walletId = "annex-c-reader-auth-wallet",
            keyStore = holderKeyStore,
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(mdl, mdl.copy(id = "mdl-2")),
            credentialRegistry = registry,
            registrationProjection = RegistryProjection.MdocIdentity,
            annexCReaderPolicy = AnnexCReaderPolicy.RequireTrusted { evidence ->
                assertEquals(ProximityReaderAuthenticationScope.Document(0), evidence.scope)
                assertEquals(1, evidence.certificateChainDerBase64Url.size)
                assertContentEquals(readerCertificate, evidence.certificateChainDerBase64Url.single().decodeFromBase64Url())
                ProximityReaderTrustDecision(
                    state = ProximityReaderTrustState.Trusted,
                    certificatePath = ProximityReaderCertificatePathState.Valid,
                    displayName = "CN=Example",
                )
            },
        )
        wallet.refreshDigitalCredentialRegistration()
        val entries = registry.replacements.single().second
        assertTrue(entries.all { it.fields.isEmpty() })
        val parsedRequest = wallet.parseAnnexCDeviceRequest(signedRequest.encodeToBase64Url())

        val preview = wallet.previewAnnexCPresentation(
            AnnexCRequest(
                parsedRequest = parsedRequest,
                verifiedOrigin = origin,
                rawRequest = AnnexCRawRequest(SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO),
                selectedRegistryEntryIds = entries.reversed().map { it.registryEntryId },
            )
        )

        assertEquals(ReaderTrustDecision(ReaderTrustState.TRUSTED, displayName = "CN=Example"), assertIs<DigitalCredentialReaderAuthentication.Verified>(preview.readerAuthentication).trust)
        assertEquals(listOf(mdl.id, "mdl-2"), preview.credentialOptions.map { it.credential.id })
        val selected = preview.credentialOptions.first()
        assertEquals("Ada", selected.disclosures.single().displayValue)
        val submission = AnnexCSubmission(
            requestId = preview.requestId,
            verifiedOrigin = origin,
            deviceRequestBase64Url = SIGNED_READER_REQUEST,
            encryptionInfoBase64Url = READER_ENCRYPTION_INFO,
            selectedCredentialOptions = listOf(selected.selection),
        )
        assertFailsWith<IllegalArgumentException> {
            wallet.submitAnnexCPresentation(submission.copy(verifiedOrigin = "https://other.example"))
        }
        val response = wallet.submitAnnexCPresentation(
            submission
        )
        assertEquals(DigitalCredentialProtocols.ISO_MDOC_ANNEX_C, response.protocol)
        assertTrue(
            displayJson.parseToJsonElement(response.dataJson).jsonObject["response"]
                ?.jsonPrimitive?.content?.isNotBlank() == true
        )

        val tamperedSignature = signature.copy(
            signature = signature.signature.copyOf().also { bytes ->
                bytes[0] = (bytes[0].toInt() xor 1).toByte()
            }
        )
        val tamperedRequest = signedRequest.copy(
            docRequests = listOf(signedRequest.docRequests.single().copy(readerAuth = tamperedSignature)),
        )
        assertFailsWith<IllegalArgumentException> {
            wallet.previewAnnexCPresentation(
                AnnexCRequest(
                    parsedRequest = parsedRequest,
                    verifiedOrigin = origin,
                    rawRequest = AnnexCRawRequest(tamperedRequest.encodeToBase64Url(), READER_ENCRYPTION_INFO),
                )
            )
        }
    }

    /**
     * The four non-trusted reader states must stay distinguishable, and none of them may be produced by
     * a signature that failed to verify. On Apple's deferred path the preview cannot check the signature
     * at all, so a bad one arriving with the raw request has to reject the submission.
     */
    @Test
    fun annexCDistinguishesReaderTrustStatesAndRejectsBadSignaturesAfterConsent() = runTest {
        val origin = "https://verifier.example"
        val namespace = "org.iso.18013.5.1"
        val docType = "org.iso.18013.5.1.mDL"
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val signature = requireNotNull(signedRequest.docRequests.single().readerAuth)
        val holderSigner = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder-key"),
                spec = KeySpec.Edwards(EdwardsCurve.ED25519),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val holderKeyStore = PreloadedKeyStore(
            WalletKeyInfo(keyId = holderSigner.id.value, keyType = "Ed25519"),
            managedKey = holderSigner,
        )
        // Without deployment trust anchors the permissive policy must never report Trusted.
        val wallet = Wallet(
            walletId = "annex-c-reader-trust-states-wallet",
            annexCReaderPolicy = AnnexCReaderPolicy.AllowUntrusted(),
            keyStore = holderKeyStore,
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(
                annexCBoundMdl(holderSigner, holderKeyStore),
            ),

        )
        val parsedRequest = wallet.parseAnnexCDeviceRequest(signedRequest.encodeToBase64Url())

        // A verified signature with no configured trust policy: untrusted, and truthfully so. The vector's
        // reader certificate is not ISO/IEC 18013-5 conforming, so the default evaluator reports that.
        val verified = wallet.previewAnnexCPresentation(
            AnnexCRequest(
                parsedRequest = parsedRequest,
                verifiedOrigin = origin,
                rawRequest = AnnexCRawRequest(SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO),
            )
        )
        val untrusted = assertIs<DigitalCredentialReaderAuthentication.Verified>(verified.readerAuthentication).trust
        assertEquals(ReaderTrustState.VALID_BUT_UNTRUSTED, untrusted.state)
        assertTrue(
            untrusted.reason.orEmpty().startsWith("Reader authentication certificate is not valid"),
            "The default evaluator must say why the reader is untrusted: " +
                untrusted.reason,
        )

        // A request carrying no reader authentication at all: anonymous, not merely unverified.
        val unauthenticated = DeviceRequest(
            docType = docType,
            requestedElements = mapOf(namespace to listOf("given_name")),
        )
        val anonymous = wallet.previewAnnexCPresentation(
            AnnexCRequest(
                parsedRequest = wallet.parseAnnexCDeviceRequest(unauthenticated.encodeToBase64Url()),
                verifiedOrigin = origin,
                rawRequest = AnnexCRawRequest(unauthenticated.encodeToBase64Url(), READER_ENCRYPTION_INFO),
            )
        )
        assertEquals(DigitalCredentialReaderAuthentication.NotAuthenticated, anonymous.readerAuthentication)

        // Apple's pre-consent shape: the raw request is withheld, so nothing has been checked yet.
        val deferred = wallet.previewAnnexCPresentation(
            AnnexCRequest(parsedRequest = parsedRequest, verifiedOrigin = origin)
        )
        assertEquals(DigitalCredentialReaderAuthentication.PendingRawRequest, deferred.readerAuthentication)

        val tamperedRequest = signedRequest.copy(
            docRequests = listOf(
                signedRequest.docRequests.single().copy(
                    readerAuth = signature.copy(
                        signature = signature.signature.copyOf().also { bytes ->
                            bytes[0] = (bytes[0].toInt() xor 1).toByte()
                        }
                    )
                )
            ),
        )
        val rejection = assertFailsWith<IllegalArgumentException> {
            wallet.submitAnnexCPresentation(
                AnnexCSubmission(
                    requestId = deferred.requestId,
                    verifiedOrigin = origin,
                    deviceRequestBase64Url = tamperedRequest.encodeToBase64Url(),
                    encryptionInfoBase64Url = READER_ENCRYPTION_INFO,
                    selectedCredentialOptions = deferred.credentialOptions.map {
                        PresentationCredentialSelection(it.queryId, it.credential.id)
                    },
                )
            )
        }
        // The failure must be the signature, not an earlier structural check.
        assertTrue(
            rejection.message?.contains("signature") == true,
            "Expected a reader-authentication signature rejection, got: ${rejection.message}",
        )
    }

    /**
     * A request whose raw bytes were available at consent must be answered byte for byte.
     *
     * Every rejected case below is a *valid* request that parses to exactly what the user saw, because
     * the parsed request carries no reader authentication, no `deviceRequestInfo` and no version.
     */
    @Test
    fun annexCAnswersOnlyTheExactRawRequestConsentWasGivenFor() = runTest {
        val origin = "https://verifier.example"
        val wallet = annexCWalletWithMdlAndHolderKey("annex-c-consent-binding-wallet")
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val docRequest = signedRequest.docRequests.single()
        val transcript = AnnexCTranscriptBuilder.buildSessionTranscript(READER_ENCRYPTION_INFO, origin)

        val preview = wallet.previewAnnexCPresentation(
            AnnexCRequest(
                parsedRequest = wallet.parseAnnexCDeviceRequest(SIGNED_READER_REQUEST),
                verifiedOrigin = origin,
                rawRequest = AnnexCRawRequest(SIGNED_READER_REQUEST, READER_ENCRYPTION_INFO),
            )
        )
        assertEquals(ReaderTrustState.VALID_BUT_UNTRUSTED, assertIs<DigitalCredentialReaderAuthentication.Verified>(preview.readerAuthentication).trust.state)

        suspend fun submit(deviceRequestBase64Url: String) = wallet.submitAnnexCPresentation(
            AnnexCSubmission(
                requestId = preview.requestId,
                verifiedOrigin = origin,
                deviceRequestBase64Url = deviceRequestBase64Url,
                encryptionInfoBase64Url = READER_ENCRYPTION_INFO,
                selectedCredentialOptions = preview.credentialOptions.map {
                    PresentationCredentialSelection(it.queryId, it.credential.id)
                },
            )
        )

        suspend fun assertRejected(deviceRequestBase64Url: String, case: String) {
            val rejection = assertFailsWith<IllegalArgumentException> { submit(deviceRequestBase64Url) }
            assertTrue(
                rejection.message?.contains("deviceRequest changed after consent") == true,
                "Expected $case to be rejected as a changed request, got: ${rejection.message}",
            )
        }

        // Dropping reader authentication leaves a request that is answerable on its own, with the
        // permitted trust state NotAuthenticated - but not the one consented to.
        assertRejected(
            signedRequest.copy(docRequests = listOf(docRequest.copy(readerAuth = null)))
                .encodeToBase64Url(),
            "a request with reader authentication removed",
        )

        // A second reader whose signature genuinely verifies - proven by the preview below, which an
        // invalid substitute would fail, so the rejection is not a verification failure in disguise.
        val otherReaderKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("other-reader-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val otherReaderCertificate = GenericX509CertificateBuilder().buildDer(
            profileData = GenericX509CertificateProfileData(
                subjectName = X509DistinguishedName(commonName = "Substitute Reader"),
                keyUsage = setOf(X509KeyUsage.DigitalSignature),
            ),
            subjectPublicKey = otherReaderKey,
            signingKey = otherReaderKey,
            signatureAlgorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER),
        )
        val substitutedReader = signedRequest.copy(
            docRequests = listOf(
                docRequest.copy(
                    readerAuth = CoseSign1.createAndSignDetached(
                        protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
                        unprotectedHeaders = CoseHeaders(
                            x5chain = listOf(CoseCertificate(otherReaderCertificate.bytes.toByteArray())),
                        ),
                        detachedPayload = ReaderAuthenticationPayloads.forDocument(transcript, docRequest.itemsRequest),
                        signer = otherReaderKey.toCoseSigner(Cose.Algorithm.ES256),
                    ),
                )
            ),
        ).encodeToBase64Url()
        assertEquals(
            ReaderTrustState.VALID_BUT_UNTRUSTED,
            wallet.previewAnnexCPresentation(
                AnnexCRequest(
                    parsedRequest = wallet.parseAnnexCDeviceRequest(substitutedReader),
                    verifiedOrigin = origin,
                    rawRequest = AnnexCRawRequest(substitutedReader, READER_ENCRYPTION_INFO),
                )
            ).readerAuthentication.let { assertIs<DigitalCredentialReaderAuthentication.Verified>(it).trust.state },
        )
        assertRejected(substitutedReader, "a request re-signed by a different valid reader")

        // deviceRequestInfo is outside the per-document reader-authentication payload, so this
        // request keeps the original reader's valid signature while changing what was requested.
        assertRejected(
            signedRequest.copy(
                version = DeviceRequest.VERSION_WITH_SIGNING,
                deviceRequestInfo = ByteStringWrapper(
                    DeviceRequestInfo(
                        useCases = listOf(UseCase(mandatory = true, documentSets = listOf(listOf(0u)))),
                    )
                ),
            ).encodeToBase64Url(),
            "a request carrying added deviceRequestInfo",
        )

        // Comparison is on decoded bytes, not on spelling: the fixture is unpadded, and its padded form
        // is the same request.
        val response = submit("$SIGNED_READER_REQUEST=")
        assertEquals(DigitalCredentialProtocols.ISO_MDOC_ANNEX_C, response.protocol)
        assertTrue(
            displayJson.parseToJsonElement(response.dataJson).jsonObject["response"]
                ?.jsonPrimitive?.content?.isNotBlank() == true
        )
    }

    /**
     * A recipient key the response could never be HPKE-sealed to must stop the request before the
     * consent dialog, not at submission: discovering it while sealing means the user has already been
     * asked to disclose claims for a request that cannot be answered. Both the rejection and the absence
     * of any credential read are asserted, the latter standing in for "no consent screen was prepared".
     */
    @Test
    fun annexCRejectsUnsealableHpkeRecipientKeyBeforeConsent() = runTest {
        val docType = "org.iso.18013.5.1.mDL"
        val namespace = "org.iso.18013.5.1"
        val credentialStore = RecordingCredentialStore(
            StoredCredential(
                id = "mdl-1",
                credential = MdocsCredential(
                    credentialData = buildJsonObject {
                        put(namespace, buildJsonObject { put("given_name", "Ada") })
                    },
                    signed = MdocsExamples.mdocsExampleBase64Url,
                    docType = docType,
                ),
                label = "mDL",
            )
        )
        val wallet = Wallet(
            walletId = "annex-c-hpke-validation-wallet",
            annexCReaderPolicy = AnnexCReaderPolicy.AllowUntrusted(),
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "unused-key", keyType = "secp256r1")),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:unused", document = JsonObject(emptyMap()))),
            credentialStore = credentialStore,

        )
        val request = DeviceRequest(
            docType = docType,
            requestedElements = mapOf(namespace to listOf("given_name")),
        ).encodeToBase64Url()
        val parsedRequest = wallet.parseAnnexCDeviceRequest(request)

        // A structurally valid encryptionInfo whose recipient key the Annex C HPKE suite cannot use.
        // The nonce is deliberately well-formed: DCAPIEncryptionParameters enforces its own 16-byte
        // minimum, so a short nonce would make this test pass on the wrong check.
        val wrongCurveKey = DCAPIEncryptionInfo(
            nonce = ByteArray(16) { it.toByte() },
            recipientPublicKey = CoseKey(
                kty = Cose.KeyTypes.EC2,
                crv = Cose.EllipticCurves.P_384,
                x = ByteArray(48) { 1 },
                y = ByteArray(48) { 2 },
            ),
        ).encodeToBase64Url()
        val privateKeyIncluded = DCAPIEncryptionInfo(
            nonce = ByteArray(16) { it.toByte() },
            recipientPublicKey = coseCompliantCbor.decodeFromByteArray(
                DCAPIEncryptionInfo.serializer(),
                READER_ENCRYPTION_INFO.decodeBase64Url(),
            ).encryptionParameters.recipientPublicKey.copy(d = ByteArray(32) { 3 }),
        ).encodeToBase64Url()

        listOf(
            wrongCurveKey to "P-256",
            privateKeyIncluded to "public material only",
        ).forEach { (encryptionInfo, expectedReason) ->
            val rejection = assertFailsWith<IllegalArgumentException> {
                wallet.previewAnnexCPresentation(
                    AnnexCRequest(
                        parsedRequest = parsedRequest,
                        verifiedOrigin = "https://verifier.example",
                        rawRequest = AnnexCRawRequest(request, encryptionInfo),
                    )
                )
            }
            assertTrue(
                rejection.causeChainMessages().any { it.contains(expectedReason) },
                "Expected an HPKE recipient-key rejection mentioning '$expectedReason', got: " +
                    rejection.causeChainMessages(),
            )
        }
        assertTrue(
            credentialStore.streamCount == 0,
            "The wallet read credentials for a request whose encryption metadata is unusable",
        )
    }

    /**
     * Reader authentication must be restricted to the active profile's algorithms, read from the
     * *protected* header where they are signed over.
     *
     * `ESP256` is the sharp case: a legitimate, fully-specified P-256 ECDSA identifier the allowlist
     * excludes, so a wallet trusting `alg` blindly would verify it. The assertion walks the cause chain
     * because both call sites wrap the failure, and the outer message alone would also match an ordinary
     * bad signature.
     */
    @Test
    fun annexCRejectsReaderAuthenticationAlgorithmOutsideTheAllowlist() = runTest {
        val wallet = annexCWalletWithMdl("annex-c-reader-alg-allowlist-wallet")
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val docRequest = signedRequest.docRequests.single()
        val readerAuth = requireNotNull(docRequest.readerAuth)
        val protectedHeaders = coseCompliantCbor.decodeFromByteArray(
            CoseHeaders.serializer(),
            readerAuth.protected,
        )
        assertEquals(Cose.Algorithm.ES256, protectedHeaders.algorithm, "Fixture must be an ES256 signature")
        val disallowedAlgorithm = signedRequest.copy(
            docRequests = listOf(
                docRequest.copy(
                    readerAuth = readerAuth.copy(
                        protected = coseCompliantCbor.encodeToByteArray(
                            CoseHeaders.serializer(),
                            protectedHeaders.copy(algorithm = Cose.Algorithm.ESP256),
                        ),
                    ),
                )
            ),
        )
        val parsedRequest = wallet.parseAnnexCDeviceRequest(signedRequest.encodeToBase64Url())

        val rejection = assertFailsWith<IllegalArgumentException> {
            wallet.previewAnnexCPresentation(
                AnnexCRequest(
                    parsedRequest = parsedRequest,
                    verifiedOrigin = "https://verifier.example",
                    rawRequest = AnnexCRawRequest(disallowedAlgorithm.encodeToBase64Url(), READER_ENCRYPTION_INFO),
                )
            )
        }
        assertTrue(
            rejection.causeChainMessages().any { it.contains("COSE algorithm is not allowed") },
            "Expected rejection by the reader-authentication algorithm allowlist, got: " +
                rejection.causeChainMessages(),
        )
    }

    /**
     * A reader `x5chain` whose certificates do not link up (issuer name and signature) is malformed or
     * tampered. The leaf still verifies the reader signature, but the chain is rejected by the reader
     * certificate validation, so the reader is shown as untrusted.
     */
    @Test
    fun annexCRejectsReaderCertificateChainWithBrokenLink() = runTest {
        val wallet = annexCWalletWithMdl("annex-c-reader-chain-broken-link-wallet")
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val docRequest = signedRequest.docRequests.single()
        val readerAuth = requireNotNull(docRequest.readerAuth)
        val protectedHeaders = coseCompliantCbor.decodeFromByteArray(CoseHeaders.serializer(), readerAuth.protected)
        val leaf = requireNotNull(protectedHeaders.x5chain ?: readerAuth.unprotected.x5chain).first()
        val brokenChain = signedRequest.copy(
            docRequests = listOf(
                docRequest.copy(
                    readerAuth = readerAuth.copy(
                        unprotected = readerAuth.unprotected.copy(
                            x5chain = listOf(leaf, CoseCertificate(Base64.decode(OTHER_READER_CERTIFICATE_BASE64))),
                        ),
                        protected = coseCompliantCbor.encodeToByteArray(
                            CoseHeaders.serializer(),
                            CoseHeaders(algorithm = Cose.Algorithm.ES256),
                        ),
                    ),
                ),
            ),
        )
        val parsedRequest = wallet.parseAnnexCDeviceRequest(brokenChain.encodeToBase64Url())

        val preview = wallet.previewAnnexCPresentation(
            AnnexCRequest(
                parsedRequest = parsedRequest,
                verifiedOrigin = "https://verifier.example",
                rawRequest = AnnexCRawRequest(brokenChain.encodeToBase64Url(), READER_ENCRYPTION_INFO),
            )
        )

        val readerTrust = assertIs<DigitalCredentialReaderAuthentication.Verified>(preview.readerAuthentication).trust
        assertEquals(ReaderTrustState.VALID_BUT_UNTRUSTED, readerTrust.state)
        assertTrue(
            readerTrust.reason.orEmpty().contains("certificate chain could not be validated"),
            "Expected the reader to be untrusted because its certificate chain does not link up, got: " +
                readerTrust.reason,
        )
    }

    /**
     * Every reader-authentication signature in one request must come from the same certificate chain.
     *
     * Otherwise whichever chain reached the configured evaluator would decide the trust state
     * shown to the user, and the reader identity displayed at consent need not be the one that
     * authenticated the request. The mismatch is checked before signature verification, so the second
     * signature here can be arbitrary bytes.
     */
    @Test
    fun annexCRejectsReaderAuthenticationSignaturesFromDifferentCertificateChains() = runTest {
        val wallet = annexCWalletWithMdl("annex-c-reader-chain-mismatch-wallet")
        val signedRequest = DeviceRequest.decodeFromBase64Url(SIGNED_READER_REQUEST)
        val docRequest = signedRequest.docRequests.single()
        val readerAuth = requireNotNull(docRequest.readerAuth)
        // The first signature establishes the chain the rest are compared against, so two doc requests
        // are needed to exercise this at all.
        val mismatchedChains = signedRequest.copy(
            docRequests = listOf(
                docRequest,
                docRequest.copy(
                    readerAuth = readerAuth.copy(
                        unprotected = readerAuth.unprotected.copy(
                            x5chain = listOf(CoseCertificate(Base64.decode(OTHER_READER_CERTIFICATE_BASE64))),
                        ),
                        protected = coseCompliantCbor.encodeToByteArray(
                            CoseHeaders.serializer(),
                            CoseHeaders(algorithm = Cose.Algorithm.ES256),
                        ),
                    ),
                ),
            ),
        )
        val parsedRequest = wallet.parseAnnexCDeviceRequest(mismatchedChains.encodeToBase64Url())

        val rejection = assertFailsWith<IllegalArgumentException> {
            wallet.previewAnnexCPresentation(
                AnnexCRequest(
                    parsedRequest = parsedRequest,
                    verifiedOrigin = "https://verifier.example",
                    rawRequest = AnnexCRawRequest(mismatchedChains.encodeToBase64Url(), READER_ENCRYPTION_INFO),
                )
            )
        }
        assertTrue(
            rejection.causeChainMessages().any { it.contains("different certificate chains") },
            "Expected rejection because the signatures use different certificate chains, got: " +
                rejection.causeChainMessages(),
        )
    }

    @Test
    fun capabilityModelsFailClosedByDefault() = runTest {
        assertFalse(UnavailableCredentialRegistry.capabilities.platformAvailable)
        assertFalse(UnavailableCredentialRegistry.capabilities.registrationAvailable)
        // Untrusted, not Trusted: a wallet with no configured policy has no basis for identifying a
        // reader, however valid its signature.
        assertEquals(
            ReaderTrustState.VALID_BUT_UNTRUSTED,
            MdocReaderAuthenticationTrustEvaluator.evaluate(
                ReaderAuthenticationEvidence(ReaderAuthenticationScope.WholeRequest)
            ).state,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun walletEventStreamDoesNotBackpressureSlowCollectors() = runTest {
        val stream = walletEventStream()
        stream.tryEmit(WalletEvent.IssuanceCompleted)
        val received = mutableListOf<WalletEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            stream.collect {
                received += it
                delay(Long.MAX_VALUE.milliseconds)
            }
        }

        runCurrent()

        repeat(100) { index ->
            val emitted = stream.tryEmit(WalletEvent.IssuanceOfferResolved)

            assertTrue(emitted, "Progress event $index should not suspend or fail when the buffer is full")
        }

        assertEquals(listOf(WalletEvent.IssuanceOfferResolved), received)
        collector.cancel()
    }

    @Test
    fun registeredRedirectIsTheOnlyDestinationShownAndUsedForRefusal() = runTest {
        val callback = "https://verifier.example/callback"
        val wallet = walletWithTrust(ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(redirectUris = listOf(callback))),
        ))
        val request = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier")
            parameters.append("response_type", "vp_token")
            parameters.append("redirect_uri", callback)
        }

        // A missing nonce is reportable only when the response destination is unambiguous.
        val invalid = assertIs<PresentationPreviewResult.Invalid>(wallet.previewPresentation(request.buildString()))
        assertEquals(callback, invalid.request.responseUri)
        assertEquals(true, invalid.request.verifierMetadata?.fromRegistration)
        assertIs<PresentationRequestAuthentication.Unauthenticated>(invalid.request.requestAuthentication)
        val refusal = assertIs<PresentationResult.OpenUrl>(wallet.rejectPresentation(invalid.previewHandle))
        assertEquals(callback, refusal.url.substringBefore('#'))

        request.parameters.append("response_uri", callback)
        assertFailsWith<IllegalArgumentException> { wallet.previewPresentation(request.buildString()) }

        // Registration of response_uri cannot authorize a competing redirect_uri.
        request.parameters["redirect_uri"] = "https://other.example/callback"
        assertFailsWith<IllegalArgumentException> { wallet.previewPresentation(request.buildString()) }
        request.parameters.remove("response_uri")
        assertFailsWith<IllegalArgumentException> { wallet.previewPresentation(request.buildString()) }
    }

    @Test
    fun hostCanDismissInvalidTransactionOrReturnTheClassifiedProtocolError() = runTest {
        val key = JWKKey.generate(KeyType.Ed25519)
        val id = key.getKeyId()
        val wallet = Wallet(
            walletId = "immediate-errors",
            keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = id, keyType = "Ed25519"), key = key),
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:test", document = JsonObject(emptyMap()))),
            credentialStore = RecordingCredentialStore(),
            presentation = PresentationConfiguration(ClientIdTrustConfiguration(preRegisteredClients = mapOf(
                "verifier2" to ClientMetadata(jwks = ClientMetadata.Jwks(listOf(
                    JsonObject(key.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive(id))),
                ))),
            ))),
        )
        for (invalidTransactionData in listOf(false, true)) {
            val signed = key.signJws(buildJsonObject {
                put("client_id", "verifier2")
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
                put("nonce", "nonce")
                put("response_type", "vp_token")
                put("response_mode", "fragment")
                put("redirect_uri", "https://verifier.example/callback")
                put("dcql_query", buildJsonObject {
                    put("credentials", buildJsonArray {
                        if (invalidTransactionData) add(buildJsonObject {
                            put("id", "pid")
                            put("format", "dc+sd-jwt")
                            put("meta", buildJsonObject { put("vct_values", buildJsonArray { add(JsonPrimitive("urn:test:pid")) }) })
                        })
                    })
                })
                if (invalidTransactionData) put("transaction_data", buildJsonArray { add(JsonPrimitive("!")) })
            }.toString().encodeToByteArray(), mapOf(
                "typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive(id),
            ))
            val url = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("request", signed)
            }.buildString()
            val invalid = assertIs<PresentationPreviewResult.Invalid>(wallet.previewPresentation(url))
            if (invalidTransactionData) {
                assertEquals(PresentationErrorCode.invalidTransactionData, invalid.errorCode)
                wallet.discardPresentationPreview(invalid.previewHandle)
            } else {
                val result = assertIs<PresentationResult.OpenUrl>(wallet.rejectPresentation(invalid.previewHandle))
                assertTrue(result.url.contains("error=invalid_request"))
            }
        }
    }

    private fun presentationRequestInfo(
        clientId: String = "https://verifier.example",
        nonce: String = "nonce-1",
    ) = PresentationRequest(
        clientId = clientId,
        verifierMetadata = VerifierMetadata(
            display = MetadataDisplay(
                name = "Example Verifier",
                locale = "en",
                logoUri = null,
                logoAltText = null,
            ),
            clientUri = null,
            policyUri = null,
            termsOfServiceUri = null,
        ),
        requestAuthentication = PresentationRequestAuthentication.Unauthenticated,
        responseUri = "https://verifier.example/direct-post",
        state = null,
        nonce = nonce,
        responseEncryption = PresentationResponseEncryption.NotRequired,
    )

    private fun presentationTransactionData(
        credentialQueryIds: List<String>,
    ) = PresentationTransactionData(
        type = "example",
        displayName = "Example",
        credentialQueryIds = credentialQueryIds,
        rawJson = "{}",
        detailsJson = "{}",
    )

    private fun presentationDisclosure(
        selectivelyDisclosable: Boolean,
        required: Boolean,
        selectable: Boolean,
    ) = PresentationDisclosure(
        path = "$.claim",
        name = "claim",
        valueJson = "true",
        displayValue = "true",
        disposition = disclosureDisposition(selectivelyDisclosable, required, selectable, true),
    )

    private fun walletWithTrust(trustConfiguration: ClientIdTrustConfiguration): Wallet = Wallet(
        walletId = "trust-test-wallet",
        keyStore = PreloadedKeyStore(WalletKeyInfo(keyId = "unused-key", keyType = "Ed25519")),
        didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:unused", document = JsonObject(emptyMap()))),
        credentialStore = RecordingCredentialStore(),

        presentation = PresentationConfiguration(trustConfiguration),
    )

    private suspend fun preRegisteredRequestUrl(verifierKey: Key, clientId: String = "verifier2"): String {
        val requestObject = verifierKey.signJws(
            buildJsonObject {
                put("client_id", clientId)
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
                put("nonce", "nonce-123")
                put("response_type", "vp_token")
                put("response_mode", "direct_post")
                put("response_uri", "https://verifier.example/direct-post")
                put("dcql_query", buildJsonObject { put("credentials", buildJsonArray {}) })
            }.toString().encodeToByteArray(),
            mapOf(
                "typ" to JsonPrimitive("oauth-authz-req+jwt"),
                "kid" to JsonPrimitive(verifierKey.getKeyId()),
            ),
        )
        return URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", clientId)
            parameters.append("request", requestObject)
        }.buildString()
    }

    /** A pre-authorized offer carried inline, so resolving it needs no offer fetch of its own. */
    private fun preAuthorizedOfferUrl(): String = URLBuilder(CROSS_DEVICE_CREDENTIAL_OFFER_URL).apply {
        parameters.append("credential_offer", preAuthorizedOfferJson())
    }.buildString()

    /** Credential Offer JSON object as delivered by Digital Credentials API create requests. */
    private fun preAuthorizedOfferJson(): String = buildJsonObject {
        put("credential_issuer", MOCK_ISSUER)
        put("credential_configuration_ids", buildJsonArray { add(JsonPrimitive(MOCK_CONFIGURATION_ID)) })
        put("grants", buildJsonObject {
            put(
                "urn:ietf:params:oauth:grant-type:pre-authorized_code",
                buildJsonObject { put("pre-authorized_code", "pre-code") },
            )
        })
    }.toString()

    /**
     * The smallest OpenID4VCI issuer that answers one pre-authorized request with one credential.
     *
     * Only the endpoints the flow reaches are served, so a request the wallet should not make surfaces
     * as a 404 instead of being silently absorbed.
     */
    private suspend fun issuanceWallet(
        walletId: String,
        issuer: HttpClient,
        credentialStore: WalletCredentialStore = InMemoryCredentialStore(),
        registry: CredentialRegistry = DisabledCredentialRegistry(),
        policy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None,
        onSign: () -> Unit = {},
    ): Wallet {
        val holderKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("issuance-holder-key"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        return Wallet(
            walletId = walletId,
            keyStore = PreloadedKeyStore(
                WalletKeyInfo(holderKey.id.value, holderKey.spec.toString()),
                managedKey = object : ManagedKeyMaterial by holderKey {
                    override val capabilities = holderKey.capabilities.copy(signer = Signer { data, algorithm ->
                        onSign()
                        requireNotNull(holderKey.capabilities.signer).sign(data, algorithm)
                    })
                },
                authorizationPolicy = policy,
            ),
            didStore = InMemoryDidStore().also {
                it.addDid(WalletDidEntry(did = "did:key:holder", document = JsonObject(emptyMap())))
            },
            credentialStore = credentialStore,
            credentialRegistry = registry,
            issuanceHttpClient = issuer,
        )
    }

    private fun mockIssuer(notifications: MutableList<String>? = null, dpop: Boolean = false): HttpClient = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                when (request.url.toString()) {
                    "$MOCK_ISSUER/.well-known/openid-credential-issuer" -> jsonResponse(
                        """
                        {
                          "credential_issuer":"$MOCK_ISSUER",
                          "credential_endpoint":"$MOCK_ISSUER/credential",
                          "notification_endpoint":"$MOCK_ISSUER/notification",
                          "credential_configurations_supported":{
                            "$MOCK_CONFIGURATION_ID":{
                              "format":"dc+sd-jwt",
                              "vct":"https://credentials.example.com/identity_credential"
                            }
                          }
                        }
                        """.trimIndent()
                    )

                    "$MOCK_ISSUER/.well-known/oauth-authorization-server" -> jsonResponse(
                        """
                        {
                          "issuer":"$MOCK_ISSUER",
                          "token_endpoint":"$MOCK_ISSUER/token",
                          ${if (dpop) """"dpop_signing_alg_values_supported":["ES256"],""" else ""}
                          "response_types_supported":["code"],
                          "authorization_details_types_supported":["openid_credential"],
                          "grant_types_supported":["urn:ietf:params:oauth:grant-type:pre-authorized_code"]
                        }
                        """.trimIndent()
                    )

                    "$MOCK_ISSUER/token" ->
                        jsonResponse("""{"access_token":"access","token_type":"${if (dpop) "DPoP" else "Bearer"}"}""")

                    "$MOCK_ISSUER/credential" -> jsonResponse(
                        buildJsonObject {
                            put("credentials", buildJsonArray {
                                add(buildJsonObject { put("credential", SdJwtExamples.sdJwtVcSignedExample2) })
                            })
                            put("notification_id", "notification-id")
                        }.toString()
                    )

                    "$MOCK_ISSUER/notification" -> {
                        notifications?.let {
                            it += displayJson.parseToJsonElement(request.bodyText()).jsonObject
                                .getValue("event").jsonPrimitive.content
                        }
                        respond(content = "", status = HttpStatusCode.NoContent)
                    }

                    else -> respondError(HttpStatusCode.NotFound)
                }
            }
        }
        install(ContentNegotiation) { json(displayJson) }
    }

    private fun HttpRequestData.bodyText(): String = when (val requestBody = body) {
        is OutgoingContent.ByteArrayContent -> requestBody.bytes().decodeToString()
        is TextContent -> requestBody.text
        else -> error("Unsupported request body type: ${requestBody::class}")
    }

    private fun MockRequestHandleScope.jsonResponse(content: String) = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    /** A wallet holding one bound mDL, for Annex C tests that must reach reader-authentication checks. */
    private suspend fun annexCWalletWithMdl(walletId: String): Wallet =
        annexCWalletWithMdlAndHolderKey(walletId)

    /** [annexCWalletWithMdl] with a signing key, for Annex C tests that build a response. */
    private suspend fun annexCWalletWithMdlAndHolderKey(
        walletId: String,
        policy: AnnexCReaderPolicy? = AnnexCReaderPolicy.AllowUntrusted(),
        store: InMemoryCredentialStore = InMemoryCredentialStore(),
        givenName: CborElement? = null,
        onSign: () -> Unit = {},
    ): Wallet {
        // A managed crypto2 key, not an imported private JWK: Android's software provider only
        // accepts RSA private JWK material, so importing this Ed25519 key would fail there.
        val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder-key"),
                spec = KeySpec.Edwards(EdwardsCurve.ED25519),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val holderSigner = object : ManagedKeyMaterial by key {
            override val capabilities = key.capabilities.copy(signer = Signer { data, algorithm ->
                onSign()
                requireNotNull(key.capabilities.signer).sign(data, algorithm)
            })
        }
        val holderKeyStore = PreloadedKeyStore(
            WalletKeyInfo(keyId = holderSigner.id.value, keyType = "Ed25519"),
            managedKey = holderSigner,
        )
        store.addCredential(annexCBoundMdl(holderSigner, holderKeyStore, givenName))
        return Wallet(
            walletId = walletId,
            annexCReaderPolicy = policy,
            keyStore = holderKeyStore,
            didStore = PreloadedDidStore(WalletDidEntry(did = "did:key:custom", document = JsonObject(emptyMap()))),
            credentialStore = store,
        )
    }

    /**
     * The messages of a throwable and every cause beneath it.
     *
     * Annex C wraps reader-authentication failures in a positional message, so matching the outermost
     * message alone would pass for any rejection and prove nothing about which check fired.
     */
    private fun Throwable.causeChainMessages(): List<String> =
        generateSequence(this) { it.cause }.mapNotNull { it.message }.toList()

    private fun String.decodeBase64Url(): ByteArray =
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(this)

    private val displayJson = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private companion object {
        const val MOCK_ISSUER = "https://issuer.example"
        const val MOCK_CONFIGURATION_ID = "test-credential"
        const val READER_CERTIFICATE_BASE64 =
            "MIIBsTCCAVegAwIBAgIUJklaRrIjkEZlDdPk2+qPneHHD6kwCgYIKoZIzj0EAwIwLjEQMA4GA1UEAwwHRXhhbXBsZTENMAsGA1UECgwEVGVzdDELMAkGA1UEBhMCVVMwHhcNMjYwMzMxMDkwNDMwWhcNMjcwMzMxMDkwNDMwWjAuMRAwDgYDVQQDDAdFeGFtcGxlMQ0wCwYDVQQKDARUZXN0MQswCQYDVQQGEwJVUzBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABM4ukI9BoHfMYjKmokWc5GMiN7DJBQAPPZBHXHhwmuQE+JyeRcamM+uCS1N+naE0itVbs7fQ/5xbujSSK9pYdb6jUzBRMB0GA1UdDgQWBBSwjqgulcWH4AqTJwPjBGj3VGIAsTAfBgNVHSMEGDAWgBSwjqgulcWH4AqTJwPjBGj3VGIAsTAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIQCoWAleGRqR+kb+5SeRt/scogZPiQiM7wJ69tadEPPJwQIgdygIZSMQSXlxXbZ10QKtN6qSjggqFVUV4/Z2/pnBUBk="
        /** A second self-signed P-256 reader certificate, unrelated to [READER_CERTIFICATE_BASE64]. */
        const val OTHER_READER_CERTIFICATE_BASE64 =
            "MIIBzDCCAXGgAwIBAgIUePOjQNDuOrysvlG1mxyNml2jcdowCgYIKoZIzj0EAwIwMzEVMBMGA1UEAwwMT3RoZXIgUmVhZGVyMQ0wCwYDVQQKDARUZXN0MQswCQYDVQQGEwJVUzAeFw0yNjA4MDgwMzUxMDBaFw0zNjA4MDUwMzUxMDBaMDMxFTATBgNVBAMMDE90aGVyIFJlYWRlcjENMAsGA1UECgwEVGVzdDELMAkGA1UEBhMCVVMwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQNs2RBhi04sO0GTNchxPgYGqPqwgZb8KpuUM+opp5fgziyF2KmDOQs1YtIG2a+9St+5C38fLcaWDUGuwrSLxeGo2MwYTAdBgNVHQ4EFgQUvjfoXfSFM14SPJMzryov6FxnbrkwHwYDVR0jBBgwFoAUvjfoXfSFM14SPJMzryov6FxnbrkwDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCB4AwCgYIKoZIzj0EAwIDSQAwRgIhAJya7LMs0pjNW50GibaTk1i3QV4NXWfa3F6tv6JFgfG+AiEAwzZTMYiLt+Kh4yumndUoecTAp/fFdzvMRTHeZHamm3M="
    }

    private class RecordingDatabaseKeyProvider : DatabaseEncryptionKeyProvider {
        override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey =
            DatabaseEncryptionKey(ByteArray(32))

        override suspend fun deleteKey(walletId: String, databaseName: String) = Unit
    }

    private class RecordingMetadataRegistry : CredentialRegistry {
        val replacements = mutableListOf<Pair<String, List<RegistryEntry>>>()
        override val capabilities = UnavailableCredentialRegistry.capabilities

        override suspend fun replace(
            registryId: String,
            records: List<RegistryEntry>,
        ): CredentialRegistrationResult {
            replacements += registryId to records
            return CredentialRegistrationResult.Applied(records.size)
        }
    }

    /** Registry standing in for a platform whose registration call fails after the store committed. */
    private class FailingMetadataRegistry(private val failure: Throwable? = null) : CredentialRegistry {
        var replaceCalls = 0
        override val capabilities = UnavailableCredentialRegistry.capabilities

        override suspend fun replace(
            registryId: String,
            records: List<RegistryEntry>,
        ): CredentialRegistrationResult {
            replaceCalls++
            failure?.let { throw it }
            return CredentialRegistrationResult.Unavailable("Registry is unavailable")
        }
    }

    private class PreloadedKeyStore(
        private val keyInfo: WalletKeyInfo,
        private val key: Key? = null,
        private val managedKey: ManagedKeyMaterial? = null,
        private val failIfLegacyKeyRequested: Boolean = false,
        private val authorizationPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None,
    ) : PolicyAwareWalletKeyStore {
        var listKeysCalls = 0
        var managedKeyLookupCalls = 0
        val removedKeyIds = mutableListOf<String>()

        override suspend fun getKey(keyId: String): Key? {
            check(!failIfLegacyKeyRequested) { "Managed-key bootstrap must not load a legacy key" }
            return key.takeIf { keyId == keyInfo.keyId }
        }

        override suspend fun getCrypto2Key(keyId: String, usages: Set<KeyUsage>): ManagedKeyMaterial? {
            managedKeyLookupCalls++
            return managedKey.takeIf { keyId == keyInfo.keyId }
        }

        override suspend fun getPublicKeyMaterial(keyId: String): WalletPublicKeyMaterial? {
            val matchingKey = managedKey.takeIf { keyId == keyInfo.keyId } ?: return null
            val publicJwk = matchingKey.capabilities.publicKeyExporter
                ?.exportPublicKey() as? EncodedKey.Jwk
                ?: return null
            return WalletPublicKeyMaterial(publicJwk)
        }

        override suspend fun listKeys(): Flow<WalletKeyInfo> {
            listKeysCalls++
            return listOf(keyInfo).asFlow()
        }

        override suspend fun keyUseAuthorizationPolicy(keyId: String): KeyUseAuthorizationPolicy? =
            authorizationPolicy.takeIf { keyId == keyInfo.keyId }

        override suspend fun addKey(key: Key): String =
            error("Preloaded test key store should not add keys")

        override suspend fun removeKey(keyId: String): Boolean {
            removedKeyIds += keyId
            return true
        }
    }

    private class PreloadedDidStore(private val did: WalletDidEntry) : WalletDidStore {
        var listDidsCalls = 0
        val removedDids = mutableListOf<String>()

        override suspend fun getDid(did: String): WalletDidEntry? = this.did.takeIf { it.did == did }

        override suspend fun listDids(): Flow<WalletDidEntry> {
            listDidsCalls++
            return listOf(did).asFlow()
        }

        override suspend fun addDid(entry: WalletDidEntry) =
            error("Preloaded test DID store should not add DIDs")

        override suspend fun removeDid(did: String): Boolean {
            removedDids += did
            return true
        }
    }

    private class RecordingCredentialStore(
        private vararg val credentials: StoredCredential,
    ) : WalletCredentialStore {
        val removedCredentialIds = mutableListOf<String>()

        /** How often the wallet enumerated stored credentials, so tests can assert it never did. */
        var streamCount = 0
            private set

        override suspend fun getCredential(id: String): StoredCredential? = credentials.firstOrNull { it.id == id }

        override suspend fun listCredentials(): Flow<StoredCredential> {
            streamCount++
            return credentials.toList().asFlow()
        }

        override suspend fun addCredential(entry: StoredCredential) =
            error("Recording credential store should not add credentials in this test")

        override suspend fun removeCredential(id: String): Boolean {
            removedCredentialIds += id
            return true
        }
    }

    private class RecordingIssuanceSessionStore(
        vararg records: WalletIssuanceSessionRecord,
    ) : AtomicWalletIssuanceSessionStore {
        val records = records.associateByTo(linkedMapOf()) { it.id }

        override suspend fun get(id: String): WalletIssuanceSessionRecord? = records[id]
        override suspend fun list(): List<WalletIssuanceSessionRecord> = records.values.toList()
        override suspend fun put(record: WalletIssuanceSessionRecord) {
            records[record.id] = record
        }
        override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
            require(replacement == null || expected.id == replacement.id)
            if (records[expected.id] != expected) return false
            if (replacement == null) records.remove(expected.id) else records[expected.id] = replacement
            return true
        }
        override suspend fun remove(id: String): Boolean = records.remove(id) != null
    }
}
