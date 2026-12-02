package io.github.xeno_hf.rex

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rx.session.readImport
import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import io.github.xeno_hf.rex.ui.YozakuraApp
import io.github.xeno_hf.rex.ui.Strings

class MainActivity : ComponentActivity() {
    // 第一次開就一起問：通知（油圖被切換、健檢結果）＋定位（GPS 時速）＋區網（Android 17 起沒有就連不到 ECU 和電腦）。拒絕也能用，時速改用車上電腦的數值。
    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val loc = r[Manifest.permission.ACCESS_FINE_LOCATION] == true || r[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        repo().let { if (loc && it.gpsEnabled.value) it.setGpsEnabled(true) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add(LOCAL_NETWORK_PERMISSION)
            if (savedInstanceState == null && repo().gpsEnabled.value && !repo().gps.hasPermission()) { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }
        }
        if (perms.isNotEmpty()) askPerms.launch(perms.toTypedArray())
        if (savedInstanceState == null) {
            handleShare(intent)
            handleOpen(intent)
        }
        // 語言跟隨系統（含 Android 13+ 的「App 語言」）；換語言時 Activity 會重建
        val locales = resources.configuration.locales
        Strings.setLanguage((0 until locales.size()).map { locales[it].toLanguageTag() })
        setContent { YozakuraApp(repo()) }
        // 儀表模式：開關、插拔電源時重新套用
        registerReceiver(powerReceiver, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_POWER_CONNECTED); addAction(android.content.Intent.ACTION_POWER_DISCONNECTED)
        })
        lifecycleScope.launch { repo().dashMode.collect { applyDash(wake = false) } }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(powerReceiver) }
        super.onDestroy()
    }

    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            applyDash(wake = i.action == android.content.Intent.ACTION_POWER_CONNECTED)
        }
    }

    private fun charging(): Boolean {
        val st = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        return (st?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    /**
     * 儀表模式（[Repo.dashMode]）：全螢幕、插著電才常亮＋最亮；拔電就放掉常亮，讓螢幕照系統的逾時自己關。
     * [wake]＝剛插上電：把螢幕叫醒，蓋在（沒設密碼的）鎖定畫面上面。關掉儀表模式就全部還原。
     */
    private fun applyDash(wake: Boolean) {
        val on = repo().dashMode.value
        val plugged = on && charging()
        val ctl = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            ctl.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else ctl.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(on); setTurnScreenOn(on) }
        val lp = window.attributes
        lp.screenBrightness = if (plugged) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        if (on) {
            if (plugged) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else repo().let { r -> r.platform.keepScreenOn(r.target.value != null && r.keepScreenOn) }
        if (on && wake) runCatching {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "yozakura:dash").acquire(3000)
            repo().autoConnectIfIdle()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 對話框關掉、從別的 App 回來：系統列會跑回來，再藏一次
        if (hasFocus && repo().dashMode.value) applyDash(wake = false)
    }

    override fun onStart() {
        super.onStart()
        (application as RxApp).platform.overlay?.appVisible = true
        repo().appVisible = true
        // 回到 App：沒連線、使用者也沒自己停掉，就自動連
        repo().autoConnectIfIdle()
    }

    override fun onStop() {
        super.onStop()
        // 離開 App（例如切到導航）：連線中就顯示懸浮小儀表
        (application as RxApp).platform.overlay?.appVisible = false
        repo().appVisible = false
    }

    override fun onResume() {
        super.onResume()
        (application as io.github.xeno_hf.rex.RxApp).platform.activity = java.lang.ref.WeakReference(this)
        repo().let { r -> r.platform.keepScreenOn(r.target.value != null && r.keepScreenOn) }
        if (repo().dashMode.value) applyDash(wake = false)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleOpen(intent)
    }

    /** 點通知進來：打開對應的畫面（油圖視窗、最新一趟健檢）。 */
    private fun handleOpen(intent: android.content.Intent?) {
        intent ?: return
        // 從最近使用清單重開時，系統會把當初的 intent 再給一次：不要再跳一次
        if (intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        intent.getStringExtra(EXTRA_OPEN)?.let { repo().openRequest.value = it }
        intent.removeExtra(EXTRA_OPEN)
    }

    companion object { const val EXTRA_OPEN = "yozakura.open" }

    /** 從 XTune（或任何 App）分享進來的騎乘紀錄 → 加入體驗模式。 */
    private fun handleShare(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM)
        uri ?: return
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if(c.moveToFirst()) c.getString(0) else null }
                    name to (contentResolver.openInputStream(uri)?.use { it.readImport() } ?: error("Cannot read file"))
                }
            }.onSuccess { (name, bytes) -> repo().importDemoLog(name, bytes) { msg -> runOnUiThread { android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_LONG).show() } } }
             .onFailure { android.widget.Toast.makeText(this@MainActivity, it.message ?: "Import failed", android.widget.Toast.LENGTH_LONG).show() }
        }
    }
}
