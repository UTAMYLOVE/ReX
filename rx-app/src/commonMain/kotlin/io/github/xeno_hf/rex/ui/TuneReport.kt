package io.github.xeno_hf.rex.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xeno_hf.rex.Fs
import io.github.xeno_hf.rex.SessionDir
import io.github.xeno_hf.rex.res.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import rx.protocol.Fmt
import rx.session.RideTune

/**
 * 夜櫻「調車報告」：一趟騎乘裡調傳動要看的數字，跟另一趟（預設上一趟）並排比。
 * 每一列：對照那趟／這趟／差多少；有好壞方向的（巡航轉速、頂斷油、加速秒數、起步回落）變好標綠、變差標紅。
 */
@Composable
internal fun TuneReportScreen(dir: Path, onBack: () -> Unit) {
    val repo = LocalRepo.current
    var mine by remember { mutableStateOf<RideTune.Report?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var others by remember { mutableStateOf<List<Path>>(emptyList()) }
    var baseDir by remember { mutableStateOf<Path?>(null) }
    var base by remember { mutableStateOf<RideTune.Report?>(null) }
    var note by remember { mutableStateOf(repo.rideNote(dir)) }

    LaunchedEffect(dir) {
        runCatching { repo.tuneReport(dir) }.onSuccess { mine = it }.onFailure { err = it.message ?: it::class.simpleName }
        val all = withContext(Dispatchers.Default) { SessionDir.list(repo.sessionsRoot).map { it.dir }.filter { Fs.size(Path(it, "decoded.loga")) > 0 && it != repo.recording.value?.dir } }
        others = all.filter { it != dir }
        // 預設跟「比這趟早的最近一趟」比（清單是新的在前）
        baseDir = all.dropWhile { it != dir }.drop(1).firstOrNull() ?: others.firstOrNull()
    }
    LaunchedEffect(baseDir) { base = null; baseDir?.let { d -> runCatching { repo.tuneReport(d) }.onSuccess { base = it } } }

    YzBack { onBack() }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
        YzBackHeader(stringResource(R.string.tr_title) + " · " + rideTitle(dir.name), onBack)
        err?.let { Text(stringResource(R.string.lv_err, it), color = RxColors.danger, fontSize = 13.sp); return@Column }
        val r = mine
        if (r == null) { Text(stringResource(R.string.lv_loading), color = RxColors.muted, fontSize = 13.sp); LinearProgressIndicator(Modifier.fillMaxWidth()); return@Column }

        OutlinedTextField(note, { note = it.take(200); repo.setRideNote(dir, note) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.tr_note)) }, placeholder = { Text(stringResource(R.string.tr_note_hint)) })
        Spacer(Modifier.height(8.dp))
        if (others.isNotEmpty()) {
            Text(stringResource(R.string.tr_compare), color = RxColors.muted, fontSize = 12.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = baseDir == null, onClick = { baseDir = null }, label = { Text(stringResource(R.string.tr_none), fontSize = 12.sp) })
                for (d in others.take(12)) FilterChip(selected = baseDir == d, onClick = { baseDir = d }, label = {
                    Text(rideTitle(d.name) + repo.rideNote(d).takeIf { it.isNotEmpty() }?.let { " · ${it.take(14)}" }.orEmpty(), fontSize = 12.sp)
                })
            }
        }
        val b = base.takeIf { baseDir != null }
        Spacer(Modifier.height(8.dp))
        // 四格重點：一眼看出這組設定怎麼樣
        val c60 = r.cruise.firstOrNull { it.lo == 60 } ?: r.cruise.firstOrNull { it.lo == 50 }
        val b60 = c60?.let { c -> b?.cruise?.firstOrNull { it.lo == c.lo }?.rpm }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Kpi(Modifier.weight(1f), stringResource(R.string.tr_kpi_cruise, c60?.lo ?: 60), c60?.rpm, b60, "rpm", lowerBetter = true, bar = c60?.rpm?.div(11_000.0))
            Kpi(Modifier.weight(1f), stringResource(R.string.tr_kpi_settle), r.wotSettle, b?.wotSettle, "rpm", lowerBetter = true, bar = r.wotSettle?.div(11_000.0), hot = (r.wotSettle ?: 0.0) >= 10_000)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Kpi(Modifier.weight(1f), stringResource(R.string.tr_cut), r.cutSec.takeIf { r.wotSec > 0 }, b?.cutSec?.takeIf { b.wotSec > 0 }, "s", lowerBetter = true, dec = 1, hot = r.cutSec > 0.5)
            Kpi(Modifier.weight(1f), stringResource(R.string.tr_accel, RideTune.ACC_LO, RideTune.ACC_HI), r.accelSec, b?.accelSec, "s", lowerBetter = true, dec = 1)
        }
        Spacer(Modifier.height(10.dp))
        // 表頭
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text("", Modifier.weight(1.5f))
            if (b != null) Text(stringResource(R.string.tr_col_base), Modifier.weight(1f), color = RxColors.muted, fontSize = 11.sp, textAlign = TextAlign.End)
            Text(stringResource(R.string.tr_col_this), Modifier.weight(1f), color = RxColors.muted, fontSize = 11.sp, textAlign = TextAlign.End)
            if (b != null) Text(stringResource(R.string.tr_col_diff), Modifier.weight(0.9f), color = RxColors.muted, fontSize = 11.sp, textAlign = TextAlign.End)
        }
        fun rpmS(v: Double?) = v?.let { Fmt.grouped((kotlin.math.round(it / 10) * 10).toLong()) } ?: "—"

        Section(stringResource(R.string.tr_sec_cruise))
        val cruiseBands = (r.cruise.map { it.lo } + (b?.cruise?.map { it.lo } ?: emptyList())).distinct().sorted().filter { it in 30..90 }
        if (cruiseBands.isEmpty()) Hint(stringResource(R.string.tr_no_data))
        for (lo in cruiseBands) {
            val x = r.cruise.firstOrNull { it.lo == lo }?.rpm; val y = b?.cruise?.firstOrNull { it.lo == lo }?.rpm
            Line("$lo–${lo + 9} km/h", rpmS(y), rpmS(x), x, y, b != null, lowerBetter = true, unit = "")
        }
        Line(stringResource(R.string.tr_high, Fmt.grouped(RideTune.HIGH_RPM.toLong())), pct(b?.highShare), pct(r.highShare), r.highShare?.times(100), b?.highShare?.times(100), b != null, lowerBetter = true, unit = "%", dec = 0)

        Section(stringResource(R.string.tr_sec_wot))
        Line(stringResource(R.string.tr_settle), rpmS(b?.wotSettle), rpmS(r.wotSettle), r.wotSettle, b?.wotSettle, b != null, lowerBetter = true, unit = "")
        Line(stringResource(R.string.tr_top), rpmS(b?.wotTop), rpmS(r.wotTop), r.wotTop, b?.wotTop, b != null, lowerBetter = null, unit = "")
        Line(stringResource(R.string.tr_cut), cutS(b), cutS(r), r.cutSec.takeIf { r.wotSec > 0 }, b?.cutSec?.takeIf { b.wotSec > 0 }, b != null, lowerBetter = true, unit = "s", dec = 1)
        Line(stringResource(R.string.tr_accel, RideTune.ACC_LO, RideTune.ACC_HI), sec(b?.accelSec), sec(r.accelSec), r.accelSec, b?.accelSec, b != null, lowerBetter = true, unit = "s", dec = 1)
        val wotBands = (r.wot.map { it.lo } + (b?.wot?.map { it.lo } ?: emptyList())).distinct().sorted().filter { it >= 40 }
        for (lo in wotBands) {
            val x = r.wot.firstOrNull { it.lo == lo }?.rpm; val y = b?.wot?.firstOrNull { it.lo == lo }?.rpm
            Line(stringResource(R.string.tr_wot_at, lo, lo + 9), rpmS(y), rpmS(x), x, y, b != null, lowerBetter = true, unit = "", small = true)
        }
        if (r.wotSec < 1.0) Hint(stringResource(R.string.tr_no_wot))

        Section(stringResource(R.string.tr_sec_launch))
        Line(stringResource(R.string.tr_launches), b?.launches?.toString() ?: "—", r.launches.toString(), null, null, b != null, lowerBetter = null, unit = "")
        Line(stringResource(R.string.tr_dips), b?.takeIf { it.launches > 0 }?.launchDips?.toString() ?: "—", if (r.launches > 0) r.launchDips.toString() else "—",
            r.launchDips.toDouble().takeIf { r.launches > 0 }, b?.launchDips?.toDouble()?.takeIf { b.launches > 0 }, b != null, lowerBetter = true, unit = "", dec = 0)
        if (r.launches > 0 && r.launchDips >= 2) Hint(stringResource(R.string.tr_dips_warn), RxColors.danger)
        else Hint(stringResource(R.string.tr_dips_hint))

        Section(stringResource(R.string.tr_sec_idle))
        Line(stringResource(R.string.tr_idle), rpmS(b?.idleRpm), rpmS(r.idleRpm), r.idleRpm, b?.idleRpm, b != null, lowerBetter = null, unit = "")

        Spacer(Modifier.height(10.dp))
        Hint(stringResource(if (r.gps) R.string.tr_speed_gps else R.string.tr_speed_ecu))
        Hint(stringResource(R.string.tr_footer))
        Spacer(Modifier.height(24.dp))
    }
}

private fun pct(v: Double?) = v?.let { Fmt.fixed(it * 100, 0) + "%" } ?: "—"
private fun sec(v: Double?) = v?.let { Fmt.fixed(it, 1) + " s" } ?: "—"
private fun cutS(r: RideTune.Report?) = when {
    r == null || r.wotSec <= 0 -> "—"
    r.cutEpisodes == 0 -> "0"
    else -> Strings.get(R.string.tr_cut_value, Fmt.fixed(r.cutSec, 1), r.cutCount)
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        androidx.compose.foundation.layout.Box(Modifier.width(4.dp).height(16.dp).background(Yz.rose, SlantShape))
        Spacer(Modifier.width(8.dp))
        Text(title, fontWeight = FontWeight.Black, fontSize = 14.sp, color = RxColors.text)
    }
    androidx.compose.foundation.layout.Box(Modifier.padding(top = 5.dp, bottom = 3.dp).fillMaxWidth().height(1.dp).background(RxColors.line))
}

/** 一格重點數字：大字、跟對照比的差（好＝綠、差＝紅）、底下一條細量條（有給 [bar] 才畫，0–1）。[hot]＝數字用警示色。 */
@Composable
private fun Kpi(modifier: Modifier, label: String, mine: Double?, base: Double?, unit: String, lowerBetter: Boolean, dec: Int = 0, bar: Double? = null, hot: Boolean = false) {
    val shape = androidx.compose.foundation.shape.CutCornerShape(bottomEnd = 12.dp)
    Column(modifier.background(RxColors.card, shape).border(1.dp, if (hot) Yz.rose else RxColors.line, shape).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(label, color = RxColors.muted, fontSize = 11.sp, maxLines = 1)
        Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
            val shown = when { mine == null -> "—"; dec == 0 -> Fmt.grouped((kotlin.math.round(mine / 10) * 10).toLong()); else -> Fmt.fixed(mine, dec) }
            Text(shown, fontFamily = Digits, fontWeight = FontWeight.ExtraBold, fontSize = 28.sp, lineHeight = 30.sp, color = if (hot) Yz.rose else RxColors.text)
            Spacer(Modifier.width(4.dp))
            Text(unit, color = RxColors.muted, fontSize = 11.sp, modifier = Modifier.padding(bottom = 4.dp))
        }
        val d = if (mine != null && base != null) mine - base else null
        val meaningful = d != null && kotlin.math.abs(d) >= (if (dec == 0) 50.0 else 0.05)
        Text(
            when { d == null -> " "; !meaningful -> "＝"; else -> (if (d > 0) "▲ +" else "▼ ") + (if (dec == 0) Fmt.grouped((kotlin.math.round(d / 10) * 10).toLong()) else Fmt.fixed(d, dec)) },
            fontFamily = Digits, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            color = if (!meaningful) RxColors.muted else if ((d!! < 0) == lowerBetter) GOOD else RxColors.danger,
        )
        if (bar != null) {
            Spacer(Modifier.height(4.dp))
            androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                val n = 22; val gap = 2f; val w = (size.width - gap * (n - 1)) / n
                val on = (bar.coerceIn(0.0, 1.0) * n).toInt()
                // 一格一格的轉速條（賽車儀表那種）：後面 3 格是紅區
                for (k in 0 until n) drawRect(
                    if (k < on) (if (k >= n - 3) Color(0xFFE53935) else if (k >= n - 6) Color(0xFFFFB300) else GOOD) else RxColors.line,
                    androidx.compose.ui.geometry.Offset(k * (w + gap), 0f), androidx.compose.ui.geometry.Size(w, size.height))
            }
        }
    }
}

private val GOOD = Color(0xFF2E9E4F)

@Composable
private fun Hint(text: String, color: Color = RxColors.muted) = Text(text, color = color, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp))

/** 一列：名稱／對照／這趟／差。[lowerBetter]：null＝沒有好壞方向（差只顯示數字）。 */
@Composable
private fun Line(label: String, baseText: String, mineText: String, mine: Double?, base: Double?, compare: Boolean, lowerBetter: Boolean?, unit: String, dec: Int = 0, small: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = if (small) 2.dp else 5.dp)) {
        Text(label, Modifier.weight(1.5f), fontSize = if (small) 12.sp else 13.sp, color = if (small) RxColors.muted else RxColors.text)
        if (compare) Text(baseText, Modifier.weight(1f), fontFamily = Digits, fontSize = if (small) 12.sp else 14.sp, color = RxColors.muted, textAlign = TextAlign.End)
        Text(mineText, Modifier.weight(1f), fontFamily = Digits, fontSize = if (small) 12.sp else 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End)
        if (compare) {
            val d = if (mine != null && base != null) mine - base else null
            val shown = if (d == null) "" else (if (d > 0) "+" else "") + (if (dec == 0 && unit.isEmpty()) Fmt.grouped((kotlin.math.round(d / 10) * 10).toLong()) else Fmt.fixed(d, dec)) + unit.let { if (it == "%" || it == "s") it else "" }
            // 差太小（轉速 ±50 內、其他 ±0.05 內）不上色
            val meaningful = d != null && kotlin.math.abs(d) >= (if (dec == 0 && unit.isEmpty()) 50.0 else 0.05)
            val color = if (!meaningful || lowerBetter == null) RxColors.muted else if ((d!! < 0) == lowerBetter) GOOD else RxColors.danger
            Text(shown, Modifier.weight(0.9f), fontFamily = Digits, fontSize = if (small) 11.sp else 13.sp, color = color, textAlign = TextAlign.End)
        }
    }
}
