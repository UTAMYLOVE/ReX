package io.github.xeno_hf.rex.ui

import io.github.xeno_hf.rex.res.R

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import rx.session.SessionState
import io.github.xeno_hf.rex.Tuning
import xb.link.LiveTuning
import xb.tune.AdjustOp
import xb.tune.AxisLookup
import xb.tune.CalItems
import xb.tune.CalStep
import xb.tune.Cell
import xb.tune.Convert
import xb.tune.EditResult
import xb.tune.Scope
import xb.tune.TableDef
import xb.tune.TableKind
import xb.tune.TableList
import xb.tune.Tune
import xb.calui.unreadable
import xb.calui.usable

/**
 * 調校頁（ReX 1.0 即時調校）。表、操作、寫入時機都照 XTune 3.7.2 的油圖頁，程式跟 XB 桌面版共用：
 * ＋步進／−步進（步進每張表各自記住）、×倍數、＝設定、平滑、線性、全讀、全寫、復原、準星。
 * 改完停手 1.2 秒把改過的列寫進 ECU 並讀回。開始時整份讀回並備份，可以一鍵寫回。
 *
 * 還沒有這台車的調校包時，照舊可以只看油圖（[MapScreen]，XB 給的 41 張有準星的表）。
 */
@Composable
fun TuneScreen() {
    val repo = LocalRepo.current
    val st by repo.tuning.state.collectAsState()
    val conn by repo.state.collectAsState()
    var viewOnly by remember { mutableStateOf(false) }
    val s = st
    // 每一份調校工作各有一份編輯器的畫面狀態（開著的功能專頁、對話框、準備好的原廠還原）：換了一份工作（重新開始調校，可能是另一台 ECU）就整個重來
    if (s is Tuning.State.Ready) { key(s.work) { TuneEditor(s.work) }; return }
    if (viewOnly) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { viewOnly = false }, modifier = Modifier.padding(horizontal = 6.dp)) { Text("‹ " + stringResource(R.string.tune_title), fontSize = 13.sp) }
            Box(Modifier.weight(1f)) { MapScreen() }
        }
        return
    }
    val connected = conn == SessionState.Streaming || conn is SessionState.NoBroadcast || conn is SessionState.Arming
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.tune_title), fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Text(stringResource(R.string.tune_intro), color = RxColors.muted, fontSize = 13.sp, lineHeight = 19.sp)
        when (s) {
            Tuning.State.Opening -> { Text(stringResource(R.string.tune_opening), fontSize = 13.sp); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            is Tuning.State.Reading -> {
                Text(stringResource(R.string.tune_reading, s.done, s.total), fontSize = 13.sp)
                LinearProgressIndicator(progress = { if (s.total > 0) s.done.toFloat() / s.total else 0f }, modifier = Modifier.fillMaxWidth())
            }
            is Tuning.State.NoPack -> {
                Text(stringResource(R.string.tune_no_pack, s.mapType ?: "?", s.tableId ?: "?"), color = RxColors.warn, fontSize = 13.sp, lineHeight = 19.sp)
                val pc by repo.syncComputer.collectAsState()
                val sync by repo.syncStatus.collectAsState()
                // 沒有區網權限：跟設定頁的同步一樣，先顯示說明，按同步改成要權限
                val lan = rememberLocalNetworkAccess()
                if (pc != null) LocalNetworkNotice(lan)
                if (pc != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = sync !is io.github.xeno_hf.rex.Repo.SyncStatus.Running, onClick = { if (lan.granted) repo.syncNow() else lan.request() }) { Text(stringResource(R.string.sync_now)) }
                    when (val x = sync) {
                        is io.github.xeno_hf.rex.Repo.SyncStatus.Running -> Text(stringResource(R.string.sync_running, x.done, x.total), color = RxColors.muted, fontSize = 12.sp)
                        is io.github.xeno_hf.rex.Repo.SyncStatus.Done -> Text(if (x.tunePackSaved) stringResource(R.string.sync_tunepack_ok) else stringResource(R.string.sync_tunepack_none, x.outcome.tunePackError?.let { tunePackReason(it, x.outcome.tunePackErrorLocal) } ?: "—"), color = RxColors.muted, fontSize = 12.sp)
                        is io.github.xeno_hf.rex.Repo.SyncStatus.Failed -> Text(syncReason(x.reason), color = RxColors.danger, fontSize = 12.sp)
                        else -> Unit
                    }
                }
            }
            is Tuning.State.Failed -> Text(stringResource(R.string.tune_failed, s.reason), color = RxColors.danger, fontSize = 13.sp, lineHeight = 19.sp)
            else -> Unit
        }
        val busy = s == Tuning.State.Opening || s is Tuning.State.Reading
        // QB 燒錄中（含燒完等登入、逐表核對的那一段）不開始調校
        val qbBurning by repo.qbBurning.collectAsState()
        Button(onClick = { repo.tuning.start() }, enabled = connected && !busy && !qbBurning) { Text(stringResource(R.string.tune_start)) }
        if (!connected) Text(stringResource(R.string.tune_connect_first), color = RxColors.muted, fontSize = 12.sp)
        val packs = remember(s) { repo.tuning.packs() }
        Text(if (packs.isEmpty()) stringResource(R.string.tune_packs_none) else stringResource(R.string.tune_packs, packs.joinToString("、")), color = RxColors.muted, fontSize = 12.sp)
        OutlinedButton(onClick = { viewOnly = true }) { Text(stringResource(R.string.tune_view_only)) }
        XTuneImport(enabled = !busy)
        QuickBurnSection(connected && !busy)
    }
}

/**
 * QB 整顆燒錄（實驗功能）：先勾「我了解並自行承擔風險」才出現；下載並檢查 → 顯示要燒的內容 → 確認才燒。
 * 燒錄中整個區塊只顯示進度（[io.github.xeno_hf.rex.QuickBurnFlow.run] 在 App 層跑，離開畫面也會做完）。
 */
@Composable
private fun QuickBurnSection(connected: Boolean) {
    val repo = LocalRepo.current
    val qb = repo.qb
    val st by qb.state.collectAsState()
    val scope = rememberCoroutineScope()
    var consent by remember { mutableStateOf(repo.platform.kv.getBoolean("qbConsent", false)) }
    Spacer(Modifier.height(6.dp))
    Text(stringResource(R.string.qb_title), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    Text(stringResource(R.string.qb_consent), color = RxColors.muted, fontSize = 12.sp, lineHeight = 17.sp)
    val burning = st is io.github.xeno_hf.rex.QuickBurnFlow.State.Burning
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(consent, enabled = !burning, onCheckedChange = { consent = it; repo.platform.kv.putBoolean("qbConsent", it); if (!it) qb.cancel() })
        Text(stringResource(R.string.qb_understand), fontSize = 13.sp)
    }
    if (!consent && !burning) return
    when (val x = st) {
        io.github.xeno_hf.rex.QuickBurnFlow.State.Preparing -> { Text(stringResource(R.string.qb_preparing), fontSize = 13.sp); LinearProgressIndicator(Modifier.fillMaxWidth()) }
        is io.github.xeno_hf.rex.QuickBurnFlow.State.Ready -> {
            val o = x.offer
            Text(stringResource(R.string.qb_offer, o.vehicle, o.firmware, o.stock, o.fromC?.toString() ?: "?", o.toC, o.groups, o.minutes),
                color = RxColors.warn, fontSize = 13.sp, lineHeight = 19.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 燒錄在 App 層的 scope 跑：離開畫面不會中斷
                Button(onClick = { repo.scope.launch { qb.run(o) } }) { Text(stringResource(R.string.qb_go)) }
                OutlinedButton(onClick = { qb.cancel() }) { Text(stringResource(R.string.qb_cancel)) }
            }
        }
        is io.github.xeno_hf.rex.QuickBurnFlow.State.Burning -> {
            Text(stringResource(R.string.qb_burning, x.done, x.total), color = RxColors.warn, fontSize = 13.sp, lineHeight = 19.sp)
            LinearProgressIndicator(progress = { if (x.total > 0) x.done.toFloat() / x.total else 0f }, modifier = Modifier.fillMaxWidth())
        }
        is io.github.xeno_hf.rex.QuickBurnFlow.State.Done -> Text(
            stringResource(R.string.qb_done) + if (x.differs.isEmpty()) "" else "\n" + stringResource(R.string.qb_differs, x.differs.joinToString("、")),
            fontSize = 13.sp, lineHeight = 19.sp)
        is io.github.xeno_hf.rex.QuickBurnFlow.State.Failed -> Text(
            if (x.burned) stringResource(R.string.qb_failed, x.reason) else stringResource(R.string.qb_err, x.reason),
            color = RxColors.danger, fontSize = 13.sp, lineHeight = 19.sp)
        else -> Unit
    }
    if (st !is io.github.xeno_hf.rex.QuickBurnFlow.State.Ready && !burning && st != io.github.xeno_hf.rex.QuickBurnFlow.State.Preparing) {
        // 準備在 App 層跑（[io.github.xeno_hf.rex.QuickBurnFlow.prepare]）：離開這一頁、轉向不會把它取消
        OutlinedButton(enabled = connected, onClick = { qb.prepare() }) { Text(stringResource(R.string.qb_prepare)) }
    }
}

/**
 * 匯入使用者自己的 XTune 安裝檔（金鑰＋定義檔）：之後手機自己就能做調校包，不必先跟 XB 同步。
 * 安裝檔先複製到 App 私有資料夾再讀（上百 MB，不讀進記憶體），讀完就刪。
 */
@Composable
private fun XTuneImport(enabled: Boolean) {
    val repo = LocalRepo.current
    val sum by repo.xtune.summary.collectAsState()
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val dest = remember { kotlinx.io.files.Path(repo.platform.cacheDir, "xtune-import.xapk") }
    val pick = rememberFileCopyPicker(dest) { _ ->
        importing = true; msg = null
        scope.launch {
            val err = repo.xtune.import(dest)
            // 夜櫻：匯入成功就順便做油圖定義（「只看油圖」不必再跟電腦同步）
            if (err == null) runCatching { repo.buildMapDefsFromXTune() }
            msg = if (err == null) Strings.get(R.string.xt_done) to false else Strings.get(R.string.xt_err, err) to true
            importing = false
        }
    }
    Spacer(Modifier.height(6.dp))
    Text(stringResource(R.string.xt_title), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    Text(stringResource(R.string.xt_hint), color = RxColors.muted, fontSize = 12.sp, lineHeight = 17.sp)
    Text(
        if (sum.keys && sum.definitions > 0) stringResource(R.string.xt_status, sum.definitions, sum.platforms.joinToString(" / ").ifEmpty { "—" })
        else stringResource(R.string.xt_none),
        color = RxColors.muted, fontSize = 12.sp,
    )
    OutlinedButton(enabled = enabled && !importing, onClick = { pick() }) {
        Text(stringResource(if (importing) R.string.xt_importing else R.string.xt_import))
    }
    msg?.let { (t, bad) -> Text(t, color = if (bad) RxColors.danger else RxColors.muted, fontSize = 12.sp, lineHeight = 17.sp) }
}

/** 選取：左上到右下（含）。 */
private data class Sel(val r0: Int, val c0: Int, val r1: Int, val c1: Int, val axis: Char? = null) {
    val top get() = minOf(r0, r1); val bottom get() = maxOf(r0, r1)
    val left get() = minOf(c0, c1); val right get() = maxOf(c0, c1)
    fun has(r: Int, c: Int) = axis == null && r in top..bottom && c in left..right
    /** 選著軸（'x' 上排、'y' 左欄）時，軸上第幾格。 */
    fun axisIdx(): List<Int> = if (axis == 'x') (left..right).toList() else (top..bottom).toList()
    fun cells() = (top..bottom).flatMap { r -> (left..right).map { c -> Cell(r, c) } }
    val count get() = (bottom - top + 1) * (right - left + 1)
}

/** 等確認的改軸：軸的來源表、軸名、軸長、軸上第幾格、動作。 */
private data class AxisEdit(val src: Int, val name: String, val length: Int, val idx: List<Int>, val op: AdjustOp, val value: Double, val what: String, val sel: Sel)

internal fun langTag() = when (Strings.lang) { Strings.Lang.ZH_HANT -> "zh-TW"; Strings.Lang.ZH_HANS -> "zh-CN"; Strings.Lang.JA -> "ja-JP"; else -> "en-US" }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TuneEditor(work: Tuning.Work) {
    val repo = LocalRepo.current
    // 「功能」＝照 XTune 調校選單的功能專頁；「全部表」＝XB 那種依群組列出所有表
    var features by remember { mutableStateOf(repo.platform.kv.getBoolean("tuneFeatures", true)) }
    var item by remember { mutableStateOf<CalItems.Item?>(null) }
    val host = rememberRxCalHost(work)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tool(stringResource(R.string.tune_mode_features), true, on = features) { features = true; repo.platform.kv.putBoolean("tuneFeatures", true) }
            Tool(stringResource(R.string.tune_mode_tables), true, on = !features) { features = false; item = null; repo.platform.kv.putBoolean("tuneFeatures", false) }
        }
        Box(Modifier.weight(1f)) {
            val it = item
            when {
                !features -> TablesEditor(work, null, null)
                it == null -> FeatureMenu(work, host) { picked -> item = picked }
                else -> xb.calui.CalPage(host, it, rxCalColors()) { item = null }
            }
        }
    }
}

/** 一個功能專頁可以用的表：調校包裡有、ECU 上讀得到，而且是那一頁以為的那一張（[xb.tune.CalTableNames]：別的平台同號可能是別的設定）。 */
private fun itemTables(work: Tuning.Work, item: CalItems.Item): List<Int> =
    item.tables.filter {
        work.tune.definition(it) != null && work.tune.rows(it) != null && it !in work.unreadable &&
            xb.tune.CalTableNames.matches(item.page, work.session.node, it, work.tune.definition(it)?.name)
    }

/** 功能選單（XTune 的調校選單：群組 → 項目）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeatureMenu(work: Tuning.Work, host: xb.calui.CalHost, onPick: (CalItems.Item) -> Unit) {
    val lang = langTag()
    val items = remember(work) { CalItems.items(work.session.node, work.tune.file.modelId, work.tune.file.tableId.trim()) }
    // 開不了、而原因是「開始調校時沒讀到」的項目：點了在這裡講是哪幾張表（不然只是灰掉，看不出原因）
    var note by remember(work) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
    // 說明固定在選單上方、不跟著選單捲：捲到下面的群組點了也看得到
    note?.let { Text(it, color = RxColors.muted, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) }
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp)) {
        for (g in CalItems.Group.entries) {
            val inGroup = items.filter { it.group == g }
            if (inGroup.isEmpty()) continue
            Text(CalItems.name(g.key, lang), color = RxColors.brand, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (it in inGroup) {
                    val ready = host.usable(it)
                    val unread = if (ready) emptyList() else host.unreadable(it)
                    val why = if (unread.isEmpty()) null
                        else stringResource(R.string.tune_item_unreadable, CalItems.name(it.key, lang), unread.joinToString("、") { id -> work.tune.definition(id)?.name ?: "#$id" })
                    val shape = RoundedCornerShape(10.dp)
                    Column(
                        Modifier.width(104.dp).background(RxColors.card, shape).border(1.dp, RxColors.line, shape)
                            .clickable(enabled = ready || why != null) { if (ready) onPick(it) else note = why }.padding(10.dp),
                    ) {
                        Text(CalItems.name(it.key, lang), fontSize = 13.sp, color = if (ready) RxColors.text else RxColors.muted, maxLines = 2, lineHeight = 17.sp)
                    }
                }
            }
        }
    }
    }
}

/**
 * 表編輯器。[item]＝null 是「全部表」（依群組列出全部、可以選表）；有值就只在這個功能專頁的幾張表之間切換（XTune 的分頁）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TablesEditor(work: Tuning.Work, item: CalItems.Item?, onBack: (() -> Unit)?, ids: List<Int>? = null) {
    val repo = LocalRepo.current
    val tuning = repo.tuning
    val tune = work.tune
    val rev by tuning.revision.collectAsState()
    val states by work.live.states.collectAsState()
    // 鎖著等重讀的表（清除學習值之後）：復原可能動到它們，先不給按
    val held by work.live.held.collectAsState()
    val scope = rememberCoroutineScope()
    val lang = langTag()
    var showAll by remember { mutableStateOf(repo.platform.kv.getBoolean("tuneShowAll", false)) }
    val cmpNow = repo.tuning.compare.collectAsState().value
    val diffIds = remember(rev, cmpNow) { cmpNow?.let { c -> xb.tune.TuneCompare.compare(tune, c.tune).map { it.absId }.toSet() } }
    var diffOnlyList by remember(cmpNow) { mutableStateOf(cmpNow != null) }
    val groups = remember(rev, showAll, lang, diffIds, diffOnlyList) {
        TableList.groups(tune, work.opened.labels, lang, showAll, "") { it.absId !in work.unreadable && (!diffOnlyList || diffIds == null || it.absId in diffIds) }
    }
    val order = remember(groups, item, ids) { ids ?: item?.let { itemTables(work, it) } ?: groups.flatMap { g -> g.tables.map { it.def.absId } } }
    // 功能專頁的表格（[item]）、功能專頁裡嵌的表格（[ids]）：只能用給的那幾張表。一張都沒有就說沒有表，不退回別的表（之前會落到第 1 張）
    val restricted = item != null || ids != null
    var selTable by remember(item, ids) { mutableStateOf(order.firstOrNull() ?: if (restricted) -1 else 1) }
    val def = xb.calui.embeddedTable(selTable, order, restricted)?.let { tune.definition(it) }
        ?: if (restricted) null else tune.definition(order.firstOrNull() ?: -1)
    var sel by remember(selTable) { mutableStateOf(Sel(0, 0, 0, 0)) }
    // 打開表時：不確定、或鎖著等重讀的表在背景整張重讀換進編輯器（同 XB 的 TableEditor；狀態變了再試一次）
    val prepareId = def?.absId
    LaunchedEffect(prepareId, prepareId in held, prepareId?.let { states[it] }) { prepareId?.let { work.live.prepare(it) } }
    var range by remember { mutableStateOf(false) }
    var msg by remember(selTable) { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    // 夜櫻：準星跟隨（選取跟著引擎目前的格子走）、改軸模式、比較檔案
    var track by remember { mutableStateOf(repo.platform.kv.getBoolean("tuneTrack", false)) }
    var axisMode by remember(selTable) { mutableStateOf(false) }
    // 收起來的工具：「⋯」更多編輯工具、「檔案」整份的動作（存檔、還原、寫入調校檔、原廠、結束）
    var more by remember { mutableStateOf(false) }
    var fileOpen by remember { mutableStateOf(false) }
    val cmp = cmpNow
    // 改軸要先確認（軸是好幾張表共用的）：等確認的那一筆
    var pendingAxis by remember(work, def?.absId) { mutableStateOf<AxisEdit?>(null) }
    // 整個工作階段的確認框（還原備份、還原原廠、停止調校）跟著這份調校工作：切表不影響（還原原廠要先準備一陣子才跳確認框，這期間可以切表）
    var dialog by remember(work) { mutableStateOf<String?>(null) }   // "restore" "stop"
    // 數值對話框（×、＝）跟著這份調校工作與這張表：表換了（分頁給了另一張表、嵌的清單變了）就關掉，不把在上一張表輸入的值套到新的表上
    var valueDialog by remember(work, def?.absId) { mutableStateOf<String?>(null) }   // "set" "mul"
    // 數值對話框（×、＝）打開那一刻的表與選取：按確定時要還是同一張表、同一個選取才套用
    var dialogFor by remember(work) { mutableStateOf<Pair<Int, Sel>?>(null) }
    // 準備好、等使用者確認的原廠還原（背景準備完才有）。它的確認框排在使用者自己開的框後面（下面的 modalToShow），不寫進 dialog
    var stock by remember(work) { mutableStateOf<Tuning.StockOffer?>(null) }
    var stockLoading by remember(work) { mutableStateOf(false) }
    // 第幾次要原廠還原。確認了還原備份／停止調校也加一：那之前開始準備、之後才準備好的結果不要了（使用者已經選了別的）
    var stockRound by remember(work) { mutableStateOf(0) }
    // 夜櫻「寫入調校檔」：選檔 → 背景檢查、規劃（[Tuning.prepareFile]）→ 準備好放進 stock，跟原廠還原同一個確認框位置
    val pickTuneFile = rememberFilePicker { name, bytes ->
        stockLoading = true
        val round = ++stockRound
        scope.launch {
            try {
                val o = tuning.prepareFile(name, bytes)
                if (round != stockRound) return@launch
                if (o.differing == 0 && !o.learningActive) msg = Strings.get(R.string.tf_same, o.file)
                else stock = o
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (round == stockRound) msg = Strings.get(R.string.tf_err, e.message ?: e::class.simpleName ?: "")
            } finally { stockLoading = false }
        }
    }
    val pickCompare = rememberFilePicker { name, bytes ->
        scope.launch {
            msg = try {
                tuning.openCompare(name, bytes)
                null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Strings.get(R.string.tune_compare_err, e.message ?: e::class.simpleName ?: "")
            }
        }
    }
    if (def == null) { Text(stringResource(R.string.tune_no_tables), modifier = Modifier.padding(16.dp)); return }
    val title = work.opened.labels.shortName(def.absId, lang) ?: io.github.xeno_hf.rex.CalTitles.of(def.absId, work.session.node, lang) ?: def.name
    val writable = work.live.writable(def.absId)
    val rows = tune.rows(def.absId)!!

    fun done(r: EditResult, what: String, id: Int = def.absId) {
        when (r) {
            is EditResult.Done -> { if (r.changed > 0) tuning.edited(id); msg = Strings.get(R.string.tune_edit_done, what, r.changed) }
            is EditResult.Refused -> msg = Strings.get(R.string.tune_edit_refused, what, r.reason)
        }
    }
    /**
     * 改表：改 [tune] 之前用「現在」的狀態再確認一次可寫（畫面上的 [writable] 是上次重畫時的值；
     * 原廠還原、清除命令可能剛在通道上鎖了這張表——鎖著時改了編輯器，修改送不出去，還原又會蓋掉它）。
     */
    fun edit(what: String, op: () -> EditResult) {
        if (!work.live.writable(def.absId)) { msg = Strings.get(R.string.tune_locked); return }
        done(op(), what)
    }
    /** 套一個動作到選取：表格本身，或（改軸模式選著軸時）軸的來源表——軸要先確認。 */
    fun applyOp(what: String, op: AdjustOp, v: Double) {
        val a = sel.axis ?: return edit(what) { tune.adjust(def.absId, sel.cells(), op, v) }
        val found = (if (a == 'x') tune.axisX(def) else tune.axisY(def)) as? AxisLookup.Found
        val src = found?.axis?.sourceTable
        if (src == null) { msg = Strings.get(R.string.tune_axis_fixed); return }
        if (!work.live.writable(src)) { msg = Strings.get(R.string.tune_locked); return }
        pendingAxis = AxisEdit(src, found.axis.name, found.axis.values.size, sel.axisIdx(), op, v, what, sel)
    }
    val stepKey = CalStep.key(def)
    val step = repo.platform.kv.getString(stepKey, null)?.toDoubleOrNull()?.takeIf { it > 0 } ?: CalStep.default(def.absId)

    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
        if (item != null && onBack != null) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ " + CalItems.name(item.key, lang), fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        }
        // 標題列：上一張／下一張、點標題選表
        val at = order.indexOf(def.absId)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = at > 0, onClick = { selTable = order[at - 1] }) { Text("‹", fontSize = 20.sp) }
            Column(Modifier.weight(1f).clickable(enabled = item == null && ids == null) { picking = true }) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${def.name}  #${def.absId}" + (if (def.unit.isNotBlank() && def.unit != "NA") "  ${def.unit}" else ""), color = RxColors.muted, fontSize = 11.sp, maxLines = 1)
            }
            TextButton(enabled = at in 0 until order.size - 1, onClick = { selTable = order[at + 1] }) { Text("›", fontSize = 20.sp) }
        }
        LiveBadge(states[def.absId], writable)
        TableInfo(work.opened.labels.description(def.absId, lang),
            io.github.xeno_hf.rex.TableGuide.of(def.absId, def.name, rx.protocol.EcuPlatform.ofNode(work.session.node)))

        // 格子（或開關、位元選項）
        val raw0 = rows[0][0]
        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 4.dp)) {
            when {
                def.mark == "Option" && def.kind == TableKind.D1 -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    def.optionBits.split('-').forEachIndexed { bit, name ->
                        if (name.isBlank() || name == "_") return@forEachIndexed
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = (raw0 shr bit) and 1L == 1L, enabled = writable, onCheckedChange = { on ->
                                edit(name) {
                                    // 其他位元取現在的值（不用重組時捕捉的 raw0：連點兩個位元不會互蓋）
                                    val cur = tune.rows(def.absId)!![0][0]
                                    tune.setRaw(def.absId, Cell(0, 0), if (on) cur or (1L shl bit) else cur and (1L shl bit).inv())
                                }
                            })
                            Text(name, fontSize = 13.sp)
                        }
                    }
                }
                def.adjustDisabled && def.kind == TableKind.D1 -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = raw0 != 0L, enabled = writable, onCheckedChange = { on -> edit(title) { tune.setRaw(def.absId, Cell(0, 0), if (on) 1 else 0) } })
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(if (raw0 != 0L) R.string.tune_on else R.string.tune_off), fontSize = 14.sp)
                }
                else -> TuneGrid(tune, def, rev, sel, other = cmp?.tune?.rows(def.absId), track = track && !range && !axisMode,
                    onSelect = { sel = it },
                    onAxis = if (axisMode) { a, i ->
                        sel = if (range && sel.axis == a) (if (a == 'x') Sel(0, sel.c0, 0, i, a) else Sel(sel.r0, 0, i, 0, a))
                            else if (a == 'x') Sel(0, i, 0, i, a) else Sel(i, 0, i, 0, a)
                    } else null) { r, c ->
                    sel = if (range && sel.axis == null) Sel(sel.r0, sel.c0, r, c) else Sel(r, c, r, c)
                }
            }
        }
        // 選取資訊與訊息
        val selText = remember(rev, sel, def.absId, cmp) {
            val a = sel.axis
            if (a != null) {
                val ax = ((if (a == 'x') tune.axisX(def) else tune.axisY(def)) as? AxisLookup.Found)?.axis
                if (ax == null) "" else Strings.get(R.string.tune_axis_sel, ax.name, sel.axisIdx().mapNotNull { ax.values.getOrNull(it)?.let(::fmtAxis) }.joinToString(" "))
            } else if (sel.bottom >= rows.size || sel.right >= rows[0].size) "" else {
                val raw = rows[sel.r1][sel.c1]
                val o = cmp?.tune?.rows(def.absId)?.getOrNull(sel.r1)?.getOrNull(sel.c1)
                (if (sel.count > 1) Strings.get(R.string.tune_sel_count, sel.count) + " · " else "") + cellText(def, raw) + " (raw $raw)" +
                    (if (o != null) " · " + Strings.get(R.string.tune_other_value, cellText(def, o)) else "")
            }
        }
        Text(msg ?: selText.ifEmpty { if (axisMode) Strings.get(R.string.tune_axis_pick) else "" }, color = if (msg != null) RxColors.text else RxColors.muted, fontSize = 11.5.sp, maxLines = 2)

        // 工具列：常用的一排（照 XTune 油圖頁），其他收進「⋯」和「檔案」——格子才大
        val toolsOk = !(def.adjustDisabled && def.kind == TableKind.D1) && def.gain != 0f
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (toolsOk) {
                // 步進：直接打數字（每張表各自記住，同 XTune），－／＋ 加減這麼多
                // 改軸模式下 ± 用軸自己的步進（軸表的 slew；轉速軸 1 格的步進跟油表不同）
                val axStep = sel.axis?.let { a -> ((if (a == 'x') tune.axisX(def) else tune.axisY(def)) as? AxisLookup.Found)?.axis?.sourceTable?.let { tune.definition(it)?.slew?.toDouble() } }?.takeIf { it > 0 }
                val st = axStep ?: step
                Tool("−", writable) { applyOp("−" + fmtNum(st), AdjustOp.Add, -st) }
                StepField(stepKey, fmtNum(step)) { v -> repo.platform.kv.putString(stepKey, v.toString()); tuning.revision.value++ }
                Tool("＋", writable) { applyOp("＋" + fmtNum(st), AdjustOp.Add, st) }
                Tool("×", writable) { dialogFor = def.absId to sel; valueDialog = "mul" }
                Tool("＝", writable) { dialogFor = def.absId to sel; valueDialog = "set" }
                if (def.kind != TableKind.D1) Tool(stringResource(R.string.tune_range), true, on = range) { range = !range }
            }
            // 復原不知道會動到哪張：有任何一張鎖著（清除命令等重讀、全寫中）就不給按；按下那一刻再確認一次（改 Tune 之前）
            // 只能用給的表時（功能專頁）：下一步復原要改的不是這幾張表，就不在這裡復原（到「全部表」去），不然功能專頁上會改到、送出頁外的表
            // 鈕不因為「下一步是別的表」而停用：按了才看得到為什麼不能在這裡復原（下面的提示）
            Tool(stringResource(R.string.tune_undo), tune.canUndo && held.isEmpty() && !work.live.editLocked(null)) {
                // 改 Tune 之前確認：有表鎖著（不知道會動到哪張）、或這一步要改的表現在不能寫（被拒、鎖著、全寫中、讀不到）就不復原——
                // 否則畫面換回去了卻不會送（例如把 ECU 拒絕的值帶回編輯器，之後存檔會存進去）
                val target = tune.undoTarget
                msg = when {
                    !xb.calui.embeddedUndo(target, order, restricted) -> Strings.get(R.string.tune_undo_other)
                    work.live.editLocked(null) -> Strings.get(R.string.tune_locked)
                    target != null && !work.live.writable(target) -> Strings.get(R.string.tune_undo_blocked)
                    else -> tune.undo()?.let { id -> tuning.edited(id); Strings.get(R.string.tune_undone) } ?: msg
                }
            }
            Tool("⋯", true, on = more) { more = !more; if (more) fileOpen = false }
            if (ids == null) Tool(stringResource(R.string.tune_file), true, on = fileOpen) { fileOpen = !fileOpen; if (fileOpen) more = false }
        }
        if (more) {
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (toolsOk) {
                    Tool("÷", writable) { dialogFor = def.absId to sel; valueDialog = "div" }
                    if (def.kind != TableKind.D1) {
                        Tool("SMOOTH", writable && sel.axis == null) { edit("SMOOTH") { tune.smooth(def.absId, sel.cells()) } }
                        Tool("LINEAR", writable && sel.axis == null) { edit("LINEAR") { tune.linear(def.absId, sel.cells()) } }
                    }
                    Tool(stringResource(R.string.tune_revert), writable && tune.isModified(def.absId)) {
                        if (!work.live.writable(def.absId)) msg = Strings.get(R.string.tune_locked)
                        else if (!tune.isModified(def.absId)) msg = Strings.get(R.string.tune_not_modified)
                        else { tune.revert(def.absId); tuning.edited(def.absId); msg = Strings.get(R.string.tune_reverted) }
                    }
                    if (def.kind != TableKind.D1) {
                        Tool(stringResource(R.string.tune_copy), sel.axis == null) {
                            val cur = tune.rows(def.absId)!!
                            if (sel.bottom < cur.size && sel.right < cur[0].size) {
                                tuning.clip = Array(sel.bottom - sel.top + 1) { i -> DoubleArray(sel.right - sel.left + 1) { j -> Convert.rawToPhysical(def, cur[sel.top + i][sel.left + j]) } }
                                msg = Strings.get(R.string.tune_copied, sel.bottom - sel.top + 1, sel.right - sel.left + 1)
                            }
                        }
                        Tool(stringResource(R.string.tune_paste), writable && sel.axis == null && tuning.clip != null) {
                            val c = tuning.clip ?: return@Tool
                            val nr = minOf(tune.effectiveRows(def), def.storedRows); val nc = minOf(tune.effectiveColumns(def), def.storedColumns)
                            // 複製一格、選了一片：整片填同一個值；否則從選取的左上角貼整塊
                            val values = if (c.size == 1 && c[0].size == 1) sel.cells().associateWith { c[0][0] }
                                else if (sel.top + c.size > nr || sel.left + c[0].size > nc) null
                                else c.indices.flatMap { i -> c[i].indices.map { j -> Cell(sel.top + i, sel.left + j) to c[i][j] } }.toMap()
                            if (values == null) msg = Strings.get(R.string.tune_paste_out, c.size, c[0].size)
                            else edit(Strings.get(R.string.tune_paste)) { tune.setValues(def.absId, values) }
                        }
                        Tool(stringResource(R.string.tune_track), true, on = track) { track = !track; repo.platform.kv.putBoolean("tuneTrack", track) }
                        Tool(stringResource(R.string.tune_axis_mode), true, on = axisMode) {
                            axisMode = !axisMode
                            if (!axisMode && sel.axis != null) sel = Sel(0, 0, 0, 0)
                            msg = if (axisMode) Strings.get(R.string.tune_axis_pick) else null
                        }
                    }
                    if (cmp == null) Tool(stringResource(R.string.tune_compare), true) { pickCompare() }
                }
                Tool(stringResource(R.string.tune_read_all), writable || def.absId in held) {
                    scope.launch {
                        msg = runCatching { tuning.readTable(def.absId) }.fold(
                            { ch -> Strings.get(if (ch) R.string.tune_read_changed else R.string.tune_read_same) },
                            { Strings.get(R.string.tune_read_failed, it.message ?: "") })
                    }
                }
                Tool(stringResource(R.string.tune_write_all), writable) {
                    scope.launch {
                        // 照這次全寫的結果說（不是事後的畫面狀態）
                        msg = when (val st = tuning.writeTable(def.absId)) {
                            LiveTuning.TableState.Synced -> Strings.get(R.string.tune_write_sent)
                            is LiveTuning.TableState.Mismatch -> Strings.get(if (st.editorUpdated) R.string.tune_write_differs else R.string.tune_write_differs_kept, st.cells)
                            null, LiveTuning.TableState.Pending -> Strings.get(R.string.tune_write_not_sent)
                            else -> Strings.get(R.string.tune_write_failed, st.toString())
                        }
                    }
                }
                if (item == null && ids == null) Tool(stringResource(if (showAll) R.string.tune_hide_advanced else R.string.tune_show_advanced), true) {
                    showAll = !showAll; repo.platform.kv.putBoolean("tuneShowAll", showAll)
                }
            }
        }
        if (toolsOk) {
            cmp?.let { c ->
                Spacer(Modifier.height(4.dp))
                Text(Strings.get(R.string.tune_compare_on, c.name, diffIds?.size ?: 0), color = RxColors.accent, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val has = c.tune.rows(def.absId) != null
                    Tool(stringResource(R.string.tune_take_cells), writable && has && sel.axis == null) {
                        edit(Strings.get(R.string.tune_take_cells)) { tune.copyFrom(c.tune, def.absId, sel.cells()) }
                    }
                    Tool(stringResource(R.string.tune_take_table), writable && has) {
                        edit(Strings.get(R.string.tune_take_table)) { tune.copyFrom(c.tune, def.absId, null) }
                    }
                    if (item == null && ids == null) Tool(stringResource(R.string.tune_compare_diff_only), true, on = diffOnlyList) { diffOnlyList = !diffOnlyList }
                    Tool(stringResource(R.string.tune_compare_close), true) { tuning.closeCompare() }
                }
            }
        }
        if (fileOpen && ids == null) {
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Tool(stringResource(R.string.tune_save), true) {
                    scope.launch {
                        msg = try {
                            val out = tuning.saveTuneFile()
                            repo.platform.share(out, "application/octet-stream", out.name)
                            Strings.get(R.string.tune_saved, out.name)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Strings.get(R.string.tune_save_err, e.message ?: e::class.simpleName ?: "")
                        }
                    }
                }
                Tool(stringResource(R.string.tune_restore), true) { dialog = "restore" }
                Tool(stringResource(R.string.tf_write), !stockLoading) { pickTuneFile() }
                Tool(stringResource(R.string.tune_stock), !stockLoading) {
                    stockLoading = true
                    val round = ++stockRound
                    scope.launch {
                        try {
                            val o = tuning.prepareStock()
                            if (round != stockRound) return@launch
                            // 學習開著時油表隨時在變：不只看這一刻就說「跟原廠一樣」，照樣給確認、交給還原（關學習後再比）
                            if (o.differing == 0 && !o.learningActive) msg = Strings.get(R.string.tune_stock_same, o.file)
                            else stock = o
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            if (round == stockRound) msg = Strings.get(R.string.tune_stock_err, e.message ?: e::class.simpleName ?: "")
                        } finally { stockLoading = false }
                    }
                }
                Tool(stringResource(R.string.tune_stop), true) { dialog = "stop" }
            }
        }
    }

    // 一次只顯示一個模態框（[xb.calui.modalToShow]，兩邊宿主共用、有測試）：使用者自己開的（選表、數值、還原備份／停止調校的確認）先顯示；
    // 還原原廠是背景準備好才跳出來的——那時已經有別的框開著，就等那個框關掉才顯示（準備好的結果留在 stock），不疊在上面、也不取代它
    pendingAxis?.let { a ->
        if (!picking && valueDialog == null && dialog == null) {
            val users = remember(a) { tune.axisUsers(a.src) }
            Confirm(stringResource(R.string.tune_axis_confirm_title), stringResource(R.string.tune_axis_confirm, a.what, a.name, users.size,
                users.take(8).joinToString("、") { work.opened.labels.shortName(it.absId, lang) ?: it.name } + if (users.size > 8) "…" else ""), {
                pendingAxis = null
                if (sel != a.sel) msg = Strings.get(R.string.tune_target_changed)
                else if (!work.live.writable(a.src)) msg = Strings.get(R.string.tune_locked)
                else when (val r = tune.editAxis(a.src, a.length, a.idx, a.op, a.value)) {
                    is EditResult.Done -> { if (r.changed > 0) tuning.edited(a.src); msg = Strings.get(R.string.tune_axis_done, a.what, r.changed, users.size) }
                    is EditResult.Refused -> msg = Strings.get(R.string.tune_edit_refused, a.what, r.reason)
                }
            }) { pendingAxis = null }
            return
        }
    }
    when (xb.calui.modalToShow(picking, valueDialog != null, dialog != null, stock != null)) {
        xb.calui.Modal.None -> {}
        xb.calui.Modal.Picker -> TunePicker(groups, { selTable = it; picking = false }) { picking = false }
        xb.calui.Modal.Value -> when (valueDialog) {
            // 對話框開著的期間表可能鎖起來（全寫、清除命令）：按下確定、改 Tune 之前再確認一次
            "mul" -> NumberDialog(stringResource(R.string.tune_mul_title), repo.platform.kv.getString("tuneMul", "1.05") ?: "1.05", { v ->
                valueDialog = null
                if (!xb.calui.sameTarget(dialogFor, def.absId, sel)) msg = Strings.get(R.string.tune_target_changed)
                else if (!work.live.writable(def.absId)) msg = Strings.get(R.string.tune_locked)
                else { repo.platform.kv.putString("tuneMul", fmtNum(v)); applyOp("×" + fmtNum(v), AdjustOp.Multiply, v) }
            }) { valueDialog = null }
            "div" -> NumberDialog(stringResource(R.string.tune_div_title), repo.platform.kv.getString("tuneDiv", "1.05") ?: "1.05", { v ->
                valueDialog = null
                if (!xb.calui.sameTarget(dialogFor, def.absId, sel)) msg = Strings.get(R.string.tune_target_changed)
                else if (v == 0.0) msg = Strings.get(R.string.tune_edit_refused, "÷", "0")
                else if (!work.live.writable(def.absId)) msg = Strings.get(R.string.tune_locked)
                else { repo.platform.kv.putString("tuneDiv", fmtNum(v)); applyOp("÷" + fmtNum(v), AdjustOp.Divide, v) }
            }) { valueDialog = null }
            "set" -> NumberDialog(stringResource(R.string.tune_set_title), when {
                sel.axis != null -> ((if (sel.axis == 'x') tune.axisX(def) else tune.axisY(def)) as? AxisLookup.Found)?.axis?.values?.getOrNull(sel.axisIdx().last())?.let(::fmtAxis) ?: ""
                sel.bottom < rows.size && sel.right < rows[0].size -> cellText(def, rows[sel.r1][sel.c1])
                else -> ""
            }, { v ->
                valueDialog = null
                if (!xb.calui.sameTarget(dialogFor, def.absId, sel)) msg = Strings.get(R.string.tune_target_changed)
                else if (!work.live.writable(def.absId)) msg = Strings.get(R.string.tune_locked)
                else applyOp("＝" + fmtNum(v), AdjustOp.Set, v)
            }) { valueDialog = null }
        }
        xb.calui.Modal.Session -> when (dialog) {
            // 確認了還原備份或停止調校：等著顯示的原廠還原不再跳出來（使用者已經選了別的；要還原原廠再按一次、重新準備）
            "restore" -> Confirm(stringResource(R.string.tune_restore), stringResource(R.string.tune_restore_confirm, work.backup?.name ?: "—"), {
                dialog = null; stock = null; stockRound++; scope.launch {
                    val r = tuning.restore()
                    msg = when {
                        r == null -> ""
                        r.ok -> Strings.get(R.string.tune_restored, r.restored.size)
                        else -> Strings.get(R.string.tune_restore_failed, r.restored.size, r.failed.size, r.failed.entries.take(3).joinToString { "#${it.key} ${it.value}" })
                    }
                }
            }) { dialog = null }
            "stop" -> Confirm(stringResource(R.string.tune_stop), stringResource(R.string.tune_stop_confirm), { dialog = null; stock = null; stockRound++; tuning.stop() }) { dialog = null }
        }
        xb.calui.Modal.Stock -> stock?.takeIf { it.fromFile }?.let { o ->
            TuneFileConfirm(o, work, lang, onGo = {
                stock = null; scope.launch {
                    val r = try { tuning.applyFile(o) } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        msg = Strings.get(R.string.tf_err, e.message ?: e::class.simpleName ?: ""); return@launch
                    }
                    msg = when {
                        r == null -> Strings.get(R.string.tune_err_dropped)
                        r.report.ok -> Strings.get(R.string.tf_done, r.report.restored.size, r.savedBefore?.name ?: (work.backup?.name ?: "—"))
                        else -> Strings.get(R.string.tune_restore_failed, r.report.restored.size, r.report.failed.size, r.report.failed.entries.take(3).joinToString { "#${it.key} ${it.value}" })
                    }
                }
            }) { stock = null }
        } ?: stock?.let { o ->
            Confirm(stringResource(R.string.tune_stock), stringResource(R.string.tune_stock_confirm, o.file, o.md5 ?: "—", o.differing, work.backup?.name ?: "—"), {
                stock = null; scope.launch {
                    // 確認之後 ECU 的值變了、沒確認、忙碌：什麼都沒寫，照例外的訊息說（變了的話請使用者重新按、重新確認）
                    val r = try { tuning.applyStock(o) } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        msg = Strings.get(R.string.tune_stock_err, e.message ?: e::class.simpleName ?: ""); return@launch
                    }
                    msg = when {
                        r == null -> Strings.get(R.string.tune_err_dropped)
                        r.ok -> Strings.get(R.string.tune_stock_done, r.restored.size)
                        else -> Strings.get(R.string.tune_restore_failed, r.restored.size, r.failed.size, r.failed.entries.take(3).joinToString { "#${it.key} ${it.value}" })
                    }
                }
            }) { stock = null }
        }
    }
}

/**
 * 夜櫻：「這張表在做什麼」——aRacer 定義檔自己的說明（有的話）加上夜櫻的白話說明（[io.github.xeno_hf.rex.TableGuide]）。
 * 預設收起來，展開與否記在偏好設定裡（所有表共用）。兩個都沒有就不顯示。
 */
@Composable
internal fun TableInfo(aracer: String?, guide: Int?) {
    val repo = LocalRepo.current
    val a = aracer?.trim()?.takeIf { it.isNotEmpty() }
    if (a == null && guide == null) return
    var open by remember { mutableStateOf(repo.platform.kv.getBoolean("tuneGuideOpen", false)) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)) {
        Text("ⓘ " + stringResource(R.string.guide_title) + if (open) "  ▴" else "  ▾", color = RxColors.brand, fontSize = 12.5.sp,
            modifier = Modifier.clickable { open = !open; repo.platform.kv.putBoolean("tuneGuideOpen", open) }.padding(vertical = 4.dp))
        if (open) Column(Modifier.fillMaxWidth().heightIn(max = 170.dp).background(RxColors.card, RoundedCornerShape(8.dp))
            .border(1.dp, RxColors.line, RoundedCornerShape(8.dp)).verticalScroll(rememberScrollState()).padding(10.dp)) {
            if (guide != null) {
                Text(stringResource(R.string.guide_ours), color = RxColors.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(guide), color = RxColors.text, fontSize = 12.5.sp, lineHeight = 18.sp)
            }
            if (a != null) {
                if (guide != null) Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.guide_aracer), color = RxColors.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Text(a, color = RxColors.text, fontSize = 12.5.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun LiveBadge(st: LiveTuning.TableState?, writable: Boolean) {
    val (text, color) = when {
        !writable && st !is LiveTuning.TableState.Refused -> stringResource(R.string.tune_state_locked) to RxColors.muted
        st == null || st == LiveTuning.TableState.Synced -> stringResource(R.string.tune_state_synced) to RxColors.accent
        st == LiveTuning.TableState.Pending -> stringResource(R.string.tune_state_pending) to RxColors.warn
        st == LiveTuning.TableState.Writing -> stringResource(R.string.tune_state_writing) to RxColors.warn
        st is LiveTuning.TableState.Refused -> stringResource(R.string.tune_state_refused, st.reason) to RxColors.danger
        st is LiveTuning.TableState.Mismatch -> stringResource(R.string.tune_state_mismatch, st.cells) to RxColors.danger
        st is LiveTuning.TableState.OutOfRange -> stringResource(R.string.tune_state_range, st.cells) to RxColors.danger
        st is LiveTuning.TableState.Failed -> stringResource(R.string.tune_state_failed, st.reason) to RxColors.danger
        else -> "" to RxColors.muted
    }
    Text(text, color = color, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 12.dp))
}

/** 格子：XTune 那種熱度色、軸、準星。點格子選取；開「範圍」再點就拉出一片。 */
@Composable
private fun TuneGrid(tune: Tune, def: TableDef, rev: Int, sel: Sel, other: List<LongArray>? = null, track: Boolean = false,
                     onSelect: (Sel) -> Unit, onAxis: ((Char, Int) -> Unit)? = null, onTap: (Int, Int) -> Unit) {
    val repo = LocalRepo.current
    val rows = tune.rows(def.absId)!!
    val ax = (tune.axisX(def) as? AxisLookup.Found)?.axis
    val ay = (tune.axisY(def) as? AxisLookup.Found)?.axis
    val nx = minOf(tune.effectiveColumns(def), def.storedColumns)
    val ny = minOf(tune.effectiveRows(def), def.storedRows)
    val phys = remember(rev, def.absId) { Array(ny) { r -> DoubleArray(nx) { c -> Convert.rawToPhysical(def, rows[r][c]) } } }
    val lo = phys.minOf { it.min() }; val hi = phys.maxOf { it.max() }

    val live by repo.live.collectAsState()
    val vars = Scope.vars(def)
    val px = vars?.first?.let { v -> live?.v(v) }?.let { v -> ax?.let { Scope.locate(v, it.values.copyOf(nx)) } }
    val py = vars?.second?.let { v -> live?.v(v) }?.let { v -> ay?.let { Scope.locate(v, it.values.copyOf(ny)) } }

    // 準星跟隨：選取跟著引擎目前最近的那一格
    val tx = px?.nearest; val ty = py?.nearest
    LaunchedEffect(track, tx, ty) {
        if (track && (tx != null || ty != null)) { val r = ty ?: 0; val c = tx ?: 0; if (sel != Sel(r, c, r, c)) onSelect(Sel(r, c, r, c)) }
    }
    // 夜櫻：格子依畫面放大——欄少就撐滿寬度、列少就撐滿高度（最小 44×30 dp，太多欄才左右捲）
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
    val head = 46.dp
    val hasHead = ax != null || nx > 1
    val cw = ((maxWidth - head) / nx.coerceAtLeast(1)).coerceIn(44.dp, 84.dp)
    val ch = (maxHeight / (ny + (if (hasHead) 1 else 0)).coerceAtLeast(1)).coerceIn(30.dp, 52.dp)
    val fs = if (cw >= 60.dp && ch >= 36.dp) 14.sp else if (cw >= 50.dp) 12.5.sp else 11.5.sp
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
        Box {
            Column {
                if (ax != null || nx > 1) Row {
                    Box(Modifier.size(head, ch))
                    for (x in 0 until nx) {
                        val on = sel.axis == 'x' && x in sel.left..sel.right
                        GridCell(ax?.values?.getOrNull(x)?.let(::fmtAxis) ?: "${x + 1}", cw, ch, if (on) RxColors.brand else RxColors.card, if (on) Color.White else RxColors.muted, bold = px?.nearest == x, fs = fs) {
                            onAxis?.invoke('x', x) ?: onSelect(Sel(0, x, ny - 1, x))
                        }
                    }
                }
                for (y in 0 until ny) Row {
                    if (ay != null || ny > 1) {
                        val on = sel.axis == 'y' && y in sel.top..sel.bottom
                        GridCell(ay?.values?.getOrNull(y)?.let(::fmtAxis) ?: "${y + 1}", head, ch, if (on) RxColors.brand else RxColors.card, if (on) Color.White else RxColors.muted, bold = py?.nearest == y, fs = fs) {
                            onAxis?.invoke('y', y) ?: onSelect(Sel(y, 0, y, nx - 1))
                        }
                    }
                    for (x in 0 until nx) {
                        val f = if (hi > lo) ((phys[y][x] - lo) / (hi - lo)).toFloat() else 0.5f
                        val mod = tune.isCellModified(def.absId, y, x)
                        val selected = sel.has(y, x)
                        val differs = other != null && other.getOrNull(y)?.getOrNull(x)?.let { it != rows[y][x] } == true
                        GridCell(cellText(def, rows[y][x]), cw, ch, if (selected) RxColors.brand else heat(f), if (selected) Color.White else RxColors.text,
                            bold = mod, outline = (px != null || py != null) && (px == null || px.nearest == x) && (py == null || py.nearest == y), mark = differs, fs = fs) { onTap(y, x) }
                    }
                }
            }
            if (px != null || py != null) Canvas(Modifier.matchParentSize()) {
                val cwPx = cw.toPx(); val chPx = ch.toPx(); val headPx = if (ay != null || ny > 1) head.toPx() else 0f
                val top = if (ax != null || nx > 1) chPx else 0f
                val cx = px?.let { headPx + (it.pos * cwPx).toFloat() }
                val cy = py?.let { top + (it.pos * chPx).toFloat() }
                val c = Color(0xFFFF3B30)
                if (cx != null) drawLine(c, Offset(cx, top), Offset(cx, size.height), strokeWidth = 2.dp.toPx())
                if (cy != null) drawLine(c, Offset(headPx, cy), Offset(size.width, cy), strokeWidth = 2.dp.toPx())
                if (cx != null && cy != null) drawCircle(c, radius = 6.dp.toPx(), center = Offset(cx, cy), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            }
        }
    }
}
}

@Composable
private fun GridCell(text: String, w: Dp, h: Dp, bg: Color, fg: Color, bold: Boolean = false, outline: Boolean = false, mark: Boolean = false,
                     fs: androidx.compose.ui.unit.TextUnit = 11.sp, onClick: () -> Unit) {
    Box(
        Modifier.size(w, h).background(bg).border(if (outline) 2.dp else 0.5.dp, if (outline) Color(0xFFFF3B30) else RxColors.line).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = fs, fontFamily = Digits, color = fg, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
        // 比較中：跟對方檔案不同的格子，右上角一個小三角
        if (mark) Canvas(Modifier.matchParentSize()) {
            val k = 7.dp.toPx()
            drawPath(androidx.compose.ui.graphics.Path().apply { moveTo(size.width - k, 0f); lineTo(size.width, 0f); lineTo(size.width, k); close() }, RxColors.accent)
        }
    }
}

@Composable
private fun Tool(label: String, enabled: Boolean, on: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.background(if (on) RxColors.brand else RxColors.card, shape).border(1.dp, RxColors.line, shape)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 11.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 13.sp, fontFamily = Digits, color = if (!enabled) RxColors.muted else if (on) Color.White else RxColors.text, maxLines = 1)
    }
}

/** 步進欄：可以直接打數字；正數才記下來。 */
@Composable
private fun StepField(key: String, value: String, onValue: (Double) -> Unit) {
    // 換表才重設文字；打字中（例如「1.」）不被格式化後的值蓋掉
    var text by remember(key) { mutableStateOf(value) }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.background(RxColors.card, shape).border(1.dp, RxColors.brand, shape).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.tune_step), color = RxColors.muted, fontSize = 11.sp)
        Spacer(Modifier.width(6.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = text,
            onValueChange = { t -> text = t.filter { it.isDigit() || it == '.' }.take(8); text.toDoubleOrNull()?.takeIf { it > 0 }?.let(onValue) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            textStyle = androidx.compose.ui.text.TextStyle(color = RxColors.text, fontSize = 14.sp, fontFamily = Digits),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(RxColors.brand),
            modifier = Modifier.width(44.dp),
        )
    }
}

@Composable
private fun NumberDialog(title: String, initial: String, onOk: (Double) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val v = text.trim().toDoubleOrNull()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it.filter { ch -> ch.isDigit() || ch == '.' || ch == '-' }.take(14) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)) },
        confirmButton = { TextButton(enabled = v != null && v.isFinite(), onClick = { onOk(v!!) }) { Text(stringResource(R.string.tune_ok)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.map_close)) } },
    )
}

@Composable
private fun Confirm(title: String, text: String, onGo: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Text(text, fontSize = 13.sp, lineHeight = 19.sp) },
        confirmButton = { TextButton(onClick = onGo) { Text(stringResource(R.string.tune_ok)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.map_close)) } },
    )
}

/**
 * 「寫入調校檔」的確認框：檔名、雜湊、身分、要改幾張表（列出前幾張）、寫之前會先存一份目前的內容；
 * 要勾「我確認這份檔案是給這台車的，而且引擎已熄火」才能按寫入。
 */
@Composable
private fun TuneFileConfirm(o: Tuning.StockOffer, work: Tuning.Work, lang: String, onGo: () -> Unit, onClose: () -> Unit) {
    val repo = LocalRepo.current
    var sure by remember(o) { mutableStateOf(false) }
    var sureBig by remember(o) { mutableStateOf(o.bigChanges.isEmpty()) }
    val names = remember(o) { o.plan.targets.keys.map { repo.tuning.tableName(work, it, lang) } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.tf_write)) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.tf_confirm, o.file, o.md5 ?: "—", o.identity, o.differing,
                    work.backup?.name ?: "—"), fontSize = 13.sp, lineHeight = 19.sp)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.tf_tables), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(names.take(40).joinToString("、") + (if (names.size > 40) " …（+${names.size - 40}）" else ""), fontSize = 12.sp, lineHeight = 17.sp, color = RxColors.muted)
                if (o.plan.skipped.isNotEmpty()) Text(stringResource(R.string.tf_skipped, o.plan.skipped.size), fontSize = 12.sp, color = RxColors.muted, modifier = Modifier.padding(top = 6.dp))
                if (o.bigChanges.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.tf_big, o.bigChanges.size), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = RxColors.danger)
                    o.bigChanges.take(8).forEach { Text("· " + it.detail, fontSize = 12.sp, color = RxColors.danger) }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp).clickable { sureBig = !sureBig }) {
                        Checkbox(sureBig, { sureBig = it })
                        Text(stringResource(R.string.tf_big_sure), fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.tf_warning), fontSize = 12.sp, lineHeight = 17.sp, color = RxColors.warn)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp).clickable { sure = !sure }) {
                    Checkbox(sure, { sure = it })
                    Text(stringResource(R.string.tf_sure), fontSize = 13.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onGo, enabled = sure && sureBig) { Text(stringResource(R.string.tf_go)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.map_close)) } },
    )
}

@Composable
private fun TunePicker(groups: List<xb.tune.GroupEntry>, onPick: (Int) -> Unit, onClose: () -> Unit) {
    var q by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.map_close)) } },
        title = { Text(stringResource(R.string.map_pick)) },
        text = {
            Column {
                OutlinedTextField(q, { q = it }, singleLine = true, label = { Text(stringResource(R.string.map_search)) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                val needle = q.trim().lowercase()
                Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (g in groups) {
                        val hits = g.tables.filter { t -> needle.isEmpty() || t.title.lowercase().contains(needle) || t.def.name.lowercase().contains(needle) || t.def.absId.toString() == needle }
                        if (hits.isEmpty()) continue
                        Text(g.title, color = RxColors.brand, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                        for (t in hits) Row(Modifier.fillMaxWidth().clickable { onPick(t.def.absId) }.background(RxColors.card, RoundedCornerShape(6.dp)).padding(8.dp)) {
                            Text("#${t.def.absId}", color = RxColors.muted, fontSize = 11.sp, modifier = Modifier.width(52.dp))
                            Text(t.title, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            if (t.level > 1) Text("Lv${t.level}", color = RxColors.warn, fontSize = 10.sp)
                        }
                    }
                }
            }
        },
    )
}

private fun cellText(def: TableDef, raw: Long): String =
    if (def.gain == 0f) raw.toString()
    else rx.protocol.Fmt.fixed(if (Convert.isOutOfRange(def, raw)) Convert.rawToPhysicalExact(def, raw) else Convert.rawToPhysical(def, raw), def.decimals.coerceIn(0, 6))
        .let { t -> if (t.startsWith("-") && t.drop(1).all { it == '0' || it == '.' }) t.drop(1) else t }  // 不顯示 -0

private fun fmtNum(v: Double): String = rx.protocol.Fmt.fixed(v, 4).trimEnd('0').trimEnd('.').ifEmpty { "0" }
private fun fmtAxis(v: Float): String = if (v == kotlin.math.floor(v)) v.toLong().toString() else rx.protocol.Fmt.fixed(v.toDouble(), 2).trimEnd('0').trimEnd('.')

private fun heat(f: Float): Color {
    val c = when {
        f < 0.5f -> lerp(Color(0xFF2F6BFF), Color(0xFF2BB673), f * 2)
        else -> lerp(Color(0xFF2BB673), Color(0xFFE5484D), (f - 0.5f) * 2)
    }
    return lerp(RxColors.card, c, 0.42f)
}
