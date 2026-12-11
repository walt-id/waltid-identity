package id.walt.walletdemo.transactions

import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun demoTransactionProfiles(advertised: Set<String>): List<TransactionDataProfile> {
    val schemas = Json.parseToJsonElement(DEMO_TRANSACTION_PROFILES).jsonObject
    val payment = TransactionDataProfile.payment(allowMdoc = true)
    return advertised.sorted().mapNotNull { type ->
        if (type == payment.type) payment else schemas[type]?.jsonObject?.let { schema ->
            TransactionDataProfile(type, schema.toString(), schema.getValue("title").jsonPrimitive.content)
        }
    }
}
