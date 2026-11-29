package id.walt.wallet2.mobile.identity

/** Durable preparation precedes provider effects. Activation publishes the DID and key together. */
internal interface SigningIdentityJournal {
    suspend fun read(): IdentityRecord?
    suspend fun write(expected: IdentityRecord, record: IdentityRecord)
    suspend fun reserve(record: IdentityRecord)
    suspend fun activate(expected: IdentityRecord, record: IdentityRecord, recovery: RecoveryRecord?, confirmation: RecoveryConfirmation): SigningIdentity
    suspend fun rollback(record: IdentityRecord)
}
