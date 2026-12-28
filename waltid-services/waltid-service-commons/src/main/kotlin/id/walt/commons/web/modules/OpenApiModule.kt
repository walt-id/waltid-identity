@file:OptIn(SealedSerializationApi::class, ExperimentalSerializationApi::class)

package id.walt.commons.web.modules

import com.sksamuel.hoplite.simpleName
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.config.statics.ServiceConfig
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.config.*
import io.github.smiley4.ktoropenapi.config.ExampleEncoder.toStructuredJsonObject
import io.github.smiley4.ktoropenapi.config.descriptors.*
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.openApi
import io.github.smiley4.ktoropenapi.route
import io.github.smiley4.ktorredoc.redoc
import io.github.smiley4.ktorswaggerui.swaggerUI
import io.github.smiley4.schemakenerator.core.data.*
import io.github.smiley4.schemakenerator.reflection.analyzer.MinimalTypeData
import io.github.smiley4.schemakenerator.reflection.analyzer.ReflectionTypeAnalyzerModule
import io.github.smiley4.schemakenerator.serialization.analyzer.SerializationTypeAnalyzerModule
import io.github.smiley4.schemakenerator.serialization.data.InitialSerialDescriptorTypeData
import io.github.smiley4.schemakenerator.swagger.SwaggerSteps.RequiredHandling
import io.github.smiley4.schemakenerator.swagger.generator.SwaggerSchemaGenerationModule
import io.klogging.noCoLogger
import io.ktor.http.HttpMethod
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.swagger.v3.oas.models.media.Discriminator
import io.swagger.v3.oas.models.media.Schema
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SealedSerializationApi
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

object OpenApiModule {

    private val logger = noCoLogger("OpenAPI")

    /** JSON shape written into OpenAPI examples when the declared body type is not a KType. */
    val openApiExampleJson = Json {
        explicitNulls = false
        encodeDefaults = false
    }

    object OpenApiConfig {
        var customInfo: (InfoConfig.() -> Unit)? = null

        var custom: (OpenApiPluginConfig.() -> Unit)? = null
    }

    // Module
    fun Application.enable() {
        val basePath = rootPath.trim('/').takeIf { it.isNotEmpty() }
        install(OpenApi) {

            schemas {
                generator = createGenerator()

            }

            examples {
                exampleEncoder = createExampleEncoder()
            }

            info {
                title = "${ServiceConfig.config.vendor} ${ServiceConfig.config.name}"
                version = ServiceConfig.config.version
                description = """
                    Interact with the ${ServiceConfig.config.vendor} ${ServiceConfig.config.name}. Version is reported to be ${ServiceConfig.config.version} and this service instance was started ${RunConfiguration.serviceStartupTime.roundToSecond()}.
                    Questions about anything here? Visit <a href='${ServiceConfig.config.supportUrl}'>support</a>.

                """.trimIndent().replace("\n", "<br/>")

                contact {
                    url = "https://walt.id"
                    name = "walt.id"
                    email = "office@walt.id"
                }
                license {
                    name = ServiceConfig.config.licenseName
                    url = ServiceConfig.config.licenseUrl
                }

                OpenApiConfig.customInfo?.invoke(this)
            }

            server {
                url = "/"
                description = "Development Server"
            }

            // Ktor registers an OPTIONS route for each route-level CORS policy. They are not API operations.
            pathFilter = { method, _ -> method != HttpMethod.Options }

            OpenApiConfig.custom?.invoke(this)

            externalDocs {
                url = "https://docs.walt.id"
                description = "docs.walt.id"
            }
        }

        routing {
            val specPath = basePath?.let { "/$it/api.json" } ?: "/api.json"
            val swaggerPath = basePath?.let { "/$it/swagger" } ?: "/swagger"
            route("api.json") {
                openApi()
            }

            route("swagger") {
                swaggerUI(specPath) {
                    filter = true
                    // onlineSpecValidator()
                }
            }

            route("redoc") {
                redoc(specPath)
            }

            get("/", {
                // This is hidden, because in the api.json would be strange empty URL if
                // this is enabled.
                hidden = true
                summary = "Redirect to swagger interface for API documentation"
            }) {
                call.respondRedirect(swaggerPath)
            }
        }
    }

    /**
     * kotlinx [ExampleEncoder.kotlinx] only serializes [KTypeDescriptor] values. Bodies declared
     * with `anyOf` or a serial descriptor are returned unchanged, and Swagger then writes them with
     * Jackson. That drops `@SerialName` (for example `txCode.input_mode`) and kotlinx JSON types
     * such as [JsonElement] and `SDMap`.
     */
    fun createExampleEncoder(): (TypeDescriptor?, Any?) -> Any? {
        val kotlinxEncoder = ExampleEncoder.kotlinx()
        val reflectionEncoder = ExampleEncoder.internal()
        return { type, example ->
            val isStringType = when (type) {
                is KTypeDescriptor -> type.type.classifier == String::class
                is SerialTypeDescriptor -> type.descriptor.serialName == "kotlin.String"
                else -> false
            }

            if (example == null) {
                null
            } else if (example is String && isStringType) {
                example
            } else if (example is JsonElement) {
                Json.encodeToString(example).toStructuredJsonObject()
            } else {
                val encoded = runCatching { kotlinxEncoder.invoke(type, example) }.getOrElse { error ->
                    logger.debug { "Failed kotlinx example encoding for \"${type?.typeName()}\": ${error.message}" }
                    null
                }
                if (encoded != null && encoded !== example) {
                    encoded
                } else {
                    runCatching { encodeSerializableExample(example) }.recoverCatching { error ->
                        logger.debug {
                            "Failed serializable example encoding for \"${type?.typeName()}\", trying internal encoder: ${error.message}"
                        }
                        reflectionEncoder.invoke(type, example)
                    }.getOrThrow()
                }
            }
        }
    }

    @OptIn(InternalSerializationApi::class)
    private fun encodeSerializableExample(example: Any): Any? {
        @Suppress("UNCHECKED_CAST")
        val serializer = example::class.serializer() as KSerializer<Any>
        return openApiExampleJson.encodeToString(serializer, example).toStructuredJsonObject()
    }

    fun createGenerator(): GenericSchemaGenerator {
        // Document what requests may actually send: nullable properties accept null, and properties
        // with a default value may be omitted.
        val kotlinxGenerator = SchemaGenerator.kotlinx {
            explicitNullTypes = true
            optionals = RequiredHandling.NON_REQUIRED
            customAnalyzer(StripNotAllowedCharactersAnalyzerModule)
            customAnalyzer(ContextualSerializationTypeAnalyzerModule)
            customAnalyzer(FixSealedClassInheritanceModule)
            customGenerator(FixSealedClassInheritanceModule)
            customGenerator(FixJsonCustomParameters)
            overwrite(SchemaGenerator.TypeOverwrites.KotlinUuid())
            overwrite(SchemaGenerator.TypeOverwrites.File())
            overwrite(SchemaGenerator.TypeOverwrites.Instant())
            overwrite(CustomTypeOverrides.KotlinxInstant())
            overwrite(CustomTypeOverrides.JsonArray())
            overwrite(CustomTypeOverrides.JsonObject())
            overwrite(CustomTypeOverrides.JsonElement())
            overwrite(CustomTypeOverrides.SdMap())
            overwrite(CustomTypeOverrides.QuickFixPolymorphic())
        }
        val reflectionGenerator = SchemaGenerator.reflection {
            explicitNullTypes = true
            optionals = RequiredHandling.NON_REQUIRED
            customGenerator(FixJsonCustomParameters)
            overwrite(SchemaGenerator.TypeOverwrites.KotlinUuid())
            overwrite(SchemaGenerator.TypeOverwrites.File())
            overwrite(SchemaGenerator.TypeOverwrites.Instant())
            overwrite(CustomTypeOverrides.KotlinxInstant())
            overwrite(CustomTypeOverrides.JsonArray())
            overwrite(CustomTypeOverrides.JsonObject())
            overwrite(CustomTypeOverrides.JsonElement())
            overwrite(CustomTypeOverrides.SdMap())
        }

        fun InitialTypeData.schemaName() =
            when (this) {
                is InitialKTypeData -> "${this.type} (KType)"
                is InitialSerialDescriptorTypeData -> "${this.type.serialName} (Serialname)"
                else -> error("Unknown data type $this")
            }

        return { type ->
            runCatching {
                kotlinxGenerator.invoke(type)
            }.recoverCatching {
                logger.debug { "Failed kotlinx schema generation, trying reflection schema generation for: \"${type.schemaName()}\", due to: \"${it.message}\"." }
                reflectionGenerator.invoke(type)
            }.getOrThrow()
        }
    }
}

private fun TypeDescriptor.typeName(): String = when (this) {
    is SwaggerTypeDescriptor -> "${schema.name} ${schema.type} (SwaggerType)"
    is KTypeDescriptor -> type.simpleName + "<" + type.arguments.joinToString { it.type?.simpleName.toString() } + "> (KType)"
    is SerialTypeDescriptor -> "${descriptor.serialName} (SerialType)"
    is AnyOfTypeDescriptor -> "Any of ${types.map { it.typeName() }} (AnyOfType)"
    is ArrayTypeDescriptor -> "Array of ${type.typeName()} (ArrayType)"
    is EmptyTypeDescriptor -> "Empty Type (EmptyType)"
    is RefTypeDescriptor -> "$schemaId (RefType)"
}

private fun Instant.roundToSecond(): Instant =
    minus(nanosecondsOfSecond.nanoseconds)

/**
 * When schema is generated for a class which inherits from a sealed class, then an "anyOf" schema is generated
 * for the sealed class. Kotlin Json adds implicitly a type parameter to the child classes. This is not reflected
 * in the generated schema. This class should fix the problem.
 */
private object FixSealedClassInheritanceModule : SwaggerSchemaGenerationModule, SerializationTypeAnalyzerModule {
    const val gerneratorMarker = "FIX_INHERITANCE_MARKER"
    val childElementNames = mutableSetOf<String>()

    override fun applies(typeData: TypeData): Boolean {
        if (childElementNames.contains(typeData.identifyingName.full)) {
            return !typeData.annotations.any { a -> a.name.equals(gerneratorMarker) }
        }
        if (typeData.subtypes.isNotEmpty()
            && typeData.identifyingName.full.startsWith("id.walt.")
        ) {
            return !typeData.annotations.any { a -> a.name.equals(gerneratorMarker) }
        }
        return false
    }

    override fun generate(context: SwaggerSchemaGenerationModule.Context): Schema<*> {
        context.typeData.annotations.add(AnnotationData(gerneratorMarker, mutableMapOf()))
        val stringType = context.knownTypeData.first { it.identifyingName.full.equals("kotlin.String") }
        if (context.typeData.subtypes.isNotEmpty()) {
            context.typeData.subtypes.forEach { subTypeId ->
                val subType = context.knownTypeData.first { search -> search.id.id.equals(subTypeId.id) }
                subType.members.add(
                    MemberData(
                        name = "type",
                        type = stringType.id,
                        nullable = false,
                        optional = false,
                        visibility = Visibility.PUBLIC,
                        kind = MemberKind.PROPERTY,
                        annotations = mutableListOf()
                    )
                )
            }
        }
        val generated = context.generate(context.typeData)
        if (generated.anyOf != null) {
            generated.discriminator = Discriminator()
                .propertyName("type")
        } else if (childElementNames.contains(context.typeData.identifyingName.full)) {
            Schema<String>().let {
                it.`raw$ref`(stringType.id.id)
                it.nullable = false
                it.exampleSetFlag = false
                generated.properties.put("type", it)
            }
        }
        return generated
    }

    override fun applies(descriptor: SerialDescriptor): Boolean {
        if (descriptor.kind == PolymorphicKind.SEALED) {
            descriptor.elementDescriptors
                .filter { it.kind == SerialKind.CONTEXTUAL }
                .forEach {
                    childElementNames.addAll(it.elementNames)
                }
        }
        return false
    }

    override fun analyze(context: SerializationTypeAnalyzerModule.Context): WrappedTypeData {
        TODO("Should never be reached")
    }
}

/*
 * JsonCustomProperties are properties which can be added to the object, but are not
 * part of the specification. All subclasses of id.walt.oid4vc.data.JsonDataObject
 * might have additional properties.
 *
 * When the spec is generated the standard way, a property with the name
 * "customParameters" is added. To fix this, this generator module
 * removes the "customParameters" from the spec and sets the additional
 * properties
 */
private object FixJsonCustomParameters : SwaggerSchemaGenerationModule {

    override fun applies(typeData: TypeData): Boolean {
        return typeData.members.any { it.name.equals("customParameters") }
    }

    override fun generate(context: SwaggerSchemaGenerationModule.Context): Schema<*> {
        val typeData = context.typeData
        typeData.members.removeIf { it.name.equals("customParameters") }
        val generated = context.generate(typeData)
        generated.additionalProperties = Schema<Any>()
        generated.required?.removeIf { it.equals("customParameters") }
        return generated
    }
}


private object StripNotAllowedCharactersAnalyzerModule : SerializationTypeAnalyzerModule {

    val notAllowedChars = Regex("/")

    override fun applies(descriptor: SerialDescriptor): Boolean =
        notAllowedChars.find(descriptor.serialName) != null

    override fun analyze(context: SerializationTypeAnalyzerModule.Context): WrappedTypeData {
        val newSerialName = context.descriptor.serialName.replace(notAllowedChars, ".")
        val result = context.analyze(object : SerialDescriptor {
            override val serialName: String
                get() = newSerialName
            override val kind: SerialKind
                get() = context.descriptor.kind
            override val elementsCount: Int
                get() = context.descriptor.elementsCount

            override fun getElementName(index: Int): String =
                context.descriptor.getElementName(index)

            override fun getElementIndex(name: String): Int =
                context.descriptor.getElementIndex(name)

            override fun getElementAnnotations(index: Int): List<Annotation> =
                context.descriptor.getElementAnnotations(index)

            override fun getElementDescriptor(index: Int): SerialDescriptor =
                context.descriptor.getElementDescriptor(index)

            override fun isElementOptional(index: Int): Boolean =
                context.descriptor.isElementOptional(index)
        })
        return result
    }

}


/**
 * This analyzer is needed for attributes like:
 * @Contextual val id: Uuid
 */
private object ContextualSerializationTypeAnalyzerModule : SerializationTypeAnalyzerModule {

    // at the moment only UUID is supported
    private val classToKindMap = mapOf("kotlin.uuid.Uuid" to PrimitiveKind.STRING)

    override fun applies(descriptor: SerialDescriptor): Boolean {
        return descriptor.kind == SerialKind.CONTEXTUAL
                && descriptor.serialName.startsWith("kotlinx.serialization.ContextualSerializer")
                && classToKindMap.keys.contains(referencedClassName(descriptor))
    }

    override fun analyze(context: SerializationTypeAnalyzerModule.Context): WrappedTypeData {
        val internalClassName = referencedClassName(context.descriptor)
        val result = context.analyze(object : SerialDescriptor {
            override val serialName: String
                get() = internalClassName
            override val kind: SerialKind
                get() = classToKindMap.get(internalClassName)!!
            override val elementsCount: Int
                get() = context.descriptor.elementsCount

            override fun getElementName(index: Int): String =
                context.descriptor.getElementName(index)

            override fun getElementIndex(name: String): Int =
                context.descriptor.getElementIndex(name)

            override fun getElementAnnotations(index: Int): List<Annotation> =
                context.descriptor.getElementAnnotations(index)

            override fun getElementDescriptor(index: Int): SerialDescriptor =
                context.descriptor.getElementDescriptor(index)

            override fun isElementOptional(index: Int): Boolean =
                context.descriptor.isElementOptional(index)
        })
        return result
    }

    private fun referencedClassName(descriptor: SerialDescriptor): String {
        val descriptorString = descriptor.toString()
        return "kClass:\\s+class\\s+([.a-z0-9]+)".toRegex(RegexOption.IGNORE_CASE)
            .find(descriptorString)!!.groups[1]!!.value
    }
}

object CustomTypeOverrides {
    class KotlinxInstant : SchemaOverwriteModule(
        identifier = Instant::class.qualifiedName!!,
        schema = {
            Schema<Any>().also {
                it.types = setOf("string")
                it.format = "date-time"
            }
        }
    )

    class JsonElement : SchemaOverwriteModule(
        identifier = kotlinx.serialization.json.JsonElement::class.qualifiedName!!,
        schema = {
            Schema<Any>().also {
                it.types = setOf("object")
            }
        },
    )

    class JsonObject :
        SchemaOverwriteModule(
            identifier = kotlinx.serialization.json.JsonObject::class.qualifiedName!!,
            schema = {
                Schema<Any>().also {
                    it.types = setOf("object")
                }
            },
        )

    class JsonArray : SchemaOverwriteModule(
        identifier = kotlinx.serialization.json.JsonArray::class.qualifiedName!!,
        schema = {
            Schema<Any>().also {
                it.types = setOf("array")
            }
        },
    )

    class SdMap : SchemaOverwriteModule(
        identifier = "id.walt.sdjwt.SDMap",
        schema = {
            Schema<Any>().also {
                it.types = setOf("object")
            }
        },
    )

    // TODO: real implementation which analyzes inheritance and generates schema
    class QuickFixPolymorphic : SchemaOverwriteModule(
        identifier = kotlinx.serialization.Polymorphic::class.qualifiedName!!,
        schema = {
            Schema<Any>().also {
                it.types = setOf("object")
            }
        },
    ) {
        override fun applies(descriptor: SerialDescriptor): Boolean {
            return descriptor.serialName.startsWith("kotlinx.serialization.Polymorphic")
        }

        override fun analyze(context: SerializationTypeAnalyzerModule.Context): WrappedTypeData {
            val original = super.analyze(context)
            return original.copy(
                typeData = original.typeData.copy(
                    identifyingName = TypeName("kotlinx.serialization.Polymorphic", "Polymorphic"),
                    descriptiveName = TypeName("kotlinx.serialization.Polymorphic", short = "Polymorphic"),
                ),
            )
        }

        override fun analyze(
            context: ReflectionTypeAnalyzerModule.Context,
            minimalTypeData: MinimalTypeData
        ): WrappedTypeData {
            TODO("Seems not to be needed")
        }
    }
}
