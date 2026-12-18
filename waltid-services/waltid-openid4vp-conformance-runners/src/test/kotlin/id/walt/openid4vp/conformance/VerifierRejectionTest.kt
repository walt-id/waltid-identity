package id.walt.openid4vp.conformance

import id.walt.credentials.CredentialParser
import id.walt.credentials.status.StatusTestIssuer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.CredentialQuery
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.openid4vp.conformance.fixtures.IssuerTestPki
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.checkVerifierSession
import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedVerifierOutcome.REJECT
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreator
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationRejectionException
import id.walt.verifier2.verification2.PresentationVerificationEngine
import id.waltid.openid4vp.wallet.presentation.MdocPresenter
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class VerifierRejectionTest {
    @TempDir lateinit var root: Path

    private fun plan(mdoc: Boolean) = Oid4vpVerifierVariantPlan(
        VerifierVariantMatrix.haip().single { it.isMdoc == mdoc },
        "https://verifier.example", "suite.example", 443, executionMode = FULL_PLAN,
    )
    private val sd = plan(mdoc = false)
    private val query = sd.config.verificationSessionSetup.core.dcqlQuery!!.credentials.single()
    private val wrongType = "oid4vp-1final-verifier-wrong-vct"

    private suspend fun rejectionFailure(
        session: Verification2Session,
        module: String = wrongType,
        expectedId: String = session.id,
        expectedQuery: CredentialQuery = query,
    ) = checkVerifierSession(module, session, expectedId, expectedQuery, REJECT).error

    @Test
    fun `a suite pass cannot turn expiration or nonce rejection into a wrong vct pass`() = runTest {
        val wrong = sdSession("wrong-vct")
        val expired = wrong.copy(status = VerificationSessionStatus.EXPIRED)
        val unrelated = sdSession("invalid-kb-jwt-nonce")
        for ((index, session) in listOf(wrong, expired, unrelated).withIndex()) {
            val result = sd.runWithPassingSuite(root.resolve(index.toString()), wrongType, session)
            assertEquals(session.status, result.verifierStatus)
            assertEquals("WRONG_VCT".takeIf { session === wrong }, result.confirmedVerifierRejection)
            val history = Files.readString(root.resolve("$index/attempts/plan/0.json"))
            val attempt = Json.decodeFromString<List<FullPlanAttempts.Attempt>>(history).single()
            assertEquals(session.status.name, attempt.verifierStatus)
            assertEquals(result.confirmedVerifierRejection, attempt.confirmedVerifierRejection)
            assertFalse(result.copy(confirmedVerifierRejection = null).isAccepted(mode = FULL_PLAN))
            assertEquals(session === wrong, result.isAccepted(mode = FULL_PLAN))
        }
    }

    @Test
    fun `wrong vct requires the requested query and a completed rejection of a presented credential`() = runTest {
        val wrong = sdSession("wrong-vct")
        val failure = assertIs<SessionFailure.DcqlFulfillment>(wrong.failure)
        assertNull(rejectionFailure(wrong))
        assertNotNull(rejectionFailure(wrong, expectedId = "different-session"))
        assertNotNull(rejectionFailure(wrong, expectedQuery = query.copy(id = "different-query")))
        for (status in VerificationSessionStatus.entries - VerificationSessionStatus.FAILED) {
            assertNotNull(rejectionFailure(wrong.copy(status = status)))
        }
        val missingClaim = sdSession("missing-claim")
        assertEquals(failure.failure, assertIs<SessionFailure.DcqlFulfillment>(missingClaim.failure).failure)
        for (session in listOf(
            missingClaim, sdSession("invalid-kb-jwt-nonce"),
            wrong.copy(presentedCredentials = null),
            wrong.copy(failure = null),
            wrong.copy(failure = failure.copy(failure = failure.failure.copy(missingQueryIds = setOf("other")))),
        )) {
            assertNotNull(rejectionFailure(session))
        }
    }

    @Test
    fun `each SD-JWT failure can only satisfy its own negative case`() = runTest {
        val negatives = sd.config.moduleOutcomes.filterValues { it == REJECT }.keys
        val mutations = listOf(
            "wrong-vct", "invalid-credential-signature", "invalid-kb-jwt-signature", "invalid-sd-hash",
            "invalid-kb-jwt-nonce", "invalid-kb-jwt-aud", "kb-jwt-iat-in-past", "kb-jwt-iat-in-future",
        )
        for (mutation in mutations) {
            val session = sdSession(mutation)
            val matches = negatives.filter { rejectionFailure(session, it) == null }
            assertEquals(listOf("oid4vp-1final-verifier-$mutation"), matches, mutation)
        }
    }

    @Test
    fun `unrelated errors and incomplete evidence never establish rejection`() = runTest {
        val stale = sdSession("kb-jwt-iat-in-past")
        val nonce = sdSession("invalid-kb-jwt-nonce")
        val denied = assertIs<SessionFailure.PresentationValidation>(nonce.failure)
        for (session in listOf(
            stale.copy(presentationValidationResults = null),
            nonce.copy(failure = denied.copy(failedPolicies = mapOf("other" to denied.failedPolicies.getValue(query.id)))),
            nonce.copy(failure = SessionFailure.WalletErrorResponse("private", "access_denied")),
            sdSession("multiple"), sdSession("missing-sd-hash"), sdSession("missing-iat"),
        )) {
            sd.config.moduleOutcomes.filterValues { it == REJECT }.keys.forEach {
                assertNotNull(rejectionFailure(session, it), it)
            }
        }
    }

    @Test
    fun `only the suite transcript mutation corroborates an mDL device authentication rejection`() = runTest {
        val mdl = plan(mdoc = true)
        val issuer = WalletCredentialIssuer()
        val raw = issuer.issueMdl(IssuerTestPki("https://fixture.example/issuer.crl").signerCertificate)
        val credential = CredentialParser.detectAndParse(raw).second
        val query = mdl.config.verificationSessionSetup.core.dcqlQuery!!.credentials.single()
        val match = DcqlMatcher.matchCredential(
            query.copy(claims = query.claims!!.take(3)),
            RawDcqlCredential(query.id, credential.format, credential.credentialData),
        ).getOrThrow()
        for (suffix in listOf("INVALID", "OTHER")) {
            val session = createSession(mdl)
            val request = session.authorizationRequest
            val presentation = MdocPresenter.presentMdoc(
                credential, match, request.copy(nonce = request.nonce + suffix),
                issuer.holderCrypto2Key(), TransactionDataTypeRegistry(), session.jwkThumbprint,
            )
            val rejected = verify(session, query.id, presentation.content)
            assertIs<SessionFailure.PresentationValidation>(rejected.failure)
            val reason = rejectionFailure(
                rejected, "oid4vp-1final-verifier-invalid-session-transcript", expectedQuery = query,
            )
            assertEquals(suffix == "INVALID", reason == null)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun createSession(plan: Oid4vpVerifierVariantPlan): Verification2Session {
        val setup = plan.config.verificationSessionSetup
        return VerificationSessionCreator.createVerificationSession(
            setup, clientId = setup.core.clientId, key = setup.core.key?.key, x5c = setup.core.x5c,
            urlPrefix = "https://verifier.example", urlHost = "https://suite.example/authorize",
        )
    }

    private suspend fun sdSession(mutation: String): Verification2Session {
        val session = createSession(sd)
        val issuer = StatusTestIssuer.create()
        val holder = JWKKey.generate(KeyType.secp256r1)
        val holderJwk = holder.getPublicKey().exportJWKObject()
        val signed = issuer.sign(buildJsonObject {
            put("iss", issuer.did)
            put("vct", if (mutation == "wrong-vct") "urn:example:other" else "urn:eudi:pid:1")
            put("given_name", "Example")
            put("family_name", "Example")
            if (mutation != "missing-claim") put("birthdate", "1990-01-01")
            putJsonObject("cnf") { put("jwk", holderJwk) }
        }, "dc+sd-jwt")
        fun corrupt(jwt: String): String {
            val index = jwt.lastIndexOf('.') + 1
            return jwt.replaceRange(index, index + 1, if (jwt[index] == 'A') "B" else "A")
        }
        val credential = (if (mutation == "invalid-credential-signature") corrupt(signed) else signed) + "~"
        val binding = holder.signJws(
            buildJsonObject {
                val request = session.authorizationRequest
                put("aud", if (mutation == "invalid-kb-jwt-aud" || mutation == "multiple") "other" else request.clientId)
                put("nonce", if (mutation == "invalid-kb-jwt-nonce" || mutation == "multiple") "other" else request.nonce)
                val now = Clock.System.now()
                when (mutation) {
                    "kb-jwt-iat-in-past" -> put("iat", (now - 365.days).epochSeconds)
                    "kb-jwt-iat-in-future" -> put("iat", (now + 365.days).epochSeconds)
                    "missing-iat" -> Unit
                    else -> put("iat", now.epochSeconds)
                }
                if (mutation != "missing-sd-hash") {
                    put("sd_hash", if (mutation == "invalid-sd-hash") "other" else ShaUtils.calculateSha256Base64Url(credential))
                }
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive("kb+jwt")),
        )
        return verify(session, query.id, credential + if (mutation == "invalid-kb-jwt-signature") corrupt(binding) else binding)
    }

    private suspend fun verify(session: Verification2Session, id: String, presentation: String): Verification2Session {
        assertFailsWith<PresentationRejectionException> {
            PresentationVerificationEngine.executeAllVerification(
                vpTokenContents = mapOf(id to listOf(presentation)), session = session,
                updateSessionCallback = { s, _, block -> s.block() },
                failSessionCallback = { s, event, update -> update(s, event) { status = VerificationSessionStatus.FAILED } },
            )
        }
        assertEquals(VerificationSessionStatus.FAILED, session.status)
        return Json.decodeFromString(Json.encodeToString(session.publicView()))
    }
}
