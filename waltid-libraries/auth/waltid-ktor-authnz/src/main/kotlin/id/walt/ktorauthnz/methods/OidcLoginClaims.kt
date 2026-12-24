package id.walt.ktorauthnz.methods

import id.walt.ktorauthnz.methods.sessiondata.OidcSessionAuthenticatedData
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val EMAIL = "email"
private const val EMAIL_VERIFIED = "email_verified"

/**
 * The claims of an OIDC login, from its ID token and from the userinfo response, which the login accepts only for the ID
 * token's subject (OIDC Core 1.0, 5.3.2). A claim of the ID token, which is signed for this login, is never replaced by the
 * userinfo endpoint's, not even when its value is null or structured.
 *
 * `email` and `email_verified` are one pair: the flag says whether the user has proven to own the address of its own source
 * (OIDC Core 1.0, 5.1). So both come from the source of the `email` claim, the ID token if it has one (even an unusable
 * one, as for every claim), else userinfo. Contradictory evidence counts against the address: if the other source says
 * `email_verified: false` for the same address or for no address, the pair is unverified. If the source of the address
 * sends no flag, the other source's flag for the same address counts. A provider that sends no flag still supplies its
 * address.
 *
 * The same address is the same mailbox: the same local part, letter for letter, which a mail server may tell apart by
 * case, at the same domain, in any case (RFC 5321, 2.4).
 */
fun oidcLoginClaims(idToken: JsonObject?, userInfo: JsonObject?): JsonObject {
    val fromIdToken = idToken.orEmpty()
    val fromUserInfo = userInfo.orEmpty()
    val claims = (fromUserInfo + fromIdToken).toMutableMap()

    val (selected, other) = if (EMAIL in fromIdToken) fromIdToken to fromUserInfo else fromUserInfo to fromIdToken
    // Without a usable address, `email_verified` describes none and stays an ordinary claim.
    val address = selected.address() ?: return JsonObject(claims)

    claims.remove(EMAIL_VERIFIED)
    val otherAddress = other.address()
    val sameAddress = otherAddress != null && sameMailbox(otherAddress, address)
    val contradicted = other.verification() == false && (otherAddress == null || sameAddress)
    // The other source's flag also counts for the same address, where the source of the address sends none.
    val flag = if (contradicted) JsonPrimitive(false) else selected[EMAIL_VERIFIED] ?: other[EMAIL_VERIFIED]?.takeIf { sameAddress }
    flag?.let { claims[EMAIL_VERIFIED] = it }
    return JsonObject(claims)
}

/** [oidcLoginClaims] of this login. */
fun OidcSessionAuthenticatedData.loginClaims(): JsonObject = oidcLoginClaims(idTokenClaims, userInfoClaims)

private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

/** The local parts exactly, the domains in any case; text without an `@` only exactly. */
private fun sameMailbox(a: String, b: String): Boolean {
    val at = a.lastIndexOf('@')
    if (at < 0 || at != b.lastIndexOf('@')) return a == b
    return a.regionMatches(0, b, 0, at) && a.substring(at).equals(b.substring(at), ignoreCase = true)
}

private fun JsonObject.address(): String? =
    (this[EMAIL] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

/** `email_verified` as sent: a boolean, or the text of one in any case. Anything else says nothing. */
private fun JsonObject.verification(): Boolean? =
    (this[EMAIL_VERIFIED] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.lowercase()?.toBooleanStrictOrNull()
