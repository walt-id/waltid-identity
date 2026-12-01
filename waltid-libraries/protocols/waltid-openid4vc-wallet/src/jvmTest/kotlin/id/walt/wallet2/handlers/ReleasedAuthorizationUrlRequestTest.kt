package id.walt.wallet2.handlers

import io.ktor.http.Url
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleasedAuthorizationUrlRequestTest {
    @Test
    fun compiledClientCanConstructAndCopyRequests() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/compat/ReleasedAuthorizationUrlRequestClient.class.bin"))
            .use { it.readBytes() }
        val callerClass = object : ClassLoader(javaClass.classLoader) {
            fun loadCaller() = defineClass("ReleasedAuthorizationUrlRequestClient", bytes, 0, bytes.size)
        }.loadCaller()
        val caller = callerClass.getDeclaredConstructor().newInstance()

        val explicit = callerClass.getMethod("createWithExplicitArguments").invoke(caller) as GenerateAuthorizationUrlRequest
        assertEquals("explicit-client", explicit.clientId)
        assertFalse(explicit.usePkce)
        assertTrue(explicit.useScope)
        assertFalse(explicit.useDpop)

        val defaults = callerClass.getMethod("createWithDefaultArguments").invoke(caller) as GenerateAuthorizationUrlRequest
        assertTrue(defaults.usePkce)
        assertTrue(defaults.useScope)
        assertFalse(defaults.useDpop)

        val optedIn = GenerateAuthorizationUrlRequest(offerUrl = Url("https://issuer.example/offer"), useDpop = true)
        val explicitCopy = callerClass.getMethod("copyWithExplicitArguments", GenerateAuthorizationUrlRequest::class.java)
            .invoke(caller, optedIn) as GenerateAuthorizationUrlRequest
        val defaultCopy = callerClass.getMethod("copyWithDefaultArguments", GenerateAuthorizationUrlRequest::class.java)
            .invoke(caller, optedIn) as GenerateAuthorizationUrlRequest
        assertEquals(optedIn.copy(clientId = "explicit-copy", useDpop = true), explicitCopy)
        assertEquals(optedIn.copy(clientId = "default-copy", useDpop = true), defaultCopy)
    }
}
