package id.walt.scim.audit

import id.walt.scim.path.AttributePath
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * One structured record per mutating request (design §7.7). It names the changed attribute *paths* and never carries
 * attribute values, tokens or secrets. Where records are stored and for how long is host policy.
 */
data class ScimAuditRecord(
    val requestId: String,
    val tenantId: String,
    val connectionId: String,
    val principal: String,
    val credentialId: String?,
    val operation: Operation,
    val resourceType: String,
    val resourceId: String?,
    /** The HTTP status the request ended with. */
    val status: Int,
    val changedAttributes: Set<AttributePath> = emptySet(),
) {
    enum class Operation { CREATE, REPLACE, PATCH, DELETE }

    val succeeded: Boolean get() = status in 200..299
}

/** Receives audit records. Implementations must not throw; failures are logged and ignored. */
fun interface ScimAuditSink {
    fun record(record: ScimAuditRecord)

    companion object {
        private val log = KotlinLogging.logger("id.walt.scim.audit")

        /** Writes one log line per record at INFO. The default. */
        val LOG = ScimAuditSink { r ->
            log.info {
                "scim-audit request=${r.requestId} tenant=${r.tenantId} connection=${r.connectionId} " +
                    "principal=${r.principal} credential=${r.credentialId ?: "-"} op=${r.operation} " +
                    "type=${r.resourceType} id=${r.resourceId ?: "-"} status=${r.status} " +
                    "changed=${r.changedAttributes.joinToString(",")}"
            }
        }

        val NONE = ScimAuditSink { }
    }
}
