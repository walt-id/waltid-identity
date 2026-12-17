package id.waltid.openid4vp.wallet

import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import kotlin.coroutines.Continuation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant

class RegistrationBinaryCompatibilityTest {
    private val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
    private val deadline = Instant.fromEpochSeconds(1_800_000_000)
    private val recheck: suspend () -> Unit = {}

    @Test
    fun oldClientFactsDefaultsAndCopiesRetainRegistrationEvidence() {
        val type = AuthenticatedClientFacts::class.java
        type.getConstructor(ClientMetadata::class.java, Boolean::class.javaPrimitiveType,
            String::class.java, Int::class.javaPrimitiveType, marker)
            .newInstance(null, false, null, 7, null)
        val facts = AuthenticatedClientFacts(registrationExpiresAt = deadline, recheckRegistrationStatus = recheck)
        val copied = type.getMethod("copy\$default", type, ClientMetadata::class.java,
            Boolean::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType, Any::class.java)
            .invoke(null, facts, null, false, null, 7, null) as AuthenticatedClientFacts
        assertEquals(deadline, copied.registrationExpiresAt)
        assertSame(recheck, copied.recheckRegistrationStatus)
    }

    @Test
    fun oldDcRequestDefaultsAndCopiesRetainRegistrationEvidence() {
        val type = ResolvedDcApiRequest::class.java
        val request = AuthorizationRequest()
        type.getConstructor(DcApiRequestProtocol::class.java, String::class.java,
            AuthorizationRequest::class.java, ClientMetadata::class.java, Int::class.javaPrimitiveType, marker)
            .newInstance(DcApiRequestProtocol.OPENID4VP_V1_SIGNED, "https://verifier.example", request, null, 8, null)
        val resolved = ResolvedDcApiRequest(DcApiRequestProtocol.OPENID4VP_V1_SIGNED,
            "https://verifier.example", request, registrationExpiresAt = deadline, recheckRegistrationStatus = recheck)
        val copied = type.getMethod("copy\$default", type, DcApiRequestProtocol::class.java,
            String::class.java, AuthorizationRequest::class.java, ClientMetadata::class.java,
            Int::class.javaPrimitiveType, Any::class.java)
            .invoke(null, resolved, null, null, null, null, 15, null) as ResolvedDcApiRequest
        assertEquals(deadline, copied.registrationExpiresAt)
        assertSame(recheck, copied.recheckRegistrationStatus)
    }

    @Test
    fun oldInlineResolverAndItsDefaultEntryPointRemainAvailable() {
        val type = AuthorizationRequestResolver::class.java
        type.getMethod("resolveInlineRequestObject", String::class.java, ClientIdTrustConfiguration::class.java,
            String::class.java, Boolean::class.javaPrimitiveType, String::class.java, Continuation::class.java)
        type.getMethod("resolveInlineRequestObject\$default", type, String::class.java,
            ClientIdTrustConfiguration::class.java, String::class.java, Boolean::class.javaPrimitiveType,
            String::class.java, Continuation::class.java, Int::class.javaPrimitiveType, Any::class.java)
    }
}
