package id.walt.walletdemo.compose.ui

import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.unit.dp
import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.walletdemo.compose.logic.WalletDemoDeferredCredential
import id.walt.walletdemo.compose.logic.toDemoDeferredCredential
import id.walt.walletdemo.compose.logic.WalletDemoCredential
import id.walt.walletdemo.compose.logic.toCredentialDetails
import id.walt.walletdemo.compose.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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
    var rows by remember(type) { mutableStateOf(emptyList<HistoryEntry>()) }
    var listReady by remember(type) { mutableStateOf(false) }
    var next by remember(type) { mutableStateOf<String?>(null) }
    var route by rememberSaveable(initialEntry) { mutableStateOf(restored?.routes ?: listOfNotNull(initialEntry?.let { "event:" + it })) }
    var entry by remember { mutableStateOf<HistoryEntry?>(null) }
    var receipt by remember { mutableStateOf<WalletReceipt?>(null) }
    var pending by remember { mutableStateOf<WalletDemoDeferredCredential?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmPurge by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(false) }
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
    val returnFocus = remember { FocusRequester() }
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
        if (route.isEmpty() || initialEntry != null && route.size == 1) close() else { route = route.dropLast(1); receipt = null }
    }
    fun push(target: String) { if (target !in route) { route = route + target; error = null } }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "The wallet could not complete this action." }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) {
        try { wallet = open() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Unlock this wallet to read its history." }
    }
    LaunchedEffect(wallet, type, refresh) {
        if (initialEntry != null) return@LaunchedEffect
        val current = wallet ?: return@LaunchedEffect
        try {
            var cursor: String? = null
            val entries = mutableListOf<HistoryEntry>()
            for (i in 0 until loaded) {
                val page = current.historyPage(type, cursor, 32)
                entries += page.entries
                cursor = page.nextCursor
                if (cursor == null) break
            }
            rows = entries
            next = cursor
            listReady = true
            if (!restoredList) {
                if (restored != null && entries.isNotEmpty()) listState.scrollToItem(restored.index.coerceAtMost(entries.lastIndex), restored.offset)
                restoredList = true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Transaction history is unavailable." }
    }
    LaunchedEffect(wallet, route, credentials, refresh) {
        val current = wallet ?: return@LaunchedEffect
        if (entry?.id != selected) entry = null
        pending = null
        if (selected == null) return@LaunchedEffect
        try {
            var previous: HistoryEntry? = null
            for ((index, target) in route.withIndex()) {
                if (!target.startsWith("event:")) break
                val id = target.removePrefix("event:")
                val record = if (index == 0 || previous?.links?.relatedId == id) current.historyEntry(id) else null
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
            if (visible?.startsWith("card:") == true || visible?.startsWith("technical:") == true) {
                val id = visible.substringAfter(':')
                if (id !in retained.links.credentialIds || credentials.none { it.id == id }) {
                    route = route.take(route.lastIndexOf("event:" + selected) + 1)
                    error = "Original credential unavailable"
                }
            } else if (visible?.startsWith("pending:") == true) {
                val id = visible.substringAfter(':')
                val item = current.listDeferredIssuance().firstOrNull { it.id == id && (id == retained.links.pendingId || id in retained.links.pendingIds) }
                if (item == null) { back(); error = "Pending issuance no longer available." }
                else pending = item.toDemoDeferredCredential()
            } else if (visible == "receipt" && receipt == null) back()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Transaction details are unavailable." }
    }
    SystemBackHandler(route.isEmpty()) { back() }
    if (initialEntry == null) Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        WalletScreenHeader("Transaction history", leading = { WalletHeaderButton(close, Modifier.testTag("history.close")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to wallet")
        } })
        Box {
            TextButton({ filters = true }, Modifier.testTag("history.filter")) { Text(type ?: "All transactions") }
            DropdownMenu(filters, { filters = false }) {
                (listOf<String?>(null, "Presentation", "CredentialIssuance", "CredentialReissuance", "CredentialDeletion",
                    "DPAReport", "KeyLifecycle", "StatusListSync", "SecurityException") + rows.map { it.type }).distinct().forEach { filter ->
                    DropdownMenuItem({ Text(filter ?: "All transactions") }, {
                        if (type != filter) { loaded = 1; type = filter; scope.launch { listState.scrollToItem(0) } }
                        filters = false
                    }, Modifier.testTag("history.filter." + (filter ?: "all")))
                }
            }
        }
        if (route.isEmpty()) error?.let { Text(it, Modifier.padding(16.dp)) }
        LazyColumn(state = listState, contentPadding = PaddingValues(16.dp)) {
            if (rows.isEmpty()) item {
                Text(if (listReady) "No transactions" else "Opening history…", Modifier.focusRequester(returnFocus).focusable())
                LaunchedEffect(focusTarget) { if (focusTarget == "empty") { returnFocus.requestFocus(); returnEntry = null } }
            }
            items(rows, key = { it.id }) { item ->
                val focus = if (focusTarget == item.id) Modifier.focusRequester(returnFocus) else Modifier
                WalletNavigationRow(item.details().title, {
                    returnEntry = item.id
                    returnIndex = rows.indexOf(item)
                    push("event:" + item.id)
                }, focus.testTag("history.row." + item.id), listOfNotNull(item.time, item.facts?.outcome?.name ?: item.result).joinToString(" · "))
                LaunchedEffect(focusTarget) { if (focusTarget == item.id) { returnFocus.requestFocus(); returnEntry = null } }
            }
            if (next != null) item { TextButton({ action {
                val page = requireNotNull(wallet).historyPage(type, requireNotNull(next), 32)
                rows = rows + page.entries
                next = page.nextCursor
                loaded++
            } }, enabled = !busy) { Text("Load more") } }
        }
    }
    if (initialEntry != null && route.isEmpty()) LaunchedEffect(Unit) { close() }
    if (visible != null) WalletReviewHost(!busy, { if (initialEntry != null) close() else route = emptyList(); receipt = null },
        dismissOnBackPress = route.size <= 1) {
        val popVisiblePage = { if (route.lastOrNull() == visible) back() }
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
        Column(Modifier.fillMaxWidth().then(edgeBack)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)).padding(16.dp)) {
            TextButton({ back() }, Modifier.testTag("history.back"), enabled = !busy) { Text("Back") }
            pages.SaveableStateProvider(visible) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    error?.let { Text(it) }
                    val item = entry
                    when {
                        visible == "receipt" -> receipt?.let { signed ->
                            val review = remember(signed.jws) { signed.review() }
                            var showPayload by remember(signed.jws) { mutableStateOf(false) }
                            var handedOff by remember(signed.jws) { mutableStateOf(false) }
                            fun cancelReport() = action {
                                requireNotNull(wallet).recordReportHandoff(requireNotNull(signed.reportId), true)
                                if (receipt?.reportId == signed.reportId && route.lastOrNull() == "receipt") back()
                            }
                            Text("Review signed receipt", style = MaterialTheme.typography.titleLarge)
                            review.rows.forEach { ListItem({ Text(it.label) }, supportingContent = { Text(it.value) }) }
                            TextButton({ showPayload = !showPayload }, Modifier.testTag("history.signedData")) {
                                Text(if (showPayload) "Hide signed data" else "Show signed data")
                            }
                            if (showPayload) Text(review.signedJson)
                            if (!handedOff) {
                                TextButton({ action {
                                    requireNotNull(wallet).recordReportHandoff(requireNotNull(signed.reportId), false)
                                    handedOff = true
                                    share(signed.jws, ::cancelReport)
                                } }, Modifier.testTag("history.shareReceipt"), enabled = !busy) { Text("Share signed receipt") }
                            }
                            TextButton(::cancelReport, Modifier.testTag("history.cancelReport"), enabled = !busy) {
                                Text(if (handedOff) "I cancelled sharing" else "Cancel report")
                            }
                        }
                        visible.startsWith("card:") || visible.startsWith("technical:") -> {
                            val id = visible.substringAfter(':')
                            val card = credentials.firstOrNull { it.id == id }
                            if (card != null && item?.links?.credentialIds?.contains(id) == true) {
                                val details = remember(card) { card.toCredentialDetails() }
                                if (visible.startsWith("technical:")) Column {
                                    Text("Technical details", Modifier.testTag("history.technical." + id),
                                        style = MaterialTheme.typography.titleLarge)
                                    CredentialTechnicalInformation(details)
                                } else Column(Modifier.testTag("history.credential." + id)) {
                                    CredentialDetailsBody(details, { push("technical:" + id) })
                                }
                            }
                        }
                        visible.startsWith("pending:") -> pending?.let { continuation ->
                            Text("Pending issuance", style = MaterialTheme.typography.titleLarge)
                            PendingCredentialRow(continuation, busy) { id -> action {
                                val current = requireNotNull(wallet)
                                val origin = current.historyEntry(requireNotNull(selected))
                                if (origin != null && (id == origin.links.pendingId || id in origin.links.pendingIds) &&
                                    current.listDeferredIssuance().any { it.id == id }) {
                                    current.resumeDeferredIssuance(DeferredIssuanceId(id))
                                    onCredentialsChanged()
                                }
                                refresh++
                                back()
                            } }
                        }
                        item != null -> {
                            val detail = item.details()
                            Text(detail.title, Modifier.testTag("history.details"), style = MaterialTheme.typography.titleLarge)
                            item.links.credentialIds.forEachIndexed { index, id ->
                                if (credentials.any { it.id == id }) WalletNavigationRow(if (item.links.credentialIds.size > 1) "View current credential · copy ${index + 1}" else "View current credential", { push("card:" + id) }, Modifier.testTag("history.card." + id))
                                else Text("Original credential unavailable")
                            }
                            WalletSection { detail.rows.forEach { fact -> ListItem({ Text(fact.label) }, supportingContent = { Text(fact.value) }) } }
                            (item.links.pendingIds + listOfNotNull(item.links.pendingId)).distinct().forEach { id ->
                                WalletNavigationRow("View pending issuance", { push("pending:" + id) }, Modifier.testTag("history.pending." + id))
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
                            TextButton({ confirmPurge = true }, enabled = !busy) { Text("Delete entry", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }
    if (confirmPurge) AlertDialog(onDismissRequest = { confirmPurge = false }, title = { Text("Delete this entry?") },
        text = { Text("This removes the entry from this wallet’s history and future exports.") },
        confirmButton = { TextButton({ confirmPurge = false; action {
            requireNotNull(wallet).purgeHistoryEntry(requireNotNull(selected))
            route = route.take(route.lastIndexOf("event:" + selected))
            refresh++
        } }) { Text("Delete entry") } },
        dismissButton = { TextButton({ confirmPurge = false }) { Text("Cancel") } })
}
