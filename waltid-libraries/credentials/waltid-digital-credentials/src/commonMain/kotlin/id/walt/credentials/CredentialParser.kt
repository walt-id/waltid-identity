@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.credentials

import id.walt.credentials.keyresolver.resolveJwtIssuer
import id.walt.credentials.keyresolver.w3cJwtPayload
import id.walt.mdoc.encoding.requireSupportedMdocVersion
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.CredentialDetectorTypes.CredentialDetectionResult
import id.walt.credentials.CredentialDetectorTypes.CredentialPrimaryDataType
import id.walt.credentials.CredentialDetectorTypes.SDJWTVCSubType
import id.walt.credentials.CredentialDetectorTypes.SignaturePrimaryType
import id.walt.credentials.CredentialDetectorTypes.W3CSubType
import id.walt.credentials.formats.*
import id.walt.w3c.vc.vcs.w3cContextUrls
import id.walt.credentials.representations.X5CCertificateString
import id.walt.credentials.representations.X5CList
import id.walt.credentials.signatures.CoseCredentialSignature
import id.walt.credentials.signatures.DataIntegrityProofCredentialSignature
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.credentials.signatures.SdJwtCredentialSignature
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.sdjwt.ObjectPropertyDisclosure
import id.walt.credentials.signatures.sdjwt.SdJwtDisclosureLocator
import id.walt.credentials.utils.JwtUtils
import id.walt.credentials.utils.JwtUtils.isJwt
import id.walt.credentials.utils.SdJwtUtils.dropDollarPrefix
import id.walt.credentials.utils.SdJwtUtils.getSdArrays
import id.walt.credentials.utils.SdJwtUtils.parseDisclosureString
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.matchesBase64Url
import id.walt.crypto.utils.HexUtils.matchesHex
import id.walt.crypto.utils.JsonUtils.toSerializedJsonElement
import id.walt.mdoc.encoding.validateMdocCbor
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.elements.IssuerSignedItem
import id.walt.sdjwt.SDJwt
import id.walt.sdjwt.SdJwtDisclosureReader
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

/** Thrown when an SD-JWT contains disclosures that cannot be reached from any payload digest hash (RFC 9901 §7.1 step 5) */
class UnreachableDisclosuresException(message: String) : IllegalArgumentException(message)

/** Thrown when the issuer certificate chain a credential carries has no readable signer certificate, as an mdoc's IssuerAuth x5chain must. */
class IssuerCertificateChainException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

object CredentialParser {

    private val log = KotlinLogging.logger { }

    val DM_1_1_CONTEXT_INDICATORS = listOf(
        "https://www.w3.org/2018/credentials/v1", "https://w3id.org/credentials/v1"
    )

    val DM_2_0_CONTEXT_INDICATORS = listOf(
        "https://www.w3.org/ns/credentials/v2",
        "https://w3id.org/vc/status-list/2021/v1",
        "https://w3id.org/security/data-integrity/v1",
        "https://w3id.org/vc-revocation-list-2020/v1"
    )

    fun detectW3CDataModelVersion(data: JsonObject): W3CSubType {
        // @context may be a JSON array (standard) or a single string (non-conformant but seen in practice).
        // JSON-LD and VC Data Model allow objects in the array (inline context definitions). Version
        // detection only needs the context URLs, so those objects are skipped.
        val rawContext = data["@context"] ?: error("Missing @context in W3C credential")
        val contextField = rawContext.w3cContextUrls()
            ?: error("@context must be a string or an array, got ${rawContext::class.simpleName}")

        return when {
            DM_2_0_CONTEXT_INDICATORS.any { contextField.contains(it) } -> W3CSubType.W3C_2
            DM_1_1_CONTEXT_INDICATORS.any { contextField.contains(it) } -> W3CSubType.W3C_1_1
            else -> error("Unknown W3C data model")
        }
    }

    fun JsonElement?.getString(key: String): String? = this?.jsonObject[key]?.jsonPrimitive?.contentOrNull
    operator fun JsonElement?.get(key: String): JsonElement? = this?.jsonObject[key]

    fun JsonElement?.getItAsStringOrId() = when (this) {
        null -> null
        is JsonNull -> null
        is JsonObject -> this.getString("id")
        is JsonPrimitive -> this.content
        else -> throw UnsupportedOperationException("Expected an identifier or an object with an id")
    }

    fun getCredentialDataIssuer(data: JsonObject) =
        data["issuer"].getItAsStringOrId() ?: data["vc"]?.jsonObject?.get("issuer")?.getItAsStringOrId()

    fun getJwtHeaderOrDataIssuer(data: JsonObject) = resolveJwtIssuer(data)

    fun getCredentialDataSubject(data: JsonObject) =
        data["credentialSubject"].getItAsStringOrId() ?: data["vc"]?.jsonObject?.get("credentialSubject")?.getItAsStringOrId()

    fun getJwtHeaderOrDataSubject(data: JsonObject) = data.getString("sub") ?: getCredentialDataSubject(data)

    /**
     * Converts an SD-JWT (VC) encoded using the JWS JSON Serialization (RFC 9901 §8) (either the
     * Flattened or the General form) into the SD-JWT Compact Serialization, or returns `null` if
     * [credential] is not a JWS JSON serialized SD-JWT.
     *
     * Per RFC 9901 §8.1, the compact form is built by concatenating the `protected` header, the
     * `payload`, and the `signature` of the JWS with `.`, followed by each Disclosure from the
     * `disclosures` member of the unprotected header (each prefixed with `~`), and finally the
     * `kb_jwt` (if present) prefixed with `~`.
     *
     * Supporting this format is OPTIONAL per the spec, but issuers MAY use it (SD-JWT VC §2.2), so a
     * conformant verifier should accept it.
     *
     * Flattened: `{ "payload", "protected", "header": { "disclosures": [...], "kb_jwt"? }, "signature" }`
     * General:   `{ "payload", "signatures": [ { "protected", "header"?, "signature" } ] }`
     */
    private fun jwsJsonToCompactSdJwtOrNull(credential: String): String? {
        if (!credential.startsWith("{")) return null

        val json = runCatching { Json.decodeFromString<JsonObject>(credential) }.getOrNull() ?: return null
        val payload = (json["payload"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null

        // Resolve the signature object: Flattened has protected/signature at top level; General nests
        // them in signatures[0]. The disclosures (and optional kb_jwt) live in the unprotected header.
        val (protectedHeader, signature, unprotectedHeader) = when {
            json.containsKey("signatures") -> {
                val sig = (json["signatures"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return null
                Triple(
                    (sig["protected"] as? JsonPrimitive)?.content,
                    (sig["signature"] as? JsonPrimitive)?.content,
                    sig["header"] as? JsonObject
                )
            }

            json.containsKey("protected") || json.containsKey("signature") -> Triple(
                (json["protected"] as? JsonPrimitive)?.content,
                (json["signature"] as? JsonPrimitive)?.content,
                json["header"] as? JsonObject
            )

            else -> return null
        }
        if (protectedHeader == null || signature == null) return null

        val disclosures = (unprotectedHeader?.get("disclosures") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: emptyList()
        val kbJwt = (unprotectedHeader?.get("kb_jwt") as? JsonPrimitive)?.content

        return buildString {
            append(protectedHeader).append('.').append(payload).append('.').append(signature)
            disclosures.forEach { append('~').append(it) }
            // RFC 9901 §4: a presentation without a KB-JWT ends with a trailing '~'.
            if (kbJwt != null) append('~').append(kbJwt) else if (disclosures.isNotEmpty()) append('~')
        }
    }

    suspend fun handleMdocs(credential: String, base64: Boolean = false): Pair<CredentialDetectionResult, MdocsCredential> {

        val deviceResponseBytes = if (base64) credential.decodeFromBase64Url() else credential.hexToByteArray()
        val document = runCatching {
            val deviceResponse = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(deviceResponseBytes)
            val document =
                deviceResponse.documents?.firstOrNull() ?: throw IllegalArgumentException("Mdoc document not found in DeviceResponse")
            log.trace { "Mdoc parsed (from device response)" }
            document
        }.recoverCatching {
            log.trace { "Mdoc could not be parsed as device response, trying as document" }
            val document = coseCompliantCbor.decodeFromByteArray<Document>(deviceResponseBytes)
            log.trace { "Mdoc parsed (from document)" }
            document
        }.recoverCatching {
            // OID4VCI §mso_mdoc: the credential response contains a bare IssuerSigned structure
            // (not a full Document). Reconstruct the Document using the docType from the MSO
            // embedded inside the issuerAuth COSE structure.
            log.trace { "Mdoc could not be parsed as document, trying as IssuerSigned (OID4VCI credential response format)" }
            val issuerSigned = coseCompliantCbor.decodeFromByteArray<IssuerSigned>(deviceResponseBytes)
            val docType = issuerSigned.decodeMobileSecurityObject().docType
            log.trace { "Mdoc parsed (from IssuerSigned)" }
            Document(docType = docType, issuerSigned = issuerSigned)
        }.getOrThrow()

        return handleMdocDocument(credential, document)
    }

    /** OpenID4VP mso_mdoc presentations contain one DeviceResponse, not a bare issuance credential. */
    suspend fun handleMdocsPresentation(credential: String, base64: Boolean): Pair<CredentialDetectionResult, MdocsCredential> {
        val bytes = if (base64) credential.decodeFromBase64Url() else credential.hexToByteArray()
        validateMdocCbor(bytes)
        val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(bytes)
        require(response.status == 0u) { "Mdoc DeviceResponse status must indicate success" }
        requireSupportedMdocVersion(response.version)
        val document = requireNotNull(response.documents?.singleOrNull()) {
            "An OpenID4VP mdoc presentation must contain exactly one document"
        }
        return handleMdocDocument(credential, document)
    }

    suspend fun handleMdocDocument(
        credential: String,
        document: Document,
    ): Pair<CredentialDetectionResult, MdocsCredential> {
        // Build a JSON object that includes the docType for the DcqlMatcher
        val credentialData = buildJsonObject {
            put("docType", JsonPrimitive(document.docType))

            document.issuerSigned.namespaces?.forEach { (namespace, issuerSignedList) ->
                putJsonObject(namespace) {
                    val issuerSignedItems = issuerSignedList.entries.map { it.value }
                    issuerSignedItems.forEach { item: IssuerSignedItem ->

                        val serialized = runCatching {
                            item.elementValue.toSerializedJsonElement()
                        }.getOrElse {
                            throw IllegalArgumentException(
                                "Could not convert an issuer-signed mdoc element to JSON",
                                it
                            )
                        }


                        put(item.elementIdentifier, serialized)
                    }

                }
            }
        }
        val hasSd = !document.issuerSigned.namespaces.isNullOrEmpty()


        val parsedIssuerAuth = try {
            document.issuerSigned.getParsedIssuerAuth()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IssuerCertificateChainException("mDoc IssuerAuth x5chain has no readable signer certificate: ${e.message}", e)
        }
        val x5CList = X5CList(parsedIssuerAuth.x5c.map { X5CCertificateString(it) })

        return CredentialDetectionResult(
            credentialPrimaryType = CredentialPrimaryDataType.MDOCS,
            credentialSubType = CredentialDetectorTypes.MdocsSubType.mdocs,
            signaturePrimary = SignaturePrimaryType.COSE,
            containsDisclosables = hasSd, providesDisclosures = hasSd
        ) to MdocsCredential(
            signature = CoseCredentialSignature(
                x5cList = x5CList,
                signerKey = DirectSerializedKey(parsedIssuerAuth.signerKey)
            ),
            credentialData = credentialData,
            signed = credential,
            docType = document.docType
        )
    }

    private suspend fun parseSdJwt(
        credential: String,
        issuerJwt: String,
        header: JsonObject,
        payload: JsonObject,
        signature: String,
    ): Pair<CredentialDetectionResult, DigitalCredential> {
        val containedDisclosables = payload.getSdArrays()
        val containedDisclosablesSaveable = containedDisclosables.dropDollarPrefix()

        val containsDisclosures = containedDisclosables.count() >= 1

        fun detectedSdjwtSigned(
            primary: CredentialPrimaryDataType, sub: CredentialDetectorTypes.CredentialSubDataType
        ) = CredentialDetectionResult(
            credentialPrimaryType = primary,
            credentialSubType = sub,
            signaturePrimary = SignaturePrimaryType.SDJWT,
            containsDisclosables = containsDisclosures,
            providesDisclosures = true
        )

        val type = header["typ"]?.jsonPrimitive?.content
        val compact = if (type == "dc+sd-jwt" || type == "vc+sd-jwt") {
            coroutineContext[SdJwtDisclosureReader]?.parse(credential) ?: SDJwt.parse(credential)
        } else null
        val availableDisclosures = if (compact == null) {
            parseDisclosureString(credential.substringAfter("~", ""))?.let { SdJwtDisclosureLocator.locate(payload, it) }
        } else if (credential.indexOf('~') == credential.lastIndex) {
            null
        } else {
            val byDigest = compact.digestedDisclosures.mapValues { (_, disclosure) ->
                SdJwtSelectiveDisclosure(
                    salt = disclosure.salt,
                    name = (disclosure as? ObjectPropertyDisclosure)?.key,
                    value = disclosure.value,
                    encoded = disclosure.disclosure,
                )
            }
            SdJwtDisclosureLocator.locate(payload, byDigest.values, byDigest)
        }
        // Even without disclosures the locator checks for repeated digests in the signed payload.
        if (availableDisclosures == null) SdJwtDisclosureLocator.locate(payload, emptyList())

        if (header["typ"]?.jsonPrimitive?.content == "dc+sd-jwt" || "vct" in payload) {
            // SD-JWT VC §2.2.2.3: these claims, including their descendants, must not be disclosed.
            // Use the resolved root path so an ordinary nested claim named exp remains allowed.
            val nonDisclosableClaims = setOf("iss", "nbf", "exp", "cnf", "vct", "vct#integrity", "aka_vcts", "status")
            val forbiddenDisclosure = availableDisclosures.orEmpty().firstOrNull {
                it.location?.firstOrNull()?.jsonPrimitive?.content in nonDisclosableClaims
            }
            require(forbiddenDisclosure == null) {
                "SD-JWT VC claim '${forbiddenDisclosure?.location?.firstOrNull()?.jsonPrimitive?.content}' must not be selectively disclosed"
            }
        }

        val fullCredentialData =
            if (availableDisclosures?.isNotEmpty() == true ||
                header.getValue("typ").jsonPrimitive.content.let { it == "vc+sd-jwt" || it == "dc+sd-jwt" }
            ) {
                (compact ?: SDJwt.parse(credential)).fullPayload
            } else payload

        return when {
            payload.contains("@context") && payload.contains("vct") -> {
                val issuer = getJwtHeaderOrDataIssuer(payload)
                val subject = getCredentialDataSubject(payload)
                detectedSdjwtSigned(CredentialPrimaryDataType.SDJWTVC, SDJWTVCSubType.sdjwtvcdm) to
                        SdJwtCredential(
                            dmtype = SDJWTVCSubType.sdjwtvcdm,
                            disclosables = containedDisclosablesSaveable,
                            disclosures = availableDisclosures,
                            signature = SdJwtCredentialSignature(signature, header, availableDisclosures),
                            signed = issuerJwt,
                            signedWithDisclosures = credential,
                            credentialData = fullCredentialData,
                            originalCredentialData = payload,

                            issuer = issuer,
                            subject = subject
                        )
            }

            w3cJwtPayload(payload) != null -> {
                val w3cPayload = requireNotNull(w3cJwtPayload(payload))
                // W3C credential wrapped in vc claim with SD-JWT envelope but no selective disclosures.
                // @context may be absent from vc top-level (e.g. nested inside credentialSubject),
                // so fall back to validFrom (DM2) / issuanceDate (DM1.1) for version detection.
                val w3cModelVersion = when {
                    "@context" in w3cPayload || "type" in w3cPayload -> detectW3CDataModelVersion(w3cPayload)
                    "validFrom" in w3cPayload -> W3CSubType.W3C_2
                    else -> W3CSubType.W3C_1_1
                }
                val credential = when (w3cModelVersion) {
                    W3CSubType.W3C_1_1 -> W3C11(
                        disclosables = containedDisclosablesSaveable,
                        disclosures = availableDisclosures,
                        signature = SdJwtCredentialSignature(signature, header, availableDisclosures),
                        signed = issuerJwt,
                        signedWithDisclosures = credential,
                        credentialData = fullCredentialData,
                        originalCredentialData = payload,

                        issuer = getJwtHeaderOrDataIssuer(payload),
                        subject = getCredentialDataSubject(w3cPayload)
                    )

                    W3CSubType.W3C_2 -> W3C2(
                        disclosables = containedDisclosablesSaveable,
                        disclosures = availableDisclosures,
                        signature = SdJwtCredentialSignature(signature, header, availableDisclosures),
                        signed = issuerJwt,
                        signedWithDisclosures = credential,
                        credentialData = fullCredentialData,
                        originalCredentialData = payload,

                        issuer = getJwtHeaderOrDataIssuer(payload),
                        subject = getCredentialDataSubject(w3cPayload)
                    )
                }
                detectedSdjwtSigned(CredentialPrimaryDataType.W3C, w3cModelVersion) to credential
            }

            payload.contains("vct") && !payload.contains("@context")
                -> {
                detectedSdjwtSigned(CredentialPrimaryDataType.SDJWTVC, SDJWTVCSubType.sdjwtvc) to
                        SdJwtCredential(
                            dmtype = SDJWTVCSubType.sdjwtvcdm,
                            disclosables = containedDisclosablesSaveable,
                            disclosures = availableDisclosures,
                            signature = SdJwtCredentialSignature(signature, header, availableDisclosures),
                            signed = issuerJwt,
                            signedWithDisclosures = credential,
                            credentialData = fullCredentialData,
                            originalCredentialData = payload,

                            issuer = getJwtHeaderOrDataIssuer(payload),
                            subject = getCredentialDataSubject(payload)
                        )
            }

            else -> {
                val expectsVct = type == "dc+sd-jwt" || type == "vc+sd-jwt" || type == "vc+sd_jwt"
                val reason = if (expectsVct && "vct" !in payload) {
                    "SD-JWT VC is missing the required 'vct' claim"
                } else {
                    "Expected an SD-JWT VC with 'vct' or a supported W3C credential"
                }
                throw IllegalArgumentException(reason)
            }
        }
    }

    /** Parses a supported credential without verifying issuer trust. See [detectAndParse] for failures. */
    suspend fun parseOnly(rawCredential: String) = detectAndParse(rawCredential).second

    /**
     * Detects a credential's format and decodes it. Verify its signature and trust separately.
     * Treat decoder failures as sensitive because nested parsers may include input details.
     *
     * @throws IllegalArgumentException for unrecognized input, proof types or SD-JWT claim sets.
     */
    suspend fun detectAndParse(rawCredential: String): Pair<CredentialDetectionResult, DigitalCredential> {
        val credential = rawCredential.trim()

        // SD-JWT VC may be encoded using the JWS JSON Serialization (RFC 9901 §8), which is a valid
        // but OPTIONAL format (SD-JWT VC draft §2.2). Detect it and convert to the compact form
        // (header.payload.signature~disclosure...~kb_jwt) so the rest of the pipeline can parse it.
        jwsJsonToCompactSdJwtOrNull(credential)?.let { compact ->
            return detectAndParse(compact)
        }

        return when {
            credential.startsWith("{") -> {
                val parsedJson = Json.decodeFromString<JsonObject>(credential)

                val containedDisclosables = parsedJson.getSdArrays()
                val containedDisclosablesSaveable = containedDisclosables.dropDollarPrefix()
                val containsDisclosures = parsedJson.contains("_sd")


                fun detectedUnsigned(
                    primary: CredentialPrimaryDataType, sub: CredentialDetectorTypes.CredentialSubDataType
                ) = CredentialDetectionResult(
                    credentialPrimaryType = primary,
                    credentialSubType = sub,
                    signaturePrimary = SignaturePrimaryType.UNSIGNED,
                    containsDisclosables = containsDisclosures
                )

                when {
                    parsedJson.contains("proof") -> { // Signed W3C
                        val proofElement = parsedJson["proof"]!!.jsonObject
                        val proofType = proofElement["type"]?.jsonPrimitive?.content ?: error("Invalid proof (no type)")
                        proofElement["cryptosuite"]?.jsonPrimitive?.content ?: error("Invalid proof (no cryptosuite)")

                        when (proofType) {
                            "DataIntegrityProof" -> {
                                val dipVersion = detectW3CDataModelVersion(parsedJson)
                                val signature = DataIntegrityProofCredentialSignature(proofElement)
                                CredentialDetectionResult(
                                    CredentialPrimaryDataType.W3C, dipVersion,
                                    SignaturePrimaryType.DATA_INTEGRITY_PROOF
                                ) to when (dipVersion) {
                                    W3CSubType.W3C_2 -> W3C2(
                                        disclosables = containedDisclosablesSaveable,
                                        disclosures = null,
                                        signature = signature,
                                        signed = credential,
                                        signedWithDisclosures = null,
                                        credentialData = parsedJson,
                                        issuer = getCredentialDataIssuer(parsedJson),
                                        subject = getCredentialDataSubject(parsedJson)
                                    )

                                    W3CSubType.W3C_1_1 -> W3C11(
                                        disclosables = containedDisclosablesSaveable,
                                        disclosures = null,
                                        signature = signature,
                                        signed = credential,
                                        signedWithDisclosures = null,
                                        credentialData = parsedJson,
                                        issuer = getCredentialDataIssuer(parsedJson),
                                        subject = getCredentialDataSubject(parsedJson)
                                    )
                                }
                            }

                            else -> throw IllegalArgumentException("Expected a W3C DataIntegrityProof")
                        }
                    }

                    // Unsigned
                    parsedJson.contains("@context") && parsedJson.contains("vct")
                        -> detectedUnsigned(
                        CredentialPrimaryDataType.SDJWTVC,
                        SDJWTVCSubType.sdjwtvcdm
                    ) to SdJwtCredential(
                        dmtype = SDJWTVCSubType.sdjwtvcdm,
                        disclosables = containedDisclosablesSaveable,
                        disclosures = null,
                        signature = null,
                        signed = null,
                        signedWithDisclosures = null,
                        credentialData = parsedJson,

                        issuer = getCredentialDataIssuer(parsedJson),
                        subject = getCredentialDataSubject(parsedJson)
                    )
                    // TODO: signed version?
                    parsedJson.contains("vct") -> detectedUnsigned(
                        CredentialPrimaryDataType.SDJWTVC, SDJWTVCSubType.sdjwtvc
                    ) to SdJwtCredential(
                        dmtype = SDJWTVCSubType.sdjwtvc,
                        disclosables = containedDisclosablesSaveable,
                        disclosures = null,
                        signature = null,
                        signed = null,
                        signedWithDisclosures = null,
                        credentialData = parsedJson,

                        issuer = getCredentialDataIssuer(parsedJson),
                        subject = getCredentialDataSubject(parsedJson)
                    )

                    (parsedJson.contains("@context") && parsedJson.contains("type")) ||
                            (parsedJson.contains("credentialSubject") &&
                                    parsedJson["credentialSubject"]?.jsonObject?.contains("@context") == true &&
                                    parsedJson["credentialSubject"]?.jsonObject?.contains("type") == true) -> {
                        val vcJson = if (parsedJson.contains("@context") && parsedJson.contains("type")) parsedJson
                        else parsedJson["credentialSubject"]!!.jsonObject
                        val w3cModelVersion = detectW3CDataModelVersion(vcJson)

                        val credential = when (w3cModelVersion) {
                            W3CSubType.W3C_1_1 -> W3C11(
                                disclosables = containedDisclosablesSaveable,
                                disclosures = null,
                                signature = null,
                                signed = null,
                                signedWithDisclosures = null,
                                credentialData = vcJson,

                                issuer = getCredentialDataIssuer(vcJson),
                                subject = getCredentialDataSubject(vcJson)
                            )

                            W3CSubType.W3C_2 -> W3C2(
                                disclosables = containedDisclosablesSaveable,
                                disclosures = null,
                                signature = null,
                                signed = null,
                                signedWithDisclosures = null,
                                credentialData = vcJson,

                                issuer = getCredentialDataIssuer(vcJson),
                                subject = getCredentialDataSubject(vcJson)
                            )
                        }

                        detectedUnsigned(
                            CredentialPrimaryDataType.W3C, w3cModelVersion
                        ) to credential
                    }

                    else -> throw IllegalArgumentException("Expected a supported W3C or SD-JWT VC claim set")
                }
            }

            credential.isJwt() -> {
                // TODO: also check if `typ` matches, and pass through `alg`
                // Per RFC 9901 §4 ABNF: SD-JWT-KB = SD-JWT KB-JWT where SD-JWT = JWT "~" *(DISCLOSURE "~").
                // The issuer-signed JWT is always the part before the first "~". We must parse only that
                // part as a JWT — the full string may contain extra dots from a KB-JWT appended after "~".
                val issuerJwt = credential.substringBefore("~")
                val (header, payload, signature) = JwtUtils.parseJwt(issuerJwt)

                when {
                    // SD-JWT disclosures
                    credential.contains("~") -> parseSdJwt(credential, issuerJwt, header, payload, signature)

                    // JOSE signature
                    else -> {
                        val unsignedCredential = payload["vc"]?.toString() ?: payload.toString()
                        val unsignedCredentialDetection = detectAndParse(unsignedCredential)

                        val signedCredential = when (val parsedCred = unsignedCredentialDetection.second) {
                            is W3C2 -> parsedCred.copy(signed = credential, signature = JwtCredentialSignature(signature, header))
                            is W3C11 -> parsedCred.copy(signed = credential, signature = JwtCredentialSignature(signature, header))
                            is SdJwtCredential -> parsedCred.copy(
                                signed = credential,
                                signature = JwtCredentialSignature(signature, header)
                            )

                            else -> throw IllegalArgumentException("Unsupported credential model in JOSE payload")
                        }

                        unsignedCredentialDetection.copy(
                            first = unsignedCredentialDetection.first.copy(
                                signaturePrimary = SignaturePrimaryType.JWT
                            ),
                            second = signedCredential.apply {
                                issuer = getJwtHeaderOrDataIssuer(payload)
                                subject = getJwtHeaderOrDataSubject(payload)
                            }
                        )
                    }
                }
            }

            // TODO: W3C could also has COSE signature
            credential.matchesHex() -> handleMdocs(credential, base64 = false)
            credential.matchesBase64Url() -> handleMdocs(credential, base64 = true)

            else -> throw IllegalArgumentException("Expected a JSON credential, JWT, SD-JWT or encoded mdoc")

        }
    }
}
