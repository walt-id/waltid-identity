package id.walt.openid4vci.core

import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.resolvers.RegisteredRedirectUri
import id.walt.openid4vci.resolvers.RegisteredRedirectUriResolver
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PushedAuthorizationConfigTest {
    @Test
    fun originalConstructorAndCopyKeepEnforcementInFourthPosition() = runTest {
        val repository = InMemoryPARRepository()
        val policy: suspend () -> Boolean = { true }
        val original = PushedAuthorizationConfig(repository, "urn:test:", 30, policy)
        val (store, prefix, lifetime, enforce) = original.copy(lifetimeSeconds = 15)
        assertSame(repository, store)
        assertEquals("urn:test:", prefix)
        assertEquals(15, lifetime)
        assertTrue(enforce())
        assertFalse(PushedAuthorizationConfig(repository).enforcePushedAuthorizationRequests())
        assertTrue(PushedAuthorizationConfig(repository) { true }.enforcePushedAuthorizationRequests())
        assertFalse(original.copy { false }.enforcePushedAuthorizationRequests())
        assertNull(original.registeredRedirectUriResolver)
    }

    @Test
    fun copyingPolicyKeepsTheResolverUnlessExplicitlyRemoved() {
        val resolver = RegisteredRedirectUriResolver {
            RegisteredRedirectUri("https://wallet.example/cb", "https://issuer.example")
        }
        val config = PushedAuthorizationConfig(InMemoryPARRepository(), registeredRedirectUriResolver = resolver)
        assertSame(resolver, config.copy().registeredRedirectUriResolver)
        assertSame(resolver, config.copy { true }.registeredRedirectUriResolver)
        assertSame(resolver, config.copy(lifetimeSeconds = 45).registeredRedirectUriResolver)
        assertNull(config.copy(registeredRedirectUriResolver = null).registeredRedirectUriResolver)
    }
}
