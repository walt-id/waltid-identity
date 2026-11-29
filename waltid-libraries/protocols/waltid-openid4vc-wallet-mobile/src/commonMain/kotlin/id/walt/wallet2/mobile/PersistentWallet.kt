package id.walt.wallet2.mobile

import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.did.dids.Crypto2DidService
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.handlers.WalletIssuanceSessionStore
import id.walt.wallet2.mobile.credentials.StatusEnrollment
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.identity.SigningIdentityJournal
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.toKeySpec
import id.walt.wallet2.mobile.migration.MigrationStorage
import id.walt.wallet2.mobile.migration.WalletMigration
import id.walt.wallet2.mobile.presentation.NativeScaPresentationAuthorizer
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.wallet2.persistence.stores.WalletSigningKeyStore
import kotlin.uuid.Uuid

/** Builds the same protocol, signing and registration services for either persistence choice. */
internal fun openPersistentWallet(
    config: WalletConfiguration,
    keyProvider: PlatformManagedKeyProvider,
    keyStore: WalletSigningKeyStore,
    didStore: WalletDidStore,
    journal: SigningIdentityJournal,
    credentialStore: WalletCredentialStore,
    issuanceSessionStore: WalletIssuanceSessionStore,
    migration: MigrationStorage,
    managedStatus: Boolean,
    enrollment: StatusEnrollment?,
    didService: Crypto2DidService,
    registry: CredentialRegistry,
    registrationProjection: RegistryProjection,
    proximityTransportFactory: BleProximityTransportFactory?,
    proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter?,
    proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory?,
    persistenceOwner: WalletPersistenceOwner?,
    deleteLocalPersistence: suspend () -> Unit,
): Wallet {
    return Wallet(
        scaAuthorizer = NativeScaPresentationAuthorizer(keyProvider, migration.log),
        walletId = config.walletId,
        createSigningIdentityManager = { lifecycle, onActive ->
            SigningIdentityManager(
                config.signingIdentity, config.keyAuthorization.policy, config.keyAuthorization.prompt,
                keyStore, didStore, keyProvider, journal, didService, onActive, lifecycle,
            )
        },
        keyStore = keyStore,
        didStore = didStore,
        managedCredentialStatus = managedStatus,
        statusMaintenance = enrollment,
        credentialStore = credentialStore,
        receiptKey = {
            val receiptId = "wallet_receipt_" + id.walt.wallet2.mobile.migration.migrationDigest(config.walletId)
            keyStore.getCrypto2Key(receiptId, setOf(KeyUsage.SIGN)) ?: keyStore.generateKey(WalletKeyCreationRequest(
                id = KeyId(receiptId),
                requirements = WalletKeyRequirements(
                    spec = id.walt.crypto2.keys.KeySpec.Ec(id.walt.crypto2.keys.EcCurve.P256),
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                    protection = id.walt.wallet2.persistence.keys.WalletKeyProtection.NativeStorage,
                ),
                prompt = config.keyAuthorization.prompt,
            ))
        },
        migrationStore = WalletMigration(migration, credentialStore, config.issuance.migrationProfiles, config.issuance.receiptTrust),
        issuanceSessionStore = issuanceSessionStore,
        runKeyUseAuthorizationPreflight = { keyType, policy ->
            keyStore.preflight(
                WalletKeyRequirements(
                    spec = keyType.toKeySpec(),
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                    authorizationPolicy = policy,
                )
            )
        },
        defaultKeyUseAuthorizationPolicy = config.keyAuthorization.policy,
        generateAndPersistHolderKey = { keyType, policy ->
            keyStore.generateKey(WalletKeyCreationRequest(
                id = KeyId("wallet_holder_${Uuid.random()}"),
                requirements = WalletKeyRequirements(keyType.toKeySpec(), setOf(KeyUsage.SIGN, KeyUsage.VERIFY), policy),
                prompt = config.keyAuthorization.prompt,
            ))
        },
        attestationConfig = config.issuance.attestation,
        walletProviderConfig = config.issuance.walletProvider,
        preferredLocales = config.preferredLocales,
        receiptTrust = config.issuance.receiptTrust,
        transactionDataProfiles = config.presentation.transactionDataProfiles,
        paymentCredentialIssuers = config.presentation.paymentCredentialIssuers,
        clientIdTrustConfiguration = config.presentation.verifierTrust,
        credentialIssuerMetadataTrustResolver = config.issuance.metadataTrustResolver,
        onEvent = config.onEvent,
        credentialRegistry = registry,
        registrationProjection = registrationProjection,
        onDigitalCredentialRegistryChanged = config.digitalCredentials.onRegistrationChanged,
        readerTrustEvaluator = config.digitalCredentials.readerTrustEvaluator,
        proximityTransportFactory = proximityTransportFactory,
        proximityNfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
        proximityWifiAwareTransportFactory = proximityWifiAwareTransportFactory,
        persistenceOwner = persistenceOwner,
        deleteLocalPersistence = deleteLocalPersistence,
    )
}

/** Live resources and reopen recipe used only for explicit erasure. */
internal class WalletPersistenceOwner(
    val close: suspend () -> Unit,
    val openForDeletion: suspend () -> Wallet,
    val storageLease: WalletStorageLease? = null,
    val reserveHostErasure: (suspend () -> Unit)? = null,
    val eraseHost: (suspend () -> Unit)? = null,
)
