package id.walt.wallet2.mobile.history

import id.walt.crypto2.keys.*
import id.walt.wallet2.history.*
import id.walt.wallet2.persistence.keys.*
import kotlinx.coroutines.CancellationException
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

/** Evidence is written at the protected provider. Signing a receipt never signs another audit record. */
internal class AuditedKeyProvider(
    private val provider: PlatformManagedKeyProvider,
    private val history: WalletHistoryStore,
) : PlatformManagedKeyProvider by provider {
    override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey =
        observe("Generation", request.nativeAlias, { provider.generateManagedKey(request) }) {
            provider.keyFacts(it.storedKey).securityLevel.name
        }

    override suspend fun importManagedKey(request: WalletKeyCreationRequest, material: EncodedKey.Jwk): ManagedKey =
        observe("Import", request.nativeAlias, { provider.importManagedKey(request, material) }) {
            provider.keyFacts(it.storedKey).securityLevel.name
        }

    override suspend fun deleteManagedKey(stored: StoredKey.Managed) {
        observe("Destruction", stored.id.value, {
            val level = try { provider.keyFacts(stored).securityLevel.name }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            provider.deleteManagedKey(stored)
            level
        }) { it }
    }

    override suspend fun deleteUncommittedKey(request: WalletKeyCreationRequest, imported: Boolean) {
        observe("Reserved key cleanup", request.nativeAlias, {
            provider.deleteUncommittedKey(request, imported)
        }) { null }
    }

    private suspend fun <T> observe(operation: String, reservation: String, call: suspend () -> T,
                                    security: suspend (T) -> String?): T {
        val key = SHA256().digest(("wallet-key-event/" + operation + "/" + reservation).encodeToByteArray()).toHexString()
        val old = history.get(key)
        val event = when {
            old == null -> WalletHistoryEvent(id = key, type = "KeyLifecycle", facts = HistoryFacts(HistoryOutcome.Pending, HistoryReason.Interrupted, operation = operation))
            old.facts?.outcome == HistoryOutcome.Pending -> WalletHistoryEvent(old.id, Instant.parse(requireNotNull(old.time)), old.type, requireNotNull(old.facts))
            else -> WalletHistoryEvent(type = "KeyLifecycle", facts = HistoryFacts(HistoryOutcome.Pending, HistoryReason.Interrupted, operation = operation))
        }
        history.record(event)
        val value = try { call() } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) {
            history.record(event.copy(facts = event.facts.copy(outcome = HistoryOutcome.Failed, reason = HistoryReason.KeyUnavailable)))
            history.record(WalletHistoryEvent(type = "SecurityException", facts = HistoryFacts(HistoryOutcome.Failed,
                HistoryReason.KeyUnavailable, operation = operation), links = HistoryLinks(relatedId = event.id)))
            throw error
        }
        val level = try { security(value) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
        history.record(event.copy(facts = event.facts.copy(outcome = HistoryOutcome.Completed, reason = null, protection = level)))
        return value
    }
}
