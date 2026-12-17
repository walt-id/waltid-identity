package id.walt.issuer2.repository

import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.commons.testing.checkReplicaCodeExchange
import id.walt.commons.testing.withIssuerReplica
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.issuer2.repository.openid4vci.ConfiguredAuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.issuer2.config.AuthenticationServiceConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.issuer2Module
import id.walt.issuer2.testsupport.installIssuer2AuthenticationForTests
import id.walt.issuer2.testsupport.issuer2TestJson
import id.walt.issuer2.testsupport.loadIssuer2ConfigFiles
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

object RedisIssuerReplica {
    @JvmStatic
    fun main(args: Array<String>) {
        val (ready, port, issuer, redisHost, redisPort) = args
        val upstream = args[5]
        loadIssuer2ConfigFiles(issuer)
        val service = ConfigManager.getConfig<Issuer2ServiceConfig>()
        ConfigManager.preloadConfig("issuer-service", service.copy(clientAuthenticationConfig = null))
        ConfigManager.preloadConfig("authentication-service", AuthenticationServiceConfig(
            authorizeUrl = "$upstream/authorize", accessTokenUrl = "$upstream/token", clientSecret = "local-test",
        ))
        ConfigManager.preloadAndRegisterConfig("persistence", PersistenceConfiguration(
            type = "redis", nodes = listOf(PersistenceNode(host = redisHost, port = redisPort.toInt())),
        ))
        ConfigManager.loadConfigs()
        FeatureManager.enabledFeatures.add(CommonsFeatureCatalog.persistenceFeature.name)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port.toInt()) {
            install(ContentNegotiation) { json(issuer2TestJson) }
            installIssuer2AuthenticationForTests()
            issuer2Module(withPlugins = true)
        }.start(wait = false)
        try {
            Files.createFile(Path.of(ready))
            System.`in`.read()
        } finally {
            server.stop(100, 1000)
        }
    }
}

internal suspend fun checkRedisIssuerReplicas(redisHost: String, redisPort: Int) {
    val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val identity = JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"replica-test"}""".encodeToByteArray())
    upstream.createContext("/token") { request ->
        request.use {
            val body = """{"access_token":"local-test","token_type":"Bearer","id_token":"$identity"}""".encodeToByteArray()
            it.responseHeaders.add("Content-Type", "application/json")
            it.sendResponseHeaders(200, body.size.toLong())
            it.responseBody.write(body)
        }
    }
    upstream.start()
    try {
        val portA = ServerSocket(0).use { it.localPort }
        val issuer = "http://127.0.0.1:$portA"
        val config = listOf(issuer, redisHost, redisPort.toString(), "http://127.0.0.1:${upstream.address.port}")
        withIssuerReplica(RedisIssuerReplica::class.java, listOf(portA.toString()) + config) {
            val portB = ServerSocket(0).use { it.localPort }
            withIssuerReplica(RedisIssuerReplica::class.java, listOf(portB.toString()) + config) {
                HttpClient(Java) { followRedirects = false }.use { client ->
                    val redirect = "https://wallet.example/callback"
                    val clientId = "replica-test-wallet"
                    suspend fun authorize(): String {
                        val initial = client.get("$issuer/openid4vci/authorize") {
                            parameter("response_type", "code")
                            parameter("client_id", clientId)
                            parameter("redirect_uri", redirect)
                            parameter("scope", "OpenBadgeCredential_jwt_vc_json")
                        }
                        assertEquals(HttpStatusCode.Found, initial.status)
                        val login = client.get(assertNotNull(initial.headers[HttpHeaders.Location]))
                        val upstreamUrl = Url(assertNotNull(login.headers[HttpHeaders.Location]))
                        val callback = client.get(assertNotNull(upstreamUrl.parameters["redirect_uri"])) {
                            parameter("state", assertNotNull(upstreamUrl.parameters["state"]))
                            parameter("code", "local-idp-grant")
                        }
                        assertEquals(HttpStatusCode.Found, callback.status)
                        return assertNotNull(Url(assertNotNull(callback.headers[HttpHeaders.Location])).parameters["code"])
                    }
                    suspend fun exchange(port: Int, code: String) = client.submitForm(
                        "http://127.0.0.1:$port/openid4vci/token",
                        Parameters.build {
                            append("grant_type", "authorization_code")
                            append("code", code)
                            append("client_id", clientId)
                            append("redirect_uri", redirect)
                        },
                    )
                    val redis = PersistenceConfiguration(type = "redis", nodes = listOf(PersistenceNode(host = redisHost, port = redisPort)))
                    ConfiguredAuthorizationCodeRepository("$issuer/openid4vci", redis).use { grants ->
                        checkReplicaCodeExchange(::authorize, { exchange(portA, it) }, { exchange(portB, it) }) { code ->
                            grants.get(AuthorizationGrant.idFor(code))?.state
                        }
                    }
                }
            }
        }
    } finally {
        upstream.stop(0)
    }
}
