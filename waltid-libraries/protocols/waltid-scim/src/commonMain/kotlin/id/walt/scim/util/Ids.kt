package id.walt.scim.util

import kotlin.random.Random

/** Random identifiers. */
object Ids {
    /** A random UUID (version 4) in its canonical text form. */
    fun randomUuid(random: Random = Random.Default): String {
        val bytes = random.nextBytes(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte() // version 4
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte() // IETF variant
        val hex = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}
