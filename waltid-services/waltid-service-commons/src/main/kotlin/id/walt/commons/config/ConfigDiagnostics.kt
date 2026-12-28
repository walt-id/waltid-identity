package id.walt.commons.config

import com.sksamuel.hoplite.ConfigException
import com.sksamuel.hoplite.ConfigFailure
import com.sksamuel.hoplite.Pos
import com.typesafe.config.ConfigException as HoconException
import kotlin.reflect.KClass
import kotlin.reflect.KType

// Carry only the safe summary through wrappers without replacing the caller's original exception.
internal class ConfigDiagnostic(val summary: String) : Exception(summary, null, false, false)

internal fun Throwable.configurationDiagnostic(): String? {
    val seen = mutableSetOf<Throwable>()
    var fallback: String? = null
    for (error in generateSequence(this) { it.cause }.takeWhile(seen::add)) {
        error.suppressed.filterIsInstance<ConfigDiagnostic>().lastOrNull()?.let { return it.summary }
        if (error is ConfigException) fallback = "configuration load failed"
    }
    return fallback
}

// Field names come from constructor parameters. Node paths, source names and descriptions can contain secrets.
internal fun ConfigFailure.safeDescription(): String = when (this) {
    is ConfigFailure.MultipleFailures -> failures.list.describeFailures()
    is ConfigFailure.DataClassFieldErrors -> errors.list.describeFailures()
    is ConfigFailure.CollectionElementErrors -> errors.list.describeFailures()
    is ConfigFailure.ParamFailure -> "${param.name}: ${error.safeDescription()}"
    is ConfigFailure.MissingConfigValue -> "missing required ${type.displayName()}"
    is ConfigFailure.DecodeError -> "expected ${target.displayName()}${node.pos.location()}"
    is ConfigFailure.NumberConversionError -> "expected ${type.displayName()}${node.pos.location()}"
    is ConfigFailure.InvalidEnumConstant -> "expected ${type.displayName()}${node.pos.location()}"
    is ConfigFailure.NullValueForNonNullField -> "null is not allowed${node.pos.location()}"
    is ConfigFailure.UnknownPath, is ConfigFailure.UnknownSource -> "file not found"
    is ConfigFailure.ErrorOpeningPath -> "cannot open file"
    is ConfigFailure.EmptyConfigSource -> "empty configuration file"
    is ConfigFailure.UnresolvedSubstitution -> "unresolved substitution${node.pos.location()}"
    is ConfigFailure.PropertySourceFailure -> when (val error = cause) {
        is HoconException.UnresolvedSubstitution -> "unresolved substitution${error.location()}"
        is HoconException.Parse -> "syntax error${error.location()}"
        else -> "cannot parse configuration source"
    }
    else -> "invalid configuration"
}

private fun List<ConfigFailure>.describeFailures() = joinToString("; ", limit = 5) { it.safeDescription() }

private fun KType.displayName() = (classifier as? KClass<*>)?.simpleName ?: "declared type"

private fun Pos.location() = when (this) {
    is Pos.LinePos -> " at line $line"
    is Pos.LineColPos -> " at line $line, column $col"
    else -> ""
}

private fun HoconException.location() = origin()?.lineNumber()?.takeIf { it > 0 }?.let { " at line $it" }.orEmpty()
