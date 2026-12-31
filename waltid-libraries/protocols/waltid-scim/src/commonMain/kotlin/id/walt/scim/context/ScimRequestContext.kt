package id.walt.scim.context

import id.walt.scim.compat.CompatProfile

/**
 * The visibility and uniqueness scope of a request: tenant plus provisioning domain.
 *
 * Never compare [domainId] alone. Connection ids are only unique inside a tenant, so two tenants may both have a
 * connection called "entra-prod". Stores key every query, uniqueness index and membership lookup on the whole value.
 */
data class ProvisioningScope(val tenantId: String, val domainId: String) {
    init {
        require(tenantId.isNotBlank()) { "tenantId must not be blank" }
        require(domainId.isNotBlank()) { "domainId must not be blank" }
    }

    companion object {
        /** The default model: each connection is its own domain. */
        fun perConnection(tenantId: String, connectionId: String) = ProvisioningScope(tenantId, connectionId)

        /** All connections of a tenant share one domain. */
        fun perTenant(tenantId: String) = ProvisioningScope(tenantId, tenantId)
    }
}

/** How the provisioning client authenticated. */
enum class AuthMethod { STATIC_BEARER, OAUTH_CLIENT_CREDENTIALS, JWT_ASSERTION, OTHER }

/**
 * Who authenticated: the provisioning client, as identified by the host's authenticator.
 *
 * @property subject client id, token subject, or issuer and subject for workload identity federation.
 * @property credentialId which token or secret was used, so audit records survive credential rotation.
 */
data class ScimPrincipal(
    val subject: String,
    val credentialId: String? = null,
    val scopes: Set<String> = emptySet(),
    val method: AuthMethod = AuthMethod.OTHER,
)

/** An operation a credential may perform on a resource type (design §5.3). */
data class ScimPermission(val resourceType: String, val action: Action) {
    /** READ: GET and search. CREATE: POST. UPDATE: PUT and PATCH. DELETE: DELETE. */
    enum class Action { READ, CREATE, UPDATE, DELETE }

    companion object {
        /** Full access to the given resource types. The default for clients whose tokens carry no scopes. */
        fun all(vararg resourceTypes: String): Set<ScimPermission> =
            resourceTypes.flatMap { type -> Action.entries.map { ScimPermission(type, it) } }.toSet()

        /** Read-only access, for example for an audit connection. */
        fun readOnly(vararg resourceTypes: String): Set<ScimPermission> =
            resourceTypes.map { ScimPermission(it, Action.READ) }.toSet()
    }
}

/** The HTTP preconditions a client sent. Values are the raw header values. */
data class Preconditions(val ifMatch: String? = null, val ifNoneMatch: String? = null)

/**
 * Everything the library and the store need to know about a request. The host builds it before calling the engine
 * (in the server module, a `ScimContextResolver` does); the library never derives tenant or domain from the request
 * body.
 *
 * @property baseUri the SCIM base URI for this connection, without a trailing slash, used for `meta.location`.
 * @property requestId server-generated, or adopted from an inbound `traceparent` or `X-Request-ID`. Ties audit records
 *   and events back to the request.
 * @property compat the connection's compatibility profile (design §9).
 */
data class ScimRequestContext(
    val tenantId: String,
    val connectionId: String,
    val scope: ProvisioningScope,
    val principal: ScimPrincipal,
    val permissions: Set<ScimPermission>,
    val requestId: String,
    val baseUri: String,
    val preconditions: Preconditions = Preconditions(),
    val compat: CompatProfile = CompatProfile.LENIENT,
    val userAgent: String? = null,
) {
    init {
        require(scope.tenantId == tenantId) {
            "The provisioning scope must belong to the request's tenant ($tenantId), not ${scope.tenantId}"
        }
        require(!baseUri.endsWith("/")) { "baseUri must not end with '/'" }
    }

    fun can(resourceType: String, action: ScimPermission.Action): Boolean =
        permissions.any { it.resourceType.equals(resourceType, ignoreCase = true) && it.action == action }
}
