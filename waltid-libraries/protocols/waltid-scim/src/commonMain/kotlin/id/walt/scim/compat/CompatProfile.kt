package id.walt.scim.compat

import id.walt.scim.ScimUrns
import id.walt.scim.document.CompatMode
import id.walt.scim.document.UnknownAttributePolicy
import id.walt.scim.path.AttributePath

/** The provisioning client a connection serves. Selects the documented vendor variants (design §9.2). */
enum class ClientProfile { GENERIC, ENTRA, OKTA, ONELOGIN }

/**
 * How one connection's input is interpreted (design §9). Resolved per connection, so a tenant can run
 * Entra-lenient on one connection and RFC mode on another. Output is always standard SCIM.
 *
 * Rules that change meaning are separate opt-ins and are never part of lenient-by-default.
 *
 * @property groupPatchNoContent answer a successful Group PATCH with 204 instead of 200 (Entra expects 204).
 *   A request that names `attributes` always gets 200 with the resource (RFC 7644 §3.5.2).
 * @property emptyStringClears attributes for which `""` unassigns the value, as Entra's validator expects. Everywhere
 *   else an empty string is an ordinary value. `null` always unassigns a non-required attribute.
 * @property entraReplaceMembersAsAdditive treat `replace members` as `add members`. A documented hazard (§9.2 row 13),
 *   off by default and never implied by a profile.
 * @property oneLoginGroupPatch accept OneLogin's Group PATCH body without `Operations`.
 * @property requireIfMatch reject PUT, PATCH and DELETE without `If-Match` (428). Off by default because mainstream
 *   clients never send it.
 * @property responseContentType overrides the response media type for this connection (OneLogin wants
 *   `application/json`). Used by the HTTP layer.
 * @property acceptRawAuthorizationToken accept `Authorization: <token>` with no scheme (Okta OIN "Header" auth). Used
 *   by the HTTP layer.
 */
data class CompatProfile(
    val mode: CompatMode = CompatMode.LENIENT,
    val unknownAttributes: UnknownAttributePolicy = mode.defaultUnknownAttributePolicy,
    val client: ClientProfile = ClientProfile.GENERIC,
    val groupPatchNoContent: Boolean = client == ClientProfile.ENTRA,
    val emptyStringClears: Set<AttributePath> = if (client == ClientProfile.ENTRA) ENTRA_CLEARABLE else emptySet(),
    val entraReplaceMembersAsAdditive: Boolean = false,
    val oneLoginGroupPatch: Boolean = client == ClientProfile.ONELOGIN,
    val requireIfMatch: Boolean = false,
    val responseContentType: String? = if (client == ClientProfile.ONELOGIN) "application/json" else null,
    val acceptRawAuthorizationToken: Boolean = false,
) {
    val lenient: Boolean get() = mode == CompatMode.LENIENT
    val interop: Boolean get() = mode == CompatMode.INTEROP_PROFILE

    /** True if `""` written to [path] should unassign it under this profile. */
    fun clearsOnEmptyString(path: AttributePath): Boolean =
        lenient && emptyStringClears.any { it.sameAs(path) || (it.subAttribute == null && it.sameAs(path.parent)) }

    companion object {
        /** RFC input plus the documented vendor variants. The default. */
        val LENIENT = CompatProfile()

        /** Exactly what RFC 7643 and RFC 7644 allow. Never rejects a request the RFC permits. */
        val RFC = CompatProfile(mode = CompatMode.RFC)

        /** The narrower interop-profile rules (opt-in). Rejects some RFC-valid requests by design. */
        val INTEROP = CompatProfile(mode = CompatMode.INTEROP_PROFILE)

        /** Microsoft Entra ID, both the default job and the `aadOptscim062020` job. */
        fun entra() = CompatProfile(client = ClientProfile.ENTRA)

        /** Okta, OIN-style and AIW apps. */
        fun okta() = CompatProfile(client = ClientProfile.OKTA)

        /** OneLogin. Its group PATCH shape is only accepted under this profile. */
        fun oneLogin() = CompatProfile(client = ClientProfile.ONELOGIN)

        /** Attributes Entra's validator clears with `""` (design §9.2 row 10). */
        val ENTRA_CLEARABLE: Set<AttributePath> = setOf(
            "displayName", "nickName", "title", "userType", "preferredLanguage", "locale", "timezone", "profileUrl",
            "name", "externalId",
        ).map { AttributePath(null, it) }.toSet() + setOf(
            "employeeNumber", "costCenter", "organization", "division", "department", "manager",
        ).map { AttributePath(ScimUrns.ENTERPRISE_USER, it) }
    }
}
