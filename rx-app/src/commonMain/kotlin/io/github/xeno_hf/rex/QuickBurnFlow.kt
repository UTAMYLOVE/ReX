package io.github.xeno_hf.rex

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import rx.session.Session
import io.github.xeno_hf.rex.res.R
import io.github.xeno_hf.rex.ui.Strings
import xb.container.OfficialStock
import xb.link.Amc
import xb.link.EcuSync
import xb.link.QuickBurn
import xb.tune.TuneFile

/**
 * QB 整顆燒錄（實驗功能，同 XB 的做法與同一份 [QuickBurn] 計畫）：
 * 依 ECU 的平台與車種代號（Table_ID）從官方 QB 清單取最新的條目，下載韌體包與原廠檔（都核對清單的 md5），
 * 依序燒韌體 → IO → 校正，每組等 ECU 確認才往下，完成後核對 IO 與校正的總和。
 *
 * 燒錄走監控用的同一條 [Session]：寫入閘門只放使用者確認的這份計畫的幀、照順序、各一次（[Session.quickBurn]）。
 * 調校密碼會回到出廠的 888888（密碼存在韌體區段，QB 清除後重寫），手機上存的密碼也跟著清掉。
 * 需要先匯入 XTune 安裝檔（解官方韌體與原廠檔要用金鑰）。未經實車實測。
 */
class QuickBurnFlow(private val repo: Repo) {
    /** 準備好的 QB：要燒的官方韌體與原廠檔，和送出的計畫。 */
    class Offer internal constructor(
        val vehicle: String, val firmware: String, val stock: String, val fromC: Int?, val toC: Int,
        internal val plan: List<QuickBurn.Group>, internal val io: ByteArray, internal val cal: ByteArray,
        /** 燒進去的原廠調校（燒完讀回比對用）。 */
        internal val stockTune: xb.tune.Tune,
        internal val session: Session,
        /** 準備時的連線代號（[Session.generation]）：開始燒的時候還要是這一條，中間斷過線、換了 ECU 就不燒。 */
        internal val generation: Long,
    ) {
        val groups: Int get() = plan.size
        val frames: Int get() = plan.sumOf { it.frames.size }
        /** 粗估分鐘數（每幀約 4 ms）。 */
        val minutes: Int get() = (frames * 4 / 60_000) + 1
    }

    sealed interface State {
        data object Idle : State
        data object Preparing : State
        class Ready(val offer: Offer) : State
        class Burning(val done: Int, val total: Int) : State
        /** 完成。[differs]：ECU 開機後跟原廠檔不同的表（照目前 MAP 套用的騎乘按鈕值等）；空的＝完全一樣。 */
        class Done(val differs: List<String>) : State
        /** [burned]＝燒錄途中失敗（ECU 可能要再燒一次）；false＝準備時就失敗、什麼都沒送。 */
        class Failed(val reason: String, val burned: Boolean = false) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** [state] 的轉換與「目前是哪一次準備」一起改。 */
    private val lock = SynchronizedObject()
    /** 目前這一次準備：[prepare] 換一個新的，[cancel] 清掉。只有它的結果會發布——被取消、被下一次取代的舊準備做完了也不算。 */
    private var preparing: Any? = null
    private var job: Job? = null

    /** 取消準備、收掉準備好的計畫或上一次的結果。燒錄中不能取消。 */
    fun cancel() {
        synchronized(lock) {
            if (_state.value is State.Burning) return
            preparing = null
            job?.cancel(); job = null
            _state.value = State.Idle
        }
    }

    /**
     * 第一步：下載、核對、算好計畫。不送任何東西到 ECU（只讀身分）。
     * 在 App 層的 scope 跑：離開調校頁、轉向不會把它取消，回來看到的還是同一次準備（不會卡在「準備中」）。
     */
    fun prepare() {
        synchronized(lock) {
            if (_state.value is State.Preparing || _state.value is State.Burning) return
            val mine = Any()
            preparing = mine
            _state.value = State.Preparing
            job = repo.scope.launch {
                val result = try { State.Ready(offer()) } catch (e: CancellationException) {
                    synchronized(lock) { if (preparing === mine) { preparing = null; _state.value = State.Idle } }
                    throw e
                } catch (e: Exception) {
                    State.Failed(e.message ?: e::class.simpleName ?: "error")
                }
                synchronized(lock) { if (preparing === mine) { preparing = null; _state.value = result } }
            }
        }
    }

    private suspend fun offer(): Offer {
        val s = repo.session ?: error(Strings.get(R.string.qb_err_connect))
        // 計畫綁定這條連線：**先**記代號，登入狀態、平台、車種代號都在那之後才讀，讀完再比一次代號——
        // 三樣都是同一條連線上那顆 ECU 的（代號沒變＝中間沒斷過線、沒換過平台）。平台決定用哪一份官方清單，不能拿上一條連線的
        val gen = s.generation
        check(s.loggedIn.value) { Strings.get(R.string.qb_err_connect) }
        val platform = s.platform.value ?: error(Strings.get(R.string.qb_err_connect))
        val container = repo.xtune.container() ?: error(Strings.get(R.string.qb_err_keys))
        val pack = repo.xtune.pack() ?: error(Strings.get(R.string.qb_err_keys))
        val id = EcuSync.identity(s)
        check(repo.session === s && s.generation == gen) { Strings.get(R.string.qb_err_changed) }
        val tid = id.tableId ?: error(Strings.get(R.string.tune_err_identity))
        val mapType = EcuSync.mapTypeOf(platform)
        return withContext(Dispatchers.Default) {
            val source = OfficialStock.Source.ofMapType(mapType) ?: error(Strings.get(R.string.qb_err_platform, platform.label))
            val list = OfficialStock.fetchList(source, container)
            val entry = list.find(tid) ?: error(Strings.get(R.string.qb_err_vehicle, tid))
            val (fwName, fwContainer) = OfficialStock.firmware(source, entry)
            val img = QuickBurn.parseHex(container.decrypt(fwContainer).decodeToString())
            QuickBurn.zones(img)
            // 原廠檔用同一份清單的同一條目（不再抓一次清單：兩次之間官方更新的話，韌體與原廠檔會分屬不同版本）
            val stock = OfficialStock.baseline(list, entry, tid, pack, container)
            val tune = stock.opened.tune
            val io = TuneFile.ioConfigBytes(tune.file.ioConfig)
            val cal = Amc.pack(tune).data
            val seed = { xb.crypto.XbCrypto.secureRandom.nextBytes(16) }
            val plan = QuickBurn.firmwarePlan(img, seed()) + QuickBurn.dataPlan(io, 0x34) + QuickBurn.dataPlan(cal, 0x30, tune.file.cCode, seed())
            Offer("${entry.vehicle} ${entry.styleEn}".trim(), fwName, entry.file, id.c, tune.file.cCode, plan, io, cal, tune, s, gen)
        }.also {
            // 下載、算計畫的期間斷過線或換了 ECU：這份計畫不是給現在這條連線的
            check(repo.session === s && s.generation == gen) { Strings.get(R.string.qb_err_changed) }
            repo.log("QB ready: ${it.firmware} + ${it.stock}, ${it.groups} groups")
        }
    }

    /**
     * 第二步：整顆燒錄。不能中斷（離開畫面也會做完）。失敗時 ECU 可能停在 bootloader，要再燒一次。
     * 回 null＝完成（IO 與校正的總和都對），否則原因。
     */
    suspend fun run(offer: Offer): String? {
        // 「準備好的就是這一份」跟「開始燒」是同一步：之後取消鈕、重新準備都動不了它
        synchronized(lock) {
            val ready = _state.value as? State.Ready ?: return null
            if (ready.offer !== offer) return null
            // 夜櫻：電瓶電壓不夠就不開始（燒到一半沒電，ECU 可能開不了機）
            repo.tuning.lowVoltage()?.let { why -> _state.value = State.Failed(why); return why }
            _state.value = State.Burning(0, offer.groups)
        }
        // 呼叫的協程被取消也做完，結果一定發布（不會停在「燒錄中」）
        return withContext(NonCancellable) {
            // 即時調校先收掉、等它收完（還沒送的修改先送完）才開始
            repo.tuning.stopAndWait()
            val r = repo.quickBurn(offer.session, offer.generation, offer.plan, offer.toC, offer.io, offer.cal, offer.stockTune) { d, t ->
                _state.value = State.Burning(d, t)
            }
            // [Repo.QbResult.started]＝false：一幀都沒送（連線換了、手機保活沒生效），ECU 沒動
            _state.value = if (r.error == null) State.Done(r.differs) else State.Failed(r.error, burned = r.started)
            r.error
        }
    }
}
