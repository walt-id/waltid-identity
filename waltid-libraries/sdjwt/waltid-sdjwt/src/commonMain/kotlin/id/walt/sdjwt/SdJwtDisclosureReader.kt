package id.walt.sdjwt

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Reuses one large scalar disclosure while an owner reads compact credentials. */
class SdJwtDisclosureReader : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SdJwtDisclosureReader>

    // A closed reader cannot be repopulated by a status read that was already in flight.
    private class Entry(val disclosure: SDisclosure?)
    private val closed = Entry(null)
    private val previous = MutableStateFlow(Entry(null))

    /** Parses and validates the entire compact token, including digest membership on payload resolution. */
    fun parse(compact: String): SDJwt = SDJwt.parse(compact) read@{ encoded ->
        if (encoded.length !in 4096..262144) return@read SDisclosure.parse(encoded)
        val entry = previous.value
        entry.disclosure?.takeIf { it.disclosure == encoded } ?: SDisclosure.parse(encoded).also {
            // Parsed primitives are immutable. Never share a caller-visible JSON object or array.
            if (entry !== closed && it.value is JsonPrimitive) previous.compareAndSet(entry, Entry(it))
        }
    }

    /** Releases the immutable wire text and value at the end of the owner's lifetime. */
    fun close() { previous.value = closed }
}
