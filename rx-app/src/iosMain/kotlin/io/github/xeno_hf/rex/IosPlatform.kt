package io.github.xeno_hf.rex

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreLocation.CLAuthorizationStatus
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.CoreLocation.kCLLocationAccuracyBest
import platform.CoreLocation.kCLLocationAccuracyThreeKilometers
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.timeIntervalSinceDate
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationState
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController
import platform.darwin.NSObject
import platform.posix.memcpy
import rx.protocol.monotonicNanos
import rx.session.EcuFinder
import rx.session.PosixProber
import rx.session.PosixTcpTransport
import rx.session.Transport
import rx.session.iosSubnets

/** iOS 平台：NSUserDefaults、Keychain、CoreLocation（同時用來讓 App 在背景繼續跑）、POSIX TCP。 */
@OptIn(ExperimentalForeignApi::class)
class IosPlatform : Platform {
    override val kv = IosKv()
    override val secrets = KeychainStore()
    override val gps = IosGps()

    override val filesDir: Path = Fs.mkdirs(Path(dir(NSApplicationSupportDirectory), "ReX"))
    /** Documents 底下：「檔案」App → 我的 iPhone → ReX 看得到（Info.plist 開了 UIFileSharingEnabled）。 */
    override val sessionsRoot: Path = Path(dir(NSDocumentDirectory), "sessions")

    override val appVersion: String = (NSBundle.mainBundle.infoDictionary?.get("CFBundleShortVersionString") as? String) ?: "?"
    override val deviceName: String = "${UIDevice.currentDevice.model} iOS ${UIDevice.currentDevice.systemVersion}"

    override val supportsNetworkBinding = false
    override val canDecryptControlFile = false
    override val compactTabBar = true
    override val backgroundNeedsLocation = true

    override suspend fun controlFileFromBytes(bytes: ByteArray): String {
        val text = bytes.decodeToString()
        require(text.contains("<ECUControlFile") || text.contains("<Variables>")) { "not a ControlFile XML" }
        return text
    }

    override fun builtinDemoLoga(): ByteArray? = NSBundle.mainBundle.pathForResource("demo", "loga")?.let(::readFile)

    override suspend fun connectEcu(host: String, port: Int): Transport = PosixTcpTransport.connect(host, port)
    override val ecuAp = MutableStateFlow<String?>(null)
    override fun ecuFinder() = EcuFinder(PosixProber(), subnets = { iosSubnets() }, udpEnabled = false)

    /** 連線期間持續定位：iOS 只有這樣才不會在鎖螢幕後把 App 暫停（Info.plist 宣告 UIBackgroundModes=location）。 */
    override fun onSessionActive(active: Boolean) { gps.keepAlive(active) }
    override fun backgroundKeepAliveActive(): Boolean = gps.keepAliveActive

    override fun keepScreenOn(on: Boolean) { onMain { UIApplication.sharedApplication.idleTimerDisabled = on } }

    override fun share(path: Path, mime: String, title: String) = onMain {
        val url = NSURL.fileURLWithPath(path.toString())
        val vc = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
        val host = topViewController() ?: return@onMain
        // iPad 上分享面板是 popover，一定要給錨點（不給會丟例外、App 當掉）：放在畫面正中、不畫箭頭。iPhone 上沒有 popover，這段不作用
        vc.popoverPresentationController?.let { p ->
            host.view.let { v ->
                p.sourceView = v
                p.sourceRect = v.bounds.useContents { platform.CoreGraphics.CGRectMake(size.width / 2, size.height / 2, 0.0, 0.0) }
            }
            p.permittedArrowDirections = 0u
        }
        host.presentViewController(vc, animated = true, completion = null)
    }

    override fun unzipFirst(zip: ByteArray, nameFilter: (String) -> Boolean) = MiniUnzip.first(zip, nameFilter)

    private fun dir(kind: ULong): Path {
        val urls = NSFileManager.defaultManager.URLsForDirectory(kind, NSUserDomainMask)
        return Path((urls.first() as NSURL).path!!)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun readFile(path: String): ByteArray? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return null
    val size = (attrs[platform.Foundation.NSFileSize] as? platform.Foundation.NSNumber)?.longLongValue ?: return null
    if (size !in 0..rx.session.ZipImport.MAX_BYTES.toLong()) return null
    val d: NSData = NSData.dataWithContentsOfFile(path) ?: return null
    if (d.length.toLong() > rx.session.ZipImport.MAX_BYTES) return null
    val out = ByteArray(d.length.toInt())
    if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), d.bytes, d.length) }
    return out
}

internal fun onMain(block: () -> Unit) {
    platform.darwin.dispatch_async(platform.darwin.dispatch_get_main_queue(), block)
}

internal fun topViewController(): UIViewController? {
    var vc = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (vc?.presentedViewController != null) vc = vc.presentedViewController
    return vc
}

@OptIn(ExperimentalForeignApi::class)
class IosKv : KeyValueStore {
    private val d = NSUserDefaults.standardUserDefaults
    override fun getString(key: String, def: String?) = d.stringForKey(key) ?: def
    override fun putString(key: String, value: String?) = if (value == null) d.removeObjectForKey(key) else d.setObject(value, key)
    override fun getInt(key: String, def: Int) = if (d.objectForKey(key) == null) def else d.integerForKey(key).toInt()
    override fun putInt(key: String, value: Int) = d.setInteger(value.convert(), key)
    override fun getBoolean(key: String, def: Boolean) = if (d.objectForKey(key) == null) def else d.boolForKey(key)
    override fun putBoolean(key: String, value: Boolean) = d.setBool(value, key)
}

/** 密碼存 Keychain（generic password，service＝ReX）。 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class KeychainStore : SecretStore {
    private fun base(slot: String): CFMutableDictionaryRef? =
        CFDictionaryCreateMutable(null, 6, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr).also { q ->
            CFDictionaryAddValue(q, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(q, kSecAttrService, CFBridgingRetain("ReX"))
            CFDictionaryAddValue(q, kSecAttrAccount, CFBridgingRetain(slot))
        }

    override fun get(slot: String): String? = memScoped {
        val q = base(slot)
        CFDictionaryAddValue(q, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(q, kSecMatchLimit, kSecMatchLimitOne)
        val out = alloc<CFTypeRefVar>()
        if (SecItemCopyMatching(q, out.ptr) != errSecSuccess) return null
        val data = CFBridgingRelease(out.value) as? NSData ?: return null
        NSString.create(data, NSUTF8StringEncoding)?.toString()
    }

    /**
     * 先試著更新既有的項目，沒有才新增——舊的值留到新的寫成功為止（之前是先刪再加，加失敗就兩個都沒了）。每一步的結果都看。
     * 可存取性設成「開機後解鎖過一次就能讀寫、只留在這支裝置」：鎖著螢幕時（背景連線中）也存得進去，也不會跟著備份搬到別支手機。
     */
    override fun put(value: String?, slot: String): Boolean {
        if (value.isNullOrEmpty()) return SecItemDelete(base(slot)).let { it == errSecSuccess || it == errSecItemNotFound }
        val data = NSString.create(string = value).dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        val change = CFDictionaryCreateMutable(null, 2, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        CFDictionaryAddValue(change, kSecValueData, CFBridgingRetain(data))
        CFDictionaryAddValue(change, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        var status = SecItemUpdate(base(slot), change)
        if (status == errSecItemNotFound) {
            val q = base(slot)
            CFDictionaryAddValue(q, kSecValueData, CFBridgingRetain(data))
            CFDictionaryAddValue(q, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            status = SecItemAdd(q, null)
        }
        return status == errSecSuccess && get(slot) == value
    }
}

/** CoreLocation：手機 GPS 欄位＋讓 App 在背景活著。 */
@OptIn(ExperimentalForeignApi::class)
class IosGps : PhoneGps {
    override val fix = MutableStateFlow<PhoneGps.Fix?>(null)
    private var wantFix = false
    private var wantAlive = false
    /**
     * 背景保活現在生效：連線中（[keepAlive]）、有定位權限，而且**這次要求定位之後真的收到過新的定位**（[confirmed]）。
     * [CLLocationManager.startUpdatingLocation] 只是送出要求：App 不在前景時要求（按連線後馬上切走）會失敗，定位沒在跑、鎖屏就會被暫停。
     * 別的執行緒會讀（QB 送第一幀前）。
     */
    @kotlin.concurrent.Volatile var keepAliveActive = false; private set
    /** 已經向系統要求定位更新（還不代表在跑）。 */
    private var requested = false
    /** 這次要求的時間：不晚於它的定位是系統快取的舊位置，不算。 */
    private var requestedAt: NSDate? = null
    /** 這次要求之後收到過新的定位：定位服務真的在跑。 */
    private var confirmed = false

    private fun foreground() = UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive
    private var permissionCallback: (() -> Unit)? = null

    private val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
            // 這次要求之後取得的有效位置才算定位在跑（系統可能先回一筆快取的舊位置）
            val since = requestedAt
            if (!confirmed && since != null && didUpdateLocations.filterIsInstance<CLLocation>().any { it.horizontalAccuracy >= 0.0 && it.timestamp.timeIntervalSinceDate(since) > 0.0 }) {
                confirmed = true
                // 確認了：換回省電的距離門檻（[apply]；已確認就不會重新要求）
                apply()
            }
            val l = didUpdateLocations.lastOrNull() as? CLLocation ?: return
            if (!wantFix) return
            l.coordinate.useContents {
                fix.value = PhoneGps.Fix(latitude, longitude, if (l.speed >= 0) l.speed * 3.6 else 0.0, l.altitude, monotonicNanos())
            }
        }

        override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
            // 代碼 0（kCLErrorLocationUnknown）是暫時拿不到位置，定位服務還在跑；其他（被拒、在背景要求而沒開成…）當作沒在跑
            if (didFailWithError.code == 0L) return
            confirmed = false
            keepAliveActive = false
            // 重新來過：下一次 [apply]（回到前景、重新連線、開關 GPS）會重新要求、不設距離門檻，等一筆新的定位。
            // 不在這裡馬上重來：持續失敗的話會變成「失敗→重來→失敗」的緊密迴圈
            requested = false
            requestedAt = null
        }

        override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) {
            permissionCallback?.invoke(); permissionCallback = null
            apply()
        }
    }

    init {
        // 回到前景：之前在背景要求而沒開成的，重新要求一次
        NSNotificationCenter.defaultCenter.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ -> apply() }
    }

    private val lm: CLLocationManager by lazy {
        CLLocationManager().apply {
            delegate = this@IosGps.delegate
            pausesLocationUpdatesAutomatically = false
        }
    }

    override fun hasPermission(): Boolean = CLLocationManager.authorizationStatus().let {
        it == kCLAuthorizationStatusAuthorizedWhenInUse || it == kCLAuthorizationStatusAuthorizedAlways
    }

    fun requestPermission(done: () -> Unit) = onMain {
        // 已經決定過（給了或拒絕）就不會再跳詢問，也不會有回呼：直接往下走
        if (CLLocationManager.authorizationStatus() != kCLAuthorizationStatusNotDetermined) { done(); return@onMain }
        permissionCallback = done
        lm.requestWhenInUseAuthorization()
    }

    override fun start() = onMain { wantFix = true; apply() }
    override fun stop() = onMain { wantFix = false; fix.value = null; apply() }
    fun keepAlive(on: Boolean) = onMain { wantAlive = on; apply() }

    /** 要精確 GPS 就開最高精度；只為了背景保活就用最省電的精度。 */
    private fun apply() {
        if (!hasPermission() || (!wantFix && !wantAlive)) {
            lm.stopUpdatingLocation()
            requested = false; confirmed = false; requestedAt = null; keepAliveActive = false
            return
        }
        lm.desiredAccuracy = if (wantFix) kCLLocationAccuracyBest else kCLLocationAccuracyThreeKilometers
        // 還沒確認在跑的時候不設距離門檻：人車都停著（QB 正是這種時候）也要等得到一筆新的定位，不然只會收到系統快取的舊位置、永遠確認不了。
        // 確認之後，只為了保活就改回 500 公尺才回報一次
        lm.distanceFilter = if (wantFix || !confirmed) -1.0 else 500.0
        lm.allowsBackgroundLocationUpdates = true
        lm.showsBackgroundLocationIndicator = true
        // 還沒確認在跑、App 在前景：重新要求一次（先停再開才會有新的第一筆定位）。不在前景就不重來（要求也開不成），等回到前景再做
        if (!confirmed && (!requested || foreground())) {
            if (requested) lm.stopUpdatingLocation()
            requestedAt = NSDate()
            requested = true
        }
        lm.startUpdatingLocation()
        keepAliveActive = wantAlive && confirmed
    }

    override fun fresh(): PhoneGps.Fix? = fix.value?.takeIf { monotonicNanos() - it.elapsedNanos < PhoneGps.FRESH_NANOS }
}
