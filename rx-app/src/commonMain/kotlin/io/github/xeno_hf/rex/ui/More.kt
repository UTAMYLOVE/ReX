package io.github.xeno_hf.rex.ui

import io.github.xeno_hf.rex.res.R
import io.github.xeno_hf.rex.Repo
import rx.protocol.hex

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rx.protocol.RxRaw
import rx.protocol.toHex

private enum class Sub(val label: Int) { Malf(R.string.more_malf), Diag(R.string.more_diag), Settings(R.string.more_settings) }

@Composable
fun MoreScreen() {
    var sub by rememberSaveable { mutableStateOf(Sub.Malf) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        androidx.compose.foundation.layout.FlowRow {
            Sub.entries.forEach { s -> FilterChip(selected = sub == s, onClick = { sub = s }, label = { Text(stringResource(s.label)) }, modifier = Modifier.padding(end = 6.dp)) }
        }
        when (sub) {
            Sub.Malf -> MalfPane()
            Sub.Diag -> DiagPane()
            Sub.Settings -> SettingsPane()
        }
    }
}

@Composable
private fun MalfPane() {
    val repo = LocalRepo.current
    val live by repo.live.collectAsState()
    val seen by repo.malfSeen.collectAsState()
    val l = live
    val active = l?.layout?.activeMalfunctions(l.raw).orEmpty()
    val flags = l?.layout?.activeMalfFlags(l.raw).orEmpty()
    Column(Modifier.verticalScroll(rememberScrollState())) {
        SectionTitle(stringResource(R.string.malf_now))
        if (l == null) Text(stringResource(R.string.not_connected), color = RxColors.muted)
        else if (active.isEmpty()) Text(stringResource(R.string.malf_none), color = RxColors.accent)
        else active.forEach { d -> MalfRow(d.name, RxColors.danger) }
        Spacer(Modifier.height(12.dp))
        SectionTitle(stringResource(R.string.malf_seen, seen.size))
        if (seen.isEmpty()) Text("—", color = RxColors.muted)
        seen.entries.sortedBy { it.value }.forEach { (n, t) -> MalfRow(stringResource(R.string.malf_first, n, rx.session.WallClock.format(t, "HH:mm:ss")), RxColors.warn) }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.malf_hint), color = RxColors.muted, fontSize = 12.sp)
        // 名字裡有 Malf 但不是故障碼的位元（Malf_On、MILReq、…KeyOn_old、沒名字的 bitN）：照實列出，不當故障
        if (flags.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            SectionTitle(stringResource(R.string.malf_flags, flags.size))
            flags.forEach { d -> Text(d.name, color = RxColors.muted, modifier = Modifier.padding(vertical = 2.dp)) }
            Text(stringResource(R.string.malf_flags_hint), color = RxColors.muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun MalfRow(text: String, color: androidx.compose.ui.graphics.Color) {
    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Badge("●", color); Spacer(Modifier.padding(4.dp)); Text(text)
    }
}

@Composable
private fun DiagPane() {
    val repo = LocalRepo.current
    val tick by repo.tick.collectAsState()
    val state by repo.state.collectAsState()
    val events by repo.events.collectAsState()
    val s = repo.session
    val frames = remember(tick) { repo.recentFrames() }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        SectionTitle(stringResource(R.string.diag_connection))
        Mono("State  $state")
        if (s != null) {
            val st = s.stats
            val plat by s.platform.collectAsState()
            Mono("ECU  ${plat?.label ?: "unknown"} (node 0x${s.node.hex(2)})")
            Mono("Frames  RX ${st.rxFrames} / TX ${st.txFrames}")
            Mono("Parser  ${st.parser}")
            Mono("Rounds  ok ${st.rounds} / partial ${st.incompleteRounds} | ${rx.protocol.Fmt.fixed(st.roundHz, 2)} Hz")
            Mono("Table  ${s.table.entries.size} ch ${s.table.payloadLength} B ${s.table.fragmentsPerRound} frag/round")
            Mono("Rearm ${st.rearms} | Reconnect ${st.reconnects} | No ACK ${st.ackMisses}")
            Mono("Login  ${st.lastLogin ?: "-"}")
            Mono("Write gate refused  ${s.gate.refusals}", if (s.gate.refusals > 0) RxColors.danger else RxColors.text)
        }
        if (s != null) OdReadPanel(s)
        val uplink by repo.uplink.collectAsState()
        uplink?.let { u ->
            SectionTitle(stringResource(R.string.set_sync))
            Mono("${stringResource(if (u.connected) R.string.diag_sync_on else R.string.diag_sync_off)}  ${repo.uplinkAddr}", if (u.connected) RxColors.accent else RxColors.warn)
            Mono("Sent ${u.sent} | Dropped ${u.dropped} | Reconnect ${u.reconnects}", if (u.dropped > 0) RxColors.warn else RxColors.text)
            u.lastError?.let { Mono("Error  $it", RxColors.muted, 11) }
        }
        SectionTitle(stringResource(R.string.diag_frames))
        frames.takeLast(30).reversed().forEach { (_, dir, f) ->
            Mono("${if (dir == RxRaw.DIR_TX) "→" else "←"} ${f.canId.hex(3)}  ${f.data.toHex()}", if (dir == RxRaw.DIR_TX) RxColors.warn else RxColors.muted, 11)
        }
        SectionTitle(stringResource(R.string.diag_events))
        events.takeLast(80).reversed().forEach { Mono(it, RxColors.muted, 11) }
        Spacer(Modifier.height(16.dp))
    }
}

/** ECU 物件字典讀取（SDO upload，唯讀；只在按下時送）。 */
@Composable
private fun OdReadPanel(s: rx.session.Session) {
    val scope = rememberCoroutineScope()
    var idx by rememberSaveable { mutableStateOf("1008") }
    var sub by rememberSaveable { mutableStateOf("0") }
    var block by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    val results = remember { mutableStateListOf<Pair<String, androidx.compose.ui.graphics.Color>>() }
    fun read(i: Int, sb: Int, blk: Boolean = block) {
        if (busy) return
        busy = true
        scope.launch {
            val r = s.readObject(i, sb, blk)
            val head = "0x${i.hex(4)}/$sb"
            results.add(0, r.fold(
                { (d, note) ->
                    val ascii = CharArray(d.size) { k -> d[k].toInt().let { c -> if (c in 32..126) c.toChar() else '·' } }.concatToString()
                    "$head  ${d.size}B $note\n${d.take(64).toByteArray().toHex()}${if (d.size > 64) "…" else ""}\n> ${ascii.take(64)}" to RxColors.accent
                },
                { e -> "$head  ${e.message}" to RxColors.warn },
            ))
            busy = false
        }
    }
    SectionTitle(stringResource(R.string.diag_od_read))
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(idx, { idx = it.trim() }, label = { Text("index（hex）") }, singleLine = true, modifier = Modifier.weight(1f))
        Spacer(Modifier.padding(3.dp))
        OutlinedTextField(sub, { sub = it.trim() }, label = { Text("sub") }, singleLine = true, modifier = Modifier.weight(0.5f))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = block, onClick = { block = !block }, label = { Text(stringResource(if (block) R.string.diag_block else R.string.diag_normal)) })
        Spacer(Modifier.padding(4.dp))
        OutlinedButton(enabled = !busy, onClick = {
            val i = idx.removePrefix("0x").toIntOrNull(16); val sb = sub.toIntOrNull()
            if (i != null && sb != null && i in 0..0xFFFF && sb in 0..255) read(i, sb)
        }) { Text(stringResource(if (busy) R.string.diag_reading else R.string.diag_read)) }
    }
    androidx.compose.foundation.layout.FlowRow {
        listOf(stringResource(R.string.diag_dev_name) to 0x1008, stringResource(R.string.diag_hw) to 0x1009, stringResource(R.string.diag_sw) to 0x100A).forEach { (n, i) ->
            OutlinedButton(enabled = !busy, onClick = { read(i, 0) }, modifier = Modifier.padding(end = 4.dp)) { Text(n, fontSize = 12.sp) }
        }
    }
    results.take(12).forEach { (t, c) -> Mono(t, c, 11) }
}

@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SettingsPane() {
    val repo = LocalRepo.current
    val reg by repo.registry.collectAsState()
    var keep by remember { mutableStateOf(repo.keepScreenOn) }
    val theme by repo.theme.collectAsState()
    Column(Modifier.verticalScroll(rememberScrollState())) {
        SectionTitle(stringResource(R.string.set_look))
        androidx.compose.foundation.layout.FlowRow {
            ThemeChoice.entries.forEach { t ->
                FilterChip(selected = theme == t, onClick = { repo.setTheme(t) }, label = { Text(stringResource(t.label)) }, modifier = Modifier.padding(end = 6.dp))
            }
        }
        Text(stringResource(R.string.set_look_hint), color = RxColors.muted, fontSize = 12.sp)
        SectionTitle(stringResource(R.string.set_dash))
        val rpmMax by repo.rpmMax.collectAsState()
        val showGear by repo.showGear.collectAsState()
        Text(stringResource(R.string.set_rpm_max))
        androidx.compose.foundation.layout.FlowRow {
            io.github.xeno_hf.rex.Repo.RPM_MAXES.forEach { k ->
                FilterChip(selected = rpmMax == k, onClick = { repo.setRpmMax(k) }, label = { Text("${k}K") }, modifier = Modifier.padding(end = 6.dp))
            }
        }
        SwitchRow(stringResource(R.string.set_show_gear), showGear) { repo.setShowGear(it) }
        SwitchRow(stringResource(R.string.set_keep_screen), keep) { keep = it; repo.keepScreenOn = it }
        SectionTitle(stringResource(R.string.set_gps))
        val gpsOn by repo.gpsEnabled.collectAsState()
        val gpsSpeed by repo.speedFromGps.collectAsState()
        val askLoc = rememberLocationPermission { repo.setGpsEnabled(repo.gps.hasPermission()) }
        SwitchRow(stringResource(R.string.set_gps_enable), gpsOn) { on ->
            if (on && !repo.gps.hasPermission()) askLoc() else repo.setGpsEnabled(on)
        }
        Text(stringResource(R.string.set_gps_hint), color = RxColors.muted, fontSize = 12.sp)
        if (gpsOn) SwitchRow(stringResource(R.string.set_gps_speed), gpsSpeed) { repo.setSpeedFromGps(it) }
        SectionTitle(stringResource(R.string.set_background))
        val autoRec by repo.autoRecord.collectAsState()
        SwitchRow(stringResource(R.string.set_auto_record), autoRec) { repo.setAutoRecord(it) }
        var afterClose by remember { mutableStateOf(repo.runAfterClose) }
        var idle by remember { mutableStateOf(repo.idleStopMinutes) }
        if (repo.platform.supportsRunAfterClose) {
            SwitchRow(stringResource(R.string.set_run_after_close), afterClose) { afterClose = it; repo.runAfterClose = it }
            Text(stringResource(R.string.set_run_after_close_hint), color = RxColors.muted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.set_idle_stop))
        androidx.compose.foundation.layout.FlowRow {
            listOf(5, 10, 30, 0).map { it to if (it == 0) stringResource(R.string.set_never) else stringResource(R.string.set_minutes, it) }.forEach { (m, l) ->
                FilterChip(selected = idle == m, onClick = { idle = m; repo.idleStopMinutes = m }, label = { Text(l) }, modifier = Modifier.padding(end = 6.dp))
            }
        }
        if (repo.platform.supportsUplink) SyncSettings()
        PasswordSettings()
        SectionTitle(stringResource(R.string.set_vehicle))
        val builtin by repo.builtinKey.collectAsState()
        val importErr by repo.registryError.collectAsState()
        val scope = rememberCoroutineScope()
        var importing by remember { mutableStateOf(false) }
        val pick = rememberFilePicker { _, bytes -> scope.launch { importing = true; repo.importControlFile(bytes); importing = false } }
        val n = reg?.channels?.size ?: 0
        Text(
            builtin?.let { k -> stringResource(R.string.set_vehicle_builtin, rx.protocol.EcuPlatform.entries.filter { it.controlFile == k }.joinToString(" / ") { it.label }, n) }
                ?: stringResource(R.string.set_vehicle_count, n),
            color = RxColors.muted, fontSize = 13.sp,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !importing, onClick = { pick() }) {
                Text(stringResource(if (builtin != null) R.string.set_vehicle_import else R.string.set_reimport))
            }
            if (builtin == null) OutlinedButton(onClick = { repo.clearRegistry() }) { Text(stringResource(R.string.set_vehicle_use_builtin)) }
        }
        importErr?.let { Text(it, color = RxColors.danger, fontSize = 12.sp) }
        SectionTitle(stringResource(R.string.set_about))
        Text("ReX ${repo.platform.appVersion}", color = RxColors.muted)
        Text(stringResource(R.string.set_about_readonly), color = RxColors.muted, fontSize = 12.sp)
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * ECU 調校密碼：連上並登入後才能改。仍是出廠預設時提醒；改之前在對話框講清楚保存時機、忘記的後果與風險。
 */
@Composable
internal fun PasswordSettings(title: Boolean = true) {
    val repo = LocalRepo.current
    val loggedIn by repo.ecuLoggedIn.collectAsState()
    val isDefault by repo.ecuPasswordIsDefault.collectAsState()
    val target by repo.target.collectAsState()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    // 開確認框那一刻的連線：按確認時還要是這一條（中間斷過線、換了 ECU 就不送）
    var ticket by remember { mutableStateOf<io.github.xeno_hf.rex.Repo.PasswordTicket?>(null) }
    val outcome by repo.passwordOutcome.collectAsState()
    if (title) SectionTitle(stringResource(R.string.set_password))
    val usable = loggedIn && target is io.github.xeno_hf.rex.Target.Ecu
    if (!usable) Text(stringResource(R.string.set_password_offline), color = RxColors.muted, fontSize = 13.sp)
    else {
        Text(stringResource(if (isDefault) R.string.set_password_default else R.string.set_password_custom),
            color = if (isDefault) RxColors.warn else RxColors.muted, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { repo.passwordOutcome.value = null; ticket = repo.passwordTicket(); open = true }) { Text(stringResource(R.string.set_password_change)) }
    }
    when (val o = outcome) {
        null -> Unit
        is io.github.xeno_hf.rex.Repo.PasswordOutcome.Changed ->
            if (o.saved) Text(stringResource(R.string.pw_done), color = RxColors.accent, fontSize = 12.sp)
            else Text(stringResource(R.string.pw_done_unsaved), color = RxColors.danger, fontSize = 12.sp)
        is io.github.xeno_hf.rex.Repo.PasswordOutcome.NotChanged -> Text(stringResource(R.string.pw_failed).replace("%s", o.reason), color = RxColors.danger, fontSize = 12.sp)
        is io.github.xeno_hf.rex.Repo.PasswordOutcome.Unknown -> Text(stringResource(R.string.pw_unknown), color = RxColors.danger, fontSize = 12.sp)
    }
    if (open) {
        var a by remember { mutableStateOf("") }
        var b by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        val digits = Regex("[0-9]{6}")
        val problem = when {
            !digits.matches(a) || !digits.matches(b) -> null
            a != b -> stringResource(R.string.pw_mismatch)
            else -> null
        }
        val ready = digits.matches(a) && a == b && !busy
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!busy) open = false },
            title = { Text(stringResource(R.string.set_password_change)) },
            text = {
                Column {
                    val kb = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword)
                    val hide = androidx.compose.ui.text.input.PasswordVisualTransformation()
                    OutlinedTextField(a, { a = it.filter(Char::isDigit).take(6) }, label = { Text(stringResource(R.string.pw_new)) },
                        singleLine = true, keyboardOptions = kb, visualTransformation = hide, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(b, { b = it.filter(Char::isDigit).take(6) }, label = { Text(stringResource(R.string.pw_repeat)) },
                        singleLine = true, keyboardOptions = kb, visualTransformation = hide, modifier = Modifier.fillMaxWidth())
                    problem?.let { Text(it, color = RxColors.danger, fontSize = 12.sp) }
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.pw_notes), color = RxColors.muted, fontSize = 12.sp)
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(enabled = ready, onClick = {
                    busy = true
                    val new = a.toInt()
                    // 結果由 Repo 記著、上面顯示（[io.github.xeno_hf.rex.Repo.passwordOutcome]）；送出後離開這一頁也照樣做完
                    scope.launch {
                        try { repo.changeEcuPassword(new, ticket) } finally { busy = false; open = false }
                    }
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { androidx.compose.material3.TextButton(enabled = !busy, onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** 「同步到電腦」：跟 XenoBrex 配對、連線時送即時資料、同步錄製與油圖定義。 */
@Composable
internal fun SyncSettings(title: Boolean = true) {
    val repo = LocalRepo.current
    val scope = rememberCoroutineScope()
    if (title) SectionTitle(stringResource(R.string.set_sync))
    // 沒有區網權限時，配對和同步改成要權限，不去開 socket
    val lan = rememberLocalNetworkAccess()
    LocalNetworkNotice(lan)
    var addr by remember { mutableStateOf(repo.uplinkAddr) }
    OutlinedTextField(
        addr, { addr = it; repo.uplinkAddr = it }, label = { Text(stringResource(R.string.set_sync_addr)) },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(6.dp))
    val pc by repo.syncComputer.collectAsState()
    var pairErr by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf(false) }
    val computer = pc
    if (computer == null) {
        Text(stringResource(R.string.sync_unpaired), color = RxColors.muted, fontSize = 12.sp)
        var code by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // 電腦顯示 XXXX-XXXX-XXXX-XXXX：連字號、空白可打可不打，也可以整段貼上
            OutlinedTextField(code, { code = it.uppercase().take(rx.session.SyncCode.LENGTH + 8) }, label = { Text(stringResource(R.string.sync_code)) }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedButton(enabled = !pairing && rx.session.SyncCode.complete(code), onClick = {
                if (!lan.granted) { lan.request(); return@OutlinedButton }
                scope.launch { pairing = true; pairErr = repo.pairWithComputer(rx.session.SyncCode.normalize(code)); pairing = false; if (pairErr == null) code = "" }
            }) { Text(stringResource(if (pairing) R.string.sync_pairing else R.string.sync_pair)) }
        }
        pairErr?.let { Text(syncReason(it), color = RxColors.danger, fontSize = 12.sp) }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sync_paired, computer.name), color = RxColors.accent, fontSize = 13.sp, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { repo.unpairComputer() }) { Text(stringResource(R.string.sync_unpair)) }
        }
    }
    var link by remember { mutableStateOf(repo.uplinkEnabled) }
    SwitchRow(stringResource(R.string.set_sync_enable), link) { link = it; repo.uplinkEnabled = it }
    if (computer != null) {
        val st by repo.syncStatus.collectAsState()
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = st !is Repo.SyncStatus.Running, onClick = { if (lan.granted) repo.syncNow() else lan.request() }) { Text(stringResource(R.string.sync_now)) }
            Text(
                when (val x = st) {
                    is Repo.SyncStatus.Running -> stringResource(R.string.sync_running, x.done, x.total)
                    is Repo.SyncStatus.Done -> stringResource(R.string.sync_done, x.outcome.uploaded.size, x.outcome.alreadyThere) +
                        (if (x.outcome.failed.isNotEmpty()) "  " + stringResource(R.string.sync_failed_n, x.outcome.failed.size) else "") +
                        (if (x.defsSaved) "  " + stringResource(R.string.sync_defs_ok) else x.outcome.defsError?.let { "  " + stringResource(R.string.sync_defs_none, it) } ?: "") +
                        (if (x.tunePackSaved) "  " + stringResource(R.string.sync_tunepack_ok) else x.outcome.tunePackError?.let { "  " + stringResource(R.string.sync_tunepack_none, tunePackReason(it, x.outcome.tunePackErrorLocal)) } ?: "")
                    is Repo.SyncStatus.Failed -> syncReason(x.reason)
                    else -> stringResource(R.string.sync_hint)
                },
                color = if (st is Repo.SyncStatus.Failed) RxColors.danger else RxColors.muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 調校包要不到的原因：本機判斷的（[local]）換成說明，XB 送來的照原文。 */
@Composable
internal fun tunePackReason(reason: String, local: Boolean): String = if (!local) reason else when (reason) {
    "connection-lost" -> stringResource(R.string.sync_err_lost)
    "closed-on-tune-pack" -> stringResource(R.string.sync_tunepack_closed)
    else -> reason
}

@Composable
internal fun syncReason(reason: String): String = when (reason) {
    "no-pairing" -> stringResource(R.string.sync_err_no_pairing)
    "bad-code" -> stringResource(R.string.sync_err_bad_code)
    "unknown-device", "auth" -> stringResource(R.string.sync_err_forgotten)
    "different-computer" -> stringResource(R.string.sync_err_other_pc)
    "unreachable" -> stringResource(R.string.sync_err_unreachable)
    "bad-reply" -> stringResource(R.string.sync_err_bad_reply)
    "connection-lost" -> stringResource(R.string.sync_err_lost)
    "no-lan" -> stringResource(R.string.lan_needed)
    else -> stringResource(R.string.sync_err_other, reason)
}
