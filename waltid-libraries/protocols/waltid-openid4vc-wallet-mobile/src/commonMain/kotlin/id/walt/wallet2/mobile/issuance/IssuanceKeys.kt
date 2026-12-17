@file:OptIn(id.walt.wallet2.handlers.WalletIssuanceIntegrationApi::class)

package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.ReviewedCredentialSelection
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.did.dids.Crypto2DidService
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.handlers.CredentialHolderBinding
import id.walt.wallet2.handlers.WalletCredentialSelection
import id.walt.wallet2.handlers.WalletIssuanceOfferReview
import id.walt.wallet2.handlers.WalletIssuanceOfferReview.PreparedCredential
import id.walt.wallet2.handlers.WalletIssuanceOfferRequest
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.mobile.identity.WalletKeyType
import id.walt.wallet2.mobile.identity.SigningIdentityKeyPolicy
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.SigningIdentityState
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import io.ktor.http.URLParserException
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** Chooses the issuance holder and owns generated batch keys until the session accepts them. */
internal class IssuanceKeys(
    private val keyStore: PolicyAwareWalletKeyStore,
    private val didStore: WalletDidStore,
    private val signingIdentityManager: SigningIdentityManager?,
    private val defaultKeyUseAuthorizationPolicy: KeyUseAuthorizationPolicy,
    private val generateAndPersistHolderKey: suspend (WalletKeyType, KeyUseAuthorizationPolicy) -> Key,
) {
    suspend fun offerRequest(request: IssuanceRequest): WalletIssuanceOfferRequest {
        val (offer, keyId, did, keyPolicy) = request
        val active = if (keyId == null) signingIdentityManager?.state() else null
        val identity = (active as? SigningIdentityState.Active)?.identity
        check(signingIdentityManager == null || active == null || identity != null) { "The wallet requires an active signing identity" }
        val selectedKeyId = keyId ?: identity?.keyId ?: keyStore.getDefaultKeyMaterial()?.keyId
            ?: error("No holder key is available for credential issuance")
        val restriction = keyPolicy.takeUnless { it == SigningIdentityKeyPolicy.GeneralPurpose }?.name
        val selectedDid = did
        // URL and JSON parser diagnostics can contain the entire offer.
        return try {
            when (offer) {
                is CredentialOfferInput.Uri -> WalletIssuanceOfferRequest(
                    offerUrl = Url(offer.value.trim()),
                    offerJson = null,
                    keyId = selectedKeyId,
                    did = selectedDid,
                    requiredKeyPolicy = restriction,
                )
                is CredentialOfferInput.InlineJson -> WalletIssuanceOfferRequest(
                    offerUrl = null,
                    offerJson = Json.parseToJsonElement(offer.value).jsonObject,
                    keyId = selectedKeyId,
                    did = selectedDid,
                    requiredKeyPolicy = restriction,
                )
            }
        } catch (_: URLParserException) {
            throw IllegalArgumentException("Invalid credential offer URL")
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid credential offer")
        }
    }

    suspend fun checkPolicy(keyId: String, policy: String) {
        requireNotNull(signingIdentityManager) { "Restricted holder-key policy requires a managed signing identity" }
            .requireKeyPolicy(keyId, SigningIdentityKeyPolicy.valueOf(policy))
    }

    suspend fun create(
        count: Int,
        keyType: WalletKeyType? = null,
        didMethod: String? = null,
        keyUseAuthorizationPolicy: KeyUseAuthorizationPolicy? = null,
    ): List<IssuanceHolderBinding> {
        require(count >= 1) { "At least one holder key must be requested" }
        return signingIdentityManager?.withActiveIdentity { identity ->
            generate(count, keyType, didMethod, keyUseAuthorizationPolicy ?: identity.authorization)
        } ?: generate(count, keyType, didMethod, keyUseAuthorizationPolicy ?: defaultKeyUseAuthorizationPolicy)
    }

    private suspend fun generate(
        count: Int,
        keyType: WalletKeyType?,
        didMethod: String?,
        policy: KeyUseAuthorizationPolicy,
    ): List<IssuanceHolderBinding> {
        if (didMethod != null) WalletDidSupport.ensureInitialized()
        val created = mutableListOf<IssuanceHolderBinding>()
        try {
            repeat(count) {
                currentCoroutineContext().ensureActive()
                val key = generateAndPersistHolderKey(keyType ?: WalletKeyType.secp256r1, policy)
                created += IssuanceHolderBinding(key.id.value)
                currentCoroutineContext().ensureActive()
                if (didMethod == null) return@repeat
                val registered = Crypto2DidService.registerByKey(didMethod, key)
                created[created.lastIndex] = IssuanceHolderBinding(key.id.value, registered.did)
                didStore.addDid(WalletDidEntry(registered.did, registered.didDocument.toJsonObject()))
            }
            currentCoroutineContext().ensureActive()
            return created
        } catch (cause: Throwable) {
            cleanupHolderKeys(created, cause)
            throw cause
        }
    }

    suspend fun <T> withSelections(
        credentials: List<IssuanceCredentialSelection>?,
        operation: suspend (
            List<ReviewedCredentialSelection>?,
            (suspend (WalletIssuanceOfferReview) -> List<PreparedCredential>?)?,
            () -> Unit,
        ) -> T,
    ): T {
        val requested = credentials?.toList()
        val reviewed = requested?.map { selection ->
            val configuration = selection.credentialConfigurationId
            val dataset = selection.credentialIdentifier
            when (val holders = selection.holders) {
                is IssuanceHolders.Existing -> ReviewedCredentialSelection.Existing(WalletCredentialSelection(
                    configuration, dataset, holders.bindings.map { CredentialHolderBinding(it.keyId, it.did) },
                ))
                is IssuanceHolders.NewKeys -> ReviewedCredentialSelection.NewKeys(configuration, dataset, holders.count)
            }
        }
        val generated = mutableListOf<IssuanceHolderBinding>()
        var accepted = false
        var failure: Throwable? = null
        try {
            if (requested == null) return operation(null, null) { accepted = true }
            return operation(reviewed, { review ->
                val session = review.session
                val previous = review.acceptedCredentials
                if (previous != null) {
                    require(requested == previous.map { it.toMobileSelection() }) {
                        "Cannot change accepted holders. Start a new issuance session."
                    }
                    return@operation null
                }
                requested.forEach { selection ->
                    require(session.offer.credentials.any { it.configurationId == selection.credentialConfigurationId }) { "Credential configuration was not offered" }
                    val holders = selection.holders
                    val count = when (holders) {
                        is IssuanceHolders.Existing -> holders.bindings.size
                        is IssuanceHolders.NewKeys -> holders.count
                    }
                    require(count in 1..(session.batchSize ?: 1)) { "Requested copies exceed the issuer's batch limit" }
                    review.requiredHolderKeyId?.let { keyId ->
                        require(holders is IssuanceHolders.Existing && holders.bindings.all { it.keyId == keyId }) {
                            "The required key policy limits issuance to the selected identity"
                        }
                    }
                }
                requested.map { selection ->
                    val holders = selection.holders
                    val bindings = when (holders) {
                        is IssuanceHolders.Existing -> holders.bindings
                        is IssuanceHolders.NewKeys -> create(holders.count).also { generated += it }
                    }
                    PreparedCredential(
                        WalletCredentialSelection(
                            selection.credentialConfigurationId, selection.credentialIdentifier,
                            bindings.map { CredentialHolderBinding(it.keyId, it.did) },
                        ),
                        generatedForOffer = holders is IssuanceHolders.NewKeys,
                    )
                }
            }, { accepted = true })
        } catch (cause: Throwable) {
            failure = cause
            throw cause
        } finally {
            if (!accepted) cleanupHolderKeys(generated, failure)
        }
    }

    private suspend fun cleanupHolderKeys(bindings: List<IssuanceHolderBinding>, cause: Throwable?) =
        withContext(NonCancellable) {
            var failure = cause
            fun remember(error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
            for (binding in bindings) {
                try { binding.did?.let { didStore.removeDid(it) } }
                catch (error: Throwable) { remember(error) }
                try { keyStore.removeKey(binding.keyId) }
                catch (error: Throwable) { remember(error) }
            }
            if (cause == null) failure?.let { throw it }
        }
}

internal fun PreparedCredential.toMobileSelection() = IssuanceCredentialSelection(
    selection.credentialConfigurationId,
    if (generatedForOffer) IssuanceHolders.NewKeys(selection.holderBindings.size)
    else IssuanceHolders.Existing(selection.holderBindings.map { IssuanceHolderBinding(requireNotNull(it.keyId), it.did) }),
    selection.credentialIdentifier,
)
