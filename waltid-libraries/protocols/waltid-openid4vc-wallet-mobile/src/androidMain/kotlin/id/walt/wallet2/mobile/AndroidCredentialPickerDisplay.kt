package id.walt.wallet2.mobile

import android.content.Context
import id.walt.wallet2.mobile.digitalcredentials.MAX_FIELD_DISPLAY_LENGTH
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Display text for Credential Manager. Matcher values are supplied separately by the registry. */
internal class AndroidCredentialPickerDisplay(private val context: Context) {
    fun label(path: List<String>): String {
        val qualified = path.joinToString(context.getString(R.string.waltid_picker_path_separator), transform = ::label)
        if (qualified.length <= MAX_FIELD_DISPLAY_LENGTH) return qualified

        // Preserve the leaf as well as the start of the path so long paths still identify the field.
        val half = (MAX_FIELD_DISPLAY_LENGTH - ELLIPSIS.length) / 2
        return qualified.take(half).trimEnd { it.isHighSurrogate() } +
            ELLIPSIS + qualified.takeLast(half).trimStart { it.isLowSurrogate() }
    }

    fun label(key: String): String {
        val resource = when (key) {
            "address" -> R.string.waltid_picker_address
            "home_address" -> R.string.waltid_picker_home_address
            "work_address" -> R.string.waltid_picker_work_address
            "city", "locality" -> R.string.waltid_picker_city
            "qualifications" -> R.string.waltid_picker_qualifications
            "driving_privileges" -> R.string.waltid_picker_driving_privileges
            "given_name" -> R.string.waltid_picker_given_name
            "family_name" -> R.string.waltid_picker_family_name
            else -> null
        }
        if (resource != null) return context.getString(resource)
        return key.replace(KeySeparators, " ").trim().replaceFirstChar { it.titlecase() }
            .ifEmpty { context.getString(R.string.waltid_picker_field) }
            .truncateDisplay()
    }

    fun value(valueJson: String, scalar: JsonPrimitive?): String? {
        if (scalar != null) return scalar.content.truncateDisplay()

        val container = valueJson.firstOrNull { !it.isWhitespace() }
        if (container != '[' && container != '{') return null
        if (valueJson.length > MAX_COMPOUND_JSON_LENGTH) {
            return context.getString(
                if (container == '[') R.string.waltid_picker_stored_list else R.string.waltid_picker_stored_object
            )
        }

        val compound = try {
            Json.parseToJsonElement(valueJson)
        } catch (_: SerializationException) {
            return null
        }
        // The picker receives stored metadata before the request is evaluated. Include only the
        // top-level count so this string cannot expose nested values or imply their disclosure.
        return when (compound) {
            is JsonArray -> context.resources.getQuantityString(
                R.plurals.waltid_picker_stored_entries, compound.size, compound.size
            )
            is JsonObject -> context.resources.getQuantityString(
                R.plurals.waltid_picker_stored_fields, compound.size, compound.size
            )
            else -> null
        }?.truncateDisplay()
    }

    private fun String.truncateDisplay(): String =
        if (length <= MAX_FIELD_DISPLAY_LENGTH) this
        else take(MAX_FIELD_DISPLAY_LENGTH - ELLIPSIS.length).trimEnd { it.isHighSurrogate() } + ELLIPSIS

    private companion object {
        const val MAX_COMPOUND_JSON_LENGTH = 4_096
        const val ELLIPSIS = "…"
        val KeySeparators = Regex("[\\s_-]+")
    }
}
