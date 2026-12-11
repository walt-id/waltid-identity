package id.walt.issuer2.repository

import kotlinx.serialization.json.Json

/**
 * Decodes Issuer2 state read back from persistence (Redis or memory).
 *
 * Unknown keys are ignored so that a node can read state written by a newer version that added
 * fields, e.g. during a rolling deploy or after a rollback. Encoding keeps using the default [Json].
 */
internal val IssuerStorageJson = Json { ignoreUnknownKeys = true }
