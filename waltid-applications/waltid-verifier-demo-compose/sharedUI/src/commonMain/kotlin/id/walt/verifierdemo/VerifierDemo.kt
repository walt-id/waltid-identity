package id.walt.verifierdemo

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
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

private enum class Screen(val title: String) {
    HOME("walt.id Verifier"), SETTINGS("Settings"), EDITOR("Advanced request")
}

/** The composition owns one foreground exchange. Closing always precedes another start. */
@Composable
internal fun Demo(
    verifier: suspend () -> Verifier,
    readerKey: ReaderKey,
    demoRoot: String?,
    requestPermissions: (Engagement, Boolean, Boolean) -> Unit,
    permissionResult: Engagement?,
    consumePermission: () -> Unit,
    permissionError: String?,
    openSettings: (() -> Unit)? = null,
    handleBack: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    onBackground: @Composable (() -> Unit) -> Unit,
) {
    var screen by remember { mutableStateOf(Screen.HOME) }
    val settings = remember(demoRoot) { ReaderSettings(demoRoot) }
    var error by remember { mutableStateOf<String?>(null) }
    var session by remember { mutableStateOf<ProximityVerificationSession?>(null) }
    var state by remember { mutableStateOf<ProximityVerificationState?>(null) }
    var timings by remember { mutableStateOf<List<Pair<String, kotlin.time.Duration>>>(emptyList()) }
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
        timings = emptyList()
        engagement = method
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var owner: Verifier? = null
            try {
                val request = ProximityVerificationConfiguration(
                    documents(settings.drafts),
                    issuerRoots(demoRoot.takeIf { settings.useBundle }, settings.roots), method,
                    if (settings.signed) readerKey.identity(certificates(settings.chain).also { require(it.isNotEmpty()) }) else null,
                    settings.central, settings.peripheral, policies = settings.policies,
                )
                val reader = verifier()
                owner = reader
                val active = reader.startProximityVerification(request)
                session = active
                val timer = ExchangeTimer()
                active.state.first {
                    timer.observe(it.phase)?.let { step -> timings = timings + step }
                    state = it
                    it.phase in setOf(VerificationPhase.COMPLETED, VerificationPhase.FAILED, VerificationPhase.CANCELLED)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Could not start. Open Settings to check the request fields, certificates and reader key."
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
    val showingExchange = exchange != null || state != null
    val back: () -> Unit = {
        when {
            showingExchange -> {
                exchange?.cancel()
                state = null
            }
            screen == Screen.EDITOR -> screen = Screen.SETTINGS
            else -> screen = Screen.HOME
        }
    }
    handleBack(showingExchange || screen != Screen.HOME, back)
    VerifierTheme {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 480.dp).fillMaxSize()) {
                    when {
                        showingExchange -> VerifierHeader(Screen.HOME.title, back = back)
                        screen == Screen.HOME -> VerifierHeader(screen.title, settings = {
                            error = null
                            screen = Screen.SETTINGS
                        })
                        else -> VerifierHeader(screen.title, back = back)
                    }
                    if (!showingExchange && screen == Screen.HOME) {
                        val blocked = when {
                            !settings.central && !settings.peripheral -> "Enable a Bluetooth reader role in Settings."
                            runCatching { documents(settings.drafts) }.isFailure ->
                                "Check the documents and fields in Settings → Advanced request."
                            else -> null
                        }
                        VerifierHome(settings.preset, settings.drafts, choose = {
                            settings.preset = it
                            settings.drafts = listOf(it.document)
                            error = null
                        }, problem = blocked ?: error ?: permissionError, openSettings = openSettings.takeIf { permissionError != null }, enabled = blocked == null) { method ->
                            requestPermissions(method, settings.central, settings.peripheral)
                        }
                    } else key(screen, showingExchange) {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            when {
                                showingExchange -> {
                                    Status(state, session, engagement, settings.useBundle, timings)
                                    if (state?.phase == VerificationPhase.PREREQUISITES_REQUIRED && openSettings != null) {
                                        OutlinedButton(openSettings) { Text("Open system settings") }
                                    }
                                    if (state?.phase == VerificationPhase.FAILED && exchange == null) {
                                        Button({
                                            state = null
                                            requestPermissions(engagement, settings.central, settings.peripheral)
                                        }) { Text("Try again") }
                                    }
                                    Button(back) { Text(if (exchange != null) "Cancel" else "Clear and start again") }
                                }
                                screen == Screen.SETTINGS -> settings.Settings(readerKey) { screen = Screen.EDITOR }
                                else -> settings.RequestEditor()
                            }
                        }
                    }
                }
            }
        }
    }
}

private class ReaderSettings(val demoRoot: String?) {
    var preset by mutableStateOf(Preset.AGE)
    var drafts by mutableStateOf(listOf(preset.document))
    var useBundle by mutableStateOf(!demoRoot.isNullOrBlank())
    var roots by mutableStateOf("")
    var chain by mutableStateOf("")
    var signed by mutableStateOf(false)
    var central by mutableStateOf(true)
    var peripheral by mutableStateOf(true)
    var policies by mutableStateOf(VerificationPolicy.defaults)
}

@Composable
private fun ReaderSettings.Settings(readerKey: ReaderKey, edit: () -> Unit) {
    Panel("Issuer trust") {
        if (demoRoot.isNullOrBlank()) {
            Text("Bundled test issuers are unavailable. Add a trusted issuer below.")
        } else {
            Toggle("Use bundled test issuers", useBundle) { useBundle = it }
            Text("The OSS issuer and Portal2 Test and Demo mDL roots are for synthetic documents only. Turn them off to trust only your own roots.")
        }
        Input("Custom issuer roots (PEM)", roots) { roots = it }
        Text("Add IACA certificates obtained independently from your issuer.")
        if (!useBundle && roots.isBlank()) {
            Text("No issuers are trusted. A presentation cannot pass verification.")
        }
    }
    Panel("Verification policies") {
        VerificationPolicy.entries.forEach { policy ->
            Toggle(policy.title, policy in policies) { on -> policies = if (on) policies + policy else policies - policy }
        }
        Text("Turn a policy off for interoperability testing only. Signature, data integrity and device checks always run. Credential status checks whether the issuer has revoked the document and needs a network connection.")
    }
    Panel("Reader authentication") {
        Toggle("Sign the request", signed) { signed = it }
        if (signed) {
            Text("Have your test reader CA certify this app’s public key. Paste the reader chain, leaf first.")
            val pem = remember(readerKey) { runCatching { readerKey.publicKeyPem() }.getOrNull() }
            SelectionContainer {
                Text(pem ?: "Signing key unavailable", style = MaterialTheme.typography.bodySmall)
            }
            Input("Reader chain (PEM)", chain) { chain = it }
        }
    }
    Panel("Bluetooth reader roles") {
        Toggle("Central", central) { central = it }
        Toggle("Peripheral", peripheral) { peripheral = it }
        if (!central && !peripheral) Text("Enable at least one role.")
    }
    OutlinedButton({ edit() }, Modifier.fillMaxWidth()) {
        Text("Advanced request")
    }
}

@Composable
private fun ReaderSettings.RequestEditor() {
    Text("Edit the selected request. Choosing a preset on the home screen replaces these changes.")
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
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value, role = Role.Switch, onValueChange = change),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(value, null)
    }
}

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

private val VerificationPolicy.title: String get() = when (this) {
    VerificationPolicy.CERTIFICATE_PROFILE -> "Certificate profile"
    VerificationPolicy.DOCUMENT_VALIDITY -> "Document validity"
    VerificationPolicy.ISSUER_JURISDICTION -> "Issuer country match"
    VerificationPolicy.CREDENTIAL_STATUS -> "Credential status"
}

private val PolicyOutcome.title: String get() = when (this) {
    PolicyOutcome.PASSED -> "Passed"
    PolicyOutcome.FAILED -> "Failed"
    PolicyOutcome.SKIPPED -> "Skipped"
    PolicyOutcome.NOT_APPLICABLE -> "Not applicable"
    PolicyOutcome.UNAVAILABLE -> "Couldn’t check"
}

@Composable
private fun Status(
    state: ProximityVerificationState?,
    session: ProximityVerificationSession?,
    method: Engagement,
    useBundledIssuers: Boolean,
    timings: List<Pair<String, kotlin.time.Duration>>,
) {
    val scope = rememberCoroutineScope()
    val title = when (state?.phase) {
        null, VerificationPhase.CHECKING_PREREQUISITES -> "Checking this device"
        VerificationPhase.PREREQUISITES_REQUIRED -> "Check permissions and radios"
        VerificationPhase.AWAITING_ENGAGEMENT -> if (method == Engagement.QR) "Scan the wallet QR" else "Hold the devices together"
        VerificationPhase.CONNECTING -> "Connecting over Bluetooth"
        VerificationPhase.SENDING_REQUEST -> "Sending the request"
        VerificationPhase.AWAITING_RESPONSE -> "Waiting for the wallet to send"
        VerificationPhase.RECEIVING_RESPONSE -> "Receiving data over Bluetooth"
        VerificationPhase.DECODING_RESPONSE -> "Opening the encrypted response"
        VerificationPhase.VERIFYING -> "Checking signatures and issuer trust"
        VerificationPhase.CHECKING_STATUS -> "Checking credential status"
        VerificationPhase.CLOSING -> "Closing the connection"
        VerificationPhase.COMPLETED -> when (state.result?.verdict) {
            VerificationVerdict.VERIFIED -> "Presentation verified"
            VerificationVerdict.UNTRUSTED -> "Issuer not trusted"
            VerificationVerdict.INCOMPLETE -> "Required fields missing"
            VerificationVerdict.DECLINED -> "Sharing declined"
            VerificationVerdict.INDETERMINATE -> "Couldn’t complete the checks"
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
    if (timings.isNotEmpty()) {
        var expanded by remember { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "Exchange timing ▴" else "Exchange timing ▾")
        }
        if (expanded) {
            timings.forEach { (label, elapsed) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, Modifier.weight(1f))
                    Text(elapsed.toString(kotlin.time.DurationUnit.SECONDS, decimals = 2))
                }
            }
        }
    }
    state?.result?.let { result ->
        if (useBundledIssuers) Text("Test issuers enabled. Use synthetic documents only.")
        result.failedCheck?.let { Text("Failed check · " + it.replace('_', ' '), color = MaterialTheme.colorScheme.error) }
        val severalDocuments = result.policies.distinctBy { it.docType }.size > 1
        result.policies.forEach { item ->
            val problem = item.outcome == PolicyOutcome.FAILED || item.outcome == PolicyOutcome.UNAVAILABLE
            Column {
                Text("${item.policy.title} · ${item.outcome.title}", color = if (problem) MaterialTheme.colorScheme.error else Color.Unspecified)
                item.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (severalDocuments) Text(item.docType, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text((if (result.revocationChecked) "" else "Revocation was not checked. ") + "Read the disclosed values before acting.")
        if (result.documents.any { doc -> doc.elements.any { it.ageOver == false } }) {
            Text("Age check failed.", color = MaterialTheme.colorScheme.error)
        }
        result.documents.forEach { doc ->
            Panel(doc.docType) {
                Text(if (doc.trusted) "Trusted issuer" else "Issuer trust not established")
                if (doc.authentication.isNotEmpty()) Text("Device authentication · ${doc.authentication}")
                doc.elements.forEach { field ->
                    HorizontalDivider()
                    Text(field.name, style = MaterialTheme.typography.titleSmall)
                    Text("${field.namespace} · ${field.source}", style = MaterialTheme.typography.bodySmall)
                    field.signedName?.takeIf { it != field.name }?.let { Text("Signed field · $it") }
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
