package io.github.xeno_hf.rex.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xeno_hf.rex.res.R
import rx.protocol.Fmt
import rx.session.LogView
import rx.session.LogView.Kind
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 常見通道的中文名（其他通道顯示原名）。 */
private val ZH = mapOf(
    "RPM" to "轉速", "TPS_Percent" to "節氣門 %", "T_Eng" to "引擎溫度", "T_Air" to "進氣溫度", "SA" to "點火角度",
    "Cyl1_Comn_FuelPW" to "主噴嘴噴油", "Cyl1s_Comn_FuelPW" to "第二噴嘴噴油", LogView.PW_TOTAL to "總噴油（主＋第二）",
    "Cyl1_Injector_Period_Rate" to "噴嘴開度 %", "Cyl1_Eng_AP" to "歧管壓力", "Volt_Batt" to "電壓", "AFR_Target" to "目標空燃比",
    "AFR_WBO2" to "空燃比（AF2／AF3）", "NBO2_Volt" to "原廠含氧電壓", "Fuel_CL" to "燃油修正", "Vehicle_Speed" to "ECU 車速",
    "Phone_GPS_Speed" to "GPS 車速", "Miss_CRK_Cnt" to "曲軸訊號遺失", "MapNum" to "油圖 MAP", "Acc_Fuel_Mult" to "加速補油",
    "ISC_Air_Flow" to "怠速閥開度", "Idle_Desir_RPM" to "怠速目標", "Horsepower" to "估計馬力", "Torque" to "估計扭力",
    LogView.OS_FC to "超轉斷油", "Fuel1.Dec_FC_En" to "收油斷油", "Mode1.Inj_Cut" to "停止噴油", "Mode1.Eng_Over_Heat" to "過熱",
)

internal fun chLabel(name: String): String =
    if (Strings.lang == Strings.Lang.ZH_HANT || Strings.lang == Strings.Lang.ZH_HANS) ZH[name] ?: name else name

private val LANE_COLORS = listOf(Color.Unspecified, Color(0xFF1E88E5), Color(0xFF2E7D32), Color(0xFF8E24AA), Color(0xFFEF6C00), Color(0xFF00897B), Color(0xFF6D4C41), Color(0xFF546E7A))
private val CUT_RED = Color(0xFFE53935)

/**
 * 夜櫻「數據」頁：一趟紀錄（或外部 log）的波形。上面是自動找出來的重點事件，點了跳到那裡；
 * 下面是選的通道疊成幾條，可以左右拖、放大縮小，點一下看那一刻每個通道的值。旗標（斷油等）畫成紅色條。
 */
@Composable
internal fun LogViewerScreen(title: String, load: suspend () -> LogView, onReplay: (() -> Unit)? = null, onBack: () -> Unit) {
    val repo = LocalRepo.current
    var view by remember { mutableStateOf<LogView?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        runCatching { load() }.onSuccess { view = it }.onFailure { err = it.message ?: it::class.simpleName }
    }
    YzBack { onBack() }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        var askReplay by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { YzBackHeader(title, onBack) }
            // ReX 的體驗模式：把這趟照紀錄在儀表上重跑一次
            if (onReplay != null) YzButton(stringResource(R.string.lv_replay)) {
                if (repo.target.value is io.github.xeno_hf.rex.Target.Ecu) askReplay = true else onReplay()
            }
        }
        if (askReplay) AlertDialog(
            onDismissRequest = { askReplay = false }, containerColor = RxColors.card,
            title = { Text(stringResource(R.string.lv_replay_title)) },
            text = { Text(stringResource(R.string.lv_replay_text), fontSize = 13.sp, lineHeight = 19.sp) },
            confirmButton = { TextButton(onClick = { askReplay = false; onReplay?.invoke() }) { Text(stringResource(R.string.lv_replay)) } },
            dismissButton = { TextButton(onClick = { askReplay = false }) { Text(stringResource(R.string.cancel)) } },
        )
        val v = view
        when {
            err != null -> { Text(stringResource(R.string.lv_err, err ?: ""), color = RxColors.danger, fontSize = 13.sp); return@Column }
            v == null -> { Text(stringResource(R.string.lv_loading), color = RxColors.muted, fontSize = 13.sp); LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }
        }
        val lv = view!!
        val events = remember(lv) { lv.events() }
        val defaults = listOf("RPM", "TPS_Percent", LogView.OS_FC, LogView.PW_TOTAL, "Phone_GPS_Speed", "T_Eng")
        val saved = repo.platform.kv.getString("lvChans", null)?.split('|')
        var chans by remember(lv) { mutableStateOf((saved ?: defaults).filter { lv.has(it) }.ifEmpty { lv.names.take(4) }.take(8)) }
        var winLen by remember(lv) { mutableFloatStateOf(min(30f, max(lv.duration, 1f))) }
        var start by remember(lv) { mutableFloatStateOf(0f) }
        var cursor by remember(lv) { mutableStateOf<Float?>(null) }
        var picking by remember { mutableStateOf(false) }
        var showEvents by remember { mutableStateOf(true) }
        fun clamp() { winLen = winLen.coerceIn(2f, max(lv.duration, 2f)); start = start.coerceIn(0f, max(0f, lv.duration - winLen)) }
        fun jump(t: Float) { if (winLen > 20f) winLen = 15f; start = t - winLen * 0.3f; cursor = t; clamp() }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.lv_summary, Fmt.fixed(lv.duration / 60.0, 1), lv.size, lv.names.size), color = RxColors.muted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            // 重點事件
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { showEvents = !showEvents }) {
                Text(stringResource(R.string.lv_events, events.size) + if (showEvents) "  ▴" else "  ▾", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
            if (showEvents) {
                if (events.isEmpty()) Text(stringResource(R.string.lv_no_events), color = RxColors.muted, fontSize = 12.sp)
                Column(Modifier.heightIn(max = 210.dp).verticalScroll(rememberScrollState())) {
                    // 斷油排最前面（最常要看的），其他照時間
                    for (e in events.sortedWith(compareBy({ if (it.kind == Kind.REV_CUT) 0 else 1 }, { it.t }))) {
                        Row(Modifier.fillMaxWidth().clickable { jump(e.t) }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(timeText(e.t), fontFamily = Digits, fontSize = 12.sp, color = RxColors.muted, modifier = Modifier.width(56.dp))
                            Text(eventText(e), fontSize = 13.sp, color = if (e.kind == Kind.REV_CUT || e.kind == Kind.FAULT) RxColors.danger else RxColors.text,
                                fontWeight = if (e.kind == Kind.REV_CUT) FontWeight.Bold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            // 時間窗：前後移、放大縮小
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { start -= winLen / 2; clamp() }) { Text("◀", fontSize = 16.sp) }
                for (s in listOf(5f, 15f, 30f, 60f, 300f)) if (s < lv.duration) FilterChip(selected = winLen == s, onClick = {
                    val mid = cursor ?: (start + winLen / 2); winLen = s; start = mid - s / 2; clamp()
                }, label = { Text(stringResource(R.string.lv_sec, s.toInt()), fontSize = 12.sp) })
                FilterChip(selected = winLen >= lv.duration, onClick = { winLen = lv.duration; start = 0f; clamp() }, label = { Text(stringResource(R.string.lv_all), fontSize = 12.sp) })
                TextButton(onClick = { start += winLen / 2; clamp() }) { Text("▶", fontSize = 16.sp) }
            }
            Text("${timeText(start)} – ${timeText(start + winLen)}", fontFamily = Digits, fontSize = 11.sp, color = RxColors.muted)
            // 波形
            LogChart(lv, chans, start, winLen, cursor, onPan = { dSec -> start -= dSec; clamp() }, onTap = { cursor = it })
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                YzButton(stringResource(R.string.lv_channels)) { picking = true }
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.lv_hint), color = RxColors.muted, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.weight(1f))
            }
            // 游標那一刻的值
            cursor?.let { c ->
                val i = lv.indexAt(c)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.lv_at, timeText(lv.t[i])), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                for ((k, ch) in chans.withIndex()) {
                    val col = lv.col(ch) ?: continue
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text("■ ", color = if (lv.isFlag(ch)) CUT_RED else LANE_COLORS[k % LANE_COLORS.size].takeIf { it != Color.Unspecified } ?: RxColors.text, fontSize = 12.sp)
                        Text(chLabel(ch), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(valueText(lv, ch, col[i]), fontFamily = Digits, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }

        if (picking) ChannelPicker(lv, chans, onDone = { picked ->
            picking = false
            if (picked != null && picked.isNotEmpty()) { chans = picked; repo.platform.kv.putString("lvChans", picked.joinToString("|")) }
        })
    }
}

@Composable
private fun LogChart(lv: LogView, chans: List<String>, start: Float, len: Float, cursor: Float?, onPan: (Float) -> Unit, onTap: (Float) -> Unit) {
    val flagH = 22.dp; val laneH = 74.dp; val gap = 4.dp
    val total = chans.fold(0.dp) { acc, c -> acc + (if (lv.isFlag(c)) flagH else laneH) + gap }
    var widthPx by remember { mutableFloatStateOf(1f) }
    val tm = androidx.compose.ui.text.rememberTextMeasurer()
    val labelColor = RxColors.muted; val gridColor = RxColors.line; val cursorColor = RxColors.brand; val ink = RxColors.text
    Canvas(
        Modifier.fillMaxWidth().height(total).background(RxColors.card)
            .pointerInput(start, len) { detectHorizontalDragGestures { _, d -> onPan(d / widthPx * len) } }
            .pointerInput(start, len) { detectTapGestures { p -> onTap(start + p.x / widthPx * len) } }
    ) {
        widthPx = size.width
        val i0 = lv.indexAt(start); val i1 = min(lv.size - 1, lv.indexAt(start + len) + 1)
        fun x(t: Float) = (t - start) / len * size.width
        var y0 = 0f
        for ((k, ch) in chans.withIndex()) {
            val col = lv.col(ch) ?: continue
            val flag = lv.isFlag(ch)
            val h = (if (flag) flagH else laneH).toPx()
            // 框與名稱
            drawRect(gridColor, Offset(0f, y0), Size(size.width, h), style = Stroke(1f))
            if (flag) {
                for (i in i0 until i1) if (col[i] >= 0.5f) {
                    val xa = x(lv.t[i]); val xb = max(xa + 1.5f, x(lv.t[i + 1]))
                    drawRect(CUT_RED, Offset(xa, y0 + 2f), Size(xb - xa, h - 4f))
                }
            } else {
                val (lo, hi) = LogView.range(col, i0, i1)
                // 第一條用文字色（黑底白線、白底黑線），其他用固定的幾個顏色
                val color = LANE_COLORS[k % LANE_COLORS.size].takeIf { it != Color.Unspecified } ?: ink
                // 一個像素一欄：取那一欄的最小、最大，點再多也畫得動
                val path = Path()
                var lastPx = -1; var mn = 0f; var mx = 0f; var first = true
                fun yv(v: Float) = y0 + h - 3f - (v - lo) / (hi - lo) * (h - 6f)
                fun flush(px: Int) {
                    if (first) { path.moveTo(px.toFloat(), yv(mn)); first = false } else path.lineTo(px.toFloat(), yv(mn))
                    if (mx != mn) path.lineTo(px.toFloat(), yv(mx))
                }
                for (i in i0..i1) {
                    val px = x(lv.t[i]).roundToInt(); val v = col[i]
                    if (!v.isFinite()) continue
                    if (px != lastPx) { if (lastPx >= 0 || !first) flush(lastPx); lastPx = px; mn = v; mx = v } else { mn = min(mn, v); mx = max(mx, v) }
                }
                if (lastPx >= 0) flush(lastPx)
                drawPath(path, color, style = Stroke(2f))
                label(tm, Fmt.fixed(hi.toDouble(), 0), Offset(size.width - 4f, y0 + 2f), 9f, labelColor, right = true)
                label(tm, Fmt.fixed(lo.toDouble(), 0), Offset(size.width - 4f, y0 + h - 14f), 9f, labelColor, right = true)
            }
            label(tm, chLabel(ch), Offset(4f, y0 + 2f), 10f, if (flag) CUT_RED else labelColor)
            y0 += h + gap.toPx()
        }
        cursor?.let { c -> if (c in start..start + len) { val cx = x(c); drawLine(cursorColor, Offset(cx, 0f), Offset(cx, size.height), 2f) } }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.label(
    tm: androidx.compose.ui.text.TextMeasurer, s: String, at: Offset, sizeSp: Float, color: Color, right: Boolean = false,
) {
    val r = tm.measure(s, androidx.compose.ui.text.TextStyle(fontSize = sizeSp.sp, color = color))
    val x = if (right) at.x - r.size.width else at.x
    drawText(r, topLeft = Offset(x, at.y))
}

@Composable
private fun ChannelPicker(lv: LogView, current: List<String>, onDone: (List<String>?) -> Unit) {
    var q by remember { mutableStateOf("") }
    var sel by remember { mutableStateOf(current) }
    // 常用的排前面，其他照字母
    val order = remember(lv) { lv.names.sortedWith(compareBy({ if (it in ZH) 0 else 1 }, { if (it in ZH) ZH.keys.indexOf(it) else 0 }, { it })) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        containerColor = RxColors.card,
        title = { Text(stringResource(R.string.lv_pick_title)) },
        text = {
            Column {
                OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text(stringResource(R.string.lv_search)) }, modifier = Modifier.fillMaxWidth())
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    for (n in order.filter { q.isBlank() || it.contains(q, true) || chLabel(it).contains(q, true) }) {
                        Row(Modifier.fillMaxWidth().clickable {
                            sel = if (n in sel) sel - n else if (sel.size < 8) sel + n else sel
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(n in sel, onCheckedChange = null)
                            Column {
                                Text(chLabel(n), fontSize = 13.sp)
                                if (chLabel(n) != n) Text(n, fontSize = 10.sp, color = RxColors.muted)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDone(sel) }) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun timeText(sec: Float): String {
    val s = max(0f, sec); val m = (s / 60).toInt()
    return "$m:" + Fmt.fixed((s - m * 60).toDouble(), 1).padStart(4, '0')
}

private fun valueText(lv: LogView, ch: String, v: Float): String = when {
    lv.isFlag(ch) -> if (v >= 0.5f) "●" else "○"
    kotlin.math.abs(v) >= 100 -> Fmt.fixed(v.toDouble(), 0)
    else -> Fmt.fixed(v.toDouble(), 2)
}

private fun eventText(e: LogView.Event): String = when (e.kind) {
    Kind.REV_CUT -> Strings.get(R.string.ev_rev_cut, Fmt.fixed(e.dur.toDouble(), 1), e.a.toInt(), Fmt.grouped(e.b.toLong()))
    Kind.WOT -> Strings.get(R.string.ev_wot, Fmt.fixed(e.dur.toDouble(), 1), Fmt.grouped(e.a.toLong()), e.b.roundToInt())
    Kind.LAUNCH -> Strings.get(R.string.ev_launch, e.a.roundToInt(), Fmt.grouped(e.b.toLong()))
    Kind.VOLT_DROP -> Strings.get(R.string.ev_volt, Fmt.fixed(e.a, 1), Fmt.fixed(e.b, 1))
    Kind.CRANK -> Strings.get(R.string.ev_crank, e.a.roundToInt())
    Kind.FAULT -> Strings.get(R.string.ev_fault, e.label)
    Kind.MAP -> Strings.get(R.string.ev_map, e.a.roundToInt(), e.b.roundToInt())
}
