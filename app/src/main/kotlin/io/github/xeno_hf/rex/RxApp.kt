package io.github.xeno_hf.rex

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import rx.session.SessionState

class RxApp : Application() {
    lateinit var repo: Repo; private set
    lateinit var platform: AndroidPlatform; private set

    override fun onCreate() {
        super.onCreate()
        platform = AndroidPlatform(this)
        repo = Repo(platform)
        platform.dashMode = { repo.dashMode.value }
        repo.loadRegistry()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(RxService.CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
        // 提醒（油圖被切換、健檢結果）：預設等級＝有聲音、不跳橫幅，避免蓋住導航的轉向卡；震動由 App 自己控制
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, getString(R.string.notif_alert_channel), NotificationManager.IMPORTANCE_DEFAULT).apply { enableVibration(false) }
        )
        platform.overlay = OverlayController(this, repo).also { it.start() }
    }

    companion object { const val ALERT_CHANNEL = "rx_alert" }
}

/**
 * 前景服務：連線期間保持程序與 CPU 存活（螢幕關掉照樣錄）。
 * Session 本身由 Repo 持有，服務只負責「活著」與通知列狀態。
 */
class RxService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 使用者按「結束」：一陣子內回到 App 也不自動連。服務不在這裡自己停：真的斷線的那條路（[Repo.disconnect] → [Platform.onSessionActive]）才停，
            // 騎完的健檢／AI 做完才收；QB 燒錄中斷線不會做，服務就要留著
            if (repo().session == null) stopSelf() else repo().stopByUser()
            return START_NOT_STICKY
        }
        // GPS 開著且有權限才加 location 類型（螢幕關掉也繼續定位）；沒權限就加會被系統拒
        val r = repo()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (r.gpsEnabled.value && r.gps.hasPermission()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        startForeground(1, build(getString(R.string.notif_connecting)), type)
        // 程序被系統殺掉後重建時沒有連線，不要留一個空轉的通知
        if (repo().session == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RX:session").apply {
                setReferenceCounted(false); acquire(WAKE_HOLD_MS)
            }
        }
        if (job == null) {
            val repo = repo()
            job = repo.scope.launch {
                // 喚醒鎖定期續約：連線多久就保多久（原本固定 6 小時，長途會斷錄）。每次只保 WAKE_HOLD_MS，
                // 服務萬一沒被正常收掉，最多再佔這麼久就自動放開。不計數的鎖重新 acquire 會把到期時間往後推。
                launch { while (true) { delay(WAKE_RENEW_MS); wake?.acquire(WAKE_HOLD_MS) } }
                combine(repo.state, repo.recording) { s, r -> s to r }.collect { (s, r) ->
                    val text = when (s) {
                        SessionState.Streaming -> getString(R.string.st_connected)
                        is SessionState.Arming, is SessionState.Connecting -> getString(R.string.notif_connecting)
                        is SessionState.NoBroadcast -> getString(R.string.notif_waiting)
                        is SessionState.Reconnecting -> getString(R.string.notif_reconnecting)
                        else -> getString(R.string.not_connected)
                    } + if (r != null) getString(R.string.notif_recording) else ""
                    getSystemService(NotificationManager::class.java).notify(1, build(text))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun build(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RxService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rex)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(0, getString(R.string.notif_stop), stop)
            .build()
    }

    /** 使用者從最近使用清單滑掉 App：沒開「關閉後繼續連線」就整個停掉。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val repo = repo()
        // 只要求斷線，服務由真的斷了線的那條路停（見 [onStartCommand]）：QB 燒錄中斷線不會做，服務留著把它燒完
        if (!repo.runAfterClose) repo.disconnect()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        job?.cancel(); job = null
        wake?.takeIf { it.isHeld }?.release(); wake = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "rx_session"
        const val ACTION_STOP = "io.github.xeno_hf.rex.STOP"
        private const val WAKE_RENEW_MS = 30 * 60 * 1000L
        private const val WAKE_HOLD_MS = 2 * WAKE_RENEW_MS
        /** 前景服務現在在跑（已經進前景、拿了喚醒鎖）：[AndroidPlatform.backgroundKeepAliveActive] 用。 */
        @Volatile var running = false; private set
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, RxService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, RxService::class.java))
    }
}

fun Context.repo(): Repo = (applicationContext as RxApp).repo
