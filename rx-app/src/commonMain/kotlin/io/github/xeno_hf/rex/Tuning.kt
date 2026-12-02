package io.github.xeno_hf.rex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import rx.session.Session
import rx.session.SessionState
import rx.session.WallClock
import xb.link.EcuSync
import xb.link.LiveTuning
import kotlinx.coroutines.sync.withLock
import xb.link.LiveEditor
import xb.link.Snapshot
import xb.tune.CalCommands
import xb.tune.Tune
import xb.tune.TunePack
import xb.container.TuneIo
import xb.container.TunePackFiles
import io.github.xeno_hf.rex.res.R
import io.github.xeno_hf.rex.ui.Strings

/**
 * 功能專頁的命令（xb-tune [CalCommands]）：RPC 上的 SDO 命令幀、0x680／0x689 的廠商訊框。
 * 寫入閘門只在調校模式開著時問這裡。
 */
internal fun calCommandAllowed(f: rx.protocol.Frame): Boolean =
    if (f.canId == 0x680 || f.canId == 0x689) CalCommands.rawAllowed(f.canId, f.data) else CalCommands.frameAllowed(f.data)

/**
 * ReX 1.0 即時調校：跟 XB 桌面版用同一份程式（xb-tune 的 [Tune]、xb-link 的 [EcuSync]／[LiveTuning]），
 * 寫入走 ReX 的 [Session]（同一條監控連線、每一幀過寫入閘門的調校模式）。
 *
 * 流程照 XB：
 * 1. 調校包（XB 同步來的 [TunePack]）的清單與裡面的範本要一致，而且跟這台 ECU 的平台、V、C、車種代號（Table ID）
 *    全部對上（[EcuSync.compatibility]），否則不開始。
 * 2. 整份讀回 ECU，備份（未加密的調校檔 XML，XB 打得開）存好並讀回確認之後，才開調校模式；
 *    只准寫讀得到、已備份的表。讀不到的表鎖住。備份存不起來就不開始。
 * 3. 改格子停手 1.2 秒送整列並讀回（同 XTune）；ECU 拒絕的表鎖住、讀回不同照 ECU 為準。
 * 4. 還原＝把開始時讀回的值一列一列重寫並讀回確認（[LiveTuning.restore]，不整包寫 flash）。官方不送存檔命令，ECU 關電門自己存。
 *
 * 連線斷了、換了平台：[Session] 立刻收回寫入授權，這裡也停止調校；重連後要重新開始（重新讀回、重新備份）。
 */
class Tuning(private val repo: Repo, private val scope: CoroutineScope) {
    class Work(
        val opened: TunePack.Opened,
        val session: Session,
        val live: LiveTuning,
        val snapshot: Snapshot,
        val backup: Path,
        /** ECU 上讀不到的表（不能改）。 */
        val unreadable: Set<Int>,
        /** 開始時的連線代號（[Session.generation]）。 */
        val generation: Long,
    ) {
        val tune: Tune get() = opened.tune
    }

    sealed interface State {
        data object Idle : State
        /** 沒有這台 ECU 的調校包：要先在 XB 那邊同步（或匯入）。 */
        class NoPack(val mapType: String?, val tableId: String?) : State
        data object Opening : State
        class Reading(val done: Int, val total: Int) : State
        class Ready(val work: Work) : State
        class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** 編輯器內容變了（改格、全讀、還原）：畫面重畫用。 */
    val revision = MutableStateFlow(0)

    val work: Work? get() = (_state.value as? State.Ready)?.work

    /** 只給桌面預覽用：直接把一份假的調校工作放上畫面（不連線、不讀寫）。 */
    internal fun previewReady(w: Work) { _state.value = State.Ready(w); revision.value++ }

    private var job: Job? = null
    private var watch: Job? = null
    /** 目前這一次準備（[start]）的記號；停止（[stopInternal]）時清掉。 */
    @kotlin.concurrent.Volatile private var starting: Any? = null

    private val packDir: Path get() = Path(repo.platform.filesDir, "tunepacks")
    private val backupDir: Path get() = Path(repo.platform.filesDir, "ecu-backups")

    private fun packFile(mapType: String, tableId: String) = Path(packDir, "${mapType.uppercase()}_${tableId.trim()}.zip")

    /** 存下 XB 給的調校包（ZIP）。成功回 null，否則回原因。 */
    fun savePack(zip: ByteArray): String? {
        val p = try { unzip(zip) } catch (e: Exception) { return e.message ?: "invalid" }
        if (p.mapType.isBlank() || p.tableId.isBlank() || (p.mapType + p.tableId).any { !it.isLetterOrDigit() && it != '_' }) return "invalid model"
        Fs.writeBytes(packFile(p.mapType, p.tableId), zip)
        repo.log("Tune pack: ${p.platform.definition} ${p.mapType} C${p.cCode ?: "?"} ${p.tableId} ${p.vehicle ?: ""} (${p.manifest["app"] ?: ""})")
        return null
    }

    /** 手機上有哪些車種的調校包（map type＋Table ID）。 */
    fun packs(): List<String> = Fs.list(packDir).filter { it.name.endsWith(".zip") }.map { it.name.removeSuffix(".zip") }

    private fun unzip(zip: ByteArray): TunePack {
        val files = LinkedHashMap<String, String>()
        val names = listOf(TunePack.MANIFEST, TunePack.CONTROL, TunePack.SCALES, TunePack.GROUP, TunePack.SHORT, TunePack.DESC, TunePack.TEMPLATE) +
            listOf(TunePack.CONTROL, TunePack.GROUP, TunePack.SHORT, TunePack.DESC).map { TunePack.ATTACHED + it }
        for (n in names) repo.platform.unzipFirst(zip) { it == n }?.let { (_, b) -> files[n] = b.decodeToString() }
        return TunePack.of(files)
    }

    /**
     * 這台 ECU 的調校包：先用 XB 同步來的；沒有的話，匯入過 XTune 安裝檔就在手機上做——
     * 有網路時用官方原廠檔當範本（[TunePackFiles.build]，下載過會快取），拿不到就用 XTune 版型加上 ECU 讀到的 IO 設定
     * （[TunePackFiles.fromTemplate]，不需網路）。都沒有回 null。
     */
    private suspend fun loadPack(s: Session, mapType: String, tableId: String): TunePack.Opened? {
        val f = packFile(mapType, tableId)
        val id = EcuSync.identity(s)
        val defs = repo.xtune.pack()
        if (Fs.exists(f)) {
            val synced = withContext(Dispatchers.Default) { runCatching { unzip(Fs.readBytes(f)).open() } }
            val opened = synced.getOrNull()
            val sameVersion = opened != null && id.v != null && id.c != null && opened.tune.file.vCode == id.v && opened.tune.file.cCode == id.c
            // 同一版就用它。不同版（例如 QB 升了 C 版之後留下的舊包）或打不開：手機上做得出來（匯入過 XTune）就自己做一包，
            // 做不出來才照舊回這一包，讓後面的版本檢查講清楚原因（要到電腦上重新同步）
            if (sameVersion || defs == null) return synced.getOrThrow()
            repo.log("Tune pack: the synced pack is " + (opened?.let { "V${it.tune.file.vCode} C${it.tune.file.cCode}" } ?: "unreadable") +
                " but the ECU is V${id.v ?: "?"} C${id.c ?: "?"}; making one on the phone")
        }
        defs ?: return null
        val app = "ReX ${repo.platform.appVersion}"
        val v = id.v ?: error(Strings.get(R.string.tune_err_identity))
        val c = id.c ?: error(Strings.get(R.string.tune_err_identity))
        val stock = withContext(Dispatchers.Default) {
            try { TunePackFiles.build(defs, repo.xtune.container(), mapType, tableId, app) }
            catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                repo.log("Tune pack: no official stock tune for $mapType $tableId (${e.message}); using the XTune template")
                null
            }
        }?.takeIf { files ->
            // 官方清單只有最新版：ECU 不是那一版就用版型（換版本要整顆 QB）
            val m = TunePack.parseManifest(files.getValue(TunePack.MANIFEST))
            (m["v"] == v.toString() && m["c"] == c.toString()).also { same ->
                if (!same) repo.log("Tune pack: official stock is V${m["v"]} C${m["c"]} but the ECU is V$v C$c; using the XTune template")
            }
        }
        val files = stock ?: run {
            val io = s.readIoConfig()
            withContext(Dispatchers.Default) {
                try { TunePackFiles.fromTemplate(defs, mapType, v, c, id.a ?: 0, tableId, io, app) }
                catch (e: TuneIo.NoTemplateException) { error(Strings.get(R.string.tune_err_no_template, e.platform.display)) }
            }
        }
        val opened = withContext(Dispatchers.Default) { TunePack.of(files).open() }
        repo.log("Tune pack made on the phone: ${opened.pack.platform.definition} $mapType C${opened.pack.cCode ?: "?"} $tableId " +
            (opened.pack.manifest["stock_file"]?.let { "from $it" } ?: "from the XTune template"))
        return opened
    }

    /** 開始調校：讀型號 → 找調校包 → 比平台／版本／車種 → 整份讀回、備份 → 開即時寫入。 */
    fun start() {
        // 上一次的工作還沒完全退出（包含正在取消、還沒結束的）就不開新的；QB 燒錄中也不開
        if (job?.isCompleted == false || work != null || repo.qbBurning.value) return
        val s = repo.session ?: run { _state.value = State.Failed("not connected"); return }
        // 這一次準備的記號：下面的斷線監看只取消它自己這個工作、只在它還是目前這一次時發布失敗（不去動之後新開始的那一次）
        val mine = Any()
        starting = mine
        job = scope.launch {
            val self = currentCoroutineContext()[Job]
            _state.value = State.Opening
            var gen = -1L
            // 整個準備過程中斷線或換平台：不開始
            val dropped = launch {
                s.state.first { it is SessionState.Reconnecting || it is SessionState.Stopped || it is SessionState.Connecting }
                if (starting === mine) _state.value = State.Failed(Strings.get(R.string.tune_err_dropped))
                self?.cancel()
            }
            try {
                withTimeoutOrNull(8_000) { s.loggedIn.first { it } }
                    ?: run { _state.value = State.Failed(Strings.get(R.string.tune_err_login)); return@launch }
                gen = s.generation
                val info = repo.vehicleOf(s, fresh = true)
                val platform = s.platform.value
                val mapType = platform?.let(rx.session.XblPack::mapType)
                val tableId = info["Table ID"]
                if (mapType == null || tableId == null) { _state.value = State.NoPack(mapType, tableId); return@launch }
                val opened = loadPack(s, mapType, tableId) ?: run { _state.value = State.NoPack(mapType, tableId); return@launch }
                val tune = opened.tune
                // 調校包的清單要跟裡面的範本一致（檔名只是清單算出來的，不能當證據）
                if (!opened.pack.mapType.equals(tune.file.mapType.trim(), ignoreCase = true) || opened.pack.tableId.trim() != tune.file.tableId.trim()) {
                    _state.value = State.Failed(Strings.get(R.string.tune_err_pack)); return@launch
                }
                val id = EcuSync.identity(s)
                // 用版型做的包：身分表是版型的值，填入 ECU 讀回之後才比（同 XB 的直接連線）
                val fromTemplate = opened.pack.manifest["source"] == "template"
                fun incompatible(): Boolean {
                    val why = EcuSync.compatibility(id, platform, tune) ?: return false
                    _state.value = State.Failed(Strings.get(R.string.tune_err_version, id.label(), tune.file.vCode, tune.file.cCode) + "\n" + why)
                    return true
                }
                if (!fromTemplate && incompatible()) return@launch
                // 從讀回到發布 Ready 都拿著儀表鈕的閘門（[dashGate]）：這段期間還沒有 Work，儀表鈕會直接寫 ECU、不鎖表不重讀，
                // 編輯器一開始就會是過期的（之後開別的位元或全寫會把儀表開的值蓋回去，快取與備份也是舊的）。
                // 儀表鈕在這段期間排著等，Ready 之後改走即時調校的通道（[dashWrite]）；開始之前已經在直寫的，等它做完才開始讀
                dashGate.withLock {
                val snap = EcuSync.readAll(s, tune) { d, t -> _state.value = State.Reading(d, t) }
                // 備份一定要存好、讀回一致才往下
                val text = EcuSync.backup(snap, tune, WallClock.iso(WallClock.nowMs()))
                val name = "ECU_" + WallClock.format(WallClock.nowMs(), "yyyyMMdd_HHmmss") + "_${tableId}" + (if (snap.complete) "" else "_incomplete") + ".xml"
                val backup = Path(backupDir, name)
                val saved = runCatching { Fs.writeText(backup, text); Fs.readBytes(backup).contentEquals(text.encodeToByteArray()) }
                if (saved.getOrNull() != true) {
                    repo.log("Tuning: backup not saved: ${saved.exceptionOrNull()?.message ?: "read-back differs"}")
                    _state.value = State.Failed(Strings.get(R.string.tune_err_backup)); return@launch
                }
                for (r in snap.ok) check(tune.loadRows(r.def.absId, r.rows)) { "${r.def.name}: ECU rows do not fit the tune" }
                if (fromTemplate && incompatible()) return@launch
                // 連線代號：建立時記下（應該就是開始讀回時的 gen），之後每次讀寫、換進編輯器之前都比，斷線、換了 ECU 就不再讀寫、不套
                // 功能互斥（[xb.link.Interlocks]）由即時調校在寫進 ECU 的那一刻執行：功能頁、表格編輯器、復原、儀表鈕（[dashWrite]）都經過它
                // 夜櫻的寫入保險：每張表送出前檢查（自動調校鎖、保險絲、騎車中），基準是這次開始時的備份
                val baseRows = snap.ok.associate { it.def.absId to it.rows }
                val platform = rx.protocol.EcuPlatform.ofNode(s.node)
                val live = LiveTuning(s, tune, snap, scope, log = { repo.log("Tuning: $it") }, editor = liveEditor(tune), connection = { s.generation },
                    interlocks = xb.link.Interlocks.ofNode(s.node),
                    guard = { id, def, rows -> guardWrite(id, def, rows, baseRows[id], platform) })
                val unreadable = snap.failed.map { it.def.absId }.toSet()
                // 只准寫讀得到、已備份的表；連線代號要跟開始讀回時一樣
                if (!s.enableCalibration(snap.ok.map { EcuSync.index(it.def) }.toSet(), ::calCommandAllowed, gen)) {
                    live.close()
                    _state.value = State.Failed(Strings.get(R.string.tune_err_dropped)); return@launch
                }
                dropped.cancel()
                // 開了調校模式之後、發布之前連線才掉（[dropped] 已經判了失敗並取消這件事）或換了：不發布 Ready，收掉
                if (!currentCoroutineContext().isActive || s.generation != gen) {
                    withContext(kotlinx.coroutines.NonCancellable) { live.close() }
                    s.disableCalibration()
                    _state.value = State.Failed(Strings.get(R.string.tune_err_dropped)); return@launch
                }
                val ready = Work(opened, s, live, snap, backup, unreadable, gen)
                _state.value = State.Ready(ready)
                revision.value++
                repo.log("Tuning on: ${snap.ok.size} tables read, ${unreadable.size} unreadable, backup ${backup.name}")
                watch = scope.launch {
                    // ECU 拒絕的表：編輯器換回 ECU 上的值（ReX 沒有調校檔，畫面就是 ECU）。被拒的表不能再改、也不會再送，換回去不會吃掉排著的修改。
                    // 在畫面的執行緒換（跟使用者的編輯不交錯）、換之前確認還是同一條連線。不留復原、這張表之前的復原紀錄也作廢（[Tune.adoptRows]）：
                    // 被拒的表不能寫，留著它的紀錄只會把 ECU 不收的值帶回編輯器，還會擋住排在它下面的其他復原
                    // 讀回不同不在這裡處理：LiveTuning 當場整張重讀、合併排著的修改後換進編輯器；重讀不到就照實標讀回不同，編輯器不動
                    // （快取這時不可信，拿它蓋編輯器會丟掉使用者的修改）
                    val editor = liveEditor(tune)
                    val follow = launch {
                        live.states.collect { m ->
                            val refused = m.filterValues { it is LiveTuning.TableState.Refused }.keys
                            if (refused.isEmpty()) return@collect
                            editor.onUi {
                                if (live.closed || s.generation != gen) return@onUi
                                for (id in refused) {
                                    if (live.states.value[id] !is LiveTuning.TableState.Refused) continue
                                    val ecu = live.ecuRows(id) ?: continue
                                    val cur = tune.rows(id) ?: continue
                                    // 編輯器已經等於 ECU 的值（例如等回覆時使用者自己改回去了）：不用換，但這張表的復原紀錄一樣要作廢——
                                    // 被拒的表不能寫，留著它的紀錄會擋住復原堆疊（頂端是不能改的表，下面別的表也復原不了）
                                    if (cur.size == ecu.size && cur.indices.all { cur[it].contentEquals(ecu[it]) }) {
                                        if (tune.hasUndo(id)) { tune.forgetUndo(id); revision.value++ }
                                        continue
                                    }
                                    if (tune.adoptRows(id, ecu)) revision.value++
                                }
                            }
                        }
                    }
                    s.state.first { it is SessionState.Reconnecting || it is SessionState.Stopped || it is SessionState.Connecting || s.generation != gen }
                    follow.cancel()
                    // 另開一個協程收尾：stopInternal 會取消這個 watch。只收這一次調校（[ready]）：排到的時候它已經結束、換成別的了就不動
                    this@Tuning.scope.launch { stopInternal(Strings.get(R.string.tune_err_dropped), only = ready) }
                }
                } // dashGate
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                s.disableCalibration()
                _state.value = State.Failed(e.message ?: e::class.simpleName ?: "error")
            } finally {
                dropped.cancel()
            }
        }
    }

    /**
     * 即時調校背景同步把 ECU 上的值換進編輯器的出口（[LiveEditor]）：回畫面的執行緒換（同 [readTable]，可以復原）。
     * 沒有畫面執行緒的環境（JVM 測試）直接換。
     */
    private fun liveEditor(tune: Tune): LiveEditor {
        val ui = runCatching { Dispatchers.Main.also { it.isDispatchNeeded(kotlin.coroutines.EmptyCoroutineContext) } }.getOrNull()
        return object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { if (ui != null) withContext(ui) { block() } else block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean {
                if (!tune.loadRows(absId, rows, undoable = true)) return false
                revision.value++
                return true
            }
            // ECU 被別的路改過的表（儀表直寫、清除命令、鎖著等重讀的表重讀到了）：之前的復原紀錄作廢——
            // 復原會把儀表開的 EB 之類整格蓋回舊值送進 ECU
            override fun externallyChanged(absId: Int) {
                tune.forgetUndo(absId)
                revision.value++
            }
        }
    }

    /** 結束調校：還沒送的先送完，關掉調校模式。 */
    fun stop() { scope.launch { stopInternal(null) } }

    /** 同 [stop]，但等它收完才回來（QB 開始前用：還沒送的修改先送完、調校模式關了才開始燒）。 */
    suspend fun stopAndWait() = withContext(kotlinx.coroutines.NonCancellable) { stopInternal(null) }

    private suspend fun stopInternal(reason: String?, only: Work? = null) {
        if (only != null && work !== only) return
        starting = null
        watch?.cancel(); watch = null
        // 等準備中的工作真的退出才往下：不等的話，它可能剛過了最後一次檢查、在這之後才發布 Ready——一個調校模式已經被關掉的編輯器。
        // 等的期間 [job] 還留著（[start] 看到它還在跑就不開新的），退出之後才清掉
        job?.let { j -> j.cancelAndJoin(); if (job === j) job = null }
        val w = work
        if (w != null) {
            if (reason == null) runCatching { w.live.flushAll() }
            w.live.close()
            w.session.disableCalibration()
        } else repo.session?.disableCalibration()
        _state.value = if (reason != null) State.Failed(reason) else State.Idle
        _compare.value = null
        revision.value++
    }

    /** 編輯器改了 [absId]（改值、復原、整張貼上都算）。 */
    fun edited(absId: Int) {
        work?.live?.onEdited(absId)
        revision.value++
    }

    /** 全寫（XTune 的「全寫」）：這張表每一列都送。回傳這次全寫的結果（見 [LiveTuning.writeTable]；null＝現在不能寫）。 */
    suspend fun writeTable(absId: Int, revertBlocked: Boolean = false, revertMask: Long? = null): LiveTuning.TableState? =
        work?.live?.writeTable(absId, revertBlocked, revertMask).also { revision.value++ }

    /** 全讀（XTune 的「全讀」）：從 ECU 重讀這張表換進編輯器（可以復原）。回傳是否跟編輯器不同；失敗丟例外。 */
    suspend fun readTable(absId: Int): Boolean {
        val w = work ?: return false
        // 換進編輯器由 LiveTuning 經 [liveEditor] 在畫面的執行緒一次做完：命令後鎖住的表（清除學習值）這樣才解開；連線換了就不套
        val r = w.live.readTable(absId).getOrThrow()
        revision.value++
        return r.changed
    }

    /** 功能頁的定時更新（ECU 開著學習）：背景同步這張表，保留還沒送的修改（[LiveTuning.refresh]）。回 null 或原因。 */
    suspend fun refreshTable(absId: Int): String? {
        val w = work ?: return Strings.get(R.string.tune_err_dropped)
        return w.live.refresh(absId).also { revision.value++ }
    }

    /**
     * 功能頁的「命令＋重讀」（清除學習值）：命令幀 [frame] 走 [Session.calCommand]（寫入閘門），之後重讀 [ids] 換進編輯器。
     * 整段在 [LiveTuning.commandThenRead] 裡跟即時寫入互斥，開在 LiveTuning 的 scope 上：離開頁面也會做完。
     */
    suspend fun commandThenRead(w: Work, frame: ByteArray, ids: List<Int>, settleMs: Long): LiveTuning.CommandRead {
        if (work !== w) return LiveTuning.CommandRead.notSent(Strings.get(R.string.tune_err_dropped))
        // 重讀到的值由 LiveTuning 經 [liveEditor] 在畫面的執行緒換進去（換之前確認連線代號沒變；呼叫的頁面離開了也一樣）
        val ui = currentCoroutineContext()[ContinuationInterceptor]!!
        // 命令交給傳輸的那一刻由 Session 回報（delivered）：在那之前結束的（被拒、斷線、排隊時被取消）都是確定沒送，
        // LiveTuning 不重讀、待送的修改放回去
        val r = w.live.commandThenRead(ids, settleMs, deliver = { delivered ->
            val sent = try { w.session.calCommandOrNotSent(frame, onDelivered = delivered) } catch (e: rx.session.Session.CalCommandNotSent) {
                repo.log("Cal command not sent: ${e.message}"); throw xb.link.WriteNotAdmittedException(e.message ?: "not sent")
            }
            sent.also { repo.log("Cal command ${frame.joinToString("") { b -> (b.toInt() and 0xFF).toString(16).padStart(2, '0') }}: ${it ?: "ACK"}") }
        })
        for ((id, why) in r.failed) repo.log("Tuning: table $id not re-read after the command: $why")
        // 命令沒送：那幾張表收起來的修改已放回待送（沒有排計時），讓編輯器重新交一次最新的內容
        if (!r.sent) withContext(ui) { ids.forEach { w.live.onEdited(it) } }
        revision.value++
        return r
    }

    /**
     * 還原：開始調校時讀回的 ECU 值，一列一列重寫並讀回確認（不經過編輯器的快取、不看範圍）。
     * 成功還原的表編輯器也換回原值（可以復原）。回傳結果；[LiveTuning.RestoreReport.ok] 才算全部還原。
     */
    suspend fun restore(): LiveTuning.RestoreReport? {
        val w = work ?: return null
        return rewrite(w, w.snapshot.ok.associate { it.def.absId to it.rows }, "restore")
    }

    /** 學習開關（AT、Pro-AT、寬域閉迴路）會讓 ECU 自己改油表：先關、還原完其他表才寫回（[xb.link.Learning]）。 */
    private fun learning(w: Work) = xb.link.Learning.tables(rx.protocol.EcuPlatform.ofNode(w.session.node))

    /**
     * 學習開著時 ECU 自己改寫的油表（[xb.link.Learning.learned]）：沒有 App 的寫入紀錄也可能跟快取不同，
     * 存檔、規劃原廠前跟儀表鈕的表一起整張重讀；原廠還原一律交給還原確認（關掉學習之後再比，不同才寫）。
     */
    private fun learned(w: Work) = xb.link.Learning.learned(rx.protocol.EcuPlatform.ofNode(w.session.node)).toSet()

    /** 存檔、規劃原廠前要整張重讀的表：儀表鈕會直接寫的、學習會自己改的、學習開關本身（判斷學習開著沒用這次讀到的值）。 */
    private fun fresh(w: Work) = dash(w) + learned(w) + learning(w)

    /** 儀表鈕（TC／EB…）直接寫 ECU、不經過即時寫入：這幾張表先還原，而且一定要確認。 */
    private fun dash(w: Work) = rx.protocol.DashFn.entries.map { rx.protocol.DashTable.index(w.session.node, it) }
        .filter { it in 0x3000..0x3FFF }.map { it - 0x3000 }.toSet()

    /** 還原原廠調校的準備結果：要寫的表、跟 ECU 現值不同的表數，與調校包記的原廠檔（XB 做調校包時已核對官方雜湊）。 */
    class StockOffer internal constructor(
        internal val work: Work, internal val plan: xb.link.StockRestore.Plan, internal val stock: Tune, val file: String, val md5: String?,
        /** 規劃時 ECU 開著學習（快取裡有學習開關不是 0）：學習改的油表隨時在變，「跟原廠一樣」不能只看這一刻，照樣交給還原確認。 */
        val learningActive: Boolean,
        /** 夜櫻：這份不是官方原廠檔，是使用者選的調校檔（[prepareFile]）。[md5] 那時放的是檔案 SHA-256 的前 16 碼。 */
        val fromFile: Boolean = false,
        /** 檔案的身分（車種、Table_ID、V、C），給確認框顯示。 */
        val identity: String = "",
        /** 超過保險絲的修改（每張表第一格）；有的話確認框要多勾一次。 */
        val bigChanges: List<xb.link.TuneGuard.Refusal> = emptyList(),
    ) {
        val differing: Int get() = plan.differing
    }

    /** 原廠規劃（[prepareStock]、[applyStock] 共用）：用 LiveTuning 確認過的快取算。 */
    private fun stockPlan(w: Work, stock: Tune) =
        xb.link.StockRestore.plan(w.snapshot, stock, w.live::ecuRows, always = dash(w) + learning(w) + learned(w))

    /**
     * 兩份計畫要寫的表、每張的目標值都一樣。不比「不同的表數」：一律交給還原確認的表（儀表鈕、學習開關、學習改的油表）
     * 本來就在要寫的表裡，ECU 背景學習讓它們跟原廠一樣或不一樣，都不改變要寫什麼。
     */
    private fun samePlan(a: xb.link.StockRestore.Plan, b: xb.link.StockRestore.Plan): Boolean =
        a.targets.keys == b.targets.keys && a.targets.all { (id, rows) ->
            val o = b.targets.getValue(id); o.size == rows.size && rows.indices.all { rows[it].contentEquals(o[it]) }
        }

    /**
     * 還原原廠調校第一步：重開這次調校用的調校包，裡面的範本就是官方原廠檔（[xb.container.TunePackFiles] 用
     * [xb.container.OfficialStock] 下載、核對 md5 後放進去的；平台與 V／C／Table_ID 在開始調校時已跟 ECU 對過）。
     * 算出跟 ECU 現值不同的表。只在備份完整時可用；用版型做的調校包沒有原廠檔，不給。不送任何東西到 ECU。
     */
    suspend fun prepareStock(): StockOffer {
        val w = work ?: error(Strings.get(R.string.tune_err_dropped))
        check(w.snapshot.complete) { Strings.get(R.string.tune_stock_err_incomplete, w.unreadable.size) }
        val m = w.opened.pack.manifest
        val file = m["stock_file"]?.takeIf { it.isNotBlank() } ?: error(Strings.get(R.string.tune_stock_err_no_stock))
        val stock = withContext(Dispatchers.Default) { w.opened.pack.open() }.tune
        // 用確認過的 ECU 值規劃（[LiveTuning.confirmed]）：排著的還原、命令做完之後，先送完、重讀儀表鈕會直接寫的表和鎖著的表，
        // 同一件通道工作裡算計畫——不拿可能過期的快取判斷「跟原廠一樣」
        // 寫了沒確定收到、讀回不同等快取不算數的表也在同一件工作裡同步（[LiveTuning.confirmed]），同步不了就回報無法確認
        val planned = when (val c = w.live.confirmed(fresh(w)) {
            stockPlan(w, stock) to learning(w).any { id -> w.live.ecuRows(id)?.any { r -> r.any { it != 0L } } == true }
        }) {
            is LiveTuning.Confirmed.Ok -> c.value
            is LiveTuning.Confirmed.Unconfirmed -> error(Strings.get(R.string.tune_err_unconfirmed, c.ids.size, c.ids.take(5).joinToString { "#$it" }))
            LiveTuning.Confirmed.Busy -> error(Strings.get(R.string.tune_stock_busy))
        }
        return StockOffer(w, planned.first, stock, file, m["stock_md5"]?.takeIf { it.isNotBlank() }, learningActive = planned.second)
    }

    /**
     * 還原原廠調校第二步：原廠值一張一張寫進 ECU、讀回確認（同「還原」，不整包寫 flash、不動韌體）。
     * 開始調校時的備份不變，之後還能用 [restore] 回到那時的值。
     * 確認、重算計畫、寫入在同一件通道工作裡（[LiveTuning.confirmedRestore]）：使用者確認之後排在前面的還原、儀表直寫、修改
     * 讓計畫變了（例如備份還原把某張表改回跟原廠不同），就什麼都不寫、丟例外請使用者重新按（不照過期的計畫寫、回報成功）。
     * 沒確認、忙碌也丟例外（訊息給使用者看）。
     */
    suspend fun applyStock(offer: StockOffer): LiveTuning.RestoreReport? {
        val w = work ?: return null
        if (offer.work !== w) return null
        engineOffOrError()
        lowVoltage()?.let { error(it) }
        repo.log("Tuning: stock restore from ${offer.file} (${offer.differing} tables differ, ${offer.plan.skipped.size} skipped)")
        val c = w.live.confirmedRestore(fresh(w), recheck = dash(w), learning = learning(w)) {
            stockPlan(w, offer.stock).takeIf { samePlan(it, offer.plan) }?.targets
        }
        val report = when (c) {
            is LiveTuning.Confirmed.Ok -> c.value ?: run {
                repo.log("Tuning: stock restore not started, the ECU values changed after the confirmation")
                error(Strings.get(R.string.tune_stock_changed))
            }
            is LiveTuning.Confirmed.Unconfirmed -> error(Strings.get(R.string.tune_err_unconfirmed, c.ids.size, c.ids.take(5).joinToString { "#$it" }))
            LiveTuning.Confirmed.Busy -> error(Strings.get(R.string.tune_stock_busy))
        }
        revision.value++
        repo.log("Tuning stock restore: ${report.restored.size} restored, ${report.failed.size} failed" +
            if (report.failed.isEmpty()) "" else ": " + report.failed.entries.take(6).joinToString { "${it.key} ${it.value}" })
        return report
    }

    /**
     * 夜櫻「寫入調校檔」第一步：讀使用者選的調校檔（.asx／.amx…，加密的要先匯入 XTune 安裝檔才有金鑰），
     * 檢查後算出跟 ECU 現值不同的表。不送任何東西到 ECU。保護：
     * - 檔案太大、解不開、不是調校檔：不寫。
     * - 身分（車種、Table_ID、V、C）跟這次調校的 ECU 不完全一樣：不寫（[xb.tune.TuneFileWrite.sameIdentity]）。
     * - 開始調校時的備份不完整（有表讀不到）：不寫，因為寫壞了沒辦法完整還原。
     * - 要寫的表有一張格子大小不對、數值超出範圍、定義檔沒有：整份不寫（[xb.tune.TuneFileWrite.unsafeTables]）。
     * 規劃跟原廠還原同一套（[stockPlan]、[LiveTuning.confirmed]）：用確認過的 ECU 值算，學習開關、學習改的油表、儀表鈕的表一律交給還原確認。
     */
    suspend fun prepareFile(name: String?, bytes: ByteArray): StockOffer {
        val w = work ?: error(Strings.get(R.string.tune_err_dropped))
        if (bytes.size > xb.tune.TuneFileWrite.MAX_BYTES) error(Strings.get(R.string.tf_err_parse))
        check(w.snapshot.complete) { Strings.get(R.string.tf_err_incomplete, w.unreadable.size) }
        val tf = parseTuneBytes(bytes)
        val ecu = w.tune.file
        if (!xb.tune.TuneFileWrite.sameIdentity(tf, ecu))
            error(Strings.get(R.string.tf_err_mismatch, xb.tune.TuneFileWrite.identity(tf), xb.tune.TuneFileWrite.identity(ecu)))
        val fileTune = Tune(w.tune.definitions, w.tune.scales, tf, w.tune.attachedDefinitions)
        val planned = when (val c = w.live.confirmed(fresh(w)) {
            stockPlan(w, fileTune) to learning(w).any { id -> w.live.ecuRows(id)?.any { r -> r.any { it != 0L } } == true }
        }) {
            is LiveTuning.Confirmed.Ok -> c.value
            is LiveTuning.Confirmed.Unconfirmed -> error(Strings.get(R.string.tune_err_unconfirmed, c.ids.size, c.ids.take(5).joinToString { "#$it" }))
            LiveTuning.Confirmed.Busy -> error(Strings.get(R.string.tune_stock_busy))
        }
        val bad = xb.tune.TuneFileWrite.unsafeTables(fileTune, planned.first.targets.keys)
        if (bad.isNotEmpty()) error(Strings.get(R.string.tf_err_unsafe, bad.size, bad.take(6).joinToString("、") { tableName(w, it) }))
        // 夜櫻保護：檔案會把自動調校打開，自動調校鎖著就不寫；超過保險絲的修改列出來，確認框要多勾一次
        val baseOf = { id: Int -> w.snapshot.ok.firstOrNull { it.def.absId == id }?.rows }
        val platform = rx.protocol.EcuPlatform.ofNode(w.session.node)
        if (repo.guardAutoTune.value) {
            val on = xb.link.TuneGuard.turnsOnLearning(platform, planned.first.targets, baseOf)
            if (on.isNotEmpty()) error(Strings.get(R.string.tf_err_autotune, on.joinToString("、") { tableName(w, it) }))
        }
        val big = if (repo.guardFuse.value) xb.link.TuneGuard.bigChanges({ w.tune.definition(it) }, planned.first.targets, baseOf, limits, platform) else emptyList()
        val hash = xb.crypto.XbCrypto.sha256(bytes).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }.take(16)
        repo.log("Tuning: tune file ${name ?: "?"} ${xb.tune.TuneFileWrite.identity(tf)} sha256 $hash: ${planned.first.differing} tables differ, ${planned.first.skipped.size} skipped")
        return StockOffer(w, planned.first, fileTune, name ?: "tune", hash, learningActive = planned.second, fromFile = true, identity = xb.tune.TuneFileWrite.identity(tf), bigChanges = big)
    }

    /** 讀調校檔（.asx 等、.xml、.xbx）：解密、解析。失敗丟出可以直接顯示的訊息。 */
    private suspend fun parseTuneBytes(bytes: ByteArray): xb.tune.TuneFile = withContext(Dispatchers.Default) {
        if (bytes.size > xb.tune.TuneFileWrite.MAX_BYTES) error(Strings.get(R.string.tf_err_parse))
        // .xbx（XenoBrex 專案）裡面包著調校檔
        val raw = if (xb.container.XbxProject.isXbx(bytes)) runCatching { xb.container.XbxProject.read(bytes).tuneBytes }.getOrElse { error(Strings.get(R.string.tf_err_parse)) } else bytes
        val plain = if (xb.container.TuneContainer.looksEncrypted(raw)) {
            val c = repo.xtune.container() ?: error(Strings.get(R.string.tf_err_keys))
            runCatching { c.decrypt(raw) }.getOrElse { error(Strings.get(R.string.tf_err_decrypt)) }
        } else raw
        runCatching { xb.tune.TuneFile.parse(plain.decodeToString().removePrefix("\uFEFF")) }.getOrElse { error(Strings.get(R.string.tf_err_parse)) }
    }

    /** 比較中的調校檔（只讀，不會寫進 ECU；要用它的值得在編輯器按「取用」，照一般修改送出）。 */
    class Compare(val name: String, val tune: Tune)
    private val _compare = MutableStateFlow<Compare?>(null)
    val compare: StateFlow<Compare?> = _compare

    /** 打開一份調校檔來比較。型號、版本要跟 ECU 一樣（同一套定義才對得上格子）。 */
    suspend fun openCompare(name: String?, bytes: ByteArray): Compare {
        val w = work ?: error(Strings.get(R.string.tune_err_dropped))
        val tf = parseTuneBytes(bytes)
        if (!xb.tune.TuneFileWrite.sameIdentity(tf, w.tune.file))
            error(Strings.get(R.string.tf_err_mismatch, xb.tune.TuneFileWrite.identity(tf), xb.tune.TuneFileWrite.identity(w.tune.file)))
        val c = Compare(name ?: "tune", Tune(w.tune.definitions, w.tune.scales, tf, w.tune.attachedDefinitions))
        if (work !== w) error(Strings.get(R.string.tune_err_dropped))
        _compare.value = c
        revision.value++
        return c
    }

    fun closeCompare() { _compare.value = null; revision.value++ }

    /** 編輯器的剪貼簿：複製的格子（實際值，列 × 欄）。跨表貼上用。 */
    var clip: Array<DoubleArray>? = null

    /** 調校保險絲的上限（[xb.link.TuneGuard.Limits]）。 */
    val limits = xb.link.TuneGuard.Limits()

    /** 騎車中（手機 GPS 時速超過 10 km/h；架中柱催油門輪速會動，所以不看車上的輪速）。 */
    private fun riding(): Boolean = repo.guardRiding.value && (repo.gps.fresh()?.speedKmh ?: 0.0) > 10.0

    /** 每張表寫進 ECU 之前的夜櫻保險（在通道的執行緒上叫；只讀 StateFlow）。回原因＝不寫。 */
    private fun guardWrite(id: Int, def: xb.tune.TableDef, rows: List<LongArray>, base: List<LongArray>?, platform: rx.protocol.EcuPlatform?): String? {
        if (riding()) return Strings.get(R.string.guard_refused_riding)
        val r = xb.link.TuneGuard.check(id, def, platform, rows, base, repo.guardAutoTune.value, if (repo.guardFuse.value) limits else null) ?: return null
        return when (r.code) {
            xb.link.TuneGuard.AUTOTUNE -> Strings.get(R.string.guard_refused_autotune, r.detail)
            else -> Strings.get(R.string.guard_refused_big, r.detail)
        }
    }

    /** 寫入調校檔、還原原廠、QB 之前：電瓶電壓夠不夠（有即時資料才判斷）。不夠回原因。 */
    fun lowVoltage(): String? {
        val v = repo.live.value?.v(io.github.xeno_hf.rex.ui.Ch.VBATT) ?: return null
        return if (v in 1.0..11.99) Strings.get(R.string.guard_low_volt, rx.protocol.Fmt.fixed(v, 1)) else null
    }

    /** 引擎要熄火、車子不能在動。 */
    private fun engineOffOrError() {
        val l = repo.live.value
        val rpm = l?.v(io.github.xeno_hf.rex.ui.Ch.RPM) ?: 0.0
        val speed = l?.v(io.github.xeno_hf.rex.ui.Ch.SPEED) ?: 0.0
        if (rpm > 0.5 || speed > 0.5 || riding()) error(Strings.get(R.string.tf_err_engine))
    }

    /** 表的顯示名稱（有中文短名用短名）。 */
    fun tableName(w: Work, id: Int, lang: String = io.github.xeno_hf.rex.ui.langTag()): String =
        w.opened.labels.shortName(id, lang) ?: w.tune.definition(id)?.name ?: "#$id"

    /** [applyFile] 的結果：寫入的報告，與寫入前另存的 ECU 內容（沒有金鑰存不了時是 null）。 */
    class FileResult(val report: LiveTuning.RestoreReport, val savedBefore: Path?)

    /**
     * 夜櫻「寫入調校檔」第二步（使用者確認之後）。保護：
     * - 引擎要熄火：轉速超過 0 或車子在動就不寫。
     * - 寫之前先把 ECU 現在的內容存成調校檔（有匯入 XTune 金鑰時）；存不了就不寫。開始調校時的備份也還在，可以「還原」。
     * - 寫入、讀回、學習先關後恢復、確認之後計畫變了就不寫：跟還原原廠同一條路（[applyStock]）。
     */
    suspend fun applyFile(offer: StockOffer): FileResult? {
        val w = work ?: return null
        if (offer.work !== w || !offer.fromFile) return null
        engineOffOrError()
        lowVoltage()?.let { error(it) }
        val saved = if (repo.xtune.container() != null) {
            try { saveTuneFile() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error(Strings.get(R.string.tf_err_backup, e.message ?: e::class.simpleName ?: ""))
            }
        } else null
        val report = applyStock(offer) ?: return null
        return FileResult(report, saved)
    }

    /**
     * 存成調校檔（XTune 的離線存檔）：還沒送的先送完，再把編輯器的內容（＝ECU 上的值；讀不到的表是範本的值）
     * 用匯入的 XTune 金鑰加密，存一份在 App 私有資料夾的 `tunes/`，檔名同 STX 從 ECU 建檔（`ECU_<Table_ID>_v<V>c<C>.<副檔名>`，
     * 有讀不到的表加 `_incomplete`）。回分享用的副本；沒有金鑰或存不了丟例外（訊息給使用者看）。
     */
    /**
     * 儀表鈕直寫與開始調校的讀回互斥：開始調校從讀回到發布 Ready 拿著它，沒在調校時的儀表直寫也拿著它寫。
     * 調校中的儀表鈕只拿它檢查、不拿著寫（走 [LiveTuning.externalWrite]）。
     */
    private val dashGate = kotlinx.coroutines.sync.Mutex()

    /** 按下儀表鈕那一刻的連線與調校（[pressed]）：之後排隊、等互斥鎖的期間換了連線或調校，舊的按鍵就不寫。 */
    class DashPress internal constructor(internal val session: Session, internal val generation: Long, internal val work: Work?)

    /** 在按下的那一刻（還沒排隊）記下連線代號和這條連線的調校。 */
    fun pressed(session: Session): DashPress = DashPress(session, session.generation, work?.takeIf { it.session === session })

    /**
     * 儀表鈕（TC／EB…）直接寫 ECU。調校中就排進即時調校的通道（[LiveTuning.externalWrite]）：跟即時寫入、存檔依序做，
     * 做完整張重讀那張表換進編輯器（編輯器跟著 ECU）。沒在調校、或不是這條連線就直接做。
     * 一律綁定按下時的連線（[press]）：[block] 收到那時的連線代號（給 [Session.setDash]；換了連線就不寫）。
     * 按下時在調校、現在調校已經結束或換了一次，或按下時沒在調校、現在的調校不是按下時那條連線開的，都不寫（丟例外）。
     *
     * [on]：明確要開（true）、要關（false）或照 ECU 現值反轉（null）。調校中明確要開的（AT）照功能互斥的規則走：
     * 即時調校先把 ECU 上衝突的功能關掉、讀回確認，才做這次直寫（跟功能頁開 AT 同一段，[LiveTuning.externalWrite] 的 turnsOn）；關不掉就不寫。
     * 沒在調校時 ReX 沒有寫調校表的權限（只能改儀表上的功能），關不了衝突的功能：明確要開的就只在衝突的功能都確認關著時才開
     * （[block] 的第三個參數，交給 [Session.setDash] 的 mustBeOff：有一個開著、或確認不了就不寫）。規則同一份（[xb.link.Interlocks.beforeOn]）。
     * [block] 的第二個參數：寫入幀確定要交給傳輸送出的前一刻叫一下（[Session.setDash] 的 onSend）——ECU 上已經是要的狀態、一幀都沒送的時候，
     * 重讀不到也不必鎖表。調校中它還會先問即時調校這一刻能不能送（[LiveTuning.externalWrite] 的 beforeFrame）：
     * 別的操作（還原本次備份、清除學習值）已經鎖了這張表就丟例外、這一幀不送。
     */
    suspend fun <T> dashWrite(
        press: DashPress, fn: rx.protocol.DashFn, on: Boolean? = null,
        block: suspend (expectGeneration: Long, sending: () -> Unit, mustBeOff: List<Session.MustBeOff>) -> T,
    ): T {
        val session = press.session
        val id = rx.protocol.DashTable.index(session.node, fn).takeIf { it in 0x3000..0x3FFF }?.let { it - 0x3000 }
        // 沒在調校時直接寫：拿著閘門寫，不會跟開始調校的讀回重疊（見 [start]）；開始調校正在讀回就等到 Ready，再照調校中的路走
        val w = dashGate.withLock {
            val now = work?.takeIf { it.session === session }
            if (press.work != null && now !== press.work) error(Strings.get(R.string.tune_err_dropped))
            if (now != null && now.generation != press.generation) error("the ECU connection changed")
            now ?: return block(press.generation, {}, if (on == true && id != null) offBeforeOn(session.node, id) else emptyList())
        }
        // 調校中：衝突的功能由即時調校先關掉（下面的 turnsOn），不用再擋
        if (id == null) return block(press.generation, {}, emptyList())
        val sent = Flag()
        // 這幾顆開關都是整格寫 1 表示開（EB 是位元欄位，不在互斥規則裡）
        val turnsOn = if (on == true) mapOf(id to 1L) else emptyMap()
        return w.live.externalWrite(listOf(id), turnsOn = turnsOn, changed = { sent.set }) { beforeFrame ->
            block(press.generation, { beforeFrame(); sent.set = true }, emptyList())
        }.also { revision.value++ }
    }

    /** 送幀的執行緒設、通道上讀的旗標。 */
    private class Flag { @kotlin.concurrent.Volatile var set = false }

    /** 沒在調校時把表 [id]（儀表鈕的開關）打開之前，ECU 上要確認關著的開關（[xb.link.Interlocks.beforeOn]，換成物件位址）。 */
    private fun offBeforeOn(node: Int, id: Int): List<Session.MustBeOff> =
        xb.link.Interlocks.ofNode(node).beforeOn(id).map { Session.MustBeOff(0x3000 + it.absId, it.mask?.toInt()) }

    /** [saveTuneFile] 在畫面的執行緒上檢查的結果：可以存（擷取的內容），或哪幾張表還沒確認。 */
    private sealed interface SaveCheck {
        class Ok(val xml: String) : SaveCheck
        class Bad(val ids: List<Int>) : SaveCheck
    }

    suspend fun saveTuneFile(): Path {
        val w = work ?: error(Strings.get(R.string.tune_err_dropped))
        val container = repo.xtune.container() ?: error(Strings.get(R.string.tune_save_no_keys))
        // 存的是「ECU 上的值」：還沒跟 ECU 確認的表（沒送、讀回不同、沒確定寫進去、超出範圍沒送、還原後沒重讀成功、鎖著等重讀），
        // 或被拒的表編輯器跟 ECU 不一樣（例如復原把被拒的值帶回來），就不存——存了會把 ECU 上沒有的值當成這台的調校。
        // 先送完、重讀、檢查、擷取都在同一件通道工作（[LiveTuning.confirmed]）：
        // 待送的修改先送（不會被重讀蓋掉）；儀表鈕會直接寫的表（[dash]）和鎖著的表整張重讀換進編輯器；最後在畫面的執行緒檢查並擷取。
        // 儀表鈕本身也排在同一條通道上（[dashWrite]），不會夾在重讀和擷取之間。開始時沒讀到的表不檢查（用範本值、檔名加 _incomplete）
        // 學習會自己改的油表（[learned]）也整張重讀：沒有寫入紀錄也可能跟快取不同
        val time = TuneIo.now()
        val result = w.live.confirmed(fresh(w)) {
            val held = w.live.held.value
            val bad = (w.live.states.value.filter { (id, st) ->
                id !in w.unreadable && when (st) {
                    LiveTuning.TableState.Synced -> false
                    is LiveTuning.TableState.Refused -> {
                        val ecu = w.live.ecuRows(id); val cur = w.tune.rows(id)
                        ecu == null || cur == null || cur.size != ecu.size || cur.indices.any { !cur[it].contentEquals(ecu[it]) }
                    }
                    else -> true
                }
            }.keys + held.filter { it !in w.unreadable }).sorted()
            if (bad.isNotEmpty()) SaveCheck.Bad(bad)
            // 開始時沒讀到的表一律寫範本的值：之後功能頁、全讀換進編輯器的值不算（不是這份備份確認過的 ECU 值）
            else SaveCheck.Ok(w.tune.toXml(time, asFile = w.unreadable))
        }
        val checked = when (result) {
            is LiveTuning.Confirmed.Ok -> result.value
            is LiveTuning.Confirmed.Unconfirmed -> SaveCheck.Bad(result.ids)
            LiveTuning.Confirmed.Busy -> error(Strings.get(R.string.tune_save_busy))
        }
        if (checked is SaveCheck.Bad) error(Strings.get(R.string.tune_save_unconfirmed, checked.ids.size, checked.ids.take(5).joinToString { "#$it" }))
        val xml = (checked as SaveCheck.Ok).xml
        val f = w.tune.file
        val base = TuneIo.suggestedName(f.mapType, f.tableId, f.vCode, f.cCode)
        // 加密在背景做，用的是上面在畫面的執行緒擷取的內容（同 [TuneIo.content] 的加密版）
        val bytes = withContext(Dispatchers.Default) { container.encrypt(xml.encodeToByteArray()) }
        // App 私有資料夾留一份；分享用的副本放 share/（錄製資料夾只放錄製，放這裡會被當成一筆紀錄）
        val keptDir = Path(repo.platform.filesDir, "tunes")
        // 每次存檔一個新檔名（加存檔時間；同一秒再存就加序號）：同一顆 ECU 存第二版不會蓋掉第一版。
        // 先寫暫存檔、讀回一樣才改名（[Fs.writeNew]）：寫到一半失敗不會留下半個檔，也不動之前存的
        val stem = base.substringBeforeLast('.') + (if (w.snapshot.complete) "" else "_incomplete") + "_" + WallClock.format(WallClock.nowMs(), "yyyyMMdd_HHmmss")
        val ext = base.substringAfterLast('.')
        var name = "$stem.$ext"
        var n = 2
        while (Fs.exists(Path(keptDir, name)) || Fs.exists(Path(repo.shareDir, name))) name = "${stem}_${n++}.$ext"
        val kept = Path(keptDir, name)
        val out = Path(repo.shareDir, name)
        for (p in listOf(kept, out)) Fs.writeNew(p, bytes)
        repo.log("Tune file saved: $name (${bytes.size} bytes, ${w.snapshot.ok.size} tables from the ECU)")
        return out
    }

    /**
     * 把 [target] 一張一張寫進 ECU 並讀回確認；確認了的表編輯器也換過去（可以復原），沒確認的換回 ECU 上的值。
     * 換進編輯器由 LiveTuning 在同一件事裡做（`commit = true`，經 [liveEditor] 在畫面的執行緒）：還原的頁面離開了也照換，
     * 而且在之後排著的修改、寫入之前——不會讓 ECU 已經還原、編輯器卻還是還原前的值（之後全寫、存檔會把舊值帶回去）。
     */
    private suspend fun rewrite(w: Work, original: Map<Int, List<LongArray>>, what: String): LiveTuning.RestoreReport {
        val report = w.live.restore(original, recheck = dash(w), learning = learning(w), commit = true)
        revision.value++
        repo.log("Tuning $what: ${report.restored.size} restored, ${report.failed.size} failed" +
            if (report.failed.isEmpty()) "" else ": " + report.failed.entries.take(6).joinToString { "${it.key} ${it.value}" })
        return report
    }
}
