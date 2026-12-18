package id.walt.scim.document

/**
 * What to do with an attribute, sub-attribute or extension that is not registered in the schema registry.
 *
 * Opaque data is client-supplied and unvalidated. Hosts must never turn it into roles, permissions,
 * entitlements or credential state. Data that should mean something is registered as a schema extension instead.
 */
enum class UnknownAttributePolicy {
    /** Store it and return it unchanged, so it survives a round trip. The default in lenient mode. */
    PRESERVE_OPAQUE,

    /** Discard it silently on input. */
    DROP,

    /** Fail the request with 400 `invalidSyntax`. The default in RFC and interop-profile modes. */
    REJECT,
}

/**
 * How strictly client input is interpreted.
 *
 * - [LENIENT]: everything RFC 7644 allows, plus documented vendor variants (added with the compatibility layer).
 * - [RFC]: exactly what RFC 7643 and RFC 7644 allow. It never rejects a request the RFC permits.
 * - [INTEROP_PROFILE]: an opt-in, narrower profile on top of the RFC. It rejects some RFC-valid requests by design.
 */
enum class CompatMode {
    LENIENT,
    RFC,
    INTEROP_PROFILE;

    val defaultUnknownAttributePolicy: UnknownAttributePolicy
        get() = if (this == LENIENT) UnknownAttributePolicy.PRESERVE_OPAQUE else UnknownAttributePolicy.REJECT
}
