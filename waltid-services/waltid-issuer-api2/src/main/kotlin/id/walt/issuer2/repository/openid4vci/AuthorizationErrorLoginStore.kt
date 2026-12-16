package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.Persistence
import id.walt.errors.ClientRequestException
import id.walt.openid4vci.requests.authorization.PendingAuthorizationError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** One use of the opaque login reference, then one use of the upstream OAuth state. */
class AuthorizationErrorLoginStore(
    private val records: Persistence<String> = ConfiguredPersistence(
        "issuer2_authorization_error_logins", LIFETIME, { it }, { it },
    ),
) : AutoCloseable {
    @Serializable
    private class Login(val pending: PendingAuthorizationError, val expiresAt: Instant)

    internal fun prepare(pending: PendingAuthorizationError): String {
        val id = UUID.randomUUID().toString()
        val login = Login(pending, Clock.System.now() + LIFETIME)
        check(records.compareAndSet("ref:$id", null, Json.encodeToString(login), LIFETIME))
        return id
    }

    internal fun start(id: String, issuer: String, state: String) {
        val login = take("ref:$id", issuer) ?: throw ClientRequestException("Invalid error login reference")
        val remaining = login.expiresAt - Clock.System.now()
        if (!remaining.isPositive() || !records.compareAndSet("state:$state", null, Json.encodeToString(login), remaining)) {
            throw ClientRequestException("Invalid error login transaction")
        }
    }

    internal fun consume(state: String, issuer: String): PendingAuthorizationError? =
        take("state:$state", issuer)?.pending

    private fun take(key: String, issuer: String): Login? {
        val login = records.getAndRemove(key)?.let { Json.decodeFromString<Login>(it) } ?: return null
        if (login.pending.issuer != issuer || Clock.System.now() >= login.expiresAt) {
            throw ClientRequestException("Expired or invalid error login")
        }
        return login
    }

    override fun close() {
        (records as? AutoCloseable)?.close()
    }

    private companion object {
        val LIFETIME = 5.minutes
    }
}
