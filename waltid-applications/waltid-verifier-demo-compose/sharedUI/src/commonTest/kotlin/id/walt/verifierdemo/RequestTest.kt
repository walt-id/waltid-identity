package id.walt.verifierdemo

import kotlin.test.*

class RequestTest {
    @Test
    fun agePresetRequestsOnlyTheBooleanWithoutRetention() {
        val field = document(MDL, ageCheck()).elements.single()
        assertEquals("age_over_18", field.name)
        assertTrue(field.required)
        assertFalse(field.intentToRetain)
    }

    @Test
    fun conflictingRequirementsCannotCollapseDuringNormalization() {
        val field = ageCheck().single()
        assertFailsWith<IllegalArgumentException> {
            document(MDL, listOf(field, field.copy(name = " ${field.name}", required = false)))
        }
    }

    @Test
    fun documentsKeepSeparateFieldsAndRejectDuplicateTypes() {
        val extra = DraftDocument(" example.other ", listOf(ageCheck().single().copy(namespace = "other", intentToRetain = true)))
        val result = documents(listOf(DraftDocument(), extra))
        assertEquals(listOf(MDL, "example.other"), result.map { it.docType })
        assertTrue(result.last().elements.single().intentToRetain)
        assertFailsWith<IllegalArgumentException> { documents(listOf(DraftDocument(), DraftDocument(fields = drivingLicence()))) }
    }

    @Test
    fun bundledAndCustomTrustAreIndependentAndRepeatedRootsDoNotMultiply() {
        fun pem(body: String) = "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----"
        val bundle = pem("AQ==") + pem("Ag==")
        val custom = pem("Ag==") + pem("Aw==")
        assertEquals(listOf(1, 2, 3), issuerRoots(bundle, custom).map { it.single().toInt() })
        assertEquals(listOf(2, 3), issuerRoots(null, custom).map { it.single().toInt() })
        assertTrue(issuerRoots(null, "").isEmpty())
        assertFailsWith<IllegalArgumentException> { issuerRoots(bundle, "invalid") }
        assertFailsWith<IllegalArgumentException> { issuerRoots("invalid", custom) }
    }

    @Test
    fun preservesChainOrderAndRejectsUnconsumedText() {
        fun pem(body: String) = "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----"
        val chain = certificates(pem("AQ==") + "\r\n" + pem("Ag=="))
        assertEquals(listOf(1, 2), chain.map { it.single().toInt() })
        assertFailsWith<IllegalArgumentException> { certificates(pem("AQ==") + "bad") }
    }
}
