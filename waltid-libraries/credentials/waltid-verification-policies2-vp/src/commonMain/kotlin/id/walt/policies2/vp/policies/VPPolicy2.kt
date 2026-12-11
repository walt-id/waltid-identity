package id.walt.policies2.vp.policies

import id.walt.crypto.utils.JsonUtils.toJsonElement
import id.walt.credentials.presentations.DcSdJwtPresentationValidationError
import id.walt.credentials.presentations.DcqlValidationError
import id.walt.credentials.presentations.PresentationValidationException
import id.walt.credentials.presentations.W3CPresentationValidationError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("policy")
@Serializable
sealed class VPPolicy2() {

    abstract val id: String
    abstract val description: String

    init {
        //check(id.isNotEmpty()) { "Initialized ${this::class.portableSimpleName} VP policy with empty ID!" }
        //check(description.isNotEmpty()) { "Initialized ${this::class.portableSimpleName} VP policy with empty description!" }
    }

    @Serializable
    data class PolicyRunError(
        val error: String,
        val message: String?,
        val cause: PolicyRunError? = null
    ) {
        constructor(ex: Throwable) : this("presentation_invalid", publicMessage((ex as? PresentationValidationException)?.error?.errorMessage))

        /** Only authored descriptions are safe in stored policy results, including older verifier sessions. */
        fun publicView(): PolicyRunError = PolicyRunError("presentation_invalid", publicMessage(message))

        companion object {
            private val publicValidationMessages = (
                W3CPresentationValidationError.entries.map { it.errorMessage } +
                    DcSdJwtPresentationValidationError.entries.map { it.errorMessage } + DcqlValidationError.entries.map { it.errorMessage }
            ).toSet()

            private fun publicMessage(message: String?): String =
                message?.takeIf { it in publicValidationMessages } ?: "Presentation policy validation failed"

            internal fun fromFailure(cause: Throwable): PolicyRunError {
                if (cause is CancellationException) throw cause
                if (cause is Error) throw cause
                return PolicyRunError(cause)
            }
        }
    }

    @Serializable
    data class PolicyRunResult(
        @SerialName("policy_executed")
        val policyExecuted: VPPolicy2,

        val success: Boolean,
        var results: Map<String, JsonElement>,
        val errors: List<PolicyRunError>,

        @SerialName("execution_time")
        val executionTime: Duration,
    )

    internal suspend fun runPolicy(
        block: suspend VPPolicyRunContext.() -> Result<Unit>,
    ): PolicyRunResult {
        val policyContext = VPPolicyRunContext()

        val timedRunResult = measureTimedValue {
            try {
                block.invoke(policyContext)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                Result.failure(cause)
            }
        }
        val runResult = timedRunResult.value

        if (runResult.isFailure) {
            policyContext.addError(runResult.exceptionOrNull()!!)
        }

        val success = runResult.isSuccess && policyContext.errors.isEmpty()
        return PolicyRunResult(
            policyExecuted = this,
            success = success,
            results = if (success) policyContext.results.mapValues { (_, value) ->
                try {
                    value.toJsonElement()
                } catch (_: IllegalArgumentException) {
                    JsonNull
                }
            } else emptyMap(),
            errors = policyContext.errors.map { PolicyRunError.fromFailure(it) },
            executionTime = timedRunResult.duration
        )
    }

    class VPPolicyRunContext() {

        val resultMutex = Mutex()

        /** Only use for reading results after run */
        val results = LinkedHashMap<String, Any?>()

        val errorMutex = Mutex()

        /** Only use for reading results after run */
        val errors = ArrayList<Throwable>()

        private var success = false

        /*suspend fun addResult(key: String, value: Any) = addJsonResult(key, JsonPrimitive(value))
        suspend fun addResult(key: String, value: Boolean) = addJsonResult(key, JsonPrimitive(value))
        suspend fun addResult(key: String, value: List<JsonElement>) = addJsonResult(key, JsonArray(value))
        */
        suspend fun addResult(key: String, value: Any?) {
            resultMutex.withLock {
                results[key] = value
            }
        }

        suspend fun addHashResult(key: String, subkey: String, value: Any) {
            resultMutex.withLock {
                if (!results.containsKey(key)) {
                    results[key] = HashMap<String, Any>()
                }
                @Suppress("UNCHECKED_CAST")
                (results[key] as HashMap<String, Any>)[subkey] = value
            }
        }

        suspend fun addHashListResult(key: String, subkey: String, value: Any) {
            resultMutex.withLock {
                if (!results.containsKey(key)) {
                    results[key] = HashMap<String, List<Any>>()
                }
                @Suppress("UNCHECKED_CAST")
                val hm = results[key] as HashMap<String, List<Any>>
                if (!hm.containsKey(subkey)) {
                    hm[subkey] = ArrayList()
                }

                @Suppress("UNCHECKED_CAST")
                (hm[subkey] as ArrayList<Any>).add(value)
            }
        }


        fun CoroutineScope.addOptionalJsonResult(key: String, valueBlock: suspend () -> JsonElement) = launch {
            addResult(key, valueBlock.invoke())
        }

        fun CoroutineScope.addOptionalResult(key: String, valueBlock: suspend () -> String) = launch {
            addResult(key, JsonPrimitive(valueBlock.invoke()))
        }

        suspend fun addError(error: Throwable) = errorMutex.withLock {
            errors.add(error)
        }

        suspend fun success(response: Unit = Unit): Result<Unit> {
            success = true
            return Result.success(response)
        }
    }

}
