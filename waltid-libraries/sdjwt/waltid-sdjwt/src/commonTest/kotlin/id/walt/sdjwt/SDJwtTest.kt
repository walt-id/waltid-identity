package id.walt.sdjwt

import id.walt.sdjwt.utils.Base64Utils.encodeToBase64Url
import id.walt.sdjwt.utils.SdjwtStringUtils.decodeFromBase64Url
import korlibs.encoding.ASCII
import kotlinx.serialization.json.*
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.test.*

class SDJwtTest {
    @Test
    fun repeatedReadsReuseOnlyExactLargeScalarDisclosuresWhileOpen() {
        val reader = SdJwtDisclosureReader()
        fun compact(value: JsonElement, salt: String = "salt"): String {
            val encoded = buildJsonArray { add(salt); add("claim"); add(value) }
                .toString().encodeToByteArray().encodeToBase64Url()
            val digest = SHA256().digest(encoded.encodeToByteArray()).encodeToBase64Url()
            val body = """{"_sd":["$digest"]}""".encodeToByteArray().encodeToBase64Url()
            return "e30.$body.AA~$encoded~"
        }
        fun read(token: String) = reader.parse(token).digestedDisclosures.values.single()
        val value = JsonPrimitive("a".repeat(4096))
        val token = compact(value)
        val first = read(token)
        assertSame(first, read(token))
        assertEquals("new salt", read(compact(value, "new salt")).salt)
        val container = compact(buildJsonArray { add(value) })
        assertNotSame(read(container), read(container))
        val cached = read(token)
        assertFailsWith<SDJwtVerificationException> {
            reader.parse("e30.e30.AA~" + token.substringAfter('~')).fullPayload
        }
        reader.close()
        val closedRead = read(token)
        assertNotSame(cached, closedRead)
        assertNotSame(closedRead, read(token))
    }

    @Test
    fun largeBase64UrlPartsPreserveBytesAndRejectInvalidInputAcrossBlocks() {
        for (size in listOf(3071, 3072, 3073, 6145, 6146, 6147)) {
            val bytes = ByteArray(size) { (it * 31).toByte() }
            val encoded = bytes.encodeToBase64Url()
            assertContentEquals(bytes, encoded.decodeFromBase64Url())
            assertContentEquals(bytes, encoded.padEnd((encoded.length + 3) / 4 * 4, '=').decodeFromBase64Url())
        }
        val block = "A".repeat(4096)
        for (invalid in listOf(block + "A", block + "AB", block + "A!", block + "AĀ", block.dropLast(1) + "=AAAA")) {
            assertFailsWith<IllegalArgumentException> { invalid.decodeFromBase64Url() }
        }
    }

    @Test
    fun compactParsingPreservesSignedSegmentsAndPresentationForm() {
        val disclosure = "WyJzYWx0IiwiY2xhaW0iLCJ2YWx1ZSJd"
        val digest = SHA256().digest(disclosure.encodeToByteArray()).encodeToBase64Url()
        val payload = """{"_sd":["$digest"]}""".encodeToByteArray().encodeToBase64Url()
        val issuerJwt = "e30.$payload.AA"
        val bindingJwt = "e30.eyJhdWQiOiJ2ZXJpZmllciJ9.BB"

        // Keep accepting the two historical forms without a final separator.
        for ((suffix, isPresentation) in listOf("" to false, "~$disclosure" to false, "~" to true, "~$disclosure~" to true)) {
            val parsed = SDJwt.parse(issuerJwt + suffix)
            assertEquals(issuerJwt, parsed.jwt)
            assertEquals(isPresentation, parsed.isPresentation)
            assertNull(parsed.keyBindingJwt)
            assertEquals(if (disclosure in suffix) setOf(disclosure) else emptySet(), parsed.disclosures)
        }

        val bound = SDJwt.parse("$issuerJwt~$disclosure~$bindingJwt")
        assertEquals(issuerJwt, bound.jwt)
        assertEquals(bindingJwt, bound.keyBindingJwt?.jwt)
        assertEquals("value", bound.fullPayload["claim"]?.jsonPrimitive?.content)
        assertTrue(bound.isPresentation)
    }

    @Test
    fun compactParsingRejectsInvalidSeparatorsAndCharacters() {
        val issuerJwt = "e30.e30.AA"
        val bindingJwt = "e30.e30.BB"
        for (invalid in listOf(
            "$issuerJwt~~", "$issuerJwt~~$bindingJwt", "$issuerJwt~$bindingJwt~",
            "$issuerJwt~AA.BB", "$issuerJwt~AA.BB.CC.DD", "$issuerJwt~A=",
            "$issuerJwt~Å", "$issuerJwt~AA\n", "$issuerJwt.BB", "e30..AA",
        )) {
            val error = assertFailsWith<IllegalArgumentException> { SDJwt.parse(invalid) }
            assertEquals("Invalid SD-JWT format", error.message)
        }
    }

    @Test
    fun testParseSdJwt() {
        val sdJwtString =
            "eyJraWQiOiJkaWQ6a2V5Ono2TWtuM2dWOFY2M2JScEJNdEFwbm5BaWhDTXZEYVBlcno2aWFyMURwZE5LZTNrMSN6Nk1rbjNnVjhWNjNiUnBCTXRBcG5uQWloQ012RGFQZXJ6NmlhcjFEcGROS2UzazEiLCJ0eXAiOiJKV1QiLCJhbGciOiJFZERTQSJ9.eyJzdWIiOiJkaWQ6a2V5Ono2TWtuM2dWOFY2M2JScEJNdEFwbm5BaWhDTXZEYVBlcno2aWFyMURwZE5LZTNrMSIsIm5iZiI6MTY4NDkxOTg2NCwiaXNzIjoiZGlkOmtleTp6Nk1rbjNnVjhWNjNiUnBCTXRBcG5uQWloQ012RGFQZXJ6NmlhcjFEcGROS2UzazEiLCJpYXQiOjE2ODQ5MTk4NjQsInZjIjp7InR5cGUiOlsiVmVyaWZpYWJsZUNyZWRlbnRpYWwiLCJWZXJpZmlhYmxlQXR0ZXN0YXRpb24iLCJWZXJpZmlhYmxlSWQiXSwiQGNvbnRleHQiOlsiaHR0cHM6Ly93d3cudzMub3JnLzIwMTgvY3JlZGVudGlhbHMvdjEiXSwiaWQiOiJ1cm46dXVpZDplMDNjMDY2OC0yMDhmLTRkNzctYTBjNi02ZDBkZjAxYWRmYWQiLCJpc3N1ZXIiOiJkaWQ6a2V5Ono2TWtuM2dWOFY2M2JScEJNdEFwbm5BaWhDTXZEYVBlcno2aWFyMURwZE5LZTNrMSIsImlzc3VhbmNlRGF0ZSI6IjIwMjMtMDUtMjRUMDk6MTc6NDRaIiwiaXNzdWVkIjoiMjAyMy0wNS0yNFQwOToxNzo0NFoiLCJ2YWxpZEZyb20iOiIyMDIzLTA1LTI0VDA5OjE3OjQ0WiIsImNyZWRlbnRpYWxTY2hlbWEiOnsiaWQiOiJodHRwczovL3Jhdy5naXRodWJ1c2VyY29udGVudC5jb20vd2FsdC1pZC93YWx0aWQtc3Npa2l0LXZjbGliL21hc3Rlci9zcmMvdGVzdC9yZXNvdXJjZXMvc2NoZW1hcy9WZXJpZmlhYmxlSWQuanNvbiIsInR5cGUiOiJGdWxsSnNvblNjaGVtYVZhbGlkYXRvcjIwMjEifSwiZXZpZGVuY2UiOlt7ImRvY3VtZW50UHJlc2VuY2UiOlsiUGh5c2ljYWwiXSwiZXZpZGVuY2VEb2N1bWVudCI6WyJQYXNzcG9ydCJdLCJzdWJqZWN0UHJlc2VuY2UiOiJQaHlzaWNhbCIsInR5cGUiOlsiRG9jdW1lbnRWZXJpZmljYXRpb24iXSwidmVyaWZpZXIiOiJkaWQ6ZWJzaToyQTlCWjlTVWU2QmF0YWNTcHZzMVY1Q2RqSHZMcFE3YkVzaTJKYjZMZEhLblF4YU4ifV0sIl9zZCI6WyJzRkoxY1BOR2d5NktrRzAxOW9tdFBvVm5GYXR6clRXQkV0Si1yQmpzQU1VIl19LCJqdGkiOiJ1cm46dXVpZDplMDNjMDY2OC0yMDhmLTRkNzctYTBjNi02ZDBkZjAxYWRmYWQifQ.XqhNYYB9CITa0KCMOj1v1tbQvj3sfuDmGaKL3sDDJndQPGEa_QosbunSnBef5O4optTslUOSaplR7BiTiY2cCQ~WyJfZ2RWc3dIS2U2b3ZVMElYT3NXQ1Z3IiwiZGF0ZU9mQmlydGgiLCIxOTgzLTA3LTA1Il0~WyJsYVpHcU5rczE1YU5USEFvYnFfWEx3IiwiZmlyc3ROYW1lIiwiU2V2ZXJpbiJd~WyJDc1FfVkFaeUVzVmxSWWQ1YjJPNWhRIiwiY3JlZGVudGlhbFN1YmplY3QiLHsiaWQiOiJkaWQ6a2V5Ono2TWtuM2dWOFY2M2JScEJNdEFwbm5BaWhDTXZEYVBlcno2aWFyMURwZE5LZTNrMSIsImN1cnJlbnRBZGRyZXNzIjpbIlZpZW5uYSJdLCJmYW1pbHlOYW1lIjoiU3RhbXBsZXIiLCJnZW5kZXIiOiJtYWxlIiwibmFtZUFuZEZhbWlseU5hbWVBdEJpcnRoIjoiSmFuZSBET0UiLCJwZXJzb25hbElkZW50aWZpZXIiOiIwOTA0MDA4MDg0SCIsInBsYWNlT2ZCaXJ0aCI6IkdyYXoiLCJfc2QiOlsiUXh4ZXlNbHk3dU9feWNRaThuU2Zmb2VUb2JQSDRVZ0JfVGh3LUMyMTJDNCIsImNJeXVGWVNBUjAtZ2JpMGxQbmZTWVQySExEdlpsTlBOSGoxUGY0am9uek0iXX1d"
        val sdJwt = SDJwt.parse(sdJwtString)
        assertContains(map = sdJwt.undisclosedPayload, key = "sub")
        assertContains(map = sdJwt.undisclosedPayload, key = "vc")
        assertContains(map = sdJwt.undisclosedPayload["vc"]!!.jsonObject, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = sdJwt.undisclosedPayload["vc"]!!.jsonObject.containsKey("credentialSubject"))

        assertContains(map = sdJwt.fullPayload["vc"]!!.jsonObject, key = "credentialSubject")

        println(sdJwt.fullPayload.toString())
    }

    @Test
    fun testSDPayloadGeneration() {
        val fullPayload = buildJsonObject {
            put("sub", "1234")
            put("nestedObject", buildJsonObject {
                put("arrProp", buildJsonArray {
                    add("item 1")
                    add("item 2")
                })
            })
        }

        val sdPayload_1 = SDPayload.createSDPayload(fullPayload, buildJsonObject { })

        assertContains(map = sdPayload_1.undisclosedPayload, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = sdPayload_1.undisclosedPayload.keys.any { setOf("sub", "nestedObject").contains(it) })
        assertEquals(
            expected = fullPayload,
            actual = Json.parseToJsonElement(sdPayload_1.fullPayload.toString()).jsonObject
        )
        assertEquals(
            expected = sdPayload_1.digestedDisclosures.size,
            actual = sdPayload_1.undisclosedPayload[SDJwt.DIGESTS_KEY]!!.jsonArray.size
        )


        val sdPayload_2 = SDPayload.createSDPayload(fullPayload, buildJsonObject {
            put("nestedObject", buildJsonObject { })
        })

        assertContains(map = sdPayload_2.undisclosedPayload, key = SDJwt.DIGESTS_KEY)
        assertContains(map = sdPayload_2.undisclosedPayload, key = "nestedObject")
        assertFalse(actual = sdPayload_2.undisclosedPayload.containsKey("sub"))
        assertContains(map = sdPayload_2.undisclosedPayload["nestedObject"]!!.jsonObject, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = sdPayload_2.undisclosedPayload["nestedObject"]!!.jsonObject.containsKey("arrProp"))
        assertEquals(expected = fullPayload, actual = Json.parseToJsonElement(sdPayload_2.fullPayload.toString()).jsonObject)
        assertEquals(
            expected = sdPayload_2.digestedDisclosures.size, actual = sdPayload_2.undisclosedPayload[SDJwt.DIGESTS_KEY]!!.jsonArray.size +
                    sdPayload_2.undisclosedPayload["nestedObject"]!!.jsonObject[SDJwt.DIGESTS_KEY]!!.jsonArray.size
        )


        val sdPayload_3 = SDPayload.createSDPayload(
            fullPayload, mapOf(
                "sub" to SDField(true),
                "nestedObject" to SDField(
                    true, mapOf(
                        "arrProp" to SDField(true)
                    ).toSDMap()
                )
            ).toSDMap()
        )

        assertContains(map = sdPayload_3.undisclosedPayload, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = sdPayload_3.undisclosedPayload.keys.any { setOf("sub", "nestedObject").contains(it) })
        val nestedDisclosure = sdPayload_3.sDisclosures.filterIsInstance<ObjectPropertyDisclosure>()
            .firstOrNull { sd -> sd.key == "nestedObject" && sd.value is JsonObject }
        assertNotNull(actual = nestedDisclosure)
        assertContains(map = nestedDisclosure.value.jsonObject, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = nestedDisclosure.value.jsonObject.containsKey("arrProp"))
        assertEquals(expected = fullPayload, actual = Json.parseToJsonElement(sdPayload_3.fullPayload.toString()))
        assertEquals(
            expected = sdPayload_3.digestedDisclosures.size, actual = sdPayload_3.undisclosedPayload[SDJwt.DIGESTS_KEY]!!.jsonArray.size +
                    nestedDisclosure.value.jsonObject[SDJwt.DIGESTS_KEY]!!.jsonArray.size
        )
    }

    @Test
    fun testSDPayloadGenerationWithDecoys() {
        val fullPayload = buildJsonObject {
            put("sub", "1234")
            put("nestedObject", buildJsonObject {
                put("arrProp", buildJsonArray {
                    add("item 1")
                    add("item 2")
                })
            })
        }

        val sdPayload_4 = SDPayload.createSDPayload(
            fullPayload, mapOf(
                "sub" to SDField(true),
                "nestedObject" to SDField(
                    true, mapOf(
                        "arrProp" to SDField(true)
                    ).toSDMap(decoyMode = DecoyMode.FIXED, decoys = 5)
                )
            ).toSDMap(decoyMode = DecoyMode.RANDOM, decoys = 5)
        )

        assertContains(map = sdPayload_4.undisclosedPayload, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = sdPayload_4.undisclosedPayload.keys.any { setOf("sub", "nestedObject").contains(it) })
        val nestedDisclosure = sdPayload_4.sDisclosures.filterIsInstance<ObjectPropertyDisclosure>()
            .firstOrNull { sd -> sd.key == "nestedObject" && sd.value is JsonObject }
        assertNotNull(actual = nestedDisclosure)
        assertContains(map = nestedDisclosure.value.jsonObject, key = SDJwt.DIGESTS_KEY)
        assertFalse(actual = nestedDisclosure.value.jsonObject.containsKey("arrProp"))
        val numSdFieldsLevel1 = sdPayload_4.sdMap.count { it.value.sd }
        assertTrue(
            actual = sdPayload_4.undisclosedPayload[SDJwt.DIGESTS_KEY]!!.jsonArray.size in IntRange(
                numSdFieldsLevel1,
                numSdFieldsLevel1 + 5
            )
        )
        val numSdFieldsLevel2 = sdPayload_4.sdMap["nestedObject"]!!.children!!.count { it.value.sd }
        assertEquals(expected = numSdFieldsLevel2 + 5, actual = nestedDisclosure.value.jsonObject[SDJwt.DIGESTS_KEY]!!.jsonArray.size)
    }

    @Test
    fun testSdMapFromJsonPaths() {
        val sdmap1 = SDMap.generateSDMap(listOf("credentialSubject", "credentialSubject.firstName"))
        assertContains(map = sdmap1, key = "credentialSubject")
        assertTrue(actual = sdmap1["credentialSubject"]!!.sd)
        assertContains(map = sdmap1["credentialSubject"]!!.children!!, key = "firstName")
        assertTrue(actual = sdmap1["credentialSubject"]!!.children!!["firstName"]!!.sd)

        val sdmap2 = SDMap.generateSDMap(listOf("credentialSubject.firstName"))
        assertContains(map = sdmap2, key = "credentialSubject")
        assertFalse(actual = sdmap2["credentialSubject"]!!.sd)
        assertContains(map = sdmap2["credentialSubject"]!!.children!!, key = "firstName")
        assertTrue(actual = sdmap2["credentialSubject"]!!.children!!["firstName"]!!.sd)

    }

    @Test
    fun testSDPayloadCreationRejectsPayloadsBreakingSdJwtProcessing() {
        val nonArrayDigests = buildJsonObject { putJsonObject("value") { put("_sd", "not-an-array") } }
        val reservedName = buildJsonObject { put("...", "value") }

        for (disclosureMap in listOf(SDMap(mapOf("value" to SDField(true))), SDMap(mapOf()))) {
            val error = assertFailsWith<SDJwtVerificationException> { SDPayload.createSDPayload(nonArrayDigests, disclosureMap) }
            assertEquals("_sd must be a JSON array", error.message)
        }
        assertFailsWith<SDJwtVerificationException> { SDPayload.createSDPayload(reservedName, SDMap(mapOf())) }
    }

    @Test
    fun testSDPayloadCreationAcceptsOnlyTopLevelSha256HashAlgorithm() {
        val hideValue = SDMap(mapOf("value" to SDField(true)))
        val nested = buildJsonObject { putJsonObject("value") { putJsonArray("items") { addJsonObject { put("_sd_alg", "sha-256") } } } }
        for (disclosureMap in listOf(hideValue, SDMap(mapOf()))) {
            val error = assertFailsWith<SDJwtVerificationException> { SDPayload.createSDPayload(nested, disclosureMap) }
            assertEquals("_sd_alg is only allowed at the top level of the payload", error.message)
        }

        for (algorithm in listOf(JsonPrimitive("sha-512"), JsonPrimitive(256), JsonNull)) {
            val payload = buildJsonObject { put("_sd_alg", algorithm); put("value", "a") }
            assertFailsWith<SDJwtVerificationException> { SDPayload.createSDPayload(payload, hideValue) }
        }

        val supported = buildJsonObject { put("_sd_alg", "sha-256"); put("value", "a") }
        assertEquals("sha-256", SDPayload.createSDPayload(supported, hideValue).undisclosedPayload.getValue("_sd_alg").jsonPrimitive.content)
    }

    @Test
    fun testParsedSDPayloadRejectsNestedHashAlgorithm() {
        fun encode(json: JsonElement) = json.toString().encodeToByteArray().encodeToBase64Url()
        fun digestOf(disclosure: String) = SHA256().digest(disclosure.encodeToByteArray()).encodeToBase64Url()

        val inDisclosedValue = encode(buildJsonArray { add("salt-1"); add("value"); addJsonObject { put("_sd_alg", "sha-512") } })
        val asNestedDisclosure = encode(buildJsonArray { add("salt-2"); add("_sd_alg"); add("sha-512") })
        val cases = listOf(
            buildJsonObject { putJsonArray("_sd") { add(digestOf(inDisclosedValue)) } } to setOf(inDisclosedValue),
            buildJsonObject { putJsonObject("value") { putJsonArray("_sd") { add(digestOf(asNestedDisclosure)) } } } to setOf(asNestedDisclosure),
            buildJsonObject { putJsonObject("value") { put("_sd_alg", "sha-256") } } to emptySet(),
        )
        for ((body, disclosures) in cases) {
            val payload = SDPayload.parse(encode(body), disclosures)
            val error = assertFailsWith<SDJwtVerificationException> { payload.fullPayload }
            assertEquals("_sd_alg is only allowed at the top level of the payload", error.message)
        }
    }

    @Test
    fun testParsedSDPayloadAcceptsOnlySha256HashAlgorithm() {
        fun encode(json: JsonElement) = json.toString().encodeToByteArray().encodeToBase64Url()
        val disclosure = encode(buildJsonArray { add("salt-1"); add("value"); add("a") })
        val digest = SHA256().digest(disclosure.encodeToByteArray()).encodeToBase64Url()
        fun parsed(algorithm: JsonElement?) = SDPayload.parse(
            encode(buildJsonObject { algorithm?.let { put("_sd_alg", it) }; putJsonArray("_sd") { add(digest) } }),
            setOf(disclosure),
        )

        // Digests match under SHA-256, but the payload declares another algorithm (RFC 9901 §7.1 step 2.d).
        for (algorithm in listOf(JsonPrimitive("sha-384"), JsonPrimitive(256))) {
            val payload = parsed(algorithm)
            assertFailsWith<SDJwtVerificationException> { payload.fullPayload }
            assertFalse(payload.verifyDisclosures())
        }

        // Through the public verify API, and with no disclosures to resolve.
        val noDisclosures = SDJwt.parse(
            "${encode(buildJsonObject { put("alg", "none") })}.${encode(buildJsonObject { put("_sd_alg", "sha-384"); put("value", "a") })}.c2ln~"
        )
        val verified = noDisclosures.verify(object : JWTCryptoProvider {
            override fun sign(payload: JsonObject, keyID: String?, typ: String, headers: Map<String, Any>): String = error("unused")
            override fun verify(jwt: String, keyID: String?) = JwtVerificationResult(true)
        })
        assertTrue(verified.signatureVerified)
        assertFalse(verified.disclosuresVerified)

        // An omitted _sd_alg defaults to sha-256 (RFC 9901 §4.1.1).
        for (algorithm in listOf(JsonPrimitive("sha-256"), null)) {
            assertEquals("a", parsed(algorithm).fullPayload.getValue("value").jsonPrimitive.content)
        }
    }

    @Test
    fun testParseKeyBindingJwt() {
        val issuerJwt =
            "eyJhbGciOiAiRVMyNTYiLCAidHlwIjogImV4YW1wbGUrc2Qtand0In0.eyJfc2QiOiBbIkNyUWU3UzVrcUJBSHQtbk1ZWGdjNmJkdDJTSDVhVFkxc1VfTS1QZ2tqUEkiLCAiSnpZakg0c3ZsaUgwUjNQeUVNZmVadTZKdDY5dTVxZWhabzdGN0VQWWxTRSIsICJQb3JGYnBLdVZ1Nnh5bUphZ3ZrRnNGWEFiUm9jMkpHbEFVQTJCQTRvN2NJIiwgIlRHZjRvTGJnd2Q1SlFhSHlLVlFaVTlVZEdFMHc1cnREc3JaemZVYW9tTG8iLCAiWFFfM2tQS3QxWHlYN0tBTmtxVlI2eVoyVmE1TnJQSXZQWWJ5TXZSS0JNTSIsICJYekZyendzY002R242Q0pEYzZ2Vks4QmtNbmZHOHZPU0tmcFBJWmRBZmRFIiwgImdiT3NJNEVkcTJ4Mkt3LXc1d1BFemFrb2I5aFYxY1JEMEFUTjNvUUw5Sk0iLCAianN1OXlWdWx3UVFsaEZsTV8zSmx6TWFTRnpnbGhRRzBEcGZheVF3TFVLNCJdLCAiaXNzIjogImh0dHBzOi8vaXNzdWVyLmV4YW1wbGUuY29tIiwgImlhdCI6IDE2ODMwMDAwMDAsICJleHAiOiAxODgzMDAwMDAwLCAic3ViIjogInVzZXJfNDIiLCAibmF0aW9uYWxpdGllcyI6IFt7Ii4uLiI6ICJwRm5kamtaX1ZDem15VGE2VWpsWm8zZGgta284YUlLUWM5RGxHemhhVllvIn0sIHsiLi4uIjogIjdDZjZKa1B1ZHJ5M2xjYndIZ2VaOGtoQXYxVTFPU2xlclAwVmtCSnJXWjAifV0sICJfc2RfYWxnIjogInNoYS0yNTYiLCAiY25mIjogeyJqd2siOiB7Imt0eSI6ICJFQyIsICJjcnYiOiAiUC0yNTYiLCAieCI6ICJUQ0FFUjE5WnZ1M09IRjRqNFc0dmZTVm9ISVAxSUxpbERsczd2Q2VHZW1jIiwgInkiOiAiWnhqaVdXYlpNUUdIVldLVlE0aGJTSWlyc1ZmdWVjQ0U2dDRqVDlGMkhaUSJ9fX0.Ds6Agd3LwQJuQW0V7EZLaX-ed2CpEvA7gFrVjuVJaPCzIAvLXhDzcmEzDzXJxx27iPs91uodf0wGVrpe529ZmQ~WyJlbHVWNU9nM2dTTklJOEVZbnN4QV9BIiwgImZhbWlseV9uYW1lIiwgIkRvZSJd~WyJBSngtMDk1VlBycFR0TjRRTU9xUk9BIiwgImFkZHJlc3MiLCB7InN0cmVldF9hZGRyZXNzIjogIjEyMyBNYWluIFN0IiwgImxvY2FsaXR5IjogIkFueXRvd24iLCAicmVnaW9uIjogIkFueXN0YXRlIiwgImNvdW50cnkiOiAiVVMifV0~WyIyR0xDNDJzS1F2ZUNmR2ZyeU5STjl3IiwgImdpdmVuX25hbWUiLCAiSm9obiJd~WyJsa2x4RjVqTVlsR1RQVW92TU5JdkNBIiwgIlVTIl0~"
        val kbJwt =
            "eyJhbGciOiAiRVMyNTYiLCAidHlwIjogImtiK2p3dCJ9.eyJub25jZSI6ICIxMjM0NTY3ODkwIiwgImF1ZCI6ICJodHRwczovL3ZlcmlmaWVyLmV4YW1wbGUub3JnIiwgImlhdCI6IDE3MTU3ODMyOTksICJzZF9oYXNoIjogIlFMbWYtQk1QUjhzY2RrckhVOGF5aTFqSk85WjdJcDEwVnJmV2VCTDd0MHMifQ._rLO1DtTo_OtJbLzNYSPGAYEwc11X67o-lAKBYux__oWRcLMV_o999VaJADaSc6UetudXNTkk_fAw65xz1F0Cw"
        val sdHash = KeyBindingJwt.parse(kbJwt).sdHash
        assertEquals(sdHash, SHA256().digest(ASCII.encode(issuerJwt)).encodeToBase64Url())
    }
}
