package id.walt.scim.filter

import id.walt.scim.path.AttributePath
import kotlinx.serialization.json.JsonPrimitive

/** Comparison operators from RFC 7644 §3.4.2.2. `pr` is modelled separately as [Filter.Present]. */
enum class CompareOp(val value: String) {
    EQ("eq"), NE("ne"), CO("co"), SW("sw"), EW("ew"), GT("gt"), GE("ge"), LT("lt"), LE("le");

    companion object {
        fun parse(word: String): CompareOp? = entries.firstOrNull { it.value.equals(word, ignoreCase = true) }
    }
}

/** Filter operators a store can declare support for, including the logical ones. */
enum class FilterOp { EQ, NE, CO, SW, EW, GT, GE, LT, LE, PR, AND, OR, NOT, VALUE_PATH }

/**
 * The parsed form of a SCIM filter (RFC 7644 §3.4.2.2). Stores translate this tree into their own queries;
 * [FilterEvaluator] evaluates it in memory.
 */
sealed interface Filter {
    /** `path op value`. [value] is a string, number, boolean or JSON null. */
    data class Compare(val path: AttributePath, val op: CompareOp, val value: JsonPrimitive) : Filter

    /** `path pr`. */
    data class Present(val path: AttributePath) : Filter

    data class And(val left: Filter, val right: Filter) : Filter
    data class Or(val left: Filter, val right: Filter) : Filter
    data class Not(val filter: Filter) : Filter

    /** `attribute[filter]`, for example `emails[type eq "work"]`. Paths inside [filter] are relative to [attribute]. */
    data class ValuePath(val attribute: AttributePath, val filter: Filter) : Filter
}

/** Every operator used in this filter. */
fun Filter.operators(): Set<FilterOp> = when (this) {
    is Filter.Compare -> setOf(FilterOp.valueOf(op.name))
    is Filter.Present -> setOf(FilterOp.PR)
    is Filter.And -> left.operators() + right.operators() + FilterOp.AND
    is Filter.Or -> left.operators() + right.operators() + FilterOp.OR
    is Filter.Not -> filter.operators() + FilterOp.NOT
    is Filter.ValuePath -> filter.operators() + FilterOp.VALUE_PATH
}

/** Every attribute path this filter reads. Paths inside a value path are returned as `attribute.sub`. */
fun Filter.attributePaths(): Set<AttributePath> = when (this) {
    is Filter.Compare -> setOf(path)
    is Filter.Present -> setOf(path)
    is Filter.And -> left.attributePaths() + right.attributePaths()
    is Filter.Or -> left.attributePaths() + right.attributePaths()
    is Filter.Not -> filter.attributePaths()
    is Filter.ValuePath -> filter.attributePaths().map { inner ->
        attribute.copy(subAttribute = inner.name)
    }.toSet() + attribute
}
