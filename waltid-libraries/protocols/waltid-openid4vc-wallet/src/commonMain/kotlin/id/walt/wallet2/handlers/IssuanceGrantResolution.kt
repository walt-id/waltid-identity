package id.walt.wallet2.handlers

import id.walt.errors.ClientRequestException
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.offers.CredentialOffer
import id.waltid.openid4vci.wallet.authorization.AuthorizationRequestBuilder
import id.waltid.openid4vci.wallet.credential.CredentialRequestBuilder
import id.waltid.openid4vci.wallet.DiscoveryException
import id.waltid.openid4vci.wallet.metadata.AuthorizationServerIssuerMismatchException
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import id.waltid.openid4vci.wallet.metadata.ResolvedAuthorizationServerMetadata
import kotlinx.coroutines.CancellationException

internal data class ResolvedIssuanceGrant(
    val grant: WalletIssuanceGrant,
    val server: ResolvedAuthorizationServerMetadata,
)

/** The released single request chooses its selector explicitly. Other paths negotiate it. */
internal enum class AuthorizationSelection {
    NEGOTIATED, SCOPE, DETAILS;

    fun scope(issuer: CredentialIssuerMetadata, ids: List<String>, server: AuthorizationServerMetadata): String? =
        when (this) {
            NEGOTIATED -> CredentialRequestBuilder.authorizationScope(issuer, ids, server)
            SCOPE -> issuer.requireCredentialScope(ids.single())
            DETAILS -> {
                val advertised = server.authorizationDetailsTypesSupported
                // Older scoped offers allow an explicit details request without discovery of supported types.
                if (advertised == null) issuer.requireCredentialScope(ids.single())
                else require("openid_credential" in advertised) { "Server does not support openid_credential details" }
                null
            }
        }
}

internal fun AuthorizationServerMetadata.requireBrowserSelection(
    issuer: CredentialIssuerMetadata,
    ids: List<String>,
    selection: AuthorizationSelection = AuthorizationSelection.NEGOTIATED,
    usePkce: Boolean = true,
) {
    require(!authorizationEndpoint.isNullOrBlank() && !tokenEndpoint.isNullOrBlank())
    require(requirePushedAuthorizationRequests != true || !pushedAuthorizationRequestEndpoint.isNullOrBlank()) {
        "Authorization server requires PAR but has no endpoint"
    }
    require(!usePkce || AuthorizationRequestBuilder.supportsS256(this)) { "Authorization requires S256 PKCE" }
    selection.scope(issuer, ids, this)
}

/** Bind the chosen grant to one declared authorization server before presenting or accepting the offer. */
internal suspend fun IssuerMetadataResolver.resolveIssuanceGrant(
    offer: CredentialOffer?,
    issuer: CredentialIssuerMetadata,
    preferred: WalletIssuanceGrant = WalletIssuanceGrant.AUTHORIZATION_CODE,
    required: WalletIssuanceGrant? = null,
    endpoints: IssuanceEndpointPolicy? = null,
    configurationIds: List<String> = offer?.credentialConfigurationIds.orEmpty(),
    allowSubset: Boolean = false,
    selection: AuthorizationSelection = AuthorizationSelection.NEGOTIATED,
    usePkce: Boolean = true,
    requireUniqueServer: Boolean = false,
): ResolvedIssuanceGrant {
    val offered = offer?.getGrantTypes().orEmpty()
    val candidates = buildList {
        if (offered.isEmpty() || GrantType.AuthorizationCode in offered) add(WalletIssuanceGrant.AUTHORIZATION_CODE)
        if (GrantType.PreAuthorizedCode in offered) add(WalletIssuanceGrant.PRE_AUTHORIZED_CODE)
    }.sortedBy { it != preferred }
    val servers = mutableMapOf<String, ResolvedAuthorizationServerMetadata>()
    val failures = mutableMapOf<String, Exception>()
    for (grant in candidates) {
        if (required != null && required != grant) continue
        val browser = grant == WalletIssuanceGrant.AUTHORIZATION_CODE
        val wireGrant = if (browser) GrantType.AuthorizationCode.value else GrantType.PreAuthorizedCode.value
        var eligible: ResolvedIssuanceGrant? = null
        var partial: ResolvedIssuanceGrant? = null
        for (server in grantServers(offer, grant, issuer).distinct()) {
            if (server in failures) continue
            val resolution = try {
                servers.getOrPut(server) {
                    endpoints?.identifier(server)
                    resolveDeclaredServer(server).also { endpoints?.check(it.metadata) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: AuthorizationServerIssuerMismatchException) {
                throw error
            } catch (error: Exception) {
                failures[server] = error
                continue
            }
            val metadata = resolution.metadata
            if (metadata.tokenEndpoint.isNullOrBlank() || (browser && metadata.authorizationEndpoint.isNullOrBlank())) continue
            // Explicit offers supply the pre-authorized code even when the server omits its optional grant list.
            if (metadata.grantTypesSupported?.contains(wireGrant) == false) continue
            val candidate = ResolvedIssuanceGrant(grant, resolution)
            if (!browser) return candidate
            fun supports(ids: List<String>) = try {
                metadata.requireBrowserSelection(issuer, ids, selection, usePkce)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            if (supports(configurationIds)) {
                if (!requireUniqueServer) return candidate
                if (eligible != null) throw ClientRequestException("Use a retained session to choose the authorization server")
                eligible = candidate
            } else if (allowSubset && partial == null && configurationIds.any { supports(listOf(it)) }) {
                partial = candidate
            }
        }
        // Split callers must be able to verify the server independently before handing back a code.
        if (eligible != null && failures.isEmpty()) return eligible
        // Keep the preferred grant, but only after looking for a server that covers the whole offer.
        if (partial != null) return partial
    }
    if (failures.isNotEmpty()) {
        throw failures.values.firstOrNull { it !is DiscoveryException.Http || !it.missing } ?: failures.values.first()
    }
    throw ClientRequestException("No usable issuance grant is supported by the advertised authorization servers")
}

internal fun grantServers(
    offer: CredentialOffer?, grant: WalletIssuanceGrant, issuer: CredentialIssuerMetadata,
): List<String> {
    val declared = issuer.authorizationServerIssuers()
    val server = when (grant) {
        WalletIssuanceGrant.AUTHORIZATION_CODE -> offer?.grants?.authorizationCode?.authorizationServer
        WalletIssuanceGrant.PRE_AUTHORIZED_CODE -> offer?.grants?.preAuthorizedCode?.authorizationServer
    } ?: return declared
    require(declared.size > 1 && server in declared) {
        "Offer authorization_server must identify one of multiple declared authorization servers"
    }
    return listOf(server)
}

internal suspend fun IssuerMetadataResolver.resolveDeclaredServer(server: String): ResolvedAuthorizationServerMetadata =
    resolveAuthorizationServerMetadataDetailed(server).also {
        require(it.metadata.issuer == server) { "Authorization server metadata issuer does not match the selected server" }
    }

/** Identifies the declared server that owns a token endpoint supplied to the stateless API. */
internal suspend fun IssuerMetadataResolver.resolveTokenServer(
    issuer: CredentialIssuerMetadata,
    tokenEndpoint: String,
    selected: String? = null,
): ResolvedAuthorizationServerMetadata {
    val declared = issuer.authorizationServerIssuers().distinct()
    if (selected != null) {
        if (selected !in declared) throw ClientRequestException("Selected authorization server is not declared by the credential issuer")
        val resolution = resolveDeclaredServer(selected)
        if (resolution.metadata.tokenEndpoint != tokenEndpoint ||
            resolution.metadata.grantTypesSupported?.contains(GrantType.PreAuthorizedCode.value) == false) {
            throw ClientRequestException("Selected authorization server does not support this endpoint and pre-authorized grant")
        }
        return resolution
    }
    val matches = declared.map { resolveDeclaredServer(it) }
        .filter { it.metadata.tokenEndpoint == tokenEndpoint }
    require(matches.size <= 1) { "Several authorization servers share this token endpoint. Use a retained issuance session." }
    return matches.singleOrNull() ?: error("Token endpoint does not match any declared authorization server")
}
