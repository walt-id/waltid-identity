package id.walt.verifier.openid.transactiondata

fun filterTransactionDataForCredentialId(
    transactionData: List<String>?,
    credentialId: String,
): List<String> = decodeList(transactionData.orEmpty())
    .filter { credentialId in it.transactionData.credentialIds }
    .map { it.encoded }

/**
 * Resolve one actual authorizing credential, even when a referenced query permits multiple matches.
 * Call before building any proof because each matching presentation would bind this same item.
 */
fun <T : Any> DecodedTransactionData.singleAuthorizer(
    selected: Map<String, List<T>>,
    invalidSelection: () -> Nothing = {
        throw IllegalArgumentException("transaction_data credential_ids must reference exactly one selected credential for transaction authorization")
    },
): T = selected.filterKeys { it in transactionData.credentialIds }.values.flatten().singleOrNull() ?: invalidSelection()
