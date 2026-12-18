package id.walt.scim

/** Schema and message URNs defined by RFC 7643 and RFC 7644. */
object ScimUrns {
    const val CORE_USER = "urn:ietf:params:scim:schemas:core:2.0:User"
    const val CORE_GROUP = "urn:ietf:params:scim:schemas:core:2.0:Group"
    const val ENTERPRISE_USER = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User"

    const val SERVICE_PROVIDER_CONFIG = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"
    const val RESOURCE_TYPE = "urn:ietf:params:scim:schemas:core:2.0:ResourceType"
    const val SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Schema"

    const val LIST_RESPONSE = "urn:ietf:params:scim:api:messages:2.0:ListResponse"
    const val PATCH_OP = "urn:ietf:params:scim:api:messages:2.0:PatchOp"
    const val ERROR = "urn:ietf:params:scim:api:messages:2.0:Error"
}

/** The content type every SCIM response uses (RFC 7644 §3.1). */
const val SCIM_CONTENT_TYPE = "application/scim+json"
