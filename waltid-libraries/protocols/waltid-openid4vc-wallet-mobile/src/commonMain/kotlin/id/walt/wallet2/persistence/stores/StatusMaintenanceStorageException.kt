package id.walt.wallet2.persistence.stores

/** SQLite rejected a restricted maintenance read or write. No wallet or SQL text is retained. */
internal class StatusMaintenanceStorageException(code: Int) :
    RuntimeException("Wallet maintenance storage unavailable (SQLite $code)")
