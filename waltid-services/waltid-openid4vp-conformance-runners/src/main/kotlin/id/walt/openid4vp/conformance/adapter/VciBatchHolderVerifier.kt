package id.walt.openid4vp.conformance.adapter

import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.crypto2.keys.KeyUsage
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier2.verification.Verifier2PresentationValidator
import id.walt.wallet2.data.HolderKeyBindingOrigin
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.handlers.BuildVpTokenRequest
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/** Verify only the two PID copies returned by this issuance. The suite deliberately reverses them. */
class VciBatchHolderVerifier(
    private val format: String,
    private val resolveWallet: suspend () -> Wallet?,
) {
    internal suspend fun verify(credentialIds: Set<String>, holderKeyIds: List<String>): Boolean {
        try {
            val remainingKeys = holderKeyIds.toMutableSet()
            if (credentialIds.size != 2 || remainingKeys.size != 2) return false
            val wallet = resolveWallet() ?: return false
            val thumbprints = mutableSetOf<String>()
            for (id in credentialIds) {
                val stored = wallet.findCredential(id) ?: return false
                if (stored.id != id || stored.holderKeyBinding?.origin != HolderKeyBindingOrigin.ISSUANCE) return false
                // Resolve the opaque stored reference for signing. The wallet checks both its public
                // material and the credential key against the persisted thumbprint.
                val holder = wallet.resolveHolderKey(stored, setOf(KeyUsage.SIGN))
                val thumbprint = holder.binding.publicKeyThumbprint.value
                if (!remainingKeys.remove(holder.keyMaterial.keyId) || !thumbprints.add(thumbprint)) return false
                if (!verifyPresentation(wallet, stored, thumbprint)) return false
            }
            return remainingKeys.isEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Key resolution and verification exceptions can include credential or key material.
            return false
        }
    }

    /** No network dispatch or signing override. Verifier2 checks a fresh challenge for each selection. */
    private suspend fun verifyPresentation(wallet: Wallet, stored: StoredCredential, thumbprint: String): Boolean {
        val query = when (format) {
            "sd_jwt_vc" -> CredentialQuery("pid", CredentialFormat.DC_SD_JWT,
                meta = SdJwtVcMeta(vctValues = listOf("urn:eudi:pid:1")))
            "mdoc" -> CredentialQuery("pid", CredentialFormat.MSO_MDOC,
                meta = MsoMdocMeta(doctypeValue = "eu.europa.ec.eudi.pid.1"))
            else -> return false
        }
        val nonce = UUID.randomUUID().toString()
        val responseUri = "https://verifier.example/response"
        val request = AuthorizationRequest(
            clientId = "redirect_uri:$responseUri", responseUri = responseUri, nonce = nonce,
            responseType = OpenID4VPResponseType.VP_TOKEN, responseMode = OpenID4VPResponseMode.DIRECT_POST,
            dcqlQuery = DcqlQuery(credentials = listOf(query)),
        )
        val token = WalletPresentationHandler.buildVpToken(
            wallet,
            BuildVpTokenRequest(Url("https://verifier.example/request"),
                selectedCredentialIds = mapOf(query.id to listOf(stored.id))),
            resolveAuthorizationRequest = { ResolvedAuthorizationRequest.Plain(request) },
        ).vpToken
        val presentation = Json.parseToJsonElement(token).jsonObject.getValue(query.id).jsonArray.single().jsonPrimitive.content
        val presented = Verifier2PresentationValidator.validatePresentation(
            presentation, query.format, request.clientId, nonce, responseUri, originalClaimsQuery = null,
            isDcApi = false, isEncrypted = false, verifierOrigin = null, jwkThumbprint = null,
        ).getOrThrow().credentials.single()

        // Bind the proof to this exact issuer-signed credential, even if an older copy uses the same key.
        val key = presented.getHolderCrypto2Key() ?: return false
        if (Jwk.sha256Thumbprint(key.exportPublicJwk()) != thumbprint) return false
        val original = stored.credential
        return when {
            original is SdJwtCredential && presented is SdJwtCredential ->
                original.signed == presented.signed &&
                    CredentialSignaturePolicy().verify(presented, PolicyExecutionContext.Empty).isSuccess
            original is MdocsCredential && presented is MdocsCredential ->
                original.document.issuerSigned.issuerAuth.serialize()
                    .contentEquals(presented.document.issuerSigned.issuerAuth.serialize())
            else -> false
        }
    }
}
