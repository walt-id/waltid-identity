package id.walt.verifierdemo

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import id.walt.verifier.mobile.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.publicvalue.multiplatform.qrcode.CameraPosition
import org.publicvalue.multiplatform.qrcode.CodeType
import org.publicvalue.multiplatform.qrcode.ScannerWithPermissions

/** The composition owns one foreground exchange. Closing always precedes another start. */
@Composable
internal fun Demo(
    verifier: () -> Verifier,
    readerKey: ReaderKey,
    demoRoot: String?,
    requestPermissions: (Engagement, Boolean, Boolean) -> Unit,
    permissionResult: Engagement?,
    consumePermission: () -> Unit,
    permissionError: String?,
    onBackground: @Composable (() -> Unit) -> Unit,
) {
    var drafts by remember { mutableStateOf(listOf(DraftDocument())) }
    var roots by remember { mutableStateOf("") }
    var chain by remember { mutableStateOf("") }
    var signed by remember { mutableStateOf(false) }
    var central by remember { mutableStateOf(true) }
    var peripheral by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var session by remember { mutableStateOf<ProximityVerificationSession?>(null) }
    var state by remember { mutableStateOf<ProximityVerificationState?>(null) }
    var exchange by remember { mutableStateOf<Job?>(null) }
    var engagement by remember { mutableStateOf(Engagement.QR) }
    val scope = rememberCoroutineScope()
    onBackground {
        exchange?.cancel()
        state = null
    }
    LaunchedEffect(permissionResult) {
        val method = permissionResult ?: return@LaunchedEffect
        consumePermission()
        if (exchange != null) return@LaunchedEffect
        error = null
        engagement = method
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var owner: Verifier? = null
            try {
                val request = ProximityVerificationConfiguration(
                    documents(drafts), certificates(roots), method,
                    if (signed) readerKey.identity(certificates(chain).also { require(it.isNotEmpty()) }) else null,
                    central, peripheral,
                )
                val reader = verifier()
                owner = reader
                val active = reader.startProximityVerification(request)
                session = active
                active.state.first {
                    state = it
                    it.phase in setOf(VerificationPhase.COMPLETED, VerificationPhase.FAILED, VerificationPhase.CANCELLED)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Could not start. Check the document fields, certificates and reader key."
            } finally {
                withContext(NonCancellable) {
                    session?.close()
                    owner?.close()
                    session = null
                }
            }
        }
        exchange = job
        job.invokeOnCompletion { if (exchange === job) exchange = null }
        job.start()
    }
    val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xffadc6ff))
        else lightColorScheme(primary = Color(0xff0565cd), background = Color(0xfff5f7fb))
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize()) {
            key(exchange != null || state != null) {
                Column(
                    Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text("walt.id   /   Verifier", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    if (exchange != null || state != null) {
                        Status(state, session, engagement)
                        Button(onClick = {
                            exchange?.cancel()
                            state = null
                        }) { Text(if (exchange != null) "Cancel" else "Clear and start again") }
                    } else {
                        Text("Verify in person", style = MaterialTheme.typography.headlineLarge)
                        Text("Choose what the wallet should share. This demo checks the response offline and keeps it in memory.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ drafts = listOf(DraftDocument()) }) { Text("Age 18+") }
                            OutlinedButton({ drafts = listOf(DraftDocument(fields = drivingLicence())) }) { Text("Driving licence") }
                            OutlinedButton({ drafts = listOf(euPid()) }) { Text("EU PID") }
                        }
                        Panel("This request") {
                            drafts.forEach { draft ->
                                Text(draft.type, style = MaterialTheme.typography.titleSmall)
                                Text(draft.fields.joinToString { it.name }.ifBlank { "Choose at least one field" })
                            }
                            Text(if (roots.isBlank()) "No trusted issuers. Add a test root below for a trusted result."
                                else "Using the configured issuer roots.")
                            Text(if (signed) "Signed reader request" else "Anonymous reader request")
                        }
                        (error ?: permissionError)?.let { Text(it, color = colors.error) }
                        val enabled = (central || peripheral) && drafts.all { it.fields.isNotEmpty() }
                        Button({ requestPermissions(Engagement.QR, central, peripheral) }, Modifier.fillMaxWidth(), enabled) { Text("Scan wallet QR") }
                        OutlinedButton({ requestPermissions(Engagement.NFC, central, peripheral) }, Modifier.fillMaxWidth(), enabled) { Text("Tap wallet with NFC") }
                        drafts.forEachIndexed { index, draft ->
                            DocumentEditor(draft, index + 1, drafts.size > 1, update = { value ->
                                drafts = drafts.toMutableList().apply { set(index, value) }
                            }, remove = {
                                drafts = drafts.filterIndexed { i, _ -> i != index }
                            })
                        }
                        OutlinedButton({
                            drafts = drafts + DraftDocument("", listOf(RequestedElement("", "")))
                        }) { Text("Add document") }
                        Panel("Demo trust and reader identity") {
                            Text("Paste trusted test IACA roots. With no roots, a presentation cannot be verified. Revocation is unchecked.")
                            if (demoRoot != null) {
                                if (roots.trim() == demoRoot.trim()) {
                                    Text("Using the public walt.id OSS test issuer. Only use synthetic documents.")
                                    TextButton({ roots = "" }) { Text("Clear test root") }
                                } else {
                                    OutlinedButton({ roots = demoRoot }) { Text("Use walt.id OSS test issuer only") }
                                }
                            }
                            Input("Issuer roots (PEM)", roots) { roots = it }
                            Toggle("Sign the request", signed) { signed = it }
                            if (signed) {
                                Text("Have your test reader CA certify this app’s public key. Paste the reader chain, leaf first.")
                                val pem = remember(readerKey) { runCatching { readerKey.publicKeyPem() }.getOrNull() }
                                SelectionContainer { Text(pem ?: "Signing key unavailable", style = MaterialTheme.typography.bodySmall) }
                                Input("Reader chain (PEM)", chain) { chain = it }
                            }
                        }
                        Panel("Bluetooth reader roles") {
                            Toggle("Central", central) { central = it }
                            Toggle("Peripheral", peripheral) { peripheral = it }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DocumentEditor(
    draft: DraftDocument,
    number: Int,
    removable: Boolean,
    update: (DraftDocument) -> Unit,
    remove: () -> Unit,
) {
    Text("Document $number", style = MaterialTheme.typography.titleLarge)
    Input("Document type", draft.type) { update(draft.copy(type = it)) }
    if (removable) TextButton(remove) { Text("Remove document") }
    draft.fields.forEachIndexed { index, field ->
        fun edit(value: RequestedElement) {
            update(draft.copy(fields = draft.fields.toMutableList().apply { set(index, value) }))
        }
        Panel("Field ${index + 1}") {
            Input("Namespace", field.namespace) { edit(field.copy(namespace = it)) }
            Input("Element name", field.name) { edit(field.copy(name = it)) }
            Toggle("Required", field.required) { edit(field.copy(required = it)) }
            Toggle("Declare intent to retain", field.intentToRetain) { edit(field.copy(intentToRetain = it)) }
            TextButton({
                update(draft.copy(fields = draft.fields.filterIndexed { i, _ -> i != index }))
            }) { Text("Remove field") }
        }
    }
    OutlinedButton({
        val namespace = draft.fields.lastOrNull()?.namespace.orEmpty()
        update(draft.copy(fields = draft.fields + RequestedElement(namespace, "")))
    }) { Text("Add field") }
}

@Composable
private fun Input(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label) }, maxLines = 5)
}

@Composable
private fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change, Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Status(state: ProximityVerificationState?, session: ProximityVerificationSession?, method: Engagement) {
    val scope = rememberCoroutineScope()
    val title = when (state?.phase) {
        null, VerificationPhase.CHECKING_PREREQUISITES -> "Checking this device"
        VerificationPhase.PREREQUISITES_REQUIRED -> "Check permissions and radios"
        VerificationPhase.AWAITING_ENGAGEMENT -> if (method == Engagement.QR) "Scan the wallet QR" else "Hold the devices together"
        VerificationPhase.CONNECTING -> "Connecting over Bluetooth"
        VerificationPhase.SENDING_REQUEST -> "Sending the request"
        VerificationPhase.AWAITING_RESPONSE -> "Waiting for the holder"
        VerificationPhase.VERIFYING -> "Checking the documents"
        VerificationPhase.CLOSING -> "Closing the connection"
        VerificationPhase.COMPLETED -> when (state.result?.verdict) {
            VerificationVerdict.VERIFIED -> "Presentation verified"
            VerificationVerdict.UNTRUSTED -> "Issuer not trusted"
            VerificationVerdict.INCOMPLETE -> "Required fields missing"
            VerificationVerdict.DECLINED -> "Sharing declined"
            else -> "Verification failed"
        }
        VerificationPhase.FAILED -> "Exchange failed"
        VerificationPhase.CANCELLED -> "Cancelled"
    }
    Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.headlineMedium)
    state?.message?.let { Text(it) }
    if (state?.phase == VerificationPhase.PREREQUISITES_REQUIRED) {
        OutlinedButton({ scope.launch { session?.retryPrerequisites() } }) { Text("Check again") }
    }
    if (state?.phase == VerificationPhase.AWAITING_ENGAGEMENT && method == Engagement.QR && session != null) {
        var manual by remember { mutableStateOf(false) }
        var input by remember { mutableStateOf("") }
        var pending by remember { mutableStateOf(false) }
        fun submit(value: String) {
            if (pending) return
            pending = true
            scope.launch {
                if (!session.submitQr(value.trim())) {
                    pending = false
                    manual = true
                }
            }
        }
        if (manual) {
            Input("Wallet QR payload", input) { input = it }
            Button({ submit(input) }, enabled = !pending && input.isNotBlank()) { Text("Connect") }
        } else {
            ScannerWithPermissions(
                modifier = Modifier.fillMaxWidth().height(300.dp),
                onScanned = { submit(it); true },
                types = listOf(CodeType.QR), cameraPosition = CameraPosition.BACK, enableTorch = false,
            )
        }
        TextButton({ manual = !manual }) { Text(if (manual) "Use camera" else "Enter manually") }
    }
    state?.result?.let { result ->
        result.failedCheck?.let { Text("Failed check · " + it.replace('_', ' '), color = MaterialTheme.colorScheme.error) }
        Text("Revocation was not checked. Read the disclosed values before acting.")
        if (result.documents.any { doc -> doc.elements.any {
                it.namespace == NAMESPACE && it.name == "age_over_18" && it.displayText == "false"
            } }) {
            Text("The disclosed age check is false.", color = MaterialTheme.colorScheme.error)
        }
        result.documents.forEach { doc ->
            Panel(doc.docType) {
                Text(if (doc.trusted) "Trusted issuer" else "Issuer trust not established")
                if (doc.authentication.isNotEmpty()) Text("Device authentication · ${doc.authentication}")
                doc.elements.forEach { field ->
                    HorizontalDivider()
                    Text(field.name, style = MaterialTheme.typography.titleSmall)
                    Text("${field.namespace} · ${field.source}", style = MaterialTheme.typography.bodySmall)
                    val bytes = remember(field) { field.binaryValue }
                    if (field.name == "portrait" && bytes != null) {
                        val context = LocalPlatformContext.current
                        val image = remember(bytes, context) {
                            ImageRequest.Builder(context).data(bytes)
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .build()
                        }
                        AsyncImage(image, "Disclosed portrait", Modifier.height(160.dp))
                    }
                    Text(field.displayText ?: bytes?.let { "${it.size} bytes" }
                        ?: if (field.valueCbor != null) "Structured value" else "Not disclosed")
                }
            }
        }
    }
}
