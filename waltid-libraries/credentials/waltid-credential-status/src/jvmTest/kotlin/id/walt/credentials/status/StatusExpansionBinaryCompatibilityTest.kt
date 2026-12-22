package id.walt.credentials.status

import id.walt.policies2.vc.policies.status.Base64UrlHandler
import id.walt.policies2.vc.policies.status.expansion.BitstringStatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.StatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.TokenStatusListExpansionAlgorithm
import kotlin.test.Test
import kotlin.test.assertIs

class StatusExpansionBinaryCompatibilityTest {
    @Test
    fun publishedConstructorSignaturesRemainCallable() {
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        for (type in listOf(TokenStatusListExpansionAlgorithm::class.java, BitstringStatusListExpansionAlgorithm::class.java)) {
            assertIs<StatusListExpansionAlgorithm>(type.getConstructor().newInstance())
            assertIs<StatusListExpansionAlgorithm>(type.getConstructor(Base64UrlHandler::class.java).newInstance(null))
            // Kotlin callers compiled with the default argument link to this synthetic constructor.
            val defaultConstructor = type.getConstructor(Base64UrlHandler::class.java, Int::class.javaPrimitiveType, marker)
            assertIs<StatusListExpansionAlgorithm>(defaultConstructor.newInstance(null, 1, null))
        }
    }
}
