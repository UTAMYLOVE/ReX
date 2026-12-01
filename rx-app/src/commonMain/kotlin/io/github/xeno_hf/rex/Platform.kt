package io.github.xeno_hf.rex

import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import rx.session.EcuFinder
import rx.session.Recorder
import rx.session.Transport
import rx.session.UplinkLink
import rx.protocol.monotonicNanos

/**
 * 平台層：Repo 與畫面共用，平台差異都在這裡。
 * Android 實作在 app 模組（Context、前景服務、Keystore、綁 WiFi），iOS 實作在 rx-ios（NSUserDefaults、Keychain、CoreLocation）。
 */
interface Platform {
    val kv: KeyValueStore
    val secrets: SecretStore
    val gps: PhoneGps

    /** App 私有資料夾（車輛資料快取、體驗用紀錄）。 */
    val filesDir: Path
    /**
     * 暫存資料夾（分享用的副本放 `share/` 底下，下次啟動時清掉）。
     * Android 的分享要經 FileProvider，位置必須對得上 `res/xml/file_paths.xml` 宣告的 `cache-path share/`。
     */
    val cacheDir: Path get() = Path(filesDir, "cache")
    /** 錄製存放處（Android＝外部 App 資料夾，可用檔案管理員拿；iOS＝Documents，可用「檔案」App 拿）。 */
    val sessionsRoot: Path

    val appVersion: String
    val deviceName: String

    /** Session／錄製用的單調時鐘（Android 用 elapsedRealtimeNanos，睡眠也照算）。 */
    fun elapsedNanos(): Long = monotonicNanos()

    /** 這個平台能不能指定連線綁哪個網路／自動加入車上 WiFi（iOS 不行）。 */
    val supportsNetworkBinding: Boolean
    /** 能不能讀加密的定義檔（本版不能）。 */
    val canDecryptControlFile: Boolean
    /** 「滑掉 App 後繼續連線」這個選項（iOS 滑掉就是結束，不顯示）。 */
    val supportsRunAfterClose: Boolean get() = false
    /** 底部頁籤列用 iOS 樣式的矮版（49 pt），Android 用 Material 導覽列。 */
    val compactTabBar: Boolean get() = false
    /** 鎖螢幕後要靠定位權限才不會被系統暫停（iOS）：連線前就算沒開 GPS 也要先問。 */
    val backgroundNeedsLocation: Boolean get() = false
    /** 能不能連區網（ECU、電腦同步）。Android 17 起要使用者給「附近的裝置」權限；iOS 由系統在第一次連線時自己問，這裡一律當作可以。 */
    fun hasLocalNetwork(): Boolean = true
    /** 有沒有「同步到電腦」。 */
    val supportsUplink: Boolean get() = false
    fun xtuneInstalled(): Boolean = false
    /** 保留給平台介面；本版不讀其他 App 的資料。 */
    suspend fun controlFileFromXTune(): String = error("not supported")
    /** 使用者自選檔案 → 車輛資料 XML（ControlFile XML）。 */
    suspend fun controlFileFromBytes(bytes: ByteArray): String

    /** App 內建的體驗用紀錄（公開版沒有）。 */
    fun builtinDemoLoga(): ByteArray?

    /** 連到 ECU（Android 依設定綁 WiFi／車上熱點）。 */
    suspend fun connectEcu(host: String, port: Int = 6666): Transport
    /** 目前用的車上熱點（顯示用，null＝沒用）。 */
    val ecuAp: StateFlow<String?>
    fun releaseEcuAp() {}
    fun ecuFinder(): EcuFinder

    /** 連線開始／結束：Android 起停前景服務；iOS 維持背景定位讓 App 不被暫停。 */
    fun onSessionActive(active: Boolean)
    /**
     * [onSessionActive] 要的保活現在真的生效了嗎（Android：前景服務在跑；iOS：有定位權限、背景定位開著）。
     * QB 開始前與第一幀送出前都問：沒生效的話，鎖屏或切到別的 App 可能讓 App 被暫停、燒錄停在一半。可能在 I/O 執行緒上叫。
     */
    fun backgroundKeepAliveActive(): Boolean = true
    fun keepScreenOn(on: Boolean)

    /** 「同步到電腦」（JVM 才有實作）。[computer] 不是 null＝跟 XB 配對過，走驗證＋加密的連線。 */
    fun startUplink(host: String, port: Int, hello: () -> String, computer: SyncComputer? = null, me: SyncMe? = null): UplinkLink? = null

    /** 用 XB 顯示的配對碼配對（阻塞在 IO 上；JVM 才有）。 */
    suspend fun syncPair(host: String, port: Int, me: SyncMe, code: String): SyncComputer = error("not supported")

    /**
     * 跟 XB 同步一次：XB 還沒有的錄製用 [pack] 打包成 .xbl 傳上去（回 null＝這筆打包失敗），順便要油圖定義包。
     * [progress]（已傳筆數、要傳的筆數）。
     */
    suspend fun syncNow(
        host: String, port: Int, me: SyncMe, computer: SyncComputer,
        rides: List<String>, pack: (String) -> Path?, defsRequest: Map<String, String>?,
        tunePackRequest: Map<String, String>?,
        progress: (Int, Int) -> Unit,
    ): SyncOutcome = error("not supported")

    /** 分享檔案（Android 分享選單／iOS 分享面板）。 */
    fun share(path: Path, mime: String, title: String)

    /** 重要提醒（油圖被切換、健檢結果）：系統通知，[vibrate] 時加震動。[id] 相同的通知會互相取代。 */
    fun alert(id: Int, title: String, text: String, vibrate: Boolean) {}

    /** AI 解讀（沒有實作的平台為 null，畫面就不顯示 AI 功能）。 */
    val ai: AiClient? get() = null

    /** 懸浮小儀表（Android：顯示在其他應用程式上層）。 */
    val supportsOverlay: Boolean get() = false
    fun overlayPermitted(): Boolean = false
    fun requestOverlayPermission() {}

    /** ZIP 讀出第一個符合的檔案（XTune 分享的紀錄是 zip）。 */
    fun unzipFirst(zip: ByteArray, nameFilter: (String) -> Boolean): Pair<String, ByteArray>?
}

/** 偏好設定（Android SharedPreferences／iOS NSUserDefaults）。 */
interface KeyValueStore {
    fun getString(key: String, def: String?): String?
    fun putString(key: String, value: String?)
    fun getInt(key: String, def: Int): Int
    fun putInt(key: String, value: Int)
    fun getBoolean(key: String, def: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

/** 密碼保管（Android Keystore／iOS Keychain）。 */
interface SecretStore {
    fun get(slot: String = "pw"): String?
    /** 存（[value]＝null 或空字串是刪掉）。回傳有沒有存好：false＝沒存成，原本存的還在或已經不確定，呼叫端要告訴使用者。 */
    fun put(value: String?, slot: String = "pw"): Boolean
}

/** 手機 GPS（XTune 同款：Phone_GPS_* 四個虛擬通道）。 */
interface PhoneGps {
    data class Fix(val lat: Double, val lon: Double, val speedKmh: Double, val altitude: Double, val elapsedNanos: Long)

    val fix: StateFlow<Fix?>
    fun hasPermission(): Boolean
    fun start()
    fun stop()
    /** 3 秒內的定位才算數（隧道、地下室斷訊就回 null）。 */
    fun fresh(): Fix?

    /** loga 欄位：順序、VarID、名稱、小數位都照 XTune。 */
    fun logColumns(): List<Recorder.ExtraColumn> = listOf(
        Recorder.ExtraColumn(SPEED_ID, GROUP, "Phone_GPS_Speed", 1) { _ -> fresh()?.speedKmh },
        Recorder.ExtraColumn(-9000, GROUP, "Phone_GPS_Latitude", 6) { _ -> fresh()?.lat },
        Recorder.ExtraColumn(-9001, GROUP, "Phone_GPS_Longitude", 6) { _ -> fresh()?.lon },
        Recorder.ExtraColumn(-9003, GROUP, "Phone_GPS_Altitude", 1) { _ -> fresh()?.altitude },
    )

    companion object {
        const val SPEED_ID = -9002
        const val GROUP = "Phone_GPS"
        const val FRESH_NANOS = 3_000_000_000L
    }
}

/** 這支手機在同步裡的身分（id 第一次用時亂數產生）。 */
class SyncMe(val id: String, val name: String)

/** 配對過的電腦（XB）。[token] 是秘密，存在 [SecretStore]。 */
class SyncComputer(val id: String, val name: String, val token: ByteArray)

/** 一次同步的結果。 */
class SyncOutcome(
    val uploaded: List<String>, val alreadyThere: Int, val failed: Map<String, String>, val defs: String?, val defsError: String?,
    /** 調校包（ZIP，即時調校用）；沒要或要不到是 null，原因在 [tunePackError]。 */
    val tunePack: ByteArray? = null, val tunePackError: String? = null,
    /** [tunePackError] 是本機判斷的代碼（connection-lost、closed-on-tune-pack），不是電腦送來的原文。 */
    val tunePackErrorLocal: Boolean = false,
)

/** 同步失敗的原因：XB 拒絕（no-pairing、bad-code、unknown-device、auth、different-computer…），或本機判斷的 unreachable、bad-reply、connection-lost。原本的例外在 cause。 */
class SyncRefusedException(val reason: String, cause: Throwable? = null) : Exception(reason, cause)
