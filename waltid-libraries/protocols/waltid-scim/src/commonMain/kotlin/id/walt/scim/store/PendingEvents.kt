package id.walt.scim.store

import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.lifecycle.ScimLifecycleEvent.Kind
import id.walt.scim.path.AttributePath
import kotlin.time.Instant

/**
 * The lifecycle events a pending write will cause, computed by the library before the store commits (design §10.2).
 *
 * A store that runs a transactional outbox calls [finalize] with the committed id, version and revision and writes the
 * returned events in the same transaction as the change. A relay then publishes them at least once, and consumers
 * dedupe on [ScimLifecycleEvent.eventId], which stays the same on every redelivery. Stores without an outbox ignore
 * this object; the engine still notifies its post-commit listener.
 */
class PendingEvents internal constructor(
    private val context: EventContext?,
    val kinds: List<Kind>,
    val changedAttributes: Set<AttributePath>,
    /** Requested membership changes. For the membership-delta path the effective sets come from the store. */
    val membersAdded: Set<String>,
    val membersRemoved: Set<String>,
    private val eventIds: Map<Kind, String>,
) {
    internal class EventContext(
        val tenantId: String,
        val connectionId: String,
        val requestId: String,
        val resourceType: String,
        val externalId: String?,
        val occurredAt: Instant,
        val newEventId: () -> String,
    )

    val isEmpty: Boolean get() = kinds.isEmpty()

    /**
     * The events for the committed write. A `MEMBERSHIP_CHANGED` event with no effective change is dropped, so a
     * client's retry of an already applied change causes no churn downstream.
     */
    fun finalize(
        resourceId: String,
        version: String,
        revision: Long,
        membersAdded: Set<String> = this.membersAdded,
        membersRemoved: Set<String> = this.membersRemoved,
    ): List<ScimLifecycleEvent> {
        val ctx = context ?: return emptyList()
        return kinds.mapNotNull { kind ->
            if (kind == Kind.MEMBERSHIP_CHANGED && membersAdded.isEmpty() && membersRemoved.isEmpty()) return@mapNotNull null
            ScimLifecycleEvent(
                eventId = eventIds.getValue(kind),
                kind = kind,
                tenantId = ctx.tenantId,
                connectionId = ctx.connectionId,
                requestId = ctx.requestId,
                resourceType = ctx.resourceType,
                resourceId = resourceId,
                externalId = ctx.externalId,
                version = version,
                revision = revision,
                occurredAt = ctx.occurredAt,
                changedAttributes = if (kind == Kind.UPDATED) changedAttributes else emptySet(),
                membersAdded = if (kind == Kind.MEMBERSHIP_CHANGED) membersAdded else emptySet(),
                membersRemoved = if (kind == Kind.MEMBERSHIP_CHANGED) membersRemoved else emptySet(),
            )
        }
    }

    /**
     * The event for a Group whose membership changed because a User was deleted in the same transaction (design §4.6).
     * Stores call it once per affected group. [eventId] must be stable for the outbox; the library derives one from the
     * delete event's id and the group id when it is not given.
     */
    fun forAffectedGroup(
        groupId: String,
        version: String,
        revision: Long,
        removedMemberId: String,
        eventId: String? = null,
    ): ScimLifecycleEvent? {
        val ctx = context ?: return null
        val deleteId = eventIds[Kind.DELETED] ?: return null
        return ScimLifecycleEvent(
            eventId = eventId ?: "$deleteId/$groupId",
            kind = Kind.MEMBERSHIP_CHANGED,
            tenantId = ctx.tenantId,
            connectionId = ctx.connectionId,
            requestId = ctx.requestId,
            resourceType = "Group",
            resourceId = groupId,
            externalId = null,
            version = version,
            revision = revision,
            occurredAt = ctx.occurredAt,
            membersRemoved = setOf(removedMemberId),
        )
    }

    override fun toString(): String = "PendingEvents(kinds=$kinds, changedAttributes=$changedAttributes)"

    companion object {
        /** No events, for example for stores used without an engine. */
        val NONE = PendingEvents(null, emptyList(), emptySet(), emptySet(), emptySet(), emptyMap())

        internal fun of(
            context: EventContext,
            kinds: List<Kind>,
            changedAttributes: Set<AttributePath> = emptySet(),
            membersAdded: Set<String> = emptySet(),
            membersRemoved: Set<String> = emptySet(),
        ) = PendingEvents(
            context, kinds, changedAttributes, membersAdded, membersRemoved,
            kinds.associateWith { context.newEventId() },
        )
    }
}
