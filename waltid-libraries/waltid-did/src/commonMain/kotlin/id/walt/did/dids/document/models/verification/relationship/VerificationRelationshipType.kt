package id.walt.did.dids.document.models.verification.relationship

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * Enumerated type representing verification relationship types according to the respective section [DID Core](https://www.w3.org/TR/did-core/#verification-relationships) specification
 */
@OptIn(ExperimentalJsExport::class)
@JsExport
@Serializable
enum class VerificationRelationshipType {
    /** The controller authorizes assertions, such as signing credentials. */
    @SerialName("assertionMethod")
    AssertionMethod,

    /** The controller authorizes authentication, such as proving control in a challenge. */
    @SerialName("authentication")
    Authentication,

    /** The controller authorizes delegation of a capability to another party. */
    @SerialName("capabilityDelegation")
    CapabilityDelegation,

    /** The controller authorizes exercising a capability. */
    @SerialName("capabilityInvocation")
    CapabilityInvocation,

    /** The controller authorizes establishing shared secrets with a peer. */
    @SerialName("keyAgreement")
    KeyAgreement;

    /** Returns the exact DID document property name for this relationship. */
    override fun toString(): String {
        return when (this) {
            AssertionMethod -> "assertionMethod"
            Authentication -> "authentication"
            CapabilityDelegation -> "capabilityDelegation"
            CapabilityInvocation -> "capabilityInvocation"
            KeyAgreement -> "keyAgreement"
        }
    }
}
