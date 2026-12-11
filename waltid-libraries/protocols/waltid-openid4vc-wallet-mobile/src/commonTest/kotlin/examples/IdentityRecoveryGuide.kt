package examples

// doc-snippet:start kotlin-create-recoverable
import id.walt.wallet2.mobile.identity.*

suspend fun createWithBackup(
    manager: SigningIdentityManager,
    choose: suspend (List<SigningIdentityCreationOption>) -> SigningIdentityCreationOption?,
    unavailable: (List<SigningIdentityFailure>) -> Unit,
): SigningIdentityOperationResult? {
    return when (val choices = manager.creationOptions(SigningIdentityIntent.Recoverable)) {
        is SigningIdentityCreationOptions.Available -> {
            val selected = choose(listOf(choices.recommended) + choices.alternatives) ?: return null
            manager.create(selected)
        }
        is SigningIdentityCreationOptions.Unavailable -> {
            unavailable(choices.reasons)
            null
        }
    }
}
// doc-snippet:end kotlin-create-recoverable

// doc-snippet:start kotlin-backup-restore
suspend fun backUp(
    manager: SigningIdentityManager,
    identity: SigningIdentity,
    choose: suspend (List<SigningIdentityBackupOption>) -> SigningIdentityBackupOption?,
): SigningIdentityOperationResult? {
    val option = choose(manager.backupOptions(identity.id)) ?: return null
    return manager.backup(option)
}

suspend fun restoreKey(
    manager: SigningIdentityManager,
    select: suspend (SigningIdentityRecoveryDiscovery) -> SigningIdentityRecoveryCandidate?,
    choose: suspend (List<SigningIdentityRestorationOption>) -> SigningIdentityRestorationOption?,
): SigningIdentityOperationResult? {
    val candidate = select(manager.discoverRecovery()) ?: return null
    val option = choose(manager.restorationOptions(candidate)) ?: return null
    return manager.restore(option)
}
// doc-snippet:end kotlin-backup-restore
