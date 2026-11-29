package id.walt.wallet2.mobile

import app.cash.sqldelight.db.SqlDriver

/** One OS-backed shared lease. Its durable byte survives removal of the encrypted database. */
internal interface BuiltInStorageFence {
    fun reserve()
    fun share()
    fun stage(): Int
    fun stage(value: Int)
    fun close()
}

/** Keep an unlinked database out of a background worker's hands for the full lifetime of its driver. */
internal inline fun withMaintenanceFence(fence: BuiltInStorageFence, open: () -> SqlDriver?): SqlDriver? {
    try {
        if (fence.stage() == 0) {
            val driver = open()
            if (driver != null) return object : SqlDriver by driver {
                override fun close() {
                    try { driver.close() } finally { fence.close() }
                }
            }
        }
        fence.close()
        return null
    } catch (failure: Throwable) {
        fence.close()
        throw failure
    }
}
