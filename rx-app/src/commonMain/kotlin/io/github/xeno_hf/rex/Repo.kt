package io.github.xeno_hf.rex

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import rx.defs.BuiltinDefs
import rx.defs.ChannelRegistry
import rx.defs.Loga
import rx.session.DecodedLayout
import io.github.xeno_hf.rex.ui.DerivedChannels

import rx.protocol.Frame

import rx.session.LogReplayTransport
import rx.session.LogaValueSource
import rx.session.Presets
import rx.session.Recorder
import rx.protocol.DashFn
import rx.session.Session
import rx.session.SessionListener
import rx.session.SessionState
import rx.session.UplinkLink
import rx.session.WallClock
import io.github.xeno_hf.rex.Fs.nameWithoutExtension
import io.github.xeno_hf.rex.res.R
import io.github.xeno_hf.rex.ui.Strings
import io.github.xeno_hf.rex.ui.ThemeChoice
import io.github.xeno_hf.rex.ui.Ch
import io.github.xeno_hf.rex.ui.MonField
import io.github.xeno_hf.rex.ui.MonStyle
import io.github.xeno_hf.rex.ui.RideStats
import io.github.xeno_hf.rex.ui.findingString
import io.github.xeno_hf.rex.ui.metricString
import rx.session.EngineHealth
import rx.session.HealthStore
import rx.session.MapWatch
import rx.session.RevFlash

/** 一輪即時資料。 */
class Live(val layout: DecodedLayout, val raw: LongArray, val tNanos: Long, val seq: Long) {
    fun v(absid: Int): Double? = layout.physical(absid, raw)
    /** 依通道名稱取值（各平台的 absid 不一樣的通道用這個）。 */
    fun byName(name: String): Double? = layout.registry.byName[name]?.absid?.let { v(it) }
}

/** 環形緩衝：示波器用（最近 [capacity] 輪）。 */
class History(val capacity: Int = 1200) {
    private val lock = SynchronizedObject()
    private val t = LongArray(capacity)
    private val rows = arrayOfNulls<LongArray>(capacity)
    private var head = 0
    var size = 0; private set

    fun add(tn: Long, raw: LongArray) = synchronized(lock) {
        t[head] = tn; rows[head] = raw; head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() = synchronized(lock) { size = 0; head = 0 }

    /** 由舊到新回傳 (t, raw)。 */
    fun snapshot(): List<Pair<Long, LongArray>> = tail(size)

    /** 最近 [n] 輪，由舊到新。 */
    fun tail(n: Int): List<Pair<Long, LongArray>> = synchronized(lock) {
        val m = minOf(n, size)
        (0 until m).map { k -> val i = (head - m + k + capacity) % capacity; t[i] to rows[i]!! }
    }
}

sealed interface Target {
    data class Ecu(val host: String) : Target
    /** 體驗模式：離線重播使用者提供的騎乘紀錄。 */
    data class Demo(val log: Path? = null) : Target
}

/** 檔案位置（ControlFile 快取）。 */
private val Platform.controlDir get() = Path(filesDir, "controlfile")
private val Platform.xmlCache get() = Path(controlDir, "ControlFile_S3.xml")
/** 解析後的精簡版（[ChannelRegistry.toCompact]），啟動時優先讀。 */
private val Platform.compactCache get() = Path(controlDir, "channels.rxdef")

/** 連線綁網路（Android 專用；iOS 不顯示）。 */
enum class BindMode { AUTO, WIFI, NONE }

/** 全 App 單例狀態（Android：Application 持有；iOS：App 啟動時建立）。 */
/** aRacer ECU 出廠預設密碼（XTune 沒存過密碼時用的值）。 */
const val DEFAULT_ECU_PASSWORD = 888888

class Repo(val platform: Platform) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs = platform.kv
    // 夜櫻：舊設定一次性調成固定值（要在下面各設定讀 prefs 之前跑）
    init { Yozakura.migrate(prefs); Yozakura.migrate2(prefs); Yozakura.migrate3(prefs) }
    val secrets get() = platform.secrets

    val registry = MutableStateFlow<ChannelRegistry?>(null)
    /** 用內建定義時＝平台代號（S3、X2…）；用使用者匯入的 XML 時為 null。 */
    val builtinKey = MutableStateFlow<String?>(null)
    val registryError = MutableStateFlow<String?>(null)
    /** 啟動時正在讀快取的定義檔（7 MB XML 要幾秒）；讀完前不能顯示匯入頁，否則像是「重裝後要重匯」。 */
    val registryLoading = MutableStateFlow(false)
    val state = MutableStateFlow<SessionState>(SessionState.Idle)
    val live = MutableStateFlow<Live?>(null)
    val target = MutableStateFlow<Target?>(null)
    val recording = MutableStateFlow<Recorder?>(null)
    /** 正在錄的那筆到目前為止的標記（收檔後從 events.jsonl 讀）。 */
    val liveMarks = MutableStateFlow<List<Recorder.Mark>>(emptyList())
    val events = MutableStateFlow<List<String>>(emptyList())
    /** 本次連線出現過的故障碼：名稱 → 首次出現時間。 */
    val malfSeen = MutableStateFlow<Map<String, Long>>(emptyMap())
    val history = History()
    /** 最近幀（診斷頁），只存物件，顯示時才格式化。 */
    private val recentFrames = ArrayDeque<Triple<Long, Int, Frame>>()
    private val framesLock = SynchronizedObject()
    val tick = MutableStateFlow(0L) // 診斷頁刷新用

    /** 分享用副本的位置；[Platform.cacheDir] 底下，Android 的 FileProvider 只開放這裡。 */
    val shareDir: Path get() = Path(platform.cacheDir, "share")

    init {
        // 上次分享留下的副本（含舊版放在 filesDir/share 的）在啟動時清掉；分享當下不清，接收端可能還在讀
        scope.launch { runCatching { Fs.delete(shareDir); Fs.delete(Path(platform.filesDir, "share")) } }
    }

    var session: Session? = null; private set
    private var stateJob: Job? = null
    private var idleJob: Job? = null
    private var seq = 0L

    /** 預留的體驗紀錄來源；本版不附範例紀錄。 */
    val hasBuiltinDemo: Boolean by lazy { runCatching { platform.builtinDemoLoga() != null }.getOrDefault(false) }

    /** 使用者匯入的騎乘紀錄（從 XTune 分享或選檔），體驗模式用。 */
    val demoLogsDir: Path get() = Fs.mkdirs(Path(platform.filesDir, "demo_logs"))
    val demoLogs = MutableStateFlow(listDemoLogs())
    private fun listDemoLogs(): List<Path> = Fs.list(demoLogsDir).filter { it.name.endsWith(".loga") }.sortedByDescending { it.name }

    /** ReX 自己錄的紀錄（sessions/<資料夾>/decoded.loga），體驗模式可以直接重播。 */
    fun ownRecordings(): List<Path> = Fs.list(sessionsRoot).mapNotNull { d -> Path(d, "decoded.loga").takeIf { Fs.size(it) > 0 && !d.name.startsWith("DEMO") } }
        .sortedByDescending { it.parent!!.name }

    /** 匯入一份 loga：可以是 XTune 分享的 zip（內含一個 .loga），也可以是 .loga 本身。 */
    fun importDemoLog(fileName: String?, bytes: ByteArray, done: (String) -> Unit) = scope.launch(Dispatchers.Default) {
        val msg = runCatching {
            val (name, data) = if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
                platform.unzipFirst(bytes) { it.endsWith(".loga", true) }?.let { (n, d) -> n.substringAfterLast('/') to d }
                    ?: error(Strings.get(R.string.err_zip_no_loga))
            } else {
                (fileName ?: "ride_${WallClock.nowMs()}.loga") to bytes
            }
            require(data.decodeToString(0, minOf(data.size, 64)).contains("aRacer")) { Strings.get(R.string.err_not_loga) }
            Loga.parse(data) // 解析得了才收
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.endsWith(".loga", true)) it else "$it.loga" }
            Fs.writeBytes(Path(demoLogsDir, safe), data)
            demoLogs.value = listDemoLogs()
            Strings.get(R.string.demo_added, safe)
        }.getOrElse { Strings.get(R.string.demo_import_failed, it.message ?: "") }
        log(msg)
        done(msg)
    }

    /** 夜櫻：把外部 log 存到重播資料夾（同 [importDemoLog]，但回傳存好的檔案），給「數據」頁的重播用。 */
    suspend fun saveForReplay(fileName: String?, bytes: ByteArray): Path = withContext(Dispatchers.Default) {
        val (name, data) = if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            platform.unzipFirst(bytes) { it.endsWith(".loga", true) }?.let { (n, d) -> n.substringAfterLast('/') to d }
                ?: error(Strings.get(R.string.err_zip_no_loga))
        } else (fileName ?: "ride_${WallClock.nowMs()}.loga") to bytes
        require(data.decodeToString(0, minOf(data.size, 64)).contains("aRacer")) { Strings.get(R.string.err_not_loga) }
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.endsWith(".loga", true)) it else "$it.loga" }
        val p = Path(demoLogsDir, safe)
        Fs.writeBytes(p, data)
        demoLogs.value = listDemoLogs()
        p
    }

    /** 夜櫻：重播一份 log（ReX 的體驗模式：儀表、通道、波形照紀錄重跑），並切到監控分頁。 */
    fun replay(log: Path) {
        connect(Target.Demo(log))
        openRequest.value = OPEN_MONITOR
    }

    fun deleteDemoLog(f: Path) { Fs.delete(f); demoLogs.value = listDemoLogs() }

    val sessionsRoot: Path get() = Fs.mkdirs(platform.sessionsRoot)

    // ---------------- 設定 ----------------
    var host: String
        get() = prefs.getString("host", "192.168.88.88")!!
        set(v) = prefs.putString("host", v)
    var presetId: String
        get() = prefs.getString("preset", Presets.ALL_CHANNELS.id)!!
        set(v) = prefs.putString("preset", v)
    /** ECU 熱點。有填就用 local-only 副連線加入，主 WiFi 保留上網＋同步。 */
    var ecuSsid: String
        get() = prefs.getString("ecuSsid", "")!!
        set(v) = prefs.putString("ecuSsid", v.trim())
    var ecuWifiPw: String
        get() = prefs.getString("ecuWifiPw", "")!!
        set(v) = prefs.putString("ecuWifiPw", v)
    var bind: BindMode
        get() = runCatching { BindMode.valueOf(prefs.getString("bind", "AUTO")!!) }.getOrDefault(BindMode.AUTO)
        set(v) = prefs.putString("bind", v.name)
    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keepScreenOn", true)
        set(v) = prefs.putBoolean("keepScreenOn", v)
    /** 從最近使用的 App 清單滑掉 ReX 後，是否繼續在背景連線。預設不繼續（關掉就是關掉）。 */
    var runAfterClose: Boolean
        get() = prefs.getBoolean("runAfterClose", false)
        set(v) = prefs.putBoolean("runAfterClose", v)
    /** 收不到資料多久自動斷線（分鐘，0＝不自動斷）。 */
    var idleStopMinutes: Int
        get() = prefs.getInt("idleStopMin", 0)
        set(v) = prefs.putInt("idleStopMin", v)

    // ---------------- 儀表選項（同 XTune 設定頁） ----------------
    /** 進階儀表轉速上限：10、12、16（×1000 rpm，XTune GaugeRpmMax 1／2／3）。 */
    val rpmMax = MutableStateFlow(prefs.getInt("rpmMax", 10).takeIf { it in RPM_MAXES } ?: 10)
    fun setRpmMax(v: Int) { rpmMax.value = v; prefs.putInt("rpmMax", v) }
    /** 進階儀表顯示檔位（XTune ShowGearNum，預設開）。 */
    val showGear = MutableStateFlow(prefs.getBoolean("showGear", true))
    fun setShowGear(v: Boolean) { showGear.value = v; prefs.putBoolean("showGear", v) }
    /** 連線就自動錄製（預設關）。 */
    val autoRecord = MutableStateFlow(prefs.getBoolean("autoRecord", AUTO_RECORD_DEFAULT))
    fun setAutoRecord(v: Boolean) { autoRecord.value = v; prefs.putBoolean("autoRecord", v) }
    /** 手機 GPS（XTune「Phone GPS」）：開了才定位，錄製時 loga 多四欄 Phone_GPS_*。 */
    val gps get() = platform.gps
    val gpsEnabled = MutableStateFlow(prefs.getBoolean("gps", true))
    fun setGpsEnabled(v: Boolean) {
        gpsEnabled.value = v; prefs.putBoolean("gps", v)
        if (session != null) platform.onSessionActive(true)
        if (v && session != null) gps.start() else if (!v) gps.stop()
    }
    /** 儀表時速改用手機 GPS（XTune 點時速切換；ECU 車速沒接或不準時用）。 */
    val speedFromGps = MutableStateFlow(prefs.getBoolean("speedFromGps", true))
    fun setSpeedFromGps(v: Boolean) { speedFromGps.value = v; prefs.putBoolean("speedFromGps", v) }
    /** 同步到電腦：連線時把資料即時轉送到 [uplinkAddr]（host:port）。 */
    var uplinkEnabled: Boolean
        get() = prefs.getBoolean("uplink", false)
        set(v) {
            // 連線中切換要馬上生效：開就開始送、關就停
            synchronized(uplinkLock) {
                if (v == uplinkEnabled) return
                prefs.putBoolean("uplink", v)
                replaceUplinkLocked(session)
            }
        }
    var uplinkAddr: String
        get() = prefs.getString("uplinkAddr", "")!!
        set(v) = prefs.putString("uplinkAddr", v.trim())
    var scopeChannels: List<Int>
        get() = prefs.getString("scope", "26,34,29,1433")!!.split(',').mapNotNull { it.toIntOrNull() }
        set(v) = prefs.putString("scope", v.joinToString(","))

    // ---------------- 外觀／儀表 ----------------
    val theme = MutableStateFlow(
        ThemeChoice.parse(prefs.getString("theme", null))
    )
    fun setTheme(t: ThemeChoice) { theme.value = t; prefs.putString("theme", t.name) }

    // ---------------- 監控畫面／懸浮小儀表 ----------------
    val monStyle = MutableStateFlow(MonStyle.parse(prefs.getString("monStyle", null)))
    fun setMonStyle(v: MonStyle) { monStyle.value = v; prefs.putString("monStyle", v.name) }
    /** 監控四格（三種錶盤風格共用一組）。 */
    val monTiles = MutableStateFlow(MonField.parse(prefs.getString(Yozakura.TILES_KEY, null), MonField.DEFAULT_TILES))
    fun setMonTile(index: Int, f: MonField) {
        val l = monTiles.value.toMutableList().also { it[index] = f }
        monTiles.value = l; prefs.putString(Yozakura.TILES_KEY, l.joinToString(",") { it.id })
    }
    /** D 風格的六格。 */
    val monSix = MutableStateFlow(MonField.parse(prefs.getString("monSix", null), MonField.DEFAULT_SIX).let { if (it.size == 6) it else MonField.DEFAULT_SIX })
    val monEight = MutableStateFlow(MonField.parse(prefs.getString("monEight", null), MonField.DEFAULT_EIGHT).let { if (it.size == 8) it else MonField.DEFAULT_EIGHT })
    fun setMonEight(index: Int, f: MonField) {
        val l = monEight.value.toMutableList().also { it[index] = f }
        monEight.value = l; prefs.putString("monEight", l.joinToString(",") { it.id })
    }
    val monDial = MutableStateFlow(MonField.parse(prefs.getString("monDial", null), MonField.DEFAULT_DIAL).let { if (it.size == 3) it else MonField.DEFAULT_DIAL })
    fun setMonDial(index: Int, f: MonField) {
        val l = monDial.value.toMutableList().also { it[index] = f }
        monDial.value = l; prefs.putString("monDial", l.joinToString(",") { it.id })
    }
    fun setMonSix(index: Int, f: MonField) {
        val l = monSix.value.toMutableList().also { it[index] = f }
        monSix.value = l; prefs.putString("monSix", l.joinToString(",") { it.id })
    }
    /** 懸浮小儀表側翼的三列。 */
    val overlayRows = MutableStateFlow(MonField.parse(prefs.getString("ovRows", null), MonField.DEFAULT_ROWS))
    fun setOverlayRow(index: Int, f: MonField) {
        val l = overlayRows.value.toMutableList().also { it[index] = f }
        overlayRows.value = l; prefs.putString("ovRows", l.joinToString(",") { it.id })
    }
    val overlayOn = MutableStateFlow(prefs.getBoolean("overlay", true))
    fun setOverlayOn(v: Boolean) { overlayOn.value = v; prefs.putBoolean("overlay", v) }
    /** 轉速條：紅線、全油門行為、要不要閃。 */
    val redline = MutableStateFlow(prefs.getInt("redline", 10_000))
    fun setRedline(v: Int) { redline.value = v; prefs.putInt("redline", v) }
    val wotMode = MutableStateFlow(runCatching { RevFlash.Wot.valueOf(prefs.getString("wotMode", "BURST3")!!) }.getOrDefault(RevFlash.Wot.BURST3))
    fun setWotMode(v: RevFlash.Wot) { wotMode.value = v; prefs.putString("wotMode", v.name) }
    val flashOn = MutableStateFlow(prefs.getBoolean("flashOn", true))
    fun setFlashOn(v: Boolean) { flashOn.value = v; prefs.putBoolean("flashOn", v) }
    /** 爆閃轉速；0＝還沒設，跟著紅線（紅線前 200）。 */
    val flashRpm = MutableStateFlow(prefs.getInt("flashRpm", 0))
    fun setFlashRpm(v: Int) { val x = v.coerceIn(3000, 12_000); flashRpm.value = x; prefs.putInt("flashRpm", x) }
    /** 調校保護（夜櫻）：自動調校鎖、保險絲（大幅修改）、騎車中禁止寫入。預設全開。 */
    val guardAutoTune = MutableStateFlow(prefs.getBoolean("guardAutoTune", true))
    fun setGuardAutoTune(v: Boolean) { guardAutoTune.value = v; prefs.putBoolean("guardAutoTune", v) }
    val guardFuse = MutableStateFlow(prefs.getBoolean("guardFuse", true))
    fun setGuardFuse(v: Boolean) { guardFuse.value = v; prefs.putBoolean("guardFuse", v) }
    val guardRiding = MutableStateFlow(prefs.getBoolean("guardRiding", true))
    fun setGuardRiding(v: Boolean) { guardRiding.value = v; prefs.putBoolean("guardRiding", v) }

    /** 熱車模式：引擎還沒熱時，把紅區和爆閃轉速暫時壓低。 */
    val warmMode = MutableStateFlow(prefs.getBoolean("warmMode", true))
    fun setWarmMode(v: Boolean) { warmMode.value = v; prefs.putBoolean("warmMode", v) }
    /**
     * 夜櫻儀表模式（舊手機固定在車上當副儀表）：全螢幕；插著電（發動）才螢幕常亮、亮度拉到最高，
     * 拔電（熄火）就讓螢幕照系統的時間自己關；再插電時把螢幕叫醒。Android 那邊做（MainActivity）。
     */
    val dashMode = MutableStateFlow(prefs.getBoolean("dashMode", false))
    fun setDashMode(v: Boolean) { dashMode.value = v; prefs.putBoolean("dashMode", v) }
    /** 先慢閃：比爆閃轉速低幾轉就開始慢閃；0＝關。 */
    val flashPre = MutableStateFlow(prefs.getInt("flashPre", 500))
    fun setFlashPre(v: Int) { flashPre.value = v; prefs.putInt("flashPre", v) }
    fun flashSettings() = RevFlash.Settings(redline.value, wotMode.value, flashOn.value, flashRpm.value.takeIf { it > 0 }, flashPre.value)

    /** 開 App 就自動連上次的 ECU（預設開）。 */
    var autoConnect: Boolean
        get() = prefs.getBoolean("autoConnect", true)
        set(v) = prefs.putBoolean("autoConnect", v)
    /**
     * 使用者自己按了「中斷連線」或通知上的「結束」：之後 [USER_STOP_HOLD_MS] 內回到 App 不自動連（例如停車後回來看健檢報告），
     * 要連就手動按；過了這段時間（通常是下一次騎車）打開 App 又會自動連。存在設定裡，App 被系統關掉也一樣。
     */
    private fun userStoppedAt() = prefs.getString("userStoppedAt", null)?.toLongOrNull() ?: 0L
    val userStopped = MutableStateFlow(WallClock.nowMs() - userStoppedAt() < USER_STOP_HOLD_MS)
    fun stopByUser() {
        prefs.putString("userStoppedAt", WallClock.nowMs().toString()); userStopped.value = true
        disconnect()
    }
    /** App 畫面是否在前景（MainActivity onStart／onStop 設定）。 */
    @kotlin.concurrent.Volatile var appVisible = false
    private var autoConnectAtMs = -1L
    /** 回到 App（或 App 剛開好）時呼叫：沒連線、使用者也沒自己停掉，就自動連上次的 ECU。 */
    fun autoConnectIfIdle() {
        if (userStopped.value && WallClock.nowMs() - userStoppedAt() >= USER_STOP_HOLD_MS) userStopped.value = false
        if (!autoConnect || userStopped.value || target.value != null || registry.value == null || host.isBlank()) return
        val now = platform.elapsedNanos() / 1_000_000
        if (autoConnectAtMs >= 0 && now - autoConnectAtMs < 10_000) return // 剛送出的連線還在建立
        autoConnectAtMs = now
        connect(Target.Ecu(host.trim()))
    }

    /** 從通知或 App 內其他地方要求打開某個畫面（[OPEN_MAP]、[OPEN_HEALTH]）；畫面處理完清回 null。 */
    val openRequest = MutableStateFlow<String?>(null)

    /** 油圖視窗裡的「解鎖切換」：只在這次暫時解鎖，不存檔；關掉視窗或切完就用 [relock] 回到存檔的狀態。 */
    fun unlockOnce() { controlsLocked.value = false }
    fun relock() { controlsLocked.value = prefs.getBoolean("locked", true) }

    // ---------------- AI ----------------
    val aiProvider = MutableStateFlow(AiProvider.parse(prefs.getString("aiProvider", null)))
    fun setAiProvider(p: AiProvider) { aiProvider.value = p; prefs.putString("aiProvider", p.id) }
    fun aiModel(p: AiProvider): String = prefs.getString("aiModel.${p.id}", null)?.ifBlank { null } ?: p.defaultModel
    fun setAiModel(p: AiProvider, m: String) = prefs.putString("aiModel.${p.id}", m.trim())
    fun aiKey(p: AiProvider): String? = secrets.get("ai.${p.id}")?.ifBlank { null }
    fun setAiKey(p: AiProvider, k: String?) = secrets.put(k?.trim()?.ifEmpty { null }, "ai.${p.id}")
    /** 每趟騎完自動請 AI 解讀（預設關，因為每次都會花 API 費用）。 */
    val aiAuto = MutableStateFlow(prefs.getBoolean("aiAuto", false))
    fun setAiAuto(v: Boolean) { aiAuto.value = v; prefs.putBoolean("aiAuto", v) }
    /** 車輛資料（第一次開 App 會問；給 AI 和健檢參考）。空白＝沒填。 */
    var vehModel: String get() = prefs.getString("veh.model", "")!!; set(v) = prefs.putString("veh.model", v.trim())
    var vehCc: String get() = prefs.getString("veh.cc", "")!!; set(v) = prefs.putString("veh.cc", v.filter { it.isDigit() })
    /** "water"／"air"／""。 */
    var vehCooling: String get() = prefs.getString("veh.cooling", "")!!; set(v) = prefs.putString("veh.cooling", v)
    /** "single"／"dual"／""。 */
    var vehInjector: String get() = prefs.getString("veh.inj", "")!!; set(v) = prefs.putString("veh.inj", v)
    /** "yes"／"no"／""。 */
    var vehAf2: String get() = prefs.getString("veh.af2", "")!!; set(v) = prefs.putString("veh.af2", v)
    var vehMods: String get() = prefs.getString("veh.mods", "")!!; set(v) = prefs.putString("veh.mods", v.trim())
    /** "commute"／"fun"／"mixed"／""。 */
    var vehUse: String get() = prefs.getString("veh.use", "")!!; set(v) = prefs.putString("veh.use", v)
    /** 問過了（或選了「之後再說」）就不再主動跳出來。 */
    var vehAsked: Boolean get() = prefs.getBoolean("veh.asked", false); set(v) = prefs.putBoolean("veh.asked", v)
    /** 給 AI 的車輛描述：把上面各項整理成一段話，最後接自由說明。 */
    fun vehicleProfileText(): String = buildString {
        if (vehModel.isNotBlank()) appendLine("車款：$vehModel")
        if (vehCc.isNotBlank()) appendLine("排氣量：${vehCc} cc")
        when (vehCooling) { "water" -> appendLine("冷卻：水冷"); "air" -> appendLine("冷卻：氣冷（引擎溫度正常範圍比水冷高）") }
        when (vehInjector) { "single" -> appendLine("噴油：單噴油嘴"); "dual" -> appendLine("噴油：雙噴油嘴（總噴油量要把兩支的噴油時間一起看；第二支通常只在大油門、高轉才噴）") }
        when (vehAf2) { "yes" -> appendLine("有裝 AF2 寬頻空燃比感知器"); "no" -> appendLine("沒有裝 AF2 寬頻空燃比感知器（空燃比相關欄位是空的或 0，不是故障）") }
        if (vehMods.isNotBlank()) appendLine("改裝：$vehMods")
        when (vehUse) { "commute" -> appendLine("用途：通勤為主"); "fun" -> appendLine("用途：常拉高轉、跑山"); "mixed" -> appendLine("用途：通勤和休閒都有") }
        if (vehicleNote.isNotBlank()) appendLine("車主補充：$vehicleNote")
    }.trim()

    /** 車輛說明（給 AI 參考）：車款、氣冷／水冷、改裝。 */
    var vehicleNote: String
        get() = prefs.getString("vehicleNote", "")!!
        set(v) = prefs.putString("vehicleNote", v)

    var dashPage: Int
        get() = prefs.getInt("dashPage", 0)
        set(v) = prefs.putInt("dashPage", v)

    /** 監控儀表的預設通道格。 */
    val monitorTiles = MutableStateFlow(intList("monitor", DEFAULT_MONITOR))
    fun setMonitorTiles(v: List<Int>) { monitorTiles.value = v; prefs.putString("monitor", v.joinToString(",")) }

    /** 儀表上可自選的格：key → absid。 */
    val slots = MutableStateFlow(DEFAULT_SLOTS.mapValues { (k, d) -> prefs.getInt("slot.$k", d).let { if (it == 124) PhoneGps.SPEED_ID else it } })
    fun setSlot(key: String, absid: Int) { slots.value = slots.value + (key to absid); prefs.putInt("slot.$key", absid) }

    /** 進階直向（race，最多 4 條）／巡航（cruise，最多 6 格）顯示幾格；預設放滿。 */
    val slotCount = MutableStateFlow(SLOT_MAX.mapValues { (g, _) -> prefs.getInt("slots.$g", SLOT_MAX[g]!!).coerceIn(1, SLOT_MAX[g]!!) })
    fun addSlot(group: String) {
        val n = slotCount.value[group]!!
        if (n >= SLOT_MAX[group]!!) return
        slotCount.value = slotCount.value + (group to n + 1); prefs.putInt("slots.$group", n + 1)
    }
    /** 移除第 [index] 格（1 起算），後面的往前補。 */
    fun removeSlot(group: String, index: Int) {
        val n = slotCount.value[group]!!
        if (n <= 1) return
        for (i in index until n) setSlot("$group$i", slots.value["$group${i + 1}"]!!)
        slotCount.value = slotCount.value + (group to n - 1); prefs.putInt("slots.$group", n - 1)
    }

    /** 兩顆多功能鈕的功能 ID（XTune 偏好鍵 MFButton_A／_B，預設 241 AT、244 TC），進階與巡航共用。 */
    val funButtons = MutableStateFlow(listOf(prefs.getInt("mfb.A", 241), prefs.getInt("mfb.B", 244)))
    fun setFunButton(i: Int, id: Int) {
        funButtons.value = funButtons.value.toMutableList().also { it[i] = id }
        prefs.putInt("mfb.${"AB"[i]}", id)
    }

    // ---- 儀表運行期控制 ----
    // 就算有密碼，ReX 也只能改儀表上的功能（MAP／AT／Pit／LC／TC／EB）；
    // 沒登入時 MAP／Pit／LC 能切，其他顯示「功能限制」；AT 要再確認一次才開。
    private val NO_LOGIN_FUNS = setOf(DashFn.PIT, DashFn.LC)

    /** 控制結果。UI 依 [outcome] 挑在地化字串，[label] 是功能名（AT、MAP 2…）。 */
    data class ControlMsg(val label: String, val outcome: Outcome, val detail: String? = null, val serial: Long = 0) {
        enum class Outcome { ON, OFF, MAP_OK, NEEDS_LOGIN, NOT_LICENSED, REFUSED, ERROR, NOT_CONNECTED, DEMO, UNVERIFIED, LOCKED, CONFLICT_ON, CONFLICT_UNKNOWN }
    }
    private var controlSerial = 0L
    /** 最近一次控制寫入結果，給 UI 顯示 toast（null＝沒有）。 */
    val lastControl = MutableStateFlow<ControlMsg?>(null)
    /** 控制寫入進行中旗標，避免連點重入。 */
    val controlBusy = MutableStateFlow(false)
    /** 這次連線有沒有登入成功（儀表鈕除 MAP 外都要）。 */
    val ecuLoggedIn = MutableStateFlow(false)

    /** 這次連線登入用的調校密碼（存的或出廠預設）；改密碼時當舊密碼。 */
    private var loginPassword = DEFAULT_ECU_PASSWORD

    /** 這次連線用的是不是出廠預設密碼（設定頁提醒用）。 */
    val ecuPasswordIsDefault = MutableStateFlow(true)
    private var loginJob: Job? = null
    /** 儀表鈕在 ECU 上的開關（[Session.dashSwitch]）；沒讀到的不在表裡，按鈕退回看即時通道。 */
    val dashSwitch = MutableStateFlow<Map<DashFn, Boolean>>(emptyMap())
    private var switchJob: Job? = null

    private fun emit(label: String, o: ControlMsg.Outcome, detail: String? = null) {
        lastControl.value = ControlMsg(label, o, detail, ++controlSerial)
        log("Control $label -> $o${detail?.let { " ($it)" } ?: ""}")
    }

    /** 控制鈕鎖定（預設鎖上）：鎖上時 MAP／AT／Pit／LC／TC／EB 都按不動，手機架在車上不會誤觸。 */
    val controlsLocked = MutableStateFlow(prefs.getBoolean("locked", true))
    fun setControlsLocked(v: Boolean) { controlsLocked.value = v; prefs.putBoolean("locked", v) }

    private fun runControl(label: String, needsLogin: Boolean, onOk: (Session) -> suspend () -> ControlMsg.Outcome, op: suspend (Session) -> Session.WriteResult) {
        if (controlsLocked.value) return emit(label, ControlMsg.Outcome.LOCKED)
        val s = session ?: return emit(label, ControlMsg.Outcome.NOT_CONNECTED)
        if (target.value is Target.Demo) return emit(label, ControlMsg.Outcome.DEMO)
        if (needsLogin && !ecuLoggedIn.value) return emit(label, ControlMsg.Outcome.NEEDS_LOGIN)
        // QB 燒錄中不送任何儀表控制：排在燒錄後面的話，燒完（或中斷、重連之後）才會寫進 ECU
        if (qbBurning.value) return emit(label, ControlMsg.Outcome.ERROR, "QB in progress")
        if (controlBusy.value) return
        controlBusy.value = true
        scope.launch {
            try {
                when (val r = runCatching { op(s) }.getOrElse { Session.WriteResult.Error(it.message ?: "exception") }) {
                    Session.WriteResult.Ack -> emit(label, onOk(s)())
                    is Session.WriteResult.Aborted -> when (r.abort.code) {
                        0x06010001L, 0x06010003L -> emit(label, ControlMsg.Outcome.NEEDS_LOGIN)
                        0x06010004L -> emit(label, ControlMsg.Outcome.NOT_LICENSED)
                        else -> emit(label, ControlMsg.Outcome.REFUSED, r.abort.toString())
                    }
                    is Session.WriteResult.Error -> emit(label, ControlMsg.Outcome.ERROR, r.reason)
                    is Session.WriteResult.Unverified -> emit(label, ControlMsg.Outcome.UNVERIFIED, r.platform)
                    // 衝突的功能開著（或確認不了關著）：沒有寫。detail 是那個功能的名稱
                    is Session.WriteResult.Conflict ->
                        emit(label, if (r.on) ControlMsg.Outcome.CONFLICT_ON else ControlMsg.Outcome.CONFLICT_UNKNOWN, switchName(r.index))
                }
            } finally { controlBusy.value = false }
        }
    }

    /** 互斥開關（調校表物件 [index]）給使用者看的名稱；不認得的寫表號。 */
    private fun switchName(index: Int): String = when (index - 0x3000) {
        1059 -> Strings.get(R.string.fn_wbcl)
        60 -> Strings.get(R.string.fn_nbcl)
        42 -> Strings.get(R.string.fn_idle_lope)
        else -> "#${index - 0x3000}"
    }

    /** 切 MAP 檔位（1-3）。免登入。 */
    fun setMap(mapNo: Int) {
        // 按下的那一刻記下連線代號：排隊期間斷線重連，舊的按鍵不寫到新連線
        val pressed = session?.let { it to it.generation }
        runControl("MAP $mapNo", needsLogin = false, onOk = { { ControlMsg.Outcome.MAP_OK } }) { s ->
            val g = pressed?.takeIf { it.first === s }?.second ?: return@runControl Session.WriteResult.Error("the connection changed")
            if (qbBurning.value) return@runControl Session.WriteResult.Error("QB in progress")
            mapWatch.expect(mapNo, platform.elapsedNanos() / 1_000_000)
            s.setMap(mapNo, g)
        }
    }

    /** 按儀表多功能鈕：[on]=null 依 ECU 現值反轉。結果讀回 ECU 再報「已開啟／已關閉」。 */
    /** 現在這條連線的按鍵綁定（[Tuning.pressed]）：要先確認才送的按鍵（AT）在打開確認框時取，按確定時交給 [pressFun]。 */
    fun dashPress(): Tuning.DashPress? = session?.let { tuning.pressed(it) }

    /** [pressed]：打開確認框時取的綁定（[dashPress]）；null＝現在取。綁定的連線換了就不寫。 */
    fun pressFun(fn: DashFn, label: String, on: Boolean? = null, pressed: Tuning.DashPress? = null) {
        // 按下的那一刻就記下連線代號與調校：排隊、等互斥鎖期間斷線重連，舊的按鍵不寫到新連線（[Tuning.dashWrite]）
        val press = pressed ?: session?.let { tuning.pressed(it) }
        // AT（會讓 ECU 自己改油表）不接受反轉：開啟要明確（確認框送 on = true），沒指定方向就只當成關
        val on = if (fn == DashFn.AT && on == null) false else on
        runControl(label, needsLogin = fn !in NO_LOGIN_FUNS,
            onOk = { s -> { when (s.readDash(fn)) { true -> ControlMsg.Outcome.ON; false -> ControlMsg.Outcome.OFF; null -> ControlMsg.Outcome.ERROR } } },
        ) { s ->
            val p = press?.takeIf { it.session === s } ?: return@runControl Session.WriteResult.Error("the connection changed")
            // 調校中：排進即時調校的通道（跟即時寫入、存檔依序做，做完重讀換進編輯器），見 [Tuning.dashWrite]。
            // 功能互斥（開 AT 先關衝突的功能）也在那條通道上做，跟功能頁的開關是同一段，不需要另外一把鎖。
            // 沒在調校時關不了衝突的功能：衝突的功能開著（或確認不了）就不開（mustBeOff）
            if (qbBurning.value) return@runControl Session.WriteResult.Error("QB in progress")
            tuning.dashWrite(p, fn, on) { g, sending, mustBeOff -> s.setDash(fn, on, g, sending, mustBeOff) }
        }
    }

    private fun intList(key: String, def: List<Int>): List<Int> =
        prefs.getString(key, null)?.split(',')?.mapNotNull { it.toIntOrNull() } ?: def

    // ---------------- ControlFile ----------------
    fun loadRegistry() {
        val f = platform.xmlCache
        val c = platform.compactCache
        if (!Fs.exists(f) && !Fs.exists(c)) { useBuiltin(lastPlatformKey); return }
        registryLoading.value = true
        scope.launch(Dispatchers.Default) {
            try {
                runCatching {
                    runCatching { ChannelRegistry.fromCompact(Fs.readText(c)) }.getOrNull()
                        ?: ChannelRegistry.parse(Fs.readText(f)).also { saveCompact(it) }
                }
                    .onSuccess { registry.value = it; builtinKey.value = null; registryError.value = null }
                    .onFailure { useBuiltin(lastPlatformKey); registryError.value = Strings.get(R.string.err_registry) }
            } finally { registryLoading.value = false }
        }
    }

    /** 上次連到的 ECU 平台的定義代號；下次啟動直接用它的內建定義。 */
    private var lastPlatformKey: String
        get() = prefs.getString("builtinDefs", "S3")!!.takeIf(BuiltinDefs::has) ?: "S3"
        set(v) = prefs.putString("builtinDefs", v)

    /** 改用 ReX 內建的監控定義（不需要匯入任何檔案）。 */
    fun useBuiltin(key: String) {
        val k = if (BuiltinDefs.has(key)) key else "S3"
        registry.value = BuiltinDefs.forKey(k)
        builtinKey.value = k
        lastPlatformKey = k
    }

    /**
     * 連線判別平台後決定頻道表。用內建定義時依 ECU 平台換名錄；匯入的 XML 一律沿用。
     * 名錄換了就重建欄位、清歷史，錄製和同步也重開，避免舊欄位對到新資料。
     */
    private fun tableForPlatform(s: () -> Session?, t: Target, preset: Presets.Preset, p: rx.protocol.EcuPlatform?, current: rx.protocol.ChannelTable): rx.protocol.ChannelTable {
        val key = builtinKey.value ?: return current
        val want = p?.controlFile?.takeIf(BuiltinDefs::has) ?: key
        if (want == key) return current
        if (recording.value != null) stopRecording()
        useBuiltin(want)
        val reg = registry.value!!
        val table = tableFor(preset, reg)
        currentLayout = DecodedLayout(reg, table)
        history.clear(); malfSeen.value = emptyMap(); live.value = null
        log("Using built-in definitions for ${p?.label ?: want}: ${reg.channels.size} channels")
        s()?.let { synchronized(uplinkLock) { if (uplink.value != null) replaceUplinkLocked(it, t, table) } }
        return table
    }

    private fun saveCompact(reg: ChannelRegistry) {
        runCatching { Fs.writeText(platform.compactCache, reg.toCompact()) }
    }

    /** [block] 回傳車輛資料 XML；解析成功就存快取。 */
    suspend fun importFrom(block: suspend () -> String) {
        runCatching {
            val xml = block()
            require(xml.contains("<Variables>")) { Strings.get(R.string.err_not_controlfile) }
            withContext(Dispatchers.Default) { ChannelRegistry.parse(xml).also { Fs.writeText(platform.xmlCache, xml); saveCompact(it) } }
        }
            .onSuccess { registry.value = it; builtinKey.value = null; registryError.value = null; log("Vehicle data imported: ${it.channels.size} channels") }
            .onFailure { registryError.value = it.message ?: it::class.simpleName }
    }

    /** 使用者選的檔案（ControlFile XML）。 */
    suspend fun importControlFile(bytes: ByteArray) = importFrom { platform.controlFileFromBytes(bytes) }

    /** 刪掉匯入的定義檔，改回內建定義。 */
    fun clearRegistry() {
        Fs.delete(platform.xmlCache); Fs.delete(platform.compactCache)
        registryError.value = null
        useBuiltin(lastPlatformKey)
    }

    // ---------------- 頻道組 ----------------
    /** 使用者自訂的頻道組（內建只有「全部」）。存成一行一組：id|名稱|absid,absid… */
    val customPresets = MutableStateFlow(loadPresets())

    private fun loadPresets(): List<Presets.Preset> =
        prefs.getString("customPresets", "")!!.lines().mapNotNull { l ->
            val p = l.split('|')
            if (p.size < 3) null else Presets.Preset(p[0], p[1], "", p[2].split(',').mapNotNull { it.toIntOrNull() })
        }

    private fun savePresets(v: List<Presets.Preset>) {
        customPresets.value = v
        prefs.putString("customPresets", v.joinToString("\n") { "${it.id}|${it.title.replace('|', ' ').replace('\n', ' ')}|${it.absids.joinToString(",")}" })
    }

    fun upsertPreset(p: Presets.Preset) {
        val l = customPresets.value
        savePresets(if (l.any { it.id == p.id }) l.map { if (it.id == p.id) p else it } else l + p)
    }

    fun deletePreset(id: String) {
        savePresets(customPresets.value.filter { it.id != id })
        if (presetId == id) presetId = Presets.ALL_CHANNELS.id
    }

    val allPresets: List<Presets.Preset> get() = listOf(Presets.ALL_CHANNELS) + customPresets.value
    fun currentPreset(): Presets.Preset = allPresets.firstOrNull { it.id == presetId } ?: Presets.ALL_CHANNELS

    // ---------------- 連線 ----------------
    private val listener = object : SessionListener {
        override fun onFrame(tNanos: Long, dir: Int, frame: Frame) {
            synchronized(framesLock) {
                recentFrames.addLast(Triple(tNanos, dir, frame))
                while (recentFrames.size > 60) recentFrames.removeFirst()
            }
        }

        override fun onRound(tNanos: Long, raw: LongArray) {
            val layout = currentLayout ?: return
            history.add(tNanos, raw)
            live.value = Live(layout, raw, tNanos, ++seq)
            onRide(tNanos, layout, raw)
            mapWatch.onSample(tNanos / 1_000_000, layout.physical(Ch.MAP_NUM, raw)?.toInt())?.let { onMapChange(it, layout, raw) }
            mapWatch.current?.let { if (mapNow.value != it) mapNow.value = it }
            val active = layout.activeMalfunctions(raw)
            if (active.isNotEmpty()) {
                val m = malfSeen.value
                val add = active.filter { it.name !in m }
                if (add.isNotEmpty()) malfSeen.value = m + add.associate { it.name to WallClock.nowMs() }
            }
            if (seq % 8 == 0L) tick.value = seq
        }

        override fun onEvent(tNanos: Long, text: String) = log(text)

        override fun onTableChanged(table: rx.protocol.ChannelTable) {
            // Session 先把 table 換成這個物件再通知：不是目前連線的表＝舊連線遲來的通知，不理
            if (session?.table !== table) return
            val reg = registry.value ?: return
            currentLayout = DecodedLayout(reg, table)
            history.clear(); live.value = null
            synchronized(uplinkLock) { if (uplink.value != null) replaceUplinkLocked(session, table = table) }
        }
    }

    // ---------------- 功能專頁的即時變數 ----------------
    /** 這次連線為功能專頁加進頻道表的變數（只加不減；按中斷連線再連就回到使用者的頻道組）。 */
    /** 為了換頻道表停掉的錄製：串流恢復後接著錄（新的一份）。 */
    private var resumeRecording = false

    /**
     * 功能專頁要看 [vars]（absid）。目前頻道表沒有的、名錄裡有的就加進去，串流中換表（ECU 重寫頻道表約 1 秒）。
     * 換表會讓錄製分成兩份（欄位不同不能接在同一份）。頁面關掉不移除，免得每開一頁就重寫一次。
     */
    fun calWatch(vars: List<Int>) {
        val s = session ?: return
        val reg = registry.value ?: return
        if (target.value !is Target.Ecu) return
        // 跟「接下來要用的頻道表」比（還沒生效的請求也算），重連後表被重設也會再加回來
        val have = s.requestedTable.entries.map { it.absid }.toSet()
        val add = vars.filter { it !in have && reg.values[it] != null }.distinct()
        if (add.isEmpty()) return
        if (s.requestedTable.entries.size >= rx.protocol.ChannelTable.MAX_ENTRIES) { log("Feature page: no room in the channel table for ${add.joinToString()}"); return }
        if (recording.value != null) { resumeRecording = true; stopRecording() }
        val took = s.requestMoreChannels(add.map { rx.protocol.ChannelTable.Entry(it, reg.values[it]!!.cellSize) }).map { it.absid }
        if (took.size < add.size) log("Feature page: no room in the channel table for ${(add - took.toSet()).joinToString()}")
        if (took.isNotEmpty()) log("Feature page: adding ${took.size} channels (${took.joinToString()})")
    }

    var currentLayout: DecodedLayout? = null; private set

    // ---------------- 油圖監看 ----------------
    /** 一次油圖變動：[local]＝這支手機切的。 */
    data class MapEvent(val from: Int, val to: Int, val wallMs: Long, val local: Boolean, val rpm: Double?, val speed: Double?, val lat: Double?, val lon: Double?)
    private val mapWatch = MapWatch()
    val mapNow = MutableStateFlow<Int?>(null)
    /** 這次連線的油圖變動紀錄（最新在後）。 */
    val mapEvents = MutableStateFlow<List<MapEvent>>(emptyList())
    /** 還沒確認的「不是這支手機切的」變動；畫面顯示提醒條，按「知道了」清掉。 */
    val mapAlert = MutableStateFlow<MapEvent?>(null)
    fun ackMapAlert() { mapAlert.value = null }

    private fun onMapChange(c: MapWatch.Change, layout: DecodedLayout, raw: LongArray) {
        val fix = gps.fresh()
        val ev = MapEvent(c.from, c.to, WallClock.nowMs(), c.local, layout.physical(Ch.RPM, raw), layout.physical(Ch.SPEED, raw), fix?.lat, fix?.lon)
        mapEvents.value = (mapEvents.value + ev).takeLast(200)
        val text = "MAP ${c.from} -> ${c.to}${if (c.local) " (this phone)" else " (NOT from this phone)"}" +
            " rpm=${ev.rpm?.toInt() ?: "-"} speed=${ev.speed?.toInt() ?: "-"}" + (fix?.let { " gps=${rx.protocol.Fmt.fixed(it.lat, 6)},${rx.protocol.Fmt.fixed(it.lon, 6)}" } ?: "")
        recording.value?.onEvent(platform.elapsedNanos(), text)
        log(text)
        if (!c.local) {
            mapAlert.value = ev
            platform.alert(ALERT_MAP, Strings.get(R.string.map_alert_title, c.from, c.to),
                Strings.get(R.string.map_alert_text, WallClock.format(ev.wallMs, "HH:mm:ss"), ev.speed?.toInt() ?: 0), vibrate = true)
        }
    }

    // ---------------- 騎乘統計與自動分段 ----------------
    val ride = MutableStateFlow(RideStats())
    private var rideKm = 0.0
    private var rideMaxRpm = 0.0
    private var rideLastNanos = -1L

    private fun resetRide() { rideKm = 0.0; rideMaxRpm = 0.0; rideLastNanos = -1; ride.value = RideStats(startMs = WallClock.nowMs()) }

    private fun onRide(tNanos: Long, layout: DecodedLayout, raw: LongArray) {
        val dt = if (rideLastNanos < 0) 0.0 else ((tNanos - rideLastNanos) / 1e9).coerceIn(0.0, 1.0)
        rideLastNanos = tNanos
        val spd = (if (speedFromGps.value) gps.fresh()?.speedKmh else null) ?: layout.physical(Ch.SPEED, raw) ?: 0.0
        rideKm += spd * dt / 3600.0
        layout.physical(Ch.RPM, raw)?.let { if (it > rideMaxRpm) rideMaxRpm = it }
        if (seq % 8 == 0L) ride.value = ride.value.copy(km = rideKm, maxRpm = rideMaxRpm)
    }

    /**
     * 自動分段：引擎發動（轉速 >300）就開始錄，熄火或收不到資料超過 [RIDE_END_MS] 就收檔並自動健檢，下次發動再開新的一筆。
     * 只用在真的 ECU；體驗模式照舊。
     */
    private suspend fun rideLoop(s: Session, t: Target) {
        var quietSince = -1L
        var lastDataMs = platform.elapsedNanos() / 1_000_000
        var everStreamed = false
        var gpsPaused = false
        while (true) {
            kotlinx.coroutines.delay(1_000)
            if (session !== s) return
            if (t !is Target.Ecu) continue
            val now = platform.elapsedNanos() / 1_000_000
            if (state.value == SessionState.Streaming) {
                everStreamed = true; lastDataMs = now
                if (gpsPaused) { gpsPaused = false; if (gpsEnabled.value) gps.start() }
            } else if (!gpsPaused && now - lastDataMs > GPS_PAUSE_MS) {
                // 車子沒在送資料（熄火、離車）：先關 GPS，最耗電的是它；資料回來再開
                gpsPaused = true; gps.stop()
            }
            val quietMs = now - lastDataMs
            // 省電：一直沒收到資料（在家打開 App 後切走、車子不在旁邊），或停車後很久都沒資料，就自己停。
            // 騎車中（還在錄、或資料有在來）不會觸發；App 畫面開著時也不停。之後回到 App 會自動再連。
            val stopReason = when {
                appVisible || recording.value != null -> null
                !everStreamed && quietMs > NEVER_STREAMED_STOP_MS -> "No data from the ECU for ${quietMs / 60_000} min since connecting"
                everStreamed && quietMs > PARKED_STOP_MS -> "Parked: no data for ${quietMs / 60_000} min"
                else -> null
            }
            if (stopReason != null) {
                log("$stopReason, stopping to save battery")
                disconnect()
                return
            }
            val l = live.value
            val fresh = l != null && state.value == SessionState.Streaming && now - l.tNanos / 1_000_000 < 3_000
            val running = fresh && (l!!.v(Ch.RPM) ?: 0.0) > 300
            if (running) quietSince = -1 else if (quietSince < 0) quietSince = now
            val rec = recording.value
            if (rec == null) { if (autoRecord.value && running) startRecording() }
            else if (quietSince >= 0 && now - quietSince > RIDE_END_MS) {
                log("Engine off for ${RIDE_END_MS / 1000} s, closing this ride")
                stopRecording()
            }
        }
    }
    private var rideJob: Job? = null
    /** 最近一趟騎完後的健檢＋AI 工作。 */
    @kotlin.concurrent.Volatile private var postRideJob: Job? = null

    // ---------------- 騎完自動健檢 ----------------
    /** 一趟騎乘的健檢結果（最新在前）。 */
    data class HealthEntry(val dir: Path, val report: EngineHealth.Report, val ai: String?)
    val healthHistory = MutableStateFlow<List<HealthEntry>>(emptyList())

    /** 健檢清單讀完了沒（通知點進來要等讀完才知道最新一趟是哪個）。 */
    val healthLoaded = MutableStateFlow(false)
    fun loadHealthHistory() = scope.launch(Dispatchers.Default) {
        healthHistory.value = Fs.list(sessionsRoot).filter { Fs.isDir(it) && Fs.exists(Path(it, HealthStore.FILE)) }
            .sortedByDescending { it.name.substringAfter('_') }
            .mapNotNull { d -> runCatching { HealthStore.decode(Fs.readText(Path(d, HealthStore.FILE)))?.let { HealthEntry(d, it, readAi(d)) } }.getOrNull() }
        healthLoaded.value = true
        // 夜櫻：用舊規則算的報告（[EngineHealth.RULES] 變了）在背景一趟一趟重算；原始紀錄不在了的就留著舊的
        for (e in healthHistory.value.filter { it.report.rules < EngineHealth.RULES }) {
            if (Fs.exists(Path(e.dir, "decoded.loga"))) runCatching { runHealth(e.dir, notify = false) }
        }
    }

    private fun readAi(d: Path) = Path(d, AI_FILE).let { if (Fs.exists(it)) Fs.readText(it) else null }

    /** 分析一趟紀錄、存檔、更新清單；[notify] 時推一則通知。 */
    /** 上一次健檢失敗的原因（給畫面顯示）；成功就是 null。 */
    @Volatile var healthError: String? = null
    private fun readLoga(p: Path, size: Long, keep: (String) -> Boolean = rx.session.LogaReader::healthColumn): Loga {
        val src = kotlinx.io.files.SystemFileSystem.source(p).buffered()
        return try { rx.session.LogaReader.read(src, size, keep) } finally { src.close() }
    }

    suspend fun runHealth(dir: Path, notify: Boolean): EngineHealth.Report? = withContext(Dispatchers.Default) {
        val loga = Path(dir, "decoded.loga")
        healthError = null
        val size = Fs.size(loga)
        if (size <= 0) { healthError = Strings.get(R.string.health_err_nofile); return@withContext null }
        // 一行一行讀、只留健檢用得到的欄位：整個檔一次讀進來的話，騎一小時就會記憶體不足
        val r = try {
            val data = readLoga(loga, size)
            if (data.rows.size < 2) { healthError = Strings.get(R.string.health_err_empty); return@withContext null }
            EngineHealth.analyze(data, warmRpm = flashRpm.value.takeIf { it > 0 } ?: redline.value)
        } catch (e: Throwable) {
            healthError = (e::class.simpleName ?: "error") + (e.message?.let { "：${it.take(120)}" } ?: "")
            log("health failed for ${dir.name}: $healthError")
            return@withContext null
        }
        runCatching { Fs.writeText(Path(dir, HealthStore.FILE), HealthStore.encode(r)) }
        healthHistory.value = (listOf(HealthEntry(dir, r, readAi(dir))) + healthHistory.value.filter { it.dir != dir })
            .sortedByDescending { it.dir.name.substringAfter('_') }
        if (notify && r.runningSec >= EngineHealth.MIN_RUNNING_SEC) {
            platform.alert(ALERT_HEALTH, Strings.get(R.string.health_notif_title, r.score), healthHeadline(r), vibrate = r.level == EngineHealth.Level.DANGER)
        }
        r
    }

    /** 通知用的一句話：最嚴重的發現，沒有就說良好。 */
    private fun healthHeadline(r: EngineHealth.Report): String {
        val f = r.findings.firstOrNull { it.level != EngineHealth.Level.INFO } ?: return Strings.get(R.string.health_none)
        return io.github.xeno_hf.rex.ui.findingString(f)
    }

    /** 請 AI 解讀一趟騎乘；成功就存成 ai.txt。 */
    suspend fun aiExplain(dir: Path): Result<String> = runCatching {
        val client = platform.ai ?: error(Strings.get(R.string.ai_unavailable))
        val p = aiProvider.value
        val key = aiKey(p) ?: error(Strings.get(R.string.ai_no_key, p.label))
        val entry = healthHistory.value.firstOrNull { it.dir == dir }
        val report = entry?.report?.takeIf { it.rules >= EngineHealth.RULES } ?: runHealth(dir, notify = false) ?: entry?.report ?: error(Strings.get(R.string.health_error, healthError ?: "no data"))
        // 引擎數據詳細摘要：從原始紀錄重新整理（不含車速、GPS）；解析大檔要在背景執行緒
        val digest = withContext(Dispatchers.Default) {
            runCatching { Path(dir, "decoded.loga").let { rx.session.EngineDigest.build(readLoga(it, Fs.size(it))) } }.getOrNull()
        }
        val user = AiPrompt.user(report, vehicleProfileText(), dir.name, ::findingString, ::metricString, digest)
        val text = client.complete(p, key, aiModel(p), AiPrompt.SYSTEM, user).trim()
        require(text.isNotEmpty()) { Strings.get(R.string.ai_empty) }
        Fs.writeText(Path(dir, AI_FILE), text)
        healthHistory.value = healthHistory.value.map { if (it.dir == dir) it.copy(ai = text) else it }
        text
    }

    /**
     * 夜櫻：給其他 AI（聊天 App）看的精簡檔（純文字，一趟 20 分鐘約 100～200 KB）：
     * 健檢結果＋引擎數據詳細摘要（用全部資料算）＋主要通道 CSV：
     * 全油門、大油門、頂到斷油、起步、電壓突然掉、曲軸計數變化的前後 2 秒是**每一筆都留**（約每秒 16 筆），其他時段每 0.5 秒一筆。
     * 不含車速、GPS（同 AI 解讀）。要完整原始資料就用「分享紀錄」的 ZIP（已壓縮）。
     */
    suspend fun aiPack(dir: Path): Path = withContext(Dispatchers.Default) {
        val f = Path(dir, "decoded.loga")
        val flags = listOf("Fuel1.OS_FC_En", "Fuel1.Dec_FC_En", "Mode1.Inj_Cut")
        val loga = readLoga(f, Fs.size(f)) { rx.session.LogaReader.healthColumn(it) || it in flags }
        require(loga.rows.size >= 2) { Strings.get(R.string.health_err_empty) }
        val report = healthHistory.value.firstOrNull { it.dir == dir }?.report?.takeIf { it.rules >= EngineHealth.RULES }
            ?: EngineHealth.analyze(loga, warmRpm = flashRpm.value.takeIf { it > 0 } ?: redline.value)
        val cols = listOf("RPM", "TPS_Percent", "T_Eng", "T_Air", "Cyl1_Eng_AP", "SA", "Cyl1_Comn_FuelPW", "Cyl1s_Comn_FuelPW",
            "Cyl1_Injector_Period_Rate", "AFR_Target", "AFR_WBO2", "NBO2_Volt", "Fuel_CL", "Volt_Batt", "MapNum", "Miss_CRK_Cnt",
            "Acc_Fuel_Mult") .plus(flags).filter { it in loga.names }
        val idx = cols.map { loga.names.indexOf(it) }
        val t0 = loga.rows.first()[0]
        val out = StringBuilder()
        out.appendLine("夜櫻 騎乘紀錄精簡版（給 AI 分析用）：${dir.name}")
        out.appendLine("車輛資料：" + vehicleProfileText().ifBlank { "（車主沒填）" })
        out.appendLine()
        out.appendLine("【規則健檢】${report.score}／100（${report.level}），引擎運轉 ${rx.protocol.Fmt.fixed(report.runningSec / 60, 1)} 分鐘")
        report.metrics.forEach { m -> out.appendLine("- ${metricString(m.key)}：${m.value?.let { rx.protocol.Fmt.fixed(it, m.decimals) + " " + m.unit } ?: "沒有"}") }
        if (report.findings.isEmpty()) out.appendLine("- 沒有發現問題") else report.findings.forEach { out.appendLine("- [${it.level}] ${findingString(it)}") }
        out.appendLine()
        out.appendLine(rx.session.EngineDigest.build(loga))
        out.appendLine()
        // 重要時段：每一筆都留（前後各 2 秒）
        fun col(n: String) = loga.names.indexOf(n)
        val cT = col("TPS_Percent"); val cO = col("Fuel1.OS_FC_En"); val cV = col("Volt_Batt"); val cM = col("Miss_CRK_Cnt"); val cR = col("RPM")
        val rows = loga.rows
        val hot = BooleanArray(rows.size)
        for (i in rows.indices) {
            val r = rows[i]
            val ev = (cT >= 0 && r[cT] >= 60) || (cO >= 0 && r[cO] > 0.5) ||
                (cT >= 0 && cR >= 0 && i > 0 && rows[i - 1][cT] < 5 && r[cT] >= 30) ||
                (cV >= 0 && cR >= 0 && i > 0 && r[cR] > 2000 && rows[i - 1][cV] - r[cV] >= 0.5) ||
                (cM >= 0 && i > 0 && r[cM] != rows[i - 1][cM])
            if (ev) { var j = i; while (j >= 0 && rows[i][0] - rows[j][0] <= 2000) { hot[j] = true; j-- }; j = i; while (j < rows.size && rows[j][0] - rows[i][0] <= 2000) { hot[j] = true; j++ } }
        }
        out.appendLine("【主要通道】全油門、大油門、頂到斷油（Fuel1.OS_FC_En=1）、起步、電壓突然掉、曲軸計數變化的前後 2 秒：每一筆都留（約每秒 16 筆）；其他時段每 0.5 秒一筆；引擎沒轉的時段省略。")
        out.appendLine("Fuel1.OS_FC_En＝超轉斷油、Fuel1.Dec_FC_En＝收油斷油、Mode1.Inj_Cut＝停止噴油（1＝有）。")
        out.appendLine((listOf("秒") + cols).joinToString(","))
        var next = Double.NEGATIVE_INFINITY
        val rpmAt = cR
        for ((ri, row) in rows.withIndex()) {
            val t = row[0]
            if (!hot[ri] && t < next) continue
            if (!hot[ri] && rpmAt >= 0 && row[rpmAt] < 100) continue
            next = t + 500
            out.append(rx.protocol.Fmt.fixed((t - t0) / 1000, 1))
            for (j in idx) { out.append(','); val v = row[j]; out.append(if (v == kotlin.math.floor(v) && kotlin.math.abs(v) < 1e7) v.toLong().toString() else rx.protocol.Fmt.fixed(v, 2)) }
            out.append('\n')
        }
        val path = Path(shareDir, "${dir.name}_AI.txt")
        Fs.writeText(path, out.toString())
        path
    }

    /** 夜櫻「調車報告」：算過就存在那趟的資料夾裡（[rx.session.RideTune.FILE]），下次、拿來比較時直接讀。 */
    suspend fun tuneReport(dir: Path): rx.session.RideTune.Report = withContext(Dispatchers.Default) {
        val cache = Path(dir, rx.session.RideTune.FILE)
        if (Fs.exists(cache)) runCatching { rx.session.RideTune.decode(Fs.readText(cache)) }.getOrNull()?.let { return@withContext it }
        val f = Path(dir, "decoded.loga")
        require(Fs.size(f) > 0) { Strings.get(R.string.health_err_nofile) }
        val r = rx.session.RideTune.analyze(readLoga(f, Fs.size(f), rx.session.LogView::keep))
        // 還在錄的那一趟不存（資料還在長）
        if (recording.value?.dir != dir) runCatching { Fs.writeText(cache, rx.session.RideTune.encode(r)) }
        r
    }

    /** 這趟的設定備註（使用者自己寫：珠子幾克、換了什麼），比較時認得出是哪一組。 */
    fun rideNote(dir: Path): String = Path(dir, "note.txt").let { if (Fs.exists(it)) runCatching { Fs.readText(it).trim() }.getOrDefault("") else "" }
    fun setRideNote(dir: Path, text: String) { runCatching { Fs.writeText(Path(dir, "note.txt"), text.take(200)) } }

    /** 夜櫻「數據」頁：讀一趟錄製（資料夾裡的 decoded.loga）。 */
    suspend fun openLogView(dir: Path): rx.session.LogView = withContext(Dispatchers.Default) {
        val f = Path(dir, "decoded.loga")
        require(Fs.size(f) > 0) { Strings.get(R.string.health_err_nofile) }
        rx.session.LogView.from(readLoga(f, Fs.size(f), rx.session.LogView::keep))
    }

    /** 夜櫻「數據」頁：讀外部的 log（.loga、.loga.txt，或包著 .loga 的 ZIP：夜櫻、ReX、XTune 分享的都可以）。 */
    suspend fun openLogView(bytes: ByteArray): rx.session.LogView = withContext(Dispatchers.Default) {
        val data = if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte())
            platform.unzipFirst(bytes) { it.endsWith(".loga", true) }?.second ?: error(Strings.get(R.string.err_zip_no_loga))
        else bytes
        require(data.decodeToString(0, minOf(data.size, 64)).contains("aRacer")) { Strings.get(R.string.err_not_loga) }
        val src = kotlinx.io.Buffer().apply { write(data) }
        rx.session.LogView.from(rx.session.LogaReader.read(src, data.size.toLong(), rx.session.LogView::keep))
    }

    fun recentFrames(): List<Triple<Long, Int, Frame>> = synchronized(framesLock) { recentFrames.toList() }

    fun log(text: String) {
        val ts = WallClock.format(WallClock.nowMs(), "HH:mm:ss")
        events.value = (events.value + "$ts  $text").takeLast(300)
    }

    /**
     * QB 正在燒錄（[quickBurn] 從開始到結束）：這段期間 App 自己不斷線、不換連線——中斷的話 ECU 可能停在 bootloader。
     * 「斷線」鈕、通知列的「停止」、從最近使用清單滑掉、閒置自動斷線、連別的目標，都經過 [connect]／[disconnect]，在這裡擋下。
     */
    val qbBurning = MutableStateFlow(false)
    /** 做過幾次 QB：排在 [lifecycle] 後面等的連線／斷線要求，等到的時候中間做過 QB 就作廢（那是 QB 之前的要求）。 */
    @kotlin.concurrent.Volatile private var qbEpoch = 0

    private fun refusedDuringQb(what: String): Boolean {
        if (!qbBurning.value) return false
        log("QB in progress: $what ignored until it ends")
        return true
    }

    /**
     * 燒錄中有人要求斷線（斷開鈕收起來了，剩通知列的「停止」、滑掉 App）：燒完、核對完之後補做，前景服務不會一直留著。
     * 記的是要斷的那條連線：補做的時候已經換了連線就不做（不去斷後來連上的）。
     */
    @kotlin.concurrent.Volatile private var disconnectAfterQb: Session? = null

    fun connect(t: Target) {
        val reg = registry.value ?: return
        if (refusedDuringQb("connect")) return
        if (userStopped.value) { userStopped.value = false; prefs.putString("userStoppedAt", null) }
        val epoch = qbEpoch
        scope.launch { lifecycle.withLock {
            if (qbEpoch != epoch) return@withLock
            disconnectInternal()
            val preset = currentPreset()
            val table = tableFor(preset, reg)
            val layout = DecodedLayout(reg, table)
            currentLayout = layout
            history.clear(); malfSeen.value = emptyMap(); live.value = null
            mapWatch.reset(); mapNow.value = null; mapEvents.value = emptyList(); mapAlert.value = null
            val connector: suspend () -> rx.session.Transport = when (t) {
                is Target.Ecu -> ({ platform.connectEcu(t.host) })
                is Target.Demo -> {
                    val loga = withContext(Dispatchers.Default) {
                        Loga.parse(t.log?.let(Fs::readBytes) ?: platform.builtinDemoLoga() ?: error("no demo log"))
                    }
                    val src = LogaValueSource(loga, reg)
                    ({ LogReplayTransport(scope, src) })
                }
            }
            // 密碼留空＝用 aRacer 出廠預設 888888
            val pw = if (t is Target.Demo) DEFAULT_ECU_PASSWORD else storedEcuPassword()?.trim()?.toIntOrNull() ?: DEFAULT_ECU_PASSWORD
            loginPassword = pw; ecuPasswordIsDefault.value = pw == DEFAULT_ECU_PASSWORD
            var created: Session? = null
            val s = Session(connector, table, pw, scope, nanoTime = platform::elapsedNanos,
                tableFor = if (t is Target.Ecu) ({ p -> tableForPlatform({ created }, t, preset, p, created?.table ?: table) }) else null,
                dashSwitches = if (t is Target.Ecu) ECU_SWITCH_FUNS else emptySet())
            created = s
            s.addListener(listener)
            synchronized(uplinkLock) {
                session = s
                target.value = t
                if (uplinkEnabled) startUplink(s, t, table)
            }
            loginJob = scope.launch { s.loggedIn.collect { ecuLoggedIn.value = it } }
            switchJob = scope.launch { s.dashSwitch.collect { dashSwitch.value = it } }
            stateJob = scope.launch {
                s.state.collectLatest {
                    state.value = it
                    // 夜櫻：不在這裡開錄，引擎發動才錄（[rideLoop]）
                }
            }
            idleJob = scope.launch { autoStopWhenIdle(s) }
            rideJob = scope.launch { rideLoop(s, t) }
            log("Connect ${if (t is Target.Ecu) t.host else "demo"}; group ${preset.title}: ${table.entries.size} ch")
            s.start()
            if (gpsEnabled.value) gps.start()
            platform.onSessionActive(true)
        } }
    }

    /** 存不進 [secrets] 的調校密碼（[rememberEcuPassword]）：這次執行期間照用它，不回頭讀存的舊值。 */
    private class Typed(val value: String?)
    @kotlin.concurrent.Volatile private var typedPassword: Typed? = null

    /**
     * 記下連線用的調校密碼（null＝出廠預設）。回傳有沒有存進手機；沒存成的話這次執行期間照樣用 [value]
     * （不然使用者照畫面指示輸入了正確的新密碼，連線還是拿存著的舊值去登入），下次開 App 要再輸入一次。
     */
    fun rememberEcuPassword(value: String?): Boolean {
        val ok = runCatching { secrets.put(value) }.getOrDefault(false)
        typedPassword = if (ok) null else Typed(value)
        if (!ok) log("The tuning password could not be stored on this phone; it is kept until the app is closed")
        return ok
    }

    /** 連線視窗密碼欄的預填值：手機存的，或存不進去、只記在記憶體裡的那一個（[rememberEcuPassword]）。 */
    fun ecuPasswordForDialog(): String = storedEcuPassword() ?: ""

    private fun storedEcuPassword(): String? {
        val typed = typedPassword
        return if (typed != null) typed.value else secrets.get()
    }

    /** 中斷連線。QB 燒錄中不做（[qbBurning]），回 false。 */
    fun disconnect(): Boolean {
        if (refusedDuringQb("disconnect")) { disconnectAfterQb = session; return false }
        val epoch = qbEpoch
        scope.launch {
            val done = lifecycle.withLock { if (qbEpoch != epoch) false else { disconnectInternal(); true } }
            if (!done) return@launch
            // 騎完的健檢／AI 還在跑：等它做完（最多 2 分鐘）才放掉前景服務，不然 App 在背景時可能被凍住做不完
            postRideJob?.let { j -> kotlinx.coroutines.withTimeoutOrNull(120_000) { j.join() } }
            // 等的期間又連上了（自動連線）就不放掉服務
            if (session == null) platform.onSessionActive(false)
        }
        return true
    }

    /** 連線與斷線整段一次一個：舊的拆完（含等同步關掉）才裝新的，拆到一半不會去清到新連線的狀態。 */
    private val lifecycle = kotlinx.coroutines.sync.Mutex()

    /** 收不到資料（熄火、離車）超過 [idleStopMinutes] 分鐘就自己斷線，不在背景一直重連。 */
    private suspend fun autoStopWhenIdle(s: Session) {
        var lastData = platform.elapsedNanos() / 1_000_000
        while (true) {
            kotlinx.coroutines.delay(5_000)
            if (session !== s) return
            val now = platform.elapsedNanos() / 1_000_000
            // QB 燒錄中 ECU 不廣播：不算閒置
            if (state.value == SessionState.Streaming || qbBurning.value) lastData = now
            val limit = idleStopMinutes
            if (limit > 0 && now - lastData > limit * 60_000L) {
                log("No data for $limit min, disconnecting")
                // 不直接結束：這次要求可能因為剛好開始 QB 而沒做成。斷成了下一圈會看到連線換了而結束；沒斷成就重新算閒置時間
                disconnect()
                lastData = now
            }
        }
    }

    private suspend fun disconnectInternal() {
        idleJob?.cancel(); idleJob = null
        rideJob?.cancel(); rideJob = null
        resumeRecording = false
        stopRecording()
        platform.releaseEcuAp()
        // 先在鎖內把連線和同步整個拆下來，之後的開關／換表就看不到這個連線、不會再開新的同步
        val (s, u) = synchronized(uplinkLock) {
            val pair = session to uplink.value
            pair.second?.let { pair.first?.removeListener(it) }
            uplink.value = null
            // 跟掛錄製器同一把鎖（[startRecordingNow]）：清掉之後不會再有錄製器掛到這條連線上
            synchronized(recLock) { session = null }
            pair
        }
        // 上面第一次停錄之後、清掉連線之前才掛上的錄製器：這裡收掉（不然畫面一直顯示錄製中，也擋住下一條連線的自動錄製）
        stopRecording(s)
        u?.close()
        s?.let { it.stop(); it.removeListener(listener) }
        gps.stop()
        stateJob?.cancel(); stateJob = null
        loginJob?.cancel(); loginJob = null; ecuLoggedIn.value = false
        switchJob?.cancel(); switchJob = null; dashSwitch.value = emptyMap()
        state.value = SessionState.Idle
        target.value = null
    }

    /** 目前用的車上熱點（顯示用）。 */
    val ecuAp get() = platform.ecuAp

    // ---------------- 分身鏡射 ----------------
    val uplink = MutableStateFlow<UplinkLink?>(null)

    /** 開關、連線、斷線、換表都在這把鎖下改 session／uplink，避免互相蓋掉（例如關掉同步時剛好連上，又開了新的）。 */
    private val uplinkLock = SynchronizedObject()

    /** 拿掉並關掉目前的同步；同步開著、而且 [s] 仍是目前的連線才開新的。呼叫者要持有 [uplinkLock]。 */
    private fun replaceUplinkLocked(s: Session?, t: Target? = target.value, table: rx.protocol.ChannelTable? = s?.table) {
        if (s == null || s !== session) return
        uplink.value?.let { u -> s.removeListener(u); uplink.value = null; scope.launch { u.close() } }
        if (uplinkEnabled && t != null && table != null) startUplink(s, t, table)
    }

    private fun startUplink(s: Session, t: Target, table: rx.protocol.ChannelTable) {
        // QB 燒錄中不把原始幀送到電腦（裡面有進 bootloader 的金鑰與韌體內容）；燒完由 [quickBurn] 重新開
        if (qbBurning.value) return
        // 只走配對過的加密連線；沒配對（或讀不到配對資料）就不送，不退回舊的明文串流
        val pc = syncComputer.value ?: run { log("Live sync off: pair with XenoBrex first"); return }
        val host = uplinkAddr.substringBeforeLast(':')
        val port = uplinkAddr.substringAfterLast(':').toIntOrNull() ?: UPLINK_PORT
        val id = WallClock.format(WallClock.nowMs(), "yyyyMMdd_HHmmss") + "_" + platform.deviceName.replace(' ', '_')
        val info = mapOf(
            "ECU SN" to (if (t is Target.Demo) "REPLAY" else ""), "Table ID" to "", "Product ID" to "",
            "rx.version" to platform.appVersion, "rx.target" to t.toString(), "rx.preset" to presetId,
            "rx.device" to platform.deviceName, "rx.defs" to (builtinKey.value ?: ""),
            // 匯入的定義檔沒有平台代號：給序號，XB 用它對自己的定義檔
            "rx.defs_serial" to (registry.value?.serial ?: ""),
        )
        val u = platform.startUplink(host, port, { rx.session.uplinkHello(id, table, info) }, pc, syncMe) ?: return
        s.addListener(u)
        uplink.value = u
        log("Sync -> $host:$port (id $id, paired with ${pc.name})")
    }

    // ---------------- 跟 XB 同步（配對、上傳錄製、油圖定義包） ----------------
    /** 這支手機的同步身分：id 第一次用時亂數產生。 */
    val syncMe: SyncMe
        get() {
            val id = prefs.getString("syncId", null) ?: kotlin.random.Random.nextBytes(12).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
                .also { prefs.putString("syncId", it) }
            return SyncMe(id, platform.deviceName)
        }

    /** 開改密碼確認框那一刻的連線（[passwordTicket]）：按下確認時還要是這一條，中間斷過線、換了 ECU 就不送。 */
    class PasswordTicket internal constructor(internal val session: Session, internal val generation: Long)

    /** 目前這條連線的改密碼憑證；沒連線、體驗模式回 null。開確認框時拿。 */
    fun passwordTicket(): PasswordTicket? {
        val s = session ?: return null
        if (target.value !is Target.Ecu) return null
        return PasswordTicket(s, s.generation)
    }

    /** [changeEcuPassword] 的結果。 */
    sealed interface PasswordOutcome {
        /** ECU 改了；[saved]＝手機也存好了新密碼（false＝這次連線照用新密碼，但沒存成，下次連線前要使用者自己在連線視窗輸入）。 */
        class Changed(val saved: Boolean) : PasswordOutcome
        /** 確定沒改。 */
        class NotChanged(val reason: String) : PasswordOutcome
        /** 送出去了但沒收到回覆：ECU 可能已經改了。手機仍存著舊密碼、這次連線也仍用舊密碼。 */
        class Unknown(val reason: String) : PasswordOutcome
    }

    /**
     * 改 ECU 的調校密碼：用這次登入的密碼當舊密碼。ECU 回成功才把新密碼存起來，之後連線用新的。
     * [ticket]＝開確認框時的連線（[passwordTicket]）：連線換過就不送。體驗模式不改。不會丟例外。
     */
    /** 最近一次改密碼的結果（設定頁顯示；開新的確認框時清掉）。留在這裡：送出後離開設定頁，回來還看得到。不含密碼本身。 */
    val passwordOutcome = MutableStateFlow<PasswordOutcome?>(null)

    suspend fun changeEcuPassword(new: Int, ticket: PasswordTicket?): PasswordOutcome = changeEcuPasswordNow(new, ticket).also { passwordOutcome.value = it }

    private suspend fun changeEcuPasswordNow(new: Int, ticket: PasswordTicket?): PasswordOutcome {
        ticket ?: return PasswordOutcome.NotChanged("not connected")
        if (target.value !is Target.Ecu || session !== ticket.session) return PasswordOutcome.NotChanged("the ECU connection changed")
        if (qbBurning.value) return PasswordOutcome.NotChanged("QB in progress")
        // 送出之後到存好新密碼不能被中斷（例如離開設定頁）：ECU 已經改了而手機沒存，下次就登不進去
        return withContext(kotlinx.coroutines.NonCancellable) {
            val result = try { ticket.session.changePassword(loginPassword, new, ticket.generation) }
                catch (e: Exception) { Session.PasswordChange.Unknown(e.message ?: e::class.simpleName ?: "error") }
            when (result) {
                Session.PasswordChange.Changed -> {
                    loginPassword = new
                    ecuPasswordIsDefault.value = new == DEFAULT_ECU_PASSWORD
                    val saved = rememberEcuPassword(new.toString().padStart(6, '0'))
                    log("Tuning password change: ok" + if (saved) "" else " (but the new password could not be stored on this phone)")
                    PasswordOutcome.Changed(saved)
                }
                is Session.PasswordChange.NotChanged -> PasswordOutcome.NotChanged(result.reason).also { log("Tuning password change: not changed (${result.reason})") }
                is Session.PasswordChange.Unknown -> PasswordOutcome.Unknown(result.reason).also { log("Tuning password change: sent, result unknown (${result.reason})") }
            }
        }
    }

    /** 掛錄製器（[startRecordingNow]）與宣告 QB 開始（[quickBurn]）互斥。 */
    private val recLock = SynchronizedObject()
    /** 目前的錄製器掛在哪一條連線上（拿著 [recLock] 讀寫）。 */
    private var recordingOn: Session? = null

    /**
     * QB 的結果：[error]＝null 是完成；[differs]＝燒完讀回跟原廠檔不同的表（名稱）。
     * [started]＝有送出東西（false＝開始前就停了，ECU 沒動）。
     */
    class QbResult(val error: String?, val differs: List<String> = emptyList(), val started: Boolean = true)

    /**
     * QB 整顆燒錄（[QuickBurnFlow]）：[s] 要還是目前這條、連到 ECU 的線。照 [plan] 燒（[Session.quickBurn]：寫入閘門只放這份計畫的幀、
     * 照順序、各一次），燒完比 ECU 回報的 IO 與校正（[QuickBurn.verdict]）。整段不能中斷。之後調校密碼是出廠 888888，手機存的密碼也清掉。
     * 校正總和不同時，等連線用 888888 重新登入，整份讀回跟 [stock] 比，把不同的表告訴使用者（ECU 會照 MAP 套用騎乘按鈕的值）。
     */
    suspend fun quickBurn(s: Session, generation: Long, plan: List<xb.link.QuickBurn.Group>, cCode: Int, io: ByteArray, cal: ByteArray, stock: xb.tune.Tune,
                          progress: (Int, Int) -> Unit): QbResult = withContext(kotlinx.coroutines.NonCancellable) {
        // 整段拿著連線／斷線的鎖：排在前面的連線、斷線先做完（之後下面的檢查會發現連線換了），燒錄中的要求在 [connect]／[disconnect] 擋下
        lifecycle.withLock {
            qbEpoch++
            disconnectAfterQb = null
            // 跟掛錄製器同一把鎖（[startRecordingNow]）：這之後不會再有錄製器掛上，已經掛上的由下面的 stopRecording 收掉
            synchronized(recLock) { qbBurning.value = true }
            val result = try { quickBurnLocked(s, generation, plan, cCode, io, cal, stock, progress) }
            finally {
                qbBurning.value = false
                // 燒錄中停掉的同步：連線還在就重新開
                synchronized(uplinkLock) { replaceUplinkLocked(session) }
            }
            // 燒錄中被擋下的斷線要求：還拿著 lifecycle 鎖時補做（不會跟後面排隊的連線、斷線交錯），而且只斷當時那條連線
            val wanted = disconnectAfterQb
            disconnectAfterQb = null
            if (wanted != null && wanted === session) {
                log("QB ended: disconnecting as requested during the flash")
                disconnectInternal(); platform.onSessionActive(false)
            }
            result
        }
    }

    private suspend fun quickBurnLocked(s: Session, generation: Long, plan: List<xb.link.QuickBurn.Group>, cCode: Int, io: ByteArray, cal: ByteArray,
                                        stock: xb.tune.Tune, progress: (Int, Int) -> Unit): QbResult {
        if (target.value !is Target.Ecu || session !== s || s.generation != generation) return QbResult(Strings.get(R.string.qb_err_changed), started = false)
        // 手機保活沒生效（iOS 沒給定位權限、Android 前景服務沒在跑）：鎖屏或切到別的 App 可能讓燒錄停在一半，不開始
        if (!platform.backgroundKeepAliveActive()) return QbResult(Strings.get(R.string.qb_err_background), started = false)
        stopRecording()
        // 同步到電腦的原始幀轉送先停（裡面會有進 bootloader 的金鑰與韌體內容）；[startUplink] 在燒錄中也不會再開
        synchronized(uplinkLock) { uplink.value?.let { u -> s.removeListener(u); uplink.value = null; scope.launch { u.close() } } }
        val groups = plan.mapIndexed { i, g ->
            Session.SysGroup("${g.stage}/${g.kind} ${i + 1}", g.frames, g.timeoutMs, { f -> xb.link.QuickBurn.isReplyFor(g, f) }, { f -> xb.link.QuickBurn.accepted(g, f) },
                settleMs = if (g.kind == xb.link.QuickBurn.Kind.RESET) 200 else 0)
        }
        var acked = 0
        // ECU 確認了最後一組（重開）之後密碼就是出廠的了（Session 也改用它重新登入）：手機上的也清掉，後面核對失敗也一樣
        fun passwordReset() { rememberEcuPassword(null); loginPassword = DEFAULT_ECU_PASSWORD; ecuPasswordIsDefault.value = true }
        try {
            log("QB start: ${plan.size} groups")
            val (ioH, calH) = s.quickBurn(groups, cCode, cal.size, expectGeneration = generation,
                beforeFirstFrame = { check(platform.backgroundKeepAliveActive()) { Strings.get(R.string.qb_err_background) } }) { d, t -> acked = d; progress(d, t) }
            passwordReset()
            fun hex(v: Int) = v.toString(16)
            val v = xb.link.QuickBurn.verdict(ioH.size, ioH.checksum, calH.size, calH.checksum, io, cal)
            log("QB: ECU reports IO ${ioH.size} B sum ${hex(ioH.checksum)}, calibration ${calH.size} B sum ${hex(calH.checksum)}: $v")
            check(v != xb.link.QuickBurn.Verdict.FAILED) {
                "after QB the ECU reports IO ${ioH.size} B / ${hex(ioH.checksum)} and calibration ${calH.size} B (sent ${io.size} B and ${cal.size} B)"
            }
            val differs = if (v == xb.link.QuickBurn.Verdict.OK) emptyList() else runCatching {
                kotlinx.coroutines.withTimeout(60_000) { s.loggedIn.first { it } }
                val after = xb.link.EcuSync.readAll(s, stock)
                xb.link.EcuSync.differences(after, stock).map { "${it.def.absId} ${it.def.name}" } + after.failed.map { "${it.def.absId} ${it.def.name} (unreadable)" }
            }.getOrElse { listOf("read-back failed: ${it.message}") }
            log("QB done; tuning password back to the default" + if (differs.isEmpty()) "" else "; differs from stock: ${differs.joinToString()}")
            return QbResult(null, differs)
        } catch (e: Exception) {
            if (acked == plan.size) passwordReset()
            val started = e !is Session.QbNotStarted
            return QbResult((e.message ?: e::class.simpleName ?: "error").also { log(if (started) "QB failed: $it" else "QB not started: $it") }, started = started)
        }
    }

    /** 配對過的 XB；token 存在 [secrets] 的 syncToken。 */
    val syncComputer = MutableStateFlow(loadComputer())

    private fun loadComputer(): SyncComputer? {
        val idName = prefs.getString("syncComputer", null) ?: return null
        val tok = secrets.get(SYNC_TOKEN_SLOT)?.takeIf { it.length == 64 } ?: return null
        return SyncComputer(idName.substringBefore('|'), idName.substringAfter('|'),
            ByteArray(32) { tok.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
    }

    private fun syncHostPort(): Pair<String, Int> =
        uplinkAddr.substringBeforeLast(':').ifEmpty { uplinkAddr } to (uplinkAddr.substringAfterLast(':', "").toIntOrNull() ?: UPLINK_PORT)

    /** 用 XB 畫面上的配對碼配對。成功回 null，失敗回原因（給畫面顯示）。 */
    suspend fun pairWithComputer(code: String): String? {
        if (!platform.hasLocalNetwork()) return "no-lan"
        val (host, port) = syncHostPort()
        return try {
            val pc = platform.syncPair(host, port, syncMe, code)
            // 配對資料存不進手機就不算配對成功（不然這次看起來好了，重開 App 之後配對就不見）
            if (!runCatching { secrets.put(pc.token.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }, SYNC_TOKEN_SLOT) }.getOrDefault(false)) {
                log("Pairing with ${pc.name} could not be stored on this phone")
                return "could not store the pairing on this phone"
            }
            prefs.putString("syncComputer", "${pc.id}|${pc.name}")
            syncComputer.value = pc
            log("Paired with ${pc.name} ($host:$port)")
            restartUplink()
            null
        } catch (e: SyncRefusedException) {
            e.cause?.let { log("Pairing failed (${e.reason}): $it") }
            e.reason
        } catch (e: Exception) {
            e.message ?: e::class.simpleName ?: "error"
        }
    }

    fun unpairComputer() {
        prefs.putString("syncComputer", null); secrets.put(null, SYNC_TOKEN_SLOT)
        syncComputer.value = null
        restartUplink()
    }

    /** 連線中的同步換成新的設定（配對、取消配對後）。 */
    private fun restartUplink() = synchronized(uplinkLock) { replaceUplinkLocked(session) }

    sealed interface SyncStatus {
        object Idle : SyncStatus
        class Running(val done: Int, val total: Int) : SyncStatus
        class Done(val outcome: SyncOutcome, val defsSaved: Boolean, val tunePackSaved: Boolean = false) : SyncStatus
        class Failed(val reason: String) : SyncStatus
    }
    val syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)

    /** 跟 XB 同步一次：上傳 XB 還沒有的錄製（打包成 .xbl），順便拿油圖定義包。 */
    fun syncNow() {
        val pc = syncComputer.value ?: return
        if (syncStatus.value is SyncStatus.Running) return
        if (!platform.hasLocalNetwork()) { syncStatus.value = SyncStatus.Failed("no-lan"); return }
        syncStatus.value = SyncStatus.Running(0, 0)
        scope.launch {
            val (host, port) = syncHostPort()
            val busy = recording.value?.dir?.name
            val rides = SessionDir.list(sessionsRoot).map { it.dir.name }.filter { it != busy && !it.startsWith("DEMO") }
            val work = Path(platform.cacheDir, "sync")
            syncStatus.value = try {
                val out = platform.syncNow(host, port, syncMe, pc, rides, { name ->
                    runCatching {
                        val f = Path(work, "$name.xbl")
                        rx.session.XblPack.pack(Path(sessionsRoot, name), f, Path(work, "stage_$name"), rx.session.ShareExport.Mode.DIAGNOSTIC, "ReX ${platform.appVersion}")
                        f
                    }.getOrNull()
                }, mapDefsRequest(), tunePackRequest()) { done, total -> syncStatus.value = SyncStatus.Running(done, total) }
                val saved = out.defs?.let { saveMapDefs(it.encodeToByteArray()) == null } == true
                val tpErr = out.tunePack?.let { tuning.savePack(it) }
                log("Synced with ${pc.name}: ${out.uploaded.size} uploaded, ${out.alreadyThere} already there, ${out.failed.size} failed" +
                    (out.defsError?.let { "; map definitions: $it" } ?: if (saved) "; map definitions updated" else "") +
                    (out.tunePackError?.let { "; tune pack: $it" } ?: tpErr?.let { "; tune pack not saved: $it" } ?: if (out.tunePack != null) "; tune pack updated" else ""))
                SyncStatus.Done(out, saved, out.tunePack != null && tpErr == null)
            } catch (e: SyncRefusedException) {
                e.cause?.let { log("Sync failed (${e.reason}): $it") }
                SyncStatus.Failed(e.reason)
            } catch (e: Exception) {
                SyncStatus.Failed(e.message ?: e::class.simpleName ?: "error")
            } finally {
                runCatching { Fs.delete(work) }
            }
        }
    }

    /** 要哪個型號的定義包：這次（或上次）連線讀到的 ECU 型號；都沒有就照目前用的定義檔平台、不篩版本。 */
    private fun mapDefsRequest(): Map<String, String> {
        val v = prefs.getString("lastVehicle", null)?.split('|')
        return if (v != null && v.size >= 3 && v[0].isNotEmpty()) mapOf("map_type" to v[0], "c" to v[1], "table_id" to v[2])
        else mapOf("platform" to (builtinKey.value ?: "S3"))
    }

    /** 要哪台車的調校包：這次（或上次）連線讀到的 ECU 型號；沒讀過就不要。 */
    private fun tunePackRequest(): Map<String, String>? {
        val v = prefs.getString("lastVehicle", null)?.split('|') ?: return null
        return if (v.size >= 3 && v[0].isNotEmpty() && v[2].isNotEmpty()) mapOf("map_type" to v[0], "c" to v[1], "table_id" to v[2]) else null
    }

    /** 使用者匯入的 XTune 金鑰與定義檔（手機自己做調校包、存加密調校檔、QB 解韌體用）。 */
    val xtune = XTuneDefs(platform, ::log)

    /** QB 整顆燒錄（實驗功能）。 */
    val qb = QuickBurnFlow(this)

    /** 即時調校（1.0）。 */
    val tuning = Tuning(this, scope)

    // ---------------- 油圖頁（只看不改） ----------------
    private val mapDefsDir: Path get() = Path(platform.filesDir, "mapdefs")

    /** 存著的油圖定義包：平台代號（S3、X2…）→ 定義。 */
    val mapDefs = MutableStateFlow<Map<String, rx.session.MapDefs>>(emptyMap())

    init {
        scope.launch {
            mapDefs.value = Fs.list(mapDefsDir).filter { it.name.endsWith(".json") }.mapNotNull { f ->
                runCatching { rx.session.MapDefs.parse(Fs.readText(f)) }.getOrNull()?.let { it.platform to it }
            }.toMap()
            // 夜櫻：匯入過 XTune、卻還沒有油圖定義（沒跟電腦同步過）：用手機上的定義檔自己做
            // 手機自己做過的（app＝Yozakura）也重做一次：新版的做法（例如補上中文表名）才會套用
            if (mapDefs.value.isEmpty() || mapDefs.value.values.any { it.app == "Yozakura" }) runCatching { buildMapDefsFromXTune(replace = false) }
        }
    }

    /**
     * 夜櫻：用匯入的 XTune 定義檔在手機上做油圖定義包（每個平台一份，見 [MapDefsBuilder]）。回做好幾份。
     * [replace]＝false：跟 XenoBrex 同步來（照版本篩過）的平台不蓋掉；手機自己做的照樣重做。
     */
    suspend fun buildMapDefsFromXTune(replace: Boolean = true): Int = withContext(Dispatchers.Default) {
        val pack = xtune.pack() ?: return@withContext 0
        var n = 0
        for (p in pack.platforms) {
            if (!replace && mapDefs.value[p.definition]?.let { it.app != "Yozakura" } == true) continue
            val json = runCatching { MapDefsBuilder.build(pack, p, "Yozakura") }.getOrNull() ?: continue
            if (saveMapDefs(json.encodeToByteArray()) == null) n++
        }
        n
    }

    /** 收下一份定義包（XB 同步來的或使用者選的檔）。成功回 null，否則回原因。 */
    fun saveMapDefs(bytes: ByteArray): String? {
        val d = try { rx.session.MapDefs.parse(bytes.decodeToString()) } catch (e: Exception) { return e.message ?: "invalid" }
        if (d.platform.isBlank() || d.platform.any { !it.isLetterOrDigit() && it != '_' }) return "invalid platform"
        Fs.writeBytes(Path(mapDefsDir, "${d.platform}.json"), bytes)
        mapDefs.value = mapDefs.value + (d.platform to d)
        log("Map definitions: ${d.tables.size} tables for ${d.mapType.ifEmpty { d.platform }} C${d.c ?: "*"} (${d.app})")
        return null
    }

    /** 目前這台 ECU（沒連就用目前的定義檔平台）用的油圖定義。 */
    fun currentMapDefs(): rx.session.MapDefs? {
        val key = session?.platform?.value?.controlFile ?: builtinKey.value ?: return mapDefs.value.values.firstOrNull()
        return mapDefs.value[key]
    }

    /** 從 ECU 讀一張表的每一列（原始值）；讀不到回 null 和原因。 */
    suspend fun readMapRows(id: Int, rows: Int, cols: Int, bytes: Int): Result<List<LongArray>> {
        val s = session ?: return Result.failure(IllegalStateException("not connected"))
        val out = ArrayList<LongArray>(rows)
        for (r in 0 until rows) {
            val d = s.readObject(0x3000 + id, r, block = cols * bytes > 4).getOrElse { return Result.failure(it) }.first
            out += rx.session.MapDefs.decodeRow(d, cols, bytes) ?: return Result.failure(IllegalStateException("row $r: ${d.size} bytes, expected ${cols * bytes}"))
        }
        return Result.success(out)
    }

    // ---------------- 錄製 ----------------
    /** 這次連線讀到的車子型號（車種代碼、V／C／A）；換連線就重讀。 */
    private var vehicleInfo: Map<String, String>? = null
    private var vehicleInfoFor: Pair<Session, Long>? = null
    private var startingRecording = false

    /**
     * 讀 ECU 的型號：0x1018 sub 6／8／9＝V／C／A，表 1001＝車種代碼（例 05_18_10_01）。唯讀，每次連線只讀一次，
     * 帶進 loga 表頭的 Table ID 與 .xbl 的車子型號。讀不到就空著，不影響錄製。
     */
    /** 調校用：這條連線讀到的型號（同 [readVehicle]，讀過就不再讀）。 */
    /** 這條連線上 ECU 的型號。[fresh]＝不用快取、一定重讀（開始調校時）。 */
    internal suspend fun vehicleOf(s: Session, fresh: Boolean = false): Map<String, String> = readVehicle(s, fresh)

    private suspend fun readVehicle(s: Session, fresh: Boolean = false): Map<String, String> {
        // 快取綁連線代號：Session 物件會跨好幾條 TCP 連線，重連後可能是另一台 ECU
        if (!fresh && vehicleInfoFor?.let { it.first === s && it.second == s.generation } == true) vehicleInfo?.let { return it }
        val gen = s.generation
        val out = LinkedHashMap<String, String>()
        kotlinx.coroutines.withTimeoutOrNull(5_000) { s.loggedIn.first { it } }
        for ((sub, key) in listOf(6 to rx.session.XblPack.INFO_V, 8 to rx.session.XblPack.INFO_C, 9 to rx.session.XblPack.INFO_A)) {
            s.readObject(0x1018, sub, block = false).getOrNull()?.first?.takeIf { it.isNotEmpty() }?.let { d ->
                out[key] = ((d[0].toInt() and 0xFF) or (if (d.size > 1) (d[1].toInt() and 0xFF) shl 8 else 0)).toString()
            }
        }
        s.readObject(0x3000 + 1001, 0, block = false).getOrNull()?.first?.takeIf { it.size == 4 }?.let { d ->
            val v = (0 until 4).fold(0L) { a, i -> a or ((d[i].toLong() and 0xFF) shl (8 * i)) }
            out["Table ID"] = rx.session.XblPack.tableIdText(v)
        }
        log("ECU model: ${out["Table ID"] ?: "vehicle code not read"}, V${out[rx.session.XblPack.INFO_V] ?: "?"} C${out[rx.session.XblPack.INFO_C] ?: "?"}")
        vehicleInfo = out; vehicleInfoFor = s to gen
        // 同步時跟 XB 要這個型號的油圖定義包
        val mapType = s.platform.value?.let(rx.session.XblPack::mapType)
        if (mapType != null && out["Table ID"] != null) prefs.putString("lastVehicle", "$mapType|${out[rx.session.XblPack.INFO_C] ?: ""}|${out["Table ID"]}")
        return out
    }

    /** 開始錄製。實車先讀型號（約一秒內）再開檔；體驗模式不讀。 */
    fun startRecording() {
        val s = session ?: return
        // 一次只有一個「開始錄製」在進行（自動錄製與手動按鈕可能同時來）：資格檢查與占位在同一把鎖下，
        // 不會兩個都過了檢查、各建一個（或同名的）資料夾。QB 燒錄中不錄（原始幀裡有進 bootloader 的金鑰與韌體內容）
        val mine = synchronized(recLock) {
            if (qbBurning.value || recording.value != null || startingRecording) false else { startingRecording = true; true }
        }
        if (!mine) return
        scope.launch {
            try {
                val vehicle = if (target.value is Target.Demo) emptyMap() else readVehicle(s)
                if (session === s) startRecordingNow(s, vehicle)
            } finally { startingRecording = false }
        }
    }

    private fun startRecordingNow(s: Session, vehicle: Map<String, String>) {
        val layout = currentLayout ?: return
        if (recording.value != null || qbBurning.value || session !== s) return
        val label = if (target.value is Target.Demo) "DEMO" else "ECU"
        val dir = Recorder.newSessionDir(sessionsRoot, label)
        val info = mapOf(
            "ECU SN" to (if (label == "DEMO") "REPLAY" else ""),
            "Table ID" to (vehicle["Table ID"] ?: ""), "Product ID" to "",
        ) + vehicle.filterKeys { it != "Table ID" } + mapOf(
            "rx.version" to platform.appVersion,
            "rx.target" to (target.value?.toString() ?: ""),
            "rx.preset" to presetId,
            "rx.device" to platform.deviceName,
            "rx.node" to s.node.toString(),
        )
        val rec = Recorder(dir, layout, info,
            extras = (if (gpsEnabled.value) gps.logColumns() else emptyList()) + powerColumns(layout),
            nanoTime = platform::elapsedNanos, clockDomain = "platform.elapsedNanos")
        rec.onEvent(platform.elapsedNanos(), "Recording started: ${layout.table.entries.size} ch, ${layout.columns.size} columns")
        // 掛上錄製器跟「QB 開始」在同一把鎖下：上面建檔的期間 QB 開始了（它的停錄那時看不到這個還沒掛上的錄製器），就不掛、把剛建的丟掉——
        // 不然燒錄的原始幀（進 bootloader 的金鑰、韌體內容）會被錄進可以分享、同步的檔案
        // 也要還是同一條連線：建檔的期間斷線了（[disconnectInternal] 在同一把鎖下把 session 清掉），就不掛到已經拆掉的連線上
        val attached = synchronized(recLock) {
            if (qbBurning.value || recording.value != null || session !== s) false
            else { s.addListener(rec); recordingOn = s; liveMarks.value = emptyList(); resetRide(); recording.value = rec; true }
        }
        if (!attached) {
            runCatching { rec.abandon() }
            runCatching { Fs.delete(dir) }
            return
        }
        log("Recording -> ${dir.name}")
    }

    /**
     * ReX 自己的欄位：MGU／BMS 電功率（V×A，保留來源電流正負號；BMS 正＝充電、負＝放電）。接在最後、VarID 用 XTune 沒用到的 -9100／-9101，
     * 其他欄位順序不變，XTune 和其他工具照樣讀前面的官方欄。車上沒 MGU／BMS 就不加。
     */
    private fun powerColumns(layout: DecodedLayout): List<Recorder.ExtraColumn> = buildList {
        fun pair(v: Int, a: Int) = layout.indexOf(v) >= 0 && layout.indexOf(a) >= 0
        fun w(raw: LongArray, v: Int, a: Int) = DerivedChannels.product(layout.physical(v, raw), layout.physical(a, raw))
        if (pair(163, 164)) add(Recorder.ExtraColumn(DerivedChannels.MGU_POWER, "ReX", "MGU_Power", 0) { w(it, 163, 164) })
        if (pair(1432, 1433)) add(Recorder.ExtraColumn(DerivedChannels.BMS_POWER, "ReX", "BMS_Power", 0) { w(it, 1432, 1433) })
    }

    fun stopRecording() = stopRecording(session)

    private fun stopRecording(from: Session?) {
        // 從連線上拿掉錄製器、清掉參照、清掉即時標記在同一個鎖區段：出了這一段，這個錄製器就不會再收到任何幀——
        // QB 宣告開始（同一把鎖）之後看到 recording 是空的，就真的沒有錄製器掛在連線上。收檔留在鎖外做
        val rec = synchronized(recLock) {
            recording.value?.also { r ->
                (recordingOn ?: from)?.removeListener(r)
                recordingOn = null
                recording.value = null
                liveMarks.value = emptyList()
            }
        } ?: return
        runCatching { rec.onEvent(platform.elapsedNanos(), "Recording stopped: ${rec.rounds} rounds") }
        try {
            rec.close()
        } catch (e: Exception) {
            // 收不完（例：儲存空間滿了）：關檔放棄沒寫出去的部分，這筆錄製的 meta 看得出沒收完
            rec.abandon()
            log("Recording did not finalize: ${e.message ?: e::class.simpleName}")
        }
        // recording 與即時標記已經在上面鎖裡清掉了：這裡不再清一次——收檔的期間可能已經掛上新的錄製器
        log("Recording stopped: ${rec.rounds} rounds, ${rec.frames} frames")
        val dir = rec.dir
        if (!dir.name.startsWith("DEMO") && rec.rounds > 0) postRideJob = scope.launch {
            val r = runHealth(dir, notify = true)
            if (r != null && aiAuto.value && r.runningSec >= EngineHealth.MIN_RUNNING_SEC && aiKey(aiProvider.value) != null) aiExplain(dir)
        }
    }

    /** 錄製中打一個標記；[label] 拿到這筆錄製裡的編號（從 1 起）。沒在錄回 null。 */
    fun mark(label: (Int) -> String): Recorder.Mark? {
        val rec = recording.value ?: return null
        val m = rec.mark(label) ?: return null
        liveMarks.value = rec.marks
        val text = "Mark: ${label(m.n)}"
        uplink.value?.onEvent(platform.elapsedNanos(), text)
        log(text)
        return m
    }

    companion object {
        val DEFAULT_MONITOR = listOf(
            20, 22, 24, 25, 26, 27, 28, 29, 30, 33, 34, 35, 44, 45, 46, 51, 52, 53, 55, 61, 66, 70, 72, 77, 78, 82, 88,
            124, 130, 144, 1183, 1265, 1420, 1427, 1428, 1429, 1430, 1431, 1432, 1433, 1434, 1435, 1436, 1437,
        )
        /**
         * 進階直向兩條 `RaceDBVars_V`="25,34"（SA、TPS%）、進階橫向斜條 `RaceDBVars_H`="34"、
         * 巡航兩格 `SimpleDBVars`="34,55"（TPS%、AFR_WBO2）。
         */
        val DEFAULT_SLOTS = mapOf(
            // 只放每台車都有的通道（BMS／MGU 沒裝就沒有）：GPS 車速、TPS、平均油耗、Fuel_CL、馬力、扭力
            "race1" to PhoneGps.SPEED_ID, "race2" to 34, "race3" to 53, "race4" to 22, "raceH" to 34,
            "cruise1" to 34, "cruise2" to PhoneGps.SPEED_ID, "cruise3" to 22, "cruise4" to 53, "cruise5" to 1420, "cruise6" to 1427,
        )
        const val AUTO_RECORD_DEFAULT = true
        /** 熄火（或收不到資料）多久算一趟騎完。 */
        const val RIDE_END_MS = 5 * 60_000L
        /** 連上後一直沒有資料，多久自己停（App 在背景時）。 */
        const val NEVER_STREAMED_STOP_MS = 30 * 60_000L
        /** 騎完停車後沒有資料，多久自己停（App 在背景時）。 */
        const val PARKED_STOP_MS = 60 * 60_000L
        /** 沒資料多久先關 GPS。 */
        const val GPS_PAUSE_MS = 60_000L
        /** 使用者自己中斷後，多久內不自動連。 */
        const val USER_STOP_HOLD_MS = 30 * 60_000L
        const val OPEN_MAP = "map"
        const val OPEN_HEALTH = "health"
        /** 夜櫻：切到監控分頁（開始重播紀錄之後）。 */
        const val OPEN_MONITOR = "monitor"
        const val AI_FILE = "ai.txt"
        const val ALERT_MAP = 101
        const val ALERT_HEALTH = 102
        const val UPLINK_PORT = 6680
        const val SYNC_TOKEN_SLOT = "syncToken"
        val SLOT_MAX = mapOf("race" to 4, "cruise" to 6)

        /**
         * 儀表燈號／多功能鈕要的狀態通道，預設組沒有就連線時補上：Fuel5 #4（AT）、Mode1 #9（過熱）、Malf8 #16（引擎燈）、
         * TCStatus #125（TC）、MGU_Mode2／4 #160／162＋MGU_Energy_Percent #1398（EB）、IOModule_Indicator_Status #973（Pit／LC）。
         */
        val DASH_CHANNELS = listOf(4, 9, 16, 125, 130, 160, 162, 973, 1398)
        /**
         * 開關狀態要直接讀 ECU 物件的儀表鈕（XTune 這三顆讀的也是校正表開關）。
         * TC 的即時通道 TCStatus.TCEnable 在開關打開、車子靜止時仍是 0（實車），騎乘中來回跳；EB 沒有對應的即時通道。
         * Pit／LC 的即時位元就是原版用的來源，不必另讀。
         */
        val ECU_SWITCH_FUNS = setOf(DashFn.AT, DashFn.TC, DashFn.EB)
        val RPM_MAXES = listOf(10, 12, 16)

        fun tableFor(p: Presets.Preset, reg: ChannelRegistry): rx.protocol.ChannelTable {
            val base = if (p.id == Presets.ALL_CHANNELS.id) Presets.allAbsids(reg) else p.absids
            return Presets.table(p.copy(absids = base + DASH_CHANNELS), reg)
        }
    }
}

/** 已錄製的 session 夾。 */
data class SessionDir(val dir: Path, val sizeBytes: Long, val rounds: Long?, val frames: Long?, val marks: List<Recorder.Mark> = emptyList()) {
    companion object {
        private val ROUNDS = Regex("\"rounds\": (\\d+)")
        private val FRAMES = Regex("\"frames\": (\\d+)")
        private const val MAX_EVENTS_FOR_MARKS = 2L shl 20
        fun list(root: Path): List<SessionDir> = Fs.list(root).filter { Fs.isDir(it) }
            .sortedByDescending { it.name.substringAfter('_') } // 依時間（ECU_／DEMO_ 前綴不影響），最新在上
            .map { d ->
                val metaFile = Path(d, "meta.json")
                val meta = if (Fs.exists(metaFile)) Fs.readText(metaFile) else ""
                // 事件檔通常只有幾十 KB；異常大的不為了列標記整檔讀進來
                val events = Path(d, "events.jsonl")
                val marks = if (Fs.size(events) in 1..MAX_EVENTS_FOR_MARKS) runCatching { Recorder.parseMarks(Fs.readText(events)) }.getOrDefault(emptyList()) else emptyList()
                SessionDir(d, Fs.walkFiles(d).sumOf { Fs.size(it) },
                    ROUNDS.find(meta)?.groupValues?.get(1)?.toLong(), FRAMES.find(meta)?.groupValues?.get(1)?.toLong(), marks)
            }
    }
}
