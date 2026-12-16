package id.walt.walletdemo.compose.ui

import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.focusable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import id.walt.walletdemo.compose.logic.WalletDateTime
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.WalletStorageInUseException
import id.walt.walletdemo.compose.logic.ClaimItem
import id.walt.walletdemo.compose.logic.ClaimItemPath
import id.walt.walletdemo.compose.logic.DisplayValue
import kotlin.time.Instant
import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.ReportHandoff
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.walletdemo.compose.logic.WalletDemoDeferredCredential
import id.walt.walletdemo.compose.logic.toDemoDeferredCredential
import id.walt.walletdemo.compose.logic.WalletDemoCredential
import id.walt.walletdemo.compose.logic.toCredentialDetails
import id.walt.walletdemo.compose.logic.toDemoCredential
import id.walt.walletdemo.compose.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

@Composable
internal expect fun rememberReceiptShare(): (String, onCancel: () -> Unit) -> Unit

@Composable
internal fun WalletHistoryScreen(open: suspend () -> Wallet, credentials: List<WalletDemoCredential>, close: () -> Unit, initialEntry: String? = null, onCredentialsChanged: () -> Unit = {}) {
    var wallet by remember { mutableStateOf<Wallet?>(null) }
    val historyReturn = LocalWalletHistoryReturn.current.takeIf { initialEntry == null }
    val restored = remember(historyReturn) { historyReturn?.position }
    var type by rememberSaveable { mutableStateOf(restored?.filter) }
    var loaded by rememberSaveable { mutableIntStateOf(restored?.pages ?: 1) }
    var refresh by remember { mutableIntStateOf(0) }
    var rows by remember(type) { mutableStateOf(emptyList<HistorySummary>()) }
    var listReady by remember(type) { mutableStateOf(false) }
    var next by remember(type) { mutableStateOf<String?>(null) }
    var route by rememberSaveable(initialEntry) { mutableStateOf(restored?.routes ?: listOfNotNull(initialEntry?.let { "event:" + it })) }
    var linkedCard by remember { mutableStateOf<WalletDemoCredential?>(null) }
    var entry by remember { mutableStateOf<HistoryEntry?>(null) }
    var receipt by remember { mutableStateOf<WalletReceipt?>(null) }
    var pending by remember { mutableStateOf<WalletDemoDeferredCredential?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var clearAll by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var availableCopies by remember { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState(restored?.index ?: 0, restored?.offset ?: 0)
    var restoredList by remember { mutableStateOf(false) }
    LaunchedEffect(historyReturn) {
        if (historyReturn != null) snapshotFlow {
            if (!restoredList || listState.isScrollInProgress) null else WalletHistoryPosition(
                historyReturn.scope, type, loaded, route.takeWhile { it != "receipt" },
                listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        }.collect { if (it != null) historyReturn.save(it) }
    }
    val pages = rememberSaveableStateHolder()
    val share = rememberReceiptShare()
    val selected = route.lastOrNull { it.startsWith("event:") }?.removePrefix("event:")
    val visible = route.lastOrNull()
    var returnEntry by remember { mutableStateOf(restored?.routes?.firstOrNull()?.removePrefix("event:")) }
    var returnIndex by remember { mutableIntStateOf(restored?.index ?: 0) }
    val focusTarget = if (visible == null && listReady && returnEntry != null) {
        rows.firstOrNull { it.id == returnEntry }?.id ?: rows.getOrNull(returnIndex.coerceAtMost(rows.lastIndex))?.id ?: "empty"
    } else null
    LaunchedEffect(focusTarget) {
        if (focusTarget != null && focusTarget != "empty" && listState.layoutInfo.visibleItemsInfo.none { it.key == focusTarget }) {
            val index = rows.indexOfFirst { it.id == focusTarget }
            if (index >= 0) listState.scrollToItem(index)
        }
    }
    fun back() {
        error = null
        if (route.isEmpty() || initialEntry != null && route.size == 1) close() else { route = route.dropLast(1); receipt = null }
    }
    fun push(target: String) { if (target !in route) { route = route + target; error = null } }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = WalletFailure.classify(e).userMessage }
            finally { busy = false }
        }
    }
    LaunchedEffect(refresh) {
        if (wallet != null) return@LaunchedEffect
        try { wallet = open() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Unlock this wallet to read its history." }
    }
    LaunchedEffect(wallet, type, refresh) {
        val filter = type
        if (initialEntry != null) return@LaunchedEffect
        val current = wallet ?: return@LaunchedEffect
        try {
            var cursor: String? = null
            val entries = mutableListOf<HistorySummary>()
            for (i in 0 until loaded) {
                val page = current.historyPage(filter, cursor, 32)
                entries += page.entries
                cursor = page.nextCursor
                if (cursor == null) break
            }
            if (filter != type || !kotlinx.coroutines.currentCoroutineContext().isActive) return@LaunchedEffect
            // Keep a newly prepared report visible when the holder opened the first row.
            if (restoredList && returnIndex == 0 && !listState.canScrollBackward) listState.requestScrollToItem(0)
            rows = entries
            next = cursor
            listReady = true
            if (!restoredList) {
                if (restored != null && entries.isNotEmpty()) listState.scrollToItem(restored.index.coerceAtMost(entries.lastIndex), restored.offset)
                restoredList = true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (filter == type) error = "Transaction history is unavailable." }
    }
    LaunchedEffect(wallet, route, credentials, refresh) {
        val path = route
        val current = wallet ?: return@LaunchedEffect
        linkedCard = null
        if (entry?.id != selected) {
            entry = null
            availableCopies = emptySet()
        }
        pending = null
        if (selected == null) return@LaunchedEffect
        try {
            var previous: HistoryEntry? = null
            for ((index, target) in path.withIndex()) {
                if (!target.startsWith("event:")) break
                val id = target.removePrefix("event:")
                val record = if (index == 0 || previous?.links?.relatedId == id) current.historyEntry(id) else null
                if (path != route) return@LaunchedEffect
                if (record == null) {
                    route = route.take(index)
                    error = "Transaction no longer available."
                    refresh++
                    return@LaunchedEffect
                }
                previous = record
            }
            val retained = previous ?: return@LaunchedEffect
            if (visible?.startsWith("card:") == true || visible?.startsWith("technical:") == true) {
                val id = visible.substringAfter(':')
                val copy = current.historyCredential(retained.id, id)?.credential?.toDemoCredential()
                if (path != route) return@LaunchedEffect
                if (copy == null) {
                    route = route.take(route.lastIndexOf("event:" + selected) + 1)
                    error = "Original credential unavailable"
                } else linkedCard = copy
            } else if (visible?.startsWith("pending:") == true) {
                val id = visible.substringAfter(':')
                val item = current.listDeferredIssuance().firstOrNull { it.id == id && id in retained.links.pendingIds }
                if (path != route) return@LaunchedEffect
                if (item == null) { back(); error = "Pending issuance no longer available." }
                else pending = item.toDemoDeferredCredential()
            } else if (visible == "receipt") {
                if (receipt == null) back()
            } else {
                val available = retained.links.credentialIds.filter { current.historyCredential(retained.id, it) != null }
                if (path != route) return@LaunchedEffect
                availableCopies = available.toSet()
            }
            if (path == route) entry = retained
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Transaction details are unavailable." }
    }
    SystemBackHandler(route.isEmpty()) { back() }
    if (initialEntry == null) HistoryList(rows, type, close, onFilter = {
        if (it == type) return@HistoryList
        loaded = 1
        type = it
        error = null
        scope.launch { listState.scrollToItem(0) }
    }, onClear = { clearAll = true }, onOpen = { index, id ->
        returnEntry = id
        returnIndex = index
        push("event:" + id)
    }, listState = listState, busy = busy, ready = listReady, error = error.takeIf { route.isEmpty() },
        focusTarget = focusTarget, onFocused = { returnEntry = null }, onRetry = { error = null; refresh++ }) {
        if (next != null) item { TextButton({ action {
            val filter = type
            val cursor = next ?: return@action
            val page = requireNotNull(wallet).historyPage(filter, cursor, 32)
            if (type != filter || cursor != next) return@action
            rows = rows + page.entries
            next = page.nextCursor
            loaded++
        } }, enabled = !busy) { Text("Load more") } }
    }
    if (initialEntry != null && route.isEmpty()) LaunchedEffect(Unit) { close() }
    fun erase(id: String?) = action {
        val current = requireNotNull(wallet)
        try {
            if (id == null) {
                current.purgeTransactionHistory()
                loaded = 1
            } else {
                current.purgeHistoryEntry(id)
                route = route.take(route.lastIndexOf("event:" + id).coerceAtLeast(0))
            }
            refresh++
        } catch (_: WalletStorageInUseException) {
            error = "Finish or dismiss any active sharing request and try again."
        }
    }
    // Keep the confirmation and the review in separate modal presentations.
    var confirmPurge by remember(selected) { mutableStateOf(false) }
    if (clearAll) HistoryDeletionDialog(true, { clearAll = false }) { erase(null) }
    if (confirmPurge && selected != null) {
        HistoryDeletionDialog(false, { confirmPurge = false }) { erase(selected) }
        return
    }
    val signed = receipt?.takeIf { visible == "receipt" }
    val review = remember(signed) { signed?.review() }
    var handedOff by remember(signed) { mutableStateOf(false) }
    fun cancelReport() = action {
        requireNotNull(wallet).recordReportHandoff(requireNotNull(signed).reportId, ReportHandoff.Cancelled)
        refresh++
        if (receipt == signed && route.lastOrNull() == "receipt") back()
    }
    fun leavePage() = if (signed != null && !handedOff) cancelReport() else back()
    if (visible != null) WalletReviewHost(!busy, {
        if (signed != null && !handedOff) cancelReport()
        else if (initialEntry != null) close()
        else { route = emptyList(); receipt = null }
    }, dismissOnBackPress = route.size <= 1) {
        val popVisiblePage = { if (route.lastOrNull() == visible) leavePage() }
        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = !busy, onBackCompleted = popVisiblePage)
        // The UIKit sheet is a separate Compose window and does not forward its edge pan
        // to the presenting controller. Consume only a positive drag starting at its edge.
        val edgeBack = if (hasSystemBackNavigation || busy) Modifier else Modifier.pointerInput(visible) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.position.x > 32.dp.toPx()) return@awaitEachGesture
                var distance = 0f
                val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, delta ->
                    if (delta > 0f) { distance = delta; change.consume() }
                } ?: return@awaitEachGesture
                val released = horizontalDrag(start.id) { change ->
                    distance += change.positionChange().x
                    change.consume()
                }
                if (released && distance >= 54.dp.toPx()) popVisiblePage()
            }
        }
        val item = entry?.takeIf { it.id == selected }
        val detail = remember(item) { item?.details() }
        var showPayload by remember(signed) { mutableStateOf(false) }
        val title = when {
            visible == "receipt" -> "Review signed receipt"
            visible.startsWith("technical:") -> "Technical details"
            visible.startsWith("card:") -> "Credential"
            visible.startsWith("pending:") -> "Pending issuance"
            else -> detail?.title ?: "Transaction details"
        }
        pages.SaveableStateProvider(visible) {
            ReviewScaffold(modifier = edgeBack, header = {
                WalletScreenHeader(title, titleTag = "history.details", leading = {
                    WalletHeaderButton(::leavePage,
                        Modifier.testTag("history.back"), enabled = !busy) {
                        if (route.size > 1) Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                        else Icon(Icons.Filled.Close, "Close")
                    }
                })
            }, actions = if (signed == null) null else ({
                WalletActions(
                    primary = if (handedOff) null else WalletAction("Share signed receipt", { action {
                        requireNotNull(wallet).recordReportHandoff(signed.reportId, ReportHandoff.Started)
                        refresh++
                        handedOff = true
                        share(signed.jws, ::cancelReport)
                    } }, !busy, "history.shareReceipt"),
                    secondary = WalletAction(if (handedOff) "I cancelled sharing" else "Cancel report",
                        ::cancelReport, !busy, "history.cancelReport"),
                )
            })) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    review != null -> {
                        HistoryReviewContent(review.detail)
                        TextButton({ showPayload = !showPayload }, Modifier.testTag("history.signedData")) {
                            Text(if (showPayload) "Hide signed data" else "Show signed data")
                        }
                        if (showPayload) Text(review.signedJson)
                    }
                    visible.startsWith("card:") || visible.startsWith("technical:") -> {
                        val id = visible.substringAfter(':')
                        val card = linkedCard?.takeIf { it.id == id }
                        if (card != null && item?.links?.credentialIds?.contains(id) == true) {
                            val details = remember(card) { card.toCredentialDetails() }
                            if (visible.startsWith("technical:")) Column(Modifier.testTag("history.technical." + id)) {
                                CredentialTechnicalInformation(details)
                            } else Column(Modifier.testTag("history.credential." + id)) {
                                CredentialDetailsBody(details, { push("technical:" + id) })
                            }
                        }
                    }
                    visible.startsWith("pending:") -> pending?.let { continuation ->
                        PendingCredentialRow(continuation, busy) { id -> action {
                            val current = requireNotNull(wallet)
                            val origin = current.historyEntry(requireNotNull(selected))
                            if (origin != null && id in origin.links.pendingIds &&
                                current.listDeferredIssuance().any { it.id == id }) {
                                current.resumeDeferredIssuance(DeferredIssuanceId(id))
                                onCredentialsChanged()
                            }
                            refresh++
                            back()
                        } }
                    }
                    item != null && detail != null -> {
                        HistoryReviewContent(detail)
                        val links = item.links
                        links.credentialIds.forEachIndexed { index, id ->
                            val label = if (links.credentialIds.size > 1) "View current credential · ${index + 1} of ${links.credentialIds.size}" else "View current credential"
                            if (id in availableCopies) WalletNavigationRow(label, { push("card:" + id) },
                                Modifier.testTag("history.card." + id), links.configurationById[id])
                            else Text("Original credential unavailable")
                        }
                        links.pendingIds.forEach { id ->
                            val state = if (id in links.awaitingSave) "Waiting to save" else "Pending issuance"
                            WalletNavigationRow(state, { push("pending:" + id) }, Modifier.testTag("history.pending." + id),
                                links.configurationById[id])
                        }
                        item.links.relatedId?.takeIf { "event:" + it !in route }?.let { id ->
                            WalletNavigationRow("View related transaction", { push("event:" + id) })
                        }
                        if (detail.reportable) TextButton({ action {
                            receipt = requireNotNull(wallet).prepareHistoryReport(item.id)
                            push("receipt")
                            refresh++
                        } }, Modifier.testTag("history.prepareReport"), enabled = !busy) {
                            Text(if (initialEntry != null) "Prepare signed receipt" else "Report this request")
                        }
                        if (initialEntry == null) TextButton({ confirmPurge = true }, Modifier.testTag("history.delete"), enabled = !busy) { Text("Delete entry", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryDeletionDialog(all: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (all) "Clear all history?" else "Delete this entry?") },
        text = { Text("You may lose evidence needed for a complaint, including security incidents. Earlier exports and shared reports keep their copies.") },
        confirmButton = {
            TextButton({ dismiss(); confirm() }, Modifier.testTag("history.confirmDelete")) {
                Text(if (all) "Clear history" else "Delete entry", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

@Composable
private fun historyTime(value: String): String {
    val instant = WalletDateTime.parseTimestamp(value) ?: return "$value · offset unknown"
    return LocalWalletTimeFormatter.current(instant).fullText
}

@Composable
internal fun HistoryReviewContent(detail: HistoryDetail) {
    Text(detail.outcome, style = MaterialTheme.typography.headlineSmall)
    Text(listOfNotNull(detail.time?.let { historyTime(it) }, detail.source).joinToString(" · "),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    detail.identity?.let { party ->
        var expanded by rememberSaveable { mutableStateOf(false) }
        val summary = @Composable { MetadataIdentityRow(null, party.name, party.assurance) }
        if (party.rows.isEmpty()) ReviewMetadataSection(party.role) { summary() }
        else ExpandableMetadataCard(party.role, expanded, { expanded = !expanded }, summary = summary, details = {
            MetadataDetailList(party.rows.map { MetadataDetailItem(it.label, it.value) })
        })
    }
    detail.sections.forEach { section ->
        when (section.kind) {
            HistorySection.Kind.Claims -> WalletSection("Disclosure review") {
                ReviewInformationGroup(section.title) {
                    section.rows.forEachIndexed { index, field ->
                        ClaimValueRow(ClaimItem(ClaimItemPath.root().indexedChild(index), label = field.label,
                            value = DisplayValue.Text(field.value)))
                    }
                }
            }
            HistorySection.Kind.Credentials -> WalletSection(section.title) {
                section.rows.forEachIndexed { index, row ->
                    if (index > 0) HorizontalDivider()
                    CredentialSummaryRow(CredentialCardArtModel(row.label, row.label), row.value, Modifier.padding(16.dp))
                }
            }
            HistorySection.Kind.Metadata -> ReviewMetadataSection(section.title) {
                MetadataDetailList(section.rows.map { MetadataDetailItem(it.label, it.value) })
            }
        }
    }
}


@Composable
internal fun HistoryList(
    rows: List<HistorySummary>, type: String?, close: () -> Unit, onFilter: (String?) -> Unit,
    onClear: () -> Unit, onOpen: (Int, String) -> Unit, listState: LazyListState = rememberLazyListState(),
    busy: Boolean = false, ready: Boolean = true, error: String? = null,
    focusTarget: String? = null, onFocused: () -> Unit = {},
    onRetry: () -> Unit = {}, footer: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
) {
    var filters by remember { mutableStateOf(false) }
    val returnFocus = remember { FocusRequester() }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        WalletScreenHeader("Transaction history", leading = { WalletHeaderButton(close, Modifier.testTag("history.close")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to wallet")
        } })
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.weight(1f, fill = false)) {
                TextButton({ filters = true }, Modifier.testTag("history.filter")) { Text(type?.let(historyFilters::get) ?: "All transactions") }
                DropdownMenu(filters, { filters = false }) {
                    (listOf<String?>(null) + historyFilters.keys).forEach { filter ->
                        DropdownMenuItem({ Text(filter?.let(historyFilters::get) ?: "All transactions") }, {
                            if (type != filter) onFilter(filter)
                            filters = false
                        }, Modifier.testTag("history.filter." + (filter ?: "all")))
                    }
                }
            }
            if (rows.isNotEmpty() && type == null) TextButton(onClear, enabled = !busy) {
                Text("Clear history", color = MaterialTheme.colorScheme.error)
            }
        }
        error?.let {
            Text(it, Modifier.padding(horizontal = 16.dp))
            TextButton(onRetry, Modifier.padding(horizontal = 8.dp)) { Text("Reload history") }
        }
        val format = LocalWalletTimeFormatter.current
        val dates = remember(rows, format) {
            rows.map { row ->
                row.time?.let(WalletDateTime::parseTimestamp)?.let {
                    format(Instant.fromEpochSeconds(it.epochSeconds.floorDiv(60L) * 60L))
                }
            }
        }
        LazyColumn(state = listState, contentPadding = PaddingValues(16.dp)) {
            if (rows.isEmpty() && error == null) item {
                Text(if (ready) "No transactions" else "Opening history…", Modifier.focusRequester(returnFocus).focusable())
                LaunchedEffect(focusTarget) { if (focusTarget == "empty") { returnFocus.requestFocus(); onFocused() } }
            }
            itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
                val date = dates[index]
                val first = index == 0 || dates[index - 1]?.date != date?.date
                val last = index == rows.lastIndex || dates[index + 1]?.date != date?.date
                if (first) Text(date?.date ?: "Time zone unknown", style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = if (index == 0) 0.dp else 20.dp, bottom = 8.dp).semantics { heading() })
                val focus = if (focusTarget == row.id) Modifier.focusRequester(returnFocus) else Modifier
                val top = if (first) 16.dp else 0.dp
                val bottom = if (last) 16.dp else 0.dp
                Surface(shape = RoundedCornerShape(
                    topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom,
                )) {
                    WalletNavigationRow(row.name, { onOpen(index, row.id) }, focus.testTag("history.row." + row.id),
                        summary = if (date == null && row.time != null) row.action + " · " + row.time else row.action,
                        trailingText = date?.time, icon = { WalletIcon(row.symbol(), null) })
                }
                LaunchedEffect(focusTarget) { if (focusTarget == row.id) { returnFocus.requestFocus(); onFocused() } }
            }
            footer()
        }
    }
}

private fun HistorySummary.symbol() = when {
    outcome == HistoryOutcome.Declined || outcome == HistoryOutcome.Cancelled -> WalletSymbol.Decline
    outcome == HistoryOutcome.Failed || type == "SecurityException" -> WalletSymbol.StatusWarning
    type == "KeyLifecycle" -> WalletSymbol.Key
    type == "CredentialDeletion" -> WalletSymbol.Delete
    type == "StatusListSync" -> WalletSymbol.Retry
    type == "CredentialIssuance" || type == "CredentialReissuance" -> WalletSymbol.Receive
    type == "Presentation" || type == "W2WPresentation" -> WalletSymbol.Share
    else -> WalletSymbol.Info
}
