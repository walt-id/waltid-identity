package id.walt.walletdemo.compose.android

import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import id.walt.credentials.formats.MdocsCredential
import id.walt.iso18013.annexc.AnnexCRequestBuilder
import id.walt.mobile.test.DigitalCredentialProviderTest
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.AnnexCReaderPolicy
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationTarget
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialsConfiguration
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.UI_ELEMENT_TIMEOUT
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real matcher without an issuer, signing key or presentation. */
@DigitalCredentialProviderTest
internal class DigitalCredentialRegistrationE2ETest : DigitalCredentialSharingE2E() {
    private val namespace = "org.iso.18013.5.1"
    private val type = "$namespace.mDL"
    private val store = InMemoryCredentialStore()
    private val config = WalletConfiguration(
        walletId = "picker-registration-test",
        persistence = WalletPersistence(credentialStore = { store }),
    )
    override val issuedCredentialIds = setOf("synthetic-card")
    override val wallet by lazy {
        runBlocking {
            store.addCredential(StoredCredential(
                id = issuedCredentialIds.single(),
                credential = MdocsCredential(
                    credentialData = buildJsonObject {
                        putJsonObject(namespace) { put("registration_probe", "Ada") }
                    },
                    signed = null,
                    docType = type,
                ),
            ))
            Wallet.open(fixture().context, config)
        }
    }

    @Test
    fun presenceExactMatchingAndWithdrawalAfterReopeningDisabled() = runBlocking {
        val fixture = fixture()
        val annex = AnnexCRequestBuilder.build(
            docType = type,
            requestedElements = mapOf(namespace to listOf("registration_probe")),
            nonce = ByteArray(16) { it.toByte() },
            recipientPublicKey = annexCReaderKey().publicCoseKey(),
        )
        val envelope = """{"requests":[${annexCRequestEntry(annex)}]}"""
        fixture.publish(policy = AnnexCReaderPolicy.AllowUntrusted())
        fixture.checkPicker(exact = false, offered = true)
        fixture.checkPicker(exact = true, offered = false)
        fixture.checkPicker(exact = false, offered = true, annex = envelope)
        fixture.publish(AndroidDigitalCredentialRegistry(fixture.context, includeClaimValues = true))
        fixture.checkPicker(exact = true, offered = true)
        fixture.checkPicker(exact = false, offered = false, annex = envelope)

        // Republish both routes so the withdrawal must remove a live entry from each database.
        fixture.publish(policy = AnnexCReaderPolicy.AllowUntrusted())
        fixture.checkPicker(exact = false, offered = true)
        fixture.checkPicker(exact = false, offered = true, annex = envelope)
        val reopened = Wallet.open(fixture.context, config)
        try {
            assertEquals(CredentialRegistrationResult.Applied(0), reopened.withdrawDigitalCredentialRegistration())
            assertEquals(issuedCredentialIds, reopened.credentials().map { it.id }.toSet())
            fixture.checkPicker(exact = false, offered = false)
            fixture.checkPicker(exact = false, offered = false, annex = envelope)
            assertEquals(CredentialRegistrationResult.Applied(0), reopened.withdrawDigitalCredentialRegistration())
        } finally {
            reopened.close()
        }
    }

    @Test
    fun withdrawalIsScopedAndAStaleOfferSurvivesAFailedRefreshUntilRetry() = runBlocking {
        val fixture = fixture()
        fixture.publish()

        val id = issuedCredentialIds.single()
        val other = InMemoryCredentialStore()
        other.addCredential(requireNotNull(store.getCredential(id)))
        var failRead = false
        val inventory = object : WalletCredentialStore by other {
            override suspend fun listCredentials(): Flow<StoredCredential> {
                check(!failRead) { "Test inventory read failed" }
                return other.listCredentials()
            }
        }
        val second = Wallet.open(fixture.context, config.copy(
            walletId = "other-picker-test",
            persistence = WalletPersistence(credentialStore = { inventory }),
            digitalCredentials = DigitalCredentialsConfiguration(
                registry = AndroidDigitalCredentialRegistry(fixture.context, includeClaimValues = true),
            ),
        ))
        try {
            assertEquals(CredentialRegistrationResult.Applied(1), second.refreshDigitalCredentialRegistration())
            assertEquals(CredentialRegistrationResult.Applied(0), wallet.withdrawDigitalCredentialRegistration())
            fixture.checkPicker(exact = true, offered = true)

            // The deletion commits, then a failed inventory read prevents the empty replacement.
            failRead = true
            assertTrue(second.deleteCredential(id))
            assertNull(other.getCredential(id))
            assertEquals(
                CredentialRegistrationResult.Unavailable("The platform could not register the stored credentials."),
                second.digitalCredentialRegistration.value,
            )
            fixture.checkPicker(exact = true, offered = true)

            failRead = false
            assertEquals(CredentialRegistrationResult.Applied(0), second.refreshDigitalCredentialRegistration())
            fixture.checkPicker(exact = false, offered = false)
        } finally {
            failRead = false
            second.withdrawDigitalCredentialRegistration()
            second.deleteLocalData()
        }
    }

    private suspend fun Fixture.publish(
        target: CredentialRegistrationTarget = CredentialRegistrationTarget.Platform,
        policy: AnnexCReaderPolicy? = null,
    ) {
        val enabled = Wallet.open(context, config.copy(
            digitalCredentials = DigitalCredentialsConfiguration(registry = target, annexCReaderPolicy = policy),
        ))
        try {
            assertEquals(CredentialRegistrationResult.Applied(1), enabled.refreshDigitalCredentialRegistration())
        } finally {
            enabled.close()
        }
    }

    private suspend fun Fixture.checkPicker(exact: Boolean, offered: Boolean, annex: String? = null) {
        val constraint = if (exact) ""","values":["Ada"]""" else ""
        val request = startCredentialRequest(
            annex ?: """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{
                "response_type":"vp_token","response_mode":"dc_api","nonce":"registration-test",
                "dcql_query":{"credentials":[{"id":"mdl","format":"mso_mdoc","meta":{"doctype_value":"$type"},
                "claims":[{"path":["$namespace","registration_probe"]$constraint}]}]}
            }}]}""",
        )
        try {
            if (offered) {
                val selector = By.pkg(CREDENTIAL_SELECTOR_PACKAGE)
                val candidate = device.wait(Until.findObject(By.copy(selector).textContains(type)), UI_ELEMENT_TIMEOUT)
                assertNotNull(pickerDiagnostic(request, type, candidateSelected = false), candidate)
                if (exact) {
                    device.findCredentialManagerText("View details")?.click()
                    val value = device.wait(Until.findObject(By.copy(selector).textContains("Ada")), UI_ELEMENT_TIMEOUT)
                    assertNotNull(pickerDiagnostic(request, type, candidateSelected = true), value)
                    device.pressBack()
                } else {
                    assertNull(device.findCredentialManagerText("Ada"))
                    if (annex == null) assertNull(device.findCredentialManagerText("View details"))
                }
                device.pressBack()
            } else {
                awaitUnsupportedRequestEmptyState(request, if (annex == null) "openid4vp-v1-unsigned" else "org-iso-mdoc", type)
            }
        } finally {
            request.abandon()
            withTimeout(10_000L) { request.awaitSettled() }
        }
    }

    @After
    fun removeTestWallet(): Unit = runBlocking {
        try {
            wallet.withdrawDigitalCredentialRegistration()
        } finally {
            wallet.deleteLocalData()
        }
    }
}
