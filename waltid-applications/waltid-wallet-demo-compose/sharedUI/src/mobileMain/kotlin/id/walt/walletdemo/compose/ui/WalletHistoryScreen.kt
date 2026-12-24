package id.walt.walletdemo.compose.ui

import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.painterResource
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
import id.walt.walletdemo.compose.logic.WalletDateTime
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
internal expect fun rememberReceiptShare(): (String, onCancel: () -> Unit, onFailure: () -> Unit) -> Unit

@Composable
internal fun WalletHistoryScreen(open: suspend () -> Wallet, credentials: List<WalletDemoCredential>, close: () -> Unit, initialEntry: String?, onCredentialsChanged: () -> Unit) {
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
    var availableCopies by remember { mutableStateOf<Set<String>?>(null) }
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
    val pageKind = visible?.substringBefore(':')
    val targetId = visible?.substringAfter(':').orEmpty()
    val isCard = pageKind == "card" || pageKind == "technical"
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
            availableCopies = null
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
            entry = retained
            if (isCard) {
                val copy = current.historyCredential(retained.id, targetId)?.credential?.toDemoCredential()
                if (path != route) return@LaunchedEffect
                if (copy == null) {
                    route = route.take(route.lastIndexOf("event:" + selected) + 1)
                    error = "Original credential unavailable"
                } else linkedCard = copy
            } else if (pageKind == "pending") {
                val item = current.listDeferredIssuance().firstOrNull { it.id == targetId && targetId in retained.links.pendingIds }
                if (path != route) return@LaunchedEffect
                if (item == null) { back(); error = "Pending issuance no longer available." }
                else pending = item.toDemoDeferredCredential()
            } else if (pageKind == "receipt") {
                if (receipt == null) back()
            } else if (retained.links.credentialIds.isNotEmpty()) {
                val available = current.availableHistoryCredentialIds(retained.id)
                if (path == route) availableCopies = available
            }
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
    }, onClear = wallet?.let { { clearAll = true } }, onOpen = { index, id ->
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
                rows = emptyList()
                next = null
                listReady = true
                error = null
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
    var shareCancelled by remember(signed) { mutableStateOf(false) }
    fun cancelReport() = action {
        requireNotNull(wallet).recordReportHandoff(requireNotNull(signed).reportId, ReportHandoff.Cancelled)
        refresh++
        if (receipt == signed && route.lastOrNull() == "receipt") back()
    }
    // The system can dismiss the sheet while the launch is still being recorded.
    LaunchedEffect(shareCancelled, busy) {
        if (shareCancelled && !busy) {
            shareCancelled = false
            cancelReport()
        }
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
        val title = when (pageKind) {
            "receipt" -> "Review signed receipt"
            "technical" -> "Technical details"
            "card" -> "Credential"
            "pending" -> "Pending issuance"
            else -> detail?.title ?: "Transaction details"
        }
        pages.SaveableStateProvider(visible) {
            ReviewScaffold(modifier = edgeBack, header = {
                HistoryHeader(title, route.size > 1, busy, if (signed == null || handedOff) ::leavePage else null)
            }, feedback = error?.let { message -> { Text(message, color = MaterialTheme.colorScheme.error) } }, actions = when {
                signed != null -> ({
                    WalletActions(
                        primary = if (handedOff) null else WalletAction("Share signed receipt", { action {
                            error = null
                            fun failed() {
                                handedOff = false
                                error = "Couldn’t share the receipt. Try again."
                            }
                            try {
                                share(signed.jws, { shareCancelled = true }, ::failed)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed()
                                return@action
                            }
                            handedOff = true
                            requireNotNull(wallet).recordReportHandoff(signed.reportId, ReportHandoff.Started)
                            refresh++
                        } }, !busy, "history.shareReceipt"),
                        secondary = WalletAction(if (handedOff) "I cancelled sharing" else "Cancel report",
                            ::cancelReport, !busy, "history.cancelReport"),
                    )
                })
                pageKind == "event" && item != null && detail != null -> ({
                    HistoryActions(detail.reportable, initialEntry != null, busy, { action {
                        receipt = requireNotNull(wallet).prepareHistoryReport(item.id)
                        push("receipt")
                        refresh++
                    } }, { confirmPurge = true })
                })
                else -> null
            }) {
                when {
                    review != null -> {
                        HistoryReviewContent(review.detail, provenance = null)
                        TextButton({ showPayload = !showPayload }, Modifier.testTag("history.signedData")) {
                            Text(if (showPayload) "Hide signed data" else "Show signed data")
                        }
                        if (showPayload) Text(review.signedJson)
                    }
                    isCard -> {
                        val id = targetId
                        val card = linkedCard?.takeIf { it.id == id }
                        if (card != null && item?.links?.credentialIds?.contains(id) == true) {
                            val details = remember(card) { card.toCredentialDetails() }
                            if (pageKind == "technical") Column(Modifier.testTag("history.technical." + id)) {
                                CredentialTechnicalInformation(details)
                            } else Column(Modifier.testTag("history.credential." + id)) {
                                CredentialDetailsBody(details, { push("technical:" + id) })
                            }
                        }
                    }
                    pageKind == "pending" -> pending?.takeIf { it.id == targetId }?.let { continuation ->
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
                        HistoryReviewContent(detail, item.provenance,
                            availableCopies = availableCopies, pending = item.links.pendingIds, open = ::push)
                        item.links.relatedId?.takeIf { "event:" + it !in route }?.let { id ->
                            WalletNavigationRow("View related transaction", { push("event:" + id) })
                        }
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
internal fun HistoryHeader(title: String, nested: Boolean, busy: Boolean, leave: (() -> Unit)?) {
    WalletScreenHeader(title, titleTag = "history.details", leading = {
        if (nested && leave != null) WalletHeaderButton(leave, Modifier.testTag("history.back"), enabled = !busy) {
            WalletIcon(WalletSymbol.Back, "Back")
        }
    }) {
        if (!nested && leave != null) WalletHeaderButton(leave, Modifier.testTag("history.back"), enabled = !busy) {
            WalletIcon(WalletSymbol.Decline, "Close")
        }
    }
}

@Composable
internal fun HistoryActions(reportable: Boolean, active: Boolean, busy: Boolean, report: () -> Unit, delete: () -> Unit) {
    WalletActions(
        primary = if (reportable) WalletAction("Prepare signed receipt", report, !busy, "history.prepareReport") else null,
        secondary = if (active) null else WalletAction("Delete entry", delete, !busy, "history.delete", destructive = true),
    )
}

@Composable
internal fun HistoryReviewContent(
    detail: HistoryDetail, provenance: HistoryProvenance?,
    availableCopies: Set<String>? = null, pending: List<String> = emptyList(), open: (String) -> Unit = {},
) {
    Text(detail.outcome, style = MaterialTheme.typography.headlineSmall)
    val time = detail.time?.let { raw ->
        WalletDateTime.parseTimestamp(raw)?.let {
            LocalWalletTimeFormatter.current(if (provenance == null) it else Instant.fromEpochSeconds(it.epochSeconds)).fullText
        } ?: "$raw · offset unknown"
    }
    val caption = listOfNotNull(time, detail.source.takeUnless { provenance == HistoryProvenance.Wallet }).joinToString(" · ")
    if (caption.isNotEmpty()) Text(caption, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    detail.identity?.let { party ->
        var expanded by rememberSaveable { mutableStateOf(false) }
        val summary = @Composable { MetadataIdentityRow(null, party.name, party.assurance) }
        if (party.rows.isEmpty()) ReviewMetadataSection(party.role) { summary() }
        else ExpandableMetadataCard(party.role, expanded, { expanded = !expanded }, summary = summary, details = {
            MetadataDetailList(party.rows.map { MetadataDetailItem(it.label, it.value) })
        })
    }
    val (claims, other) = detail.sections.partition { it.kind == HistorySection.Kind.Claims }
    other.forEach { section ->
        if (section.kind == HistorySection.Kind.Credentials) WalletSection(section.title) {
            section.rows.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider()
                val id = row.linkId
                val target = when {
                    id == null -> null
                    id in pending -> "pending"
                    id in availableCopies.orEmpty() -> "card"
                    else -> null
                }
                val art = CredentialCardArtModel(row.label, row.label)
                if (target != null) {
                    CredentialSummaryLink(art, row.value, Modifier.testTag("history.$target.$id")) { open("$target:$id") }
                } else {
                    val status = if (id != null && availableCopies != null) "${row.value} · original unavailable" else row.value
                    CredentialSummaryRow(art, status, Modifier.padding(16.dp))
                }
            }
        } else ReviewMetadataSection(section.title) {
            MetadataDetailList(section.rows.map { MetadataDetailItem(it.label, it.value) })
        }
    }
    if (claims.isNotEmpty()) WalletSection("Disclosure review") {
        val singleCard = claims.size == 1 && other.any { it.kind == HistorySection.Kind.Credentials && it.rows.size == 1 }
        claims.forEach { section ->
            ReviewInformationGroup(section.title.takeUnless { singleCard }) {
                section.rows.forEachIndexed { index, field ->
                    ClaimValueRow(ClaimItem(ClaimItemPath.root().indexedChild(index), label = field.label,
                        value = DisplayValue.Text(field.value)))
                }
            }
        }
    }
}

@Composable
internal fun HistoryList(
    rows: List<HistorySummary>, type: String?, close: () -> Unit, onFilter: (String?) -> Unit,
    onClear: (() -> Unit)?, onOpen: (Int, String) -> Unit, listState: LazyListState = rememberLazyListState(),
    busy: Boolean = false, ready: Boolean = true, error: String? = null,
    focusTarget: String? = null, onFocused: () -> Unit = {},
    onRetry: () -> Unit = {}, footer: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
) {
    var filters by remember { mutableStateOf(false) }
    val returnFocus = remember { FocusRequester() }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        WalletScreenHeader("Transaction history", leading = { WalletHeaderButton(close, Modifier.testTag("history.close")) {
            WalletIcon(WalletSymbol.Back, "Back to wallet")
        } })
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Box(Modifier.weight(1f, fill = false)) {
                TextButton({ filters = true }, Modifier.testTag("history.filter")) {
                    Text(type?.let(historyFilters::get) ?: "All transactions", Modifier.weight(1f, fill = false))
                    Icon(Icons.Filled.ArrowDropDown, null)
                }
                DropdownMenu(filters, { filters = false }) {
                    (listOf<String?>(null) + historyFilters.keys).forEach { filter ->
                        DropdownMenuItem({ Text(filter?.let(historyFilters::get) ?: "All transactions") }, {
                            if (type != filter) onFilter(filter)
                            filters = false
                        }, Modifier.testTag("history.filter." + (filter ?: "all")))
                    }
                }
            }
            if (onClear != null && (error != null || (rows.isNotEmpty() && type == null))) TextButton(onClear, enabled = !busy) {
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
                    Column {
                        val subtitle = listOfNotNull(row.action.takeIf { row.name != null }, row.time.takeIf { date == null })
                        WalletNavigationRow(row.name ?: row.action, { onOpen(index, row.id) }, focus.testTag("history.row." + row.id),
                            summary = subtitle.joinToString(" · ").ifEmpty { null },
                            trailingText = date?.time, icon = { HistoryIcon(row) })
                        if (!last) HorizontalDivider(Modifier.padding(start = 52.dp))
                    }
                }
                LaunchedEffect(focusTarget) { if (focusTarget == row.id) { returnFocus.requestFocus(); onFocused() } }
            }
            footer()
        }
    }
}

@Composable
private fun HistoryIcon(row: HistorySummary) {
    val incoming = row.type == "CredentialIssuance" || row.type == "CredentialReissuance"
    val icon = when {
        row.outcome == HistoryOutcome.Declined || row.outcome == HistoryOutcome.Cancelled -> painterResource(Res.drawable.history_cancelled)
        row.outcome == HistoryOutcome.DeliveryUnconfirmed -> painterResource(Res.drawable.history_unconfirmed)
        row.outcome == HistoryOutcome.Pending -> painterResource(Res.drawable.history_pending)
        row.type == "SecurityException" -> painterResource(Res.drawable.settings_shield)
        row.outcome == HistoryOutcome.Failed -> rememberVectorPainter(Icons.Outlined.Warning)
        row.type == "KeyLifecycle" -> painterResource(Res.drawable.settings_key)
        row.type == "DPAReport" -> painterResource(Res.drawable.history_report)
        row.type == "CredentialDeletion" -> rememberVectorPainter(Icons.Outlined.Delete)
        row.type == "StatusListSync" -> rememberVectorPainter(Icons.Outlined.Refresh)
        incoming -> painterResource(Res.drawable.history_incoming)
        row.type == "Presentation" || row.type == "W2WPresentation" -> painterResource(Res.drawable.history_outgoing)
        else -> rememberVectorPainter(Icons.Outlined.Info)
    }
    Icon(icon, null, Modifier.size(20.dp))
}
