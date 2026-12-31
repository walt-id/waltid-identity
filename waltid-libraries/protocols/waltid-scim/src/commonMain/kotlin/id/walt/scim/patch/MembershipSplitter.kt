package id.walt.scim.patch

import id.walt.scim.compat.CompatProfile
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.CompareOp
import id.walt.scim.filter.Filter
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.json.withoutIgnoreCase
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.store.MemberRef
import id.walt.scim.store.MembershipDelta
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Splits a Group PATCH into membership deltas and the remaining operations (design §4.4), for stores that implement
 * the membership SPI. Members are then never loaded for a write.
 *
 * - `add members` becomes `Add`, `replace members` becomes `ReplaceAll` (or `Add` with the opt-in
 *   `entraReplaceMembersAsAdditive`), `remove members` without a value becomes `ReplaceAll([])`.
 * - `remove members[value eq "x"]` and Entra's remove-with-value-list become `Remove`.
 * - Other member filters (`members[type eq "User"]`) become a [Step.RemoveMatching] step that the engine resolves
 *   against the member list.
 * - Members inside a path-less value are split out; the rest of the value stays a group operation.
 */
internal class MembershipSplitter(
    private val applier: PatchApplier,
    private val profile: CompatProfile,
    private val nestedGroups: Boolean,
) {
    sealed interface Step {
        data class Delta(val delta: MembershipDelta) : Step
        data class RemoveMatching(val filter: Filter) : Step
    }

    class Split(val groupOperations: List<PatchOperation>, val steps: List<Step>)

    fun split(type: ResourceTypeDefinition, operations: List<PatchOperation>): Split {
        val groupOps = ArrayList<PatchOperation>()
        val steps = ArrayList<Step>()
        for (operation in operations) {
            val rawPath = operation.path
            if (rawPath == null) {
                val value = operation.value as? JsonObject
                val membersKey = value?.keys?.firstOrNull { it.equals(MEMBERS, ignoreCase = true) }
                if (value == null || membersKey == null) {
                    groupOps += operation
                    continue
                }
                steps += Step.Delta(wholeMembers(operation.op, value[membersKey]))
                val rest = value.withoutIgnoreCase(membersKey)
                if (rest.isNotEmpty()) groupOps += operation.copy(value = rest)
                continue
            }
            val path = applier.parsePath(rawPath)
            val attribute = path.attribute
            val isMembers = attribute.name.equals(MEMBERS, ignoreCase = true) &&
                (attribute.schemaUrn == null || attribute.schemaUrn.equals(type.schemaUrn, ignoreCase = true))
            if (!isMembers) {
                groupOps += operation
                continue
            }
            if (path.subAttribute != null) {
                // value, type and $ref are immutable and display is read-only (RFC 7643 §4.2).
                throw ScimException.badRequest(ScimType.MUTABILITY, "Member references cannot be modified in place: $rawPath")
            }
            val filter = path.filter
            steps += when {
                filter == null -> when (operation.op) {
                    PatchOperation.Op.REMOVE -> if (operation.value == null || operation.value == JsonNull) {
                        Step.Delta(MembershipDelta.ReplaceAll(emptyList()))
                    } else {
                        if (!profile.lenient) {
                            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "A remove operation must not carry a value")
                        }
                        Step.Delta(MembershipDelta.Remove(listedIds(operation.value)))
                    }
                    else -> Step.Delta(wholeMembers(operation.op, operation.value))
                }
                operation.op != PatchOperation.Op.REMOVE ->
                    throw ScimException.badRequest(ScimType.MUTABILITY, "Member references cannot be modified in place: $rawPath")
                else -> valueIds(filter)?.let { Step.Delta(MembershipDelta.Remove(it)) } ?: Step.RemoveMatching(filter)
            }
        }
        return Split(groupOps, steps)
    }

    private fun wholeMembers(op: PatchOperation.Op, value: JsonElement?): MembershipDelta {
        val refs = memberRefs(value)
        return when (op) {
            PatchOperation.Op.ADD -> MembershipDelta.Add(refs)
            PatchOperation.Op.REPLACE ->
                if (profile.entraReplaceMembersAsAdditive) MembershipDelta.Add(refs) else MembershipDelta.ReplaceAll(refs)
            PatchOperation.Op.REMOVE -> MembershipDelta.Remove(refs.map { it.value })
        }
    }

    /** Parses member values. `display` and `$ref` are accepted and not authoritative (design §9.2 row 4). */
    fun memberRefs(value: JsonElement?): List<MemberRef> {
        val items: List<JsonElement> = when (value) {
            null, JsonNull -> emptyList()
            is JsonArray -> value
            is JsonObject -> if (profile.lenient) listOf(value)
            else throw ScimException.badRequest(ScimType.INVALID_VALUE, "members must be an array")
            else -> throw ScimException.badRequest(ScimType.INVALID_VALUE, "members must be an array of objects")
        }
        return items.map { item ->
            val obj = item as? JsonObject
                ?: throw ScimException.badRequest(ScimType.INVALID_VALUE, "Each member must be an object")
            val id = (obj.getIgnoreCase("value") as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
                ?: throw ScimException.badRequest(ScimType.INVALID_VALUE, "Each member needs a string value")
            val type = (obj.getIgnoreCase("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
            checkMemberType(type)
            MemberRef(id, type?.let { canonicalType(it) })
        }.distinctBy { it.value }
    }

    private fun listedIds(value: JsonElement?): List<String> {
        val listed: JsonElement? = when (value) {
            is JsonObject -> value.getIgnoreCase(MEMBERS) ?: value
            else -> value
        }
        return memberRefs(listed).map { it.value }
    }

    /** `value eq "x"`, or several of them joined with `or`. */
    private fun valueIds(filter: Filter): List<String>? = when (filter) {
        is Filter.Compare ->
            if (filter.op == CompareOp.EQ && filter.path.schemaUrn == null && filter.path.subAttribute == null &&
                filter.path.name.equals("value", ignoreCase = true) && filter.value.isString
            ) listOf(filter.value.content) else null
        is Filter.Or -> {
            val left = valueIds(filter.left)
            val right = valueIds(filter.right)
            if (left != null && right != null) left + right else null
        }
        else -> null
    }

    fun checkMemberType(type: String?) {
        if (type == null) return
        when {
            type.equals("User", ignoreCase = true) -> Unit
            type.equals("Group", ignoreCase = true) -> if (!nestedGroups) {
                throw ScimException.badRequest(ScimType.INVALID_VALUE, "Nested groups are not supported by this server")
            }
            else -> throw ScimException.badRequest(ScimType.INVALID_VALUE, "Unknown member type: $type")
        }
    }

    private fun canonicalType(type: String) = if (type.equals("Group", ignoreCase = true)) "Group" else "User"

    companion object {
        const val MEMBERS = "members"
    }
}
