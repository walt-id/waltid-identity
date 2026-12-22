package id.walt.mdoc.proximity

import id.walt.mdoc.objects.edition2.deviceretrieval.ZkRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.ZkSystemSpec
import id.walt.mdoc.objects.edition2.deviceretrieval.ZkDocument
import id.walt.mdoc.objects.SessionTranscript

/**
 * A requested zero-knowledge proof specification paired with a matching local provider.
 *
 * @constructor Keep the exact negotiated specification for proof construction.
 */
data class SelectedZkpSystem(
    /** Reader's requested proof system and parameters. */
    val specification: ZkSystemSpec,
    /** Stable local identifier of the chosen proof implementation. */
    val providerId: String,
) {
    /** Reader's identifier for this specification. */
    val systemId: String get() = specification.zkSystemId
    /** Proof system name used to match a provider. */
    val system: String get() = specification.system
}

/** A proof implementation is optional and isolated from the core mdoc/session machinery. */
interface ZkpProvider {
    /** Nonblank identifier unique within the registry. */
    val id: String
    /** Nonblank system name matched against reader specifications. */
    val system: String
    /** Check support for this candidate and exact specification without creating a proof. */
    suspend fun supports(candidate: MdocCredentialCandidate, specification: ZkSystemSpec): Boolean
    /** Produce a session-bound proof for the approved inputs. */
    suspend fun createProof(input: ZkpProofInput): ZkDocument
}

/**
 * Inputs the wallet authorizes a provider to use for this proof.
 *
 * @constructor Use the selected specification and the transcript of the current session.
 */
data class ZkpProofInput(
    /** Local credential to prove claims about. */
    val credentialId: String,
    /** Exact proof specification selected from the request. */
    val specification: ZkSystemSpec,
    /** Approved elements the proof may cover. */
    val selectedElements: Set<SelectedElement>,
    /** Current session transcript to bind into the proof. */
    val transcript: SessionTranscript,
)

/**
 * Matches requested proof systems to installed wallet providers.
 *
 * @constructor Use nonblank, distinct provider IDs. Registration order breaks ties for one specification.
 */
class ZkpRegistry(providers: List<ZkpProvider>) {
    private val providers = providers.toList()

    init {
        require(this.providers.map { it.id }.distinct().size == this.providers.size) { "ZKP provider IDs must be unique" }
        require(this.providers.all { it.id.isNotBlank() && it.system.isNotBlank() })
    }

    /** Returns the first supported specification in reader order, or null when none applies. */
    suspend fun select(request: ZkRequest?, candidate: MdocCredentialCandidate): SelectedZkpSystem? {
        if (request == null) return null
        request.systemSpecs.forEach { specification ->
            providers.firstOrNull { provider ->
                provider.system == specification.system && provider.supports(candidate, specification)
            }?.let { provider ->
                return SelectedZkpSystem(specification, provider.id)
            }
        }
        return null
    }

    /** Requires the selected provider and exact negotiated specification before invoking proof construction. */
    suspend fun createProof(selection: SelectedZkpSystem, input: ZkpProofInput): ZkDocument {
        val provider = providers.singleOrNull { it.id == selection.providerId }
            ?: throw IllegalArgumentException("Selected ZKP provider is no longer registered")
        require(provider.system == selection.system && input.specification == selection.specification) {
            "ZKP selection does not match the active request"
        }
        return provider.createProof(input)
    }

    /** Use `EMPTY` when the holder supports no zero-knowledge proof system. */
    companion object {
        /** No proof support. Requests that require a proof cannot match this registry. */
        val EMPTY = ZkpRegistry(emptyList())
    }
}
