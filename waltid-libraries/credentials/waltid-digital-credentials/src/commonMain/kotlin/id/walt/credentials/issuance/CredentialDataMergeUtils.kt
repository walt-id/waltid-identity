package id.walt.credentials.issuance

import id.walt.credentials.mapping.JsonCredentialMapping
import id.walt.credentials.mapping.FunctionCall as MappingFunctionCall
import id.walt.credentials.mapping.MappingExpressionEvaluator
import id.walt.mdoc.issuance.MdocDataMapping
import id.walt.crypto.utils.JsonUtils.toJsonObject
import id.walt.w3c.vc.vcs.W3CVC
import kotlinx.serialization.json.*
import love.forte.plugin.suspendtrans.annotation.JsPromise
import love.forte.plugin.suspendtrans.annotation.JvmAsync
import love.forte.plugin.suspendtrans.annotation.JvmBlocking
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * Merges a credential's data with a mapping: values of the mapping are written into the data, and template values
 * such as `<timestamp>` or `<uuid>` are replaced by the result of the named data function.
 *
 * W3C and SD-JWT issuance wrap the format-neutral merge and evaluator. The mdoc compatibility
 * helpers delegate namespace preparation to the mdoc module.
 */
@OptIn(ExperimentalJsExport::class)
@JsExport
object CredentialDataMergeUtils {

    fun JsonPrimitive.isTemplate(): Boolean = JsonCredentialMapping.isTemplate(content)

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun getTemplateData(
        functionCall: String,
        dataFunctions: Map<String, suspend (FunctionCall) -> JsonElement>,
        context: Map<String, JsonElement>,
        functionHistory: MutableMap<String, JsonElement>
    ): JsonElement {
        return MappingExpressionEvaluator(mappingFunctions(dataFunctions), context, functionHistory).evaluate(functionCall)
    }

    /**
     * How a mapping is merged into data. The two presets are the behaviours the formats have always had, kept
     * exactly so that no issued credential changes.
     */
    @JsExport.Ignore
    data class MergePolicy(
        /** A mapped array is appended to an existing one (true), or replaces it (false). */
        val appendArrays: Boolean,
        /** Templates inside a mapped array are evaluated (true), or copied literally (false). */
        val evaluateTemplatesInArrays: Boolean,
        /** A mapped object over a value that is not an object replaces it (true), or is an error (false). */
        val objectReplacesNonObject: Boolean,
        /** An empty mapped object still sets the key (true), or leaves the data unchanged (false). */
        val emptyObjectSetsKey: Boolean,
    ) {
        companion object {
            /** W3C and SD-JWT payloads. */
            val APPEND = MergePolicy(appendArrays = true, evaluateTemplatesInArrays = false, objectReplacesNonObject = false, emptyObjectSetsKey = false)

            /** mdoc namespace payloads. */
            val REPLACE = MergePolicy(appendArrays = false, evaluateTemplatesInArrays = true, objectReplacesNonObject = true, emptyObjectSetsKey = true)
        }
    }

    /** Read-only template inputs and the DID derived during this merge. */
    internal class MergeContext(private val supplied: Map<String, JsonElement>) : AbstractMap<String, JsonElement>() {
        override val entries get() = supplied.entries
        override fun get(key: String) = supplied[key]
        var derivedSubjectDid: JsonPrimitive? = null
    }

    /** One merge: the policy, the template inputs, and the call history `<last:...>` reads, shared across it. */
    private class Merge(
        private val policy: MergePolicy,
        context: Map<String, JsonElement>,
        private val functions: Map<String, suspend (FunctionCall) -> JsonElement>,
    ) {
        private val evaluator = MappingExpressionEvaluator(mappingFunctions(functions), MergeContext(context), HashMap())

        suspend fun evaluate(functionCall: String): JsonElement = evaluator.evaluate(functionCall)

        private val mapping = JsonCredentialMapping(
            appendArrays = policy.appendArrays,
            evaluateTemplatesInArrays = policy.evaluateTemplatesInArrays,
            objectReplacesNonObject = policy.objectReplacesNonObject,
            emptyObjectSetsKey = policy.emptyObjectSetsKey,
            evaluate = ::evaluate,
        )

        suspend fun into(data: MutableMap<String, JsonElement>, key: String, value: JsonElement) =
            mapping.mergeInto(data, key, value)

    }


    data class MergeResult(val vc: W3CVC, val results: Map<String, JsonElement>)
    data class JsonMergeResult(val vc: JsonObject, val results: Map<String, JsonElement>)


    data class FunctionCall(
        val func: String,
        val history: Map<String, JsonElement>?,
        val context: Map<String, JsonElement>,
        val args: String?
    ) {
        fun fromContext(): JsonElement {
            return context[func] ?: throw IllegalArgumentException("Cannot find in context: $func")
        }

        internal suspend fun subjectDid(holderKey: IssuanceHolderKey): JsonElement {
            val merge = context as? MergeContext
            return context["subjectDid"] ?: merge?.derivedSubjectDid
                ?: holderKey.deriveSubjectDid().also { merge?.derivedSubjectDid = it }
        }
    }

    internal fun mappingFunctions(
        functions: Map<String, suspend (FunctionCall) -> JsonElement>,
    ): Map<String, suspend (MappingFunctionCall) -> JsonElement> =
        functions.mapValues { (_, function) ->
            { call -> function(FunctionCall(call.func, call.history, call.context, call.args)) }
        }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun W3CVC.mergeWithMapping(
        mapping: JsonObject,
        context: Map<String, JsonElement>,
        data: Map<String, suspend (FunctionCall) -> JsonElement>
    ): MergeResult {
        val merge = Merge(MergePolicy.APPEND, context, data)
        val vcm = this.toMutableMap()
        val results = HashMap<String, JsonElement>()
        mapping.forEach { (k, v) ->
            if (!k.startsWith("jwt:")) {
                merge.into(vcm, k, v)
            } else {
                results[k] = merge.evaluate(v.jsonPrimitive.content)
            }
        }
        return MergeResult(W3CVC(vcm), results)
    }

    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun JsonObject.mergeSDJwtVCPayloadWithMapping(
        mapping: JsonObject,
        context: Map<String, JsonElement>,
        data: Map<String, suspend (FunctionCall) -> JsonElement>
    ): JsonObject {
        val merge = Merge(MergePolicy.APPEND, context, data)
        val vcm = this.toMutableMap()
        mapping.forEach { (k, v) ->
            if (!k.startsWith("jwt:")) {
                merge.into(vcm, k, v)
            } else {
                vcm[k.removePrefix("jwt:")] = merge.evaluate(v.jsonPrimitive.content)
            }
        }
        return vcm.toJsonObject()
    }

    @Deprecated("Use MdocDataMapping.validateNamespaceMappingShape")
    fun validateMdocNamespaceMappingShape(mapping: JsonObject) =
        MdocDataMapping.validateNamespaceMappingShape(mapping)

    @Deprecated("Use MdocDataMapping.namespaceMapping")
    fun JsonObject.mdocNamespaceMapping(credentialData: JsonObject): JsonObject? =
        MdocDataMapping.namespaceMapping(this, credentialData)

    /**
     * Compatibility entry point for mdoc namespace payloads.
     */
    @Deprecated("Use MdocDataMapping.mergeNamespaceData with a shared evaluator")
    @JvmBlocking
    @JvmAsync
    @JsPromise
    @JsExport.Ignore
    suspend fun JsonObject.mergeMdocPayloadWithMapping(
        mapping: JsonObject,
        context: Map<String, JsonElement>,
        data: Map<String, suspend (FunctionCall) -> JsonElement>,
    ): JsonObject {
        val evaluator = MappingExpressionEvaluator(mappingFunctions(data), MergeContext(context))
        return MdocDataMapping.mergeNamespaceData(this, mapping, evaluator::evaluate)
    }
}
