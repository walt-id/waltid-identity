package id.walt.openid4vci.core

import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult.Failure
import id.walt.openid4vci.resolvers.RegisteredRedirectUriResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class AuthorizationCompatibilityTest {
    @Test
    fun publishedParConstructorAndCopyRetainTheirDefaultArgumentBridges() {
        val type = PushedAuthorizationConfig::class.java
        val signature = arrayOf(PARRepository::class.java, String::class.java, Integer.TYPE, Function1::class.java)
        val constructor = type.getConstructor(*signature, Integer.TYPE, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"))
        val config = constructor.newInstance(InMemoryPARRepository(), null, 0, null, 0b1110, null)
        assertEquals(90, config.lifetimeSeconds)

        val resolver = RegisteredRedirectUriResolver { null }
        val registered = config.copy(registeredRedirectUriResolver = resolver)
        val copy = type.getMethod("copy\$default", type, *signature, Integer.TYPE, Any::class.java)
        val copied = copy.invoke(null, registered, null, null, 15, null, 0b1011, null) as PushedAuthorizationConfig
        assertEquals(15, copied.lifetimeSeconds)
        assertSame(resolver, copied.registeredRedirectUriResolver)
        assertSame(config.enforcePushedAuthorizationRequests, type.getMethod("component4").invoke(copied))
    }

    @Test
    fun publishedFailureConstructorAndCopyStillAcceptAnOAuthError() {
        val type = Failure::class.java
        val error = OAuthError("invalid_request")
        val failure = type.getConstructor(OAuthError::class.java).newInstance(error)
        assertEquals(Failure.Reason.OTHER, failure.reason)
        val copy = type.getMethod("copy\$default", type, OAuthError::class.java, Integer.TYPE, Any::class.java)
        assertEquals(failure, copy.invoke(null, failure, null, 1, null))
        assertEquals(failure, type.getMethod("copy", OAuthError::class.java).invoke(failure, error))
    }
}
