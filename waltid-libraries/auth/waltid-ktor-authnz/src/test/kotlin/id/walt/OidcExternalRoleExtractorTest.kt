package id.walt

import id.walt.ktorauthnz.methods.OIDC
import id.walt.ktorauthnz.methods.OidcExternalRoleExtractor
import id.walt.ktorauthnz.methods.config.OidcAuthConfiguration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OidcExternalRoleExtractorTest {

    private val baseConfig = OidcAuthConfiguration(
        openIdConfiguration = OIDC.OpenIdConfiguration(
            issuer = "https://issuer",
            authorizationEndpoint = "https://issuer/auth",
            tokenEndpoint = "https://issuer/token",
            jwksUri = "https://issuer/jwks",
        ),
        clientId = "waltid_ktor_authnz",
        clientSecret = "secret",
        callbackUri = "http://localhost:8080/auth/account/oidc/callback",
    )

    @Test
    fun `returns null when extraction is disabled`() {
        val result = OidcExternalRoleExtractor.extract(
            idTokenPayload = buildJsonObject { },
            config = baseConfig,
            issuer = "https://issuer",
            subject = "subject",
        )

        assertNull(result)
    }

    @Test
    fun `extracts realm and configured client roles`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(enabled = true)
        )

        val payload = buildJsonObject {
            putJsonObject("realm_access") {
                putJsonArray("roles") {
                    add(kotlinx.serialization.json.JsonPrimitive("tenant-admin"))
                    add(kotlinx.serialization.json.JsonPrimitive("auditor"))
                }
            }
            putJsonObject("resource_access") {
                putJsonObject("waltid_ktor_authnz") {
                    putJsonArray("roles") {
                        add(kotlinx.serialization.json.JsonPrimitive("wallet-operator"))
                        add(kotlinx.serialization.json.JsonPrimitive("wallet-reader"))
                    }
                }
                putJsonObject("other-client") {
                    putJsonArray("roles") {
                        add(kotlinx.serialization.json.JsonPrimitive("should-not-be-included"))
                    }
                }
            }
        }

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        assertEquals(setOf("tenant-admin", "auditor"), result.realmRoles)
        assertEquals(setOf("wallet-operator", "wallet-reader"), result.clientRoles["waltid_ktor_authnz"])
        assertEquals(1, result.clientRoles.size)
    }

    @Test
    fun `supports custom claim paths and client id override`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(
                enabled = true,
                realmRolesClaimPath = "custom.realm.roles",
                clientRolesClaimPath = "custom.clients",
                clientId = "enterprise-api",
            )
        )

        val payload = buildJsonObject {
            putJsonObject("custom") {
                putJsonObject("realm") {
                    putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("r1")) }
                }
                putJsonObject("clients") {
                    putJsonObject("enterprise-api") {
                        putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("c1")) }
                    }
                }
            }
        }

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        assertEquals(setOf("r1"), result.realmRoles)
        assertEquals(setOf("c1"), result.clientRoles["enterprise-api"])
    }

    @Test
    fun `gracefully handles missing or malformed role claims`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(enabled = true)
        )

        val payload = buildJsonObject {
            put("realm_access", "invalid")
            putJsonObject("resource_access") {
                putJsonObject("waltid_ktor_authnz") {
                    put("roles", "invalid")
                }
            }
        }

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        assertEquals(emptySet(), result.realmRoles)
        assertEquals(emptyMap(), result.clientRoles)
    }

    @Test
    fun `only strings in a role list are roles`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(enabled = true)
        )

        val payload = Json.parseToJsonElement(
            """
            {
              "realm_access": { "roles": ["admin", null, 1, true, {"name": "x"}, ["y"]] },
              "resource_access": { "waltid_ktor_authnz": { "roles": [null, "client-admin", 2] } }
            }
            """
        ).jsonObject

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        // A JSON null is no role named "null", and a number no role named "1".
        assertEquals(setOf("admin"), result.realmRoles)
        assertEquals(mapOf("waltid_ktor_authnz" to setOf("client-admin")), result.clientRoles)
    }

    @Test
    fun `reads claims whose name contains dots`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(
                enabled = true,
                realmRolesClaimPath = "https://example.com/roles",
                clientRolesClaimPath = "https://example.com/clients",
            )
        )

        val payload = buildJsonObject {
            putJsonArray("https://example.com/roles") { add(kotlinx.serialization.json.JsonPrimitive("tenant-admin")) }
            putJsonObject("https://example.com/clients") {
                putJsonObject("waltid_ktor_authnz") {
                    putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("wallet-operator")) }
                }
            }
        }

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        assertEquals(setOf("tenant-admin"), result.realmRoles)
        assertEquals(mapOf("waltid_ktor_authnz" to setOf("wallet-operator")), result.clientRoles)
    }

    @Test
    fun `a claim named like the path wins over the nested claim`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(
                enabled = true,
                realmRolesClaimPath = "custom.roles",
                clientRolesClaimPath = "custom.clients",
            )
        )
        fun clients(role: String) = buildJsonObject {
            putJsonObject("waltid_ktor_authnz") { putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive(role)) } }
        }

        val payload = buildJsonObject {
            putJsonArray("custom.roles") { add(kotlinx.serialization.json.JsonPrimitive("literal-realm-role")) }
            put("custom.clients", clients("literal-client-role"))
            putJsonObject("custom") {
                putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("nested-realm-role")) }
                put("clients", clients("nested-client-role"))
            }
        }

        val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

        assertNotNull(result)
        assertEquals(setOf("literal-realm-role"), result.realmRoles)
        assertEquals(mapOf("waltid_ktor_authnz" to setOf("literal-client-role")), result.clientRoles)
    }

    @Test
    fun `ignores client roles that are not objects`() {
        val config = baseConfig.copy(
            externalRoleExtraction = baseConfig.externalRoleExtraction.copy(enabled = true, clientRolesClaimPath = "clients")
        )

        listOf(
            buildJsonObject { putJsonArray("clients") { add(kotlinx.serialization.json.JsonPrimitive("wallet-operator")) } },
            buildJsonObject { putJsonObject("clients") { put("waltid_ktor_authnz", "wallet-operator") } },
        ).forEach { payload ->
            val result = OidcExternalRoleExtractor.extract(payload, config, "https://issuer", "subject")

            assertNotNull(result)
            assertEquals(emptyMap(), result.clientRoles)
        }
    }
}
