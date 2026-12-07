package examples

// doc-snippet:start kotlin-custodian
import id.walt.wallet2.custody.enterprise.EnterpriseIdentityKeyCustodian
import io.ktor.client.HttpClient
import io.ktor.http.Url

fun custodian(client: HttpClient, accountId: String) =
    EnterpriseIdentityKeyCustodian(client, Url("https://enterprise.example/v1/org.kms"), id = accountId)
// doc-snippet:end kotlin-custodian
