package id.walt.verifier2.sdjwt

import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.keys.KeyManager
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.LocalResolver
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier2.OSSVerifier2FeatureCatalog
import id.walt.verifier2.OSSVerifier2ServiceConfig
import id.walt.verifier2.RedisTestServer
import id.walt.verifier2.AesGcmSessionValueCodec
import id.walt.verifier2.RedisVerificationSessionRepository
import id.walt.verifier2.SessionEncryptionKey
import id.walt.verifier2.VerificationSessionValueCodec
import id.walt.verifier2.Verifier2Service
import id.walt.verifier2.configurePlugins
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.useBoundVerifierAddress
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.server.routing.routing
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A whole SD-JWT VC presentation with the sessions in Redis: the wallet fetches the request, posts its response,
 * and the operator reads the result, each through a session that the store serialised and read back.
 *
 * With an encrypted response, the session read back carries no `crypto2EphemeralDecryptionKey`, which is
 * `@Transient`. The verifier must decrypt with `ephemeralDecryptionKey` instead.
 *
 * With an encrypted store, Redis holds neither the session id nor the presented claim, and the plain store is the
 * control that shows the claim reaches the stored session.
 */
@Tag("redis")
class RedisSessionStoreSdJwtVcIntegrationTest {

    private val query = DcqlQuery(
        credentials = listOf(
            CredentialQuery(
                id = "my_pid",
                format = CredentialFormat.DC_SD_JWT,
                meta = SdJwtVcMeta(vctValues = listOf(SD_JWT_VC_TEST_VCT)),
                claims = listOf(ClaimsQuery(pathStrings = listOf("given_name"))),
            )
        )
    )

    private val holderDid = "did:key:zDnaeYb7DakQWmYkrLkmsVERAazF5Ya1G5nxbSnQcLJZ8Cr17"

    private suspend fun holderKey() = KeyManager.resolveSerializedKey(
        """{"type":"jwk","jwk":{"kty":"EC","d":"QN9Y3k_3Hy2OV0C5Pmez_ObEXJKcXonnMg3xTpcLOAg","crv":"P-256","kid":"KmQ8TOSmhg1UV9nQfQaTQ5wwbHrEgOENvJ_3AlEriAw","x":"eTT2WdzlmOWBItdgSmsqB1_BP69wfuwOe1IYvaY1WdI","y":"wbOu3GP02JiOVIRQ_ufWLRNOmDB6seYAabCmsGBfr_4"}}"""
    )

    private fun select(credential: DigitalCredential): suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>> = { q ->
        val disclosures = (credential as? SelectivelyDisclosableVerifiableCredential)?.disclosures
            ?.map { DcqlDisclosure(it.name, it.value) }
        DcqlMatcher.match(
            q,
            listOf(
                RawDcqlCredential(
                    id = "0",
                    format = credential.format,
                    data = credential.credentialData,
                    originalCredential = credential,
                    disclosures = disclosures,
                )
            ),
        ).getOrThrow()
    }

    @Test
    fun `a presentation succeeds with its session stored in Redis`() = presentThroughRedis(encryptedResponse = false)

    @Test
    fun `an encrypted presentation succeeds with its session stored in Redis`() = presentThroughRedis(encryptedResponse = true)

    @Test
    fun `an encrypted presentation succeeds with its session encrypted in Redis`() = presentThroughRedis(
        encryptedResponse = true,
        codec = AesGcmSessionValueCodec(SessionEncryptionKey.parse("8d".repeat(32))),
    )

    /** The holder's `given_name`, as the stored session's JSON holds it. */
    private val presentedClaim = "\"John\""

    private fun presentThroughRedis(
        encryptedResponse: Boolean,
        codec: VerificationSessionValueCodec = VerificationSessionValueCodec.Identity,
    ) {
        val host = "127.0.0.1"
        RedisTestServer.storePool().use { pool ->
            val repository = RedisVerificationSessionRepository(pool, codec)
            E2ETest(host, 0, true).testBlock(
                features = listOf(OSSVerifier2FeatureCatalog),
                preload = {
                    ConfigManager.preloadConfig(
                        "verifier-service",
                        OSSVerifier2ServiceConfig(
                            urlPrefix = "http://$host/verification-session",
                            urlHost = "openid4vp://authorize",
                        ),
                    )
                },
                init = {
                    DidService.apply {
                        registerResolver(LocalResolver())
                        updateResolversForMethods()
                    }
                },
                module = {
                    configurePlugins()
                    routing { Verifier2Service.run { registerRoute(repository) } }
                },
            ) {
                useBoundVerifierAddress()
                val http = testHttpClient()
                val credential = issueSdJwtVcForHolder(holderDid)
                val created = testAndReturn("Create a verification session") {
                    http.post("/verification-session/create") {
                        // Typed as the sealed parent, so that the body carries its flow_type discriminator.
                        setBody<VerificationSessionSetup>(
                            CrossDeviceFlowSetup(
                                core = GeneralFlowConfig(
                                    dcqlQuery = query,
                                    policies = Verification2Session.DefinedVerificationPolicies(
                                        vc_policies = VCPolicyList(listOf(CredentialSignaturePolicy()))
                                    ),
                                    encryptedResponse = encryptedResponse,
                                ),
                            )
                        )
                    }.body<VerificationSessionCreationResponse>()
                }

                test("The session is in Redis under verifier2_sessions") {
                    assertTrue(RedisTestServer.admin().use { it.exists(RedisTestServer.key(created.sessionId)) })
                }

                val result = testAndReturn("Present with the wallet") {
                    WalletPresentFunctionality2.walletPresentHandling(
                        holderKey = holderKey(),
                        holderDid = holderDid,
                        presentationRequestUrl = created.bootstrapAuthorizationRequestUrl!!,
                        selectCredentialsForQuery = select(credential),
                        holderPoliciesToRun = null,
                        runPolicies = null,
                        transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
                    )
                }

                test("The wallet's response was accepted") {
                    assertTrue(result.getOrThrow().transmissionSuccess == true)
                }

                val info = testAndReturn("Read the session") {
                    http.get("/verification-session/${created.sessionId}/info").body<Verification2Session>()
                }

                test("The session succeeded") {
                    assertEquals(Verification2Session.VerificationSessionStatus.SUCCESSFUL, info.status)
                }

                test("The session holds the presented credential") {
                    assertEquals(1, info.presentedCredentials?.get("my_pid")?.size)
                }

                // ISO-8859-1 maps each byte to one character, so a substring search sees every byte.
                val stored = RedisTestServer.admin().use {
                    it.hget(RedisTestServer.key(created.sessionId).encodeToByteArray(), "session".encodeToByteArray())
                }.toString(Charsets.ISO_8859_1)

                if (codec === VerificationSessionValueCodec.Identity) {
                    test("The plain stored session holds the presented claim") {
                        assertTrue(presentedClaim in stored)
                    }
                } else {
                    test("The encrypted stored session holds no presented claim") {
                        assertFalse(presentedClaim in stored)
                    }
                    test("The encrypted stored session does not hold its id") {
                        assertFalse(created.sessionId in stored)
                    }
                }

                RedisTestServer.admin().use { it.del(RedisTestServer.key(created.sessionId)) }
            }
        }
    }
}
