package rx.session

import rx.defs.Loga
import kotlin.math.abs
import kotlin.math.max

/**
 * 夜櫻「調車報告」：調傳動時要看的幾個數字，騎完在手機上直接算，不用把紀錄傳出去等人分析。
 * 巡航轉速、全油門時各車速的轉速、全油門定速、頂到斷油、全油門加速秒數、全油門起步有沒有頓、行進中高轉的比例、怠速。
 *
 * 車速優先用手機 GPS（ECU 的車速可能跟實際差一截）；沒有 GPS 才用 ECU 車速（[Report.gps]＝false）。
 * 全部是統計，樣本不夠的項目是 null／不列，不猜。
 */
object RideTune {
    const val FILE = "tune.tsv"
    private const val VERSION = 1
    /** 全油門加速量的區間（km/h，GPS）。使用者的全油門多半從 60–70 開始，所以量 80→110。 */
    const val ACC_LO = 80
    const val ACC_HI = 110
    const val HIGH_RPM = 7000.0

    /** 一個車速區間（[lo]～[lo]+9 km/h）的平均轉速。 */
    data class Band(val lo: Int, val rpm: Double, val n: Int)

    data class Report(
        val gps: Boolean,
        /** 小油門定速巡航（熱車後）：各車速的平均轉速。 */
        val cruise: List<Band>,
        /** 全油門（熱車後）：各車速的平均轉速。 */
        val wot: List<Band>,
        /** 全油門定速轉速：全油門、車速 60–100 km/h 時轉速的中位數。 */
        val wotSettle: Double?,
        val wotTop: Double?,
        val wotSec: Double,
        val cutEpisodes: Int, val cutSec: Double, val cutCount: Int,
        /** 全油門 [ACC_LO]→[ACC_HI] km/h 最快幾秒（GPS 每秒一筆，誤差約 ±0.3 秒）。 */
        val accelSec: Double?,
        /** 全油門起步次數；[launchDips]＝單次起步最多「轉速回落」幾下（2 下以上就是會頓）。 */
        val launches: Int, val launchDips: Int,
        /** 行進中轉速在 [HIGH_RPM] 以上的時間比例（0–1）。 */
        val highShare: Double?, val movingSec: Double,
        val idleRpm: Double?,
    )

    fun analyze(loga: Loga): Report {
        val n = loga.rows.size
        fun col(name: String): DoubleArray? = loga.names.indexOf(name).takeIf { it >= 0 }?.let { j -> DoubleArray(n) { loga.rows[it][j] } }
        val rpm = col("RPM")
        if (n < 2 || rpm == null) return Report(false, emptyList(), emptyList(), null, null, 0.0, 0, 0.0, 0, null, 0, 0, null, 0.0, null)
        val time = DoubleArray(n) { loga.rows[it][0] }
        val dt = DoubleArray(n) { i -> if (i + 1 < n) ((time[i + 1] - time[i]) / 1000.0).coerceIn(0.0, 1.0) else 0.0 }
        val tps = col("TPS_Percent"); val tEng = col("T_Eng")
        val ecuSpd = col("Vehicle_Speed")
        val gpsSpd = col("Phone_GPS_Speed")?.takeIf { c -> c.any { it > 5.0 } }
        val spd = gpsSpd ?: ecuSpd
        val os = col("Fuel1.OS_FC_En")
        fun warm(i: Int, c: Double = 60.0) = tEng == null || tEng[i] >= c

        // 巡航、全油門：依車速分區
        val cruiseSum = HashMap<Int, DoubleArray>(); val wotSum = HashMap<Int, DoubleArray>()
        val settle = ArrayList<Double>()
        var wotTop = 0.0; var wotSec = 0.0; var moving = 0.0; var high = 0.0
        if (tps != null && spd != null) for (i in 0 until n) {
            val v = spd[i]
            if (v > 5.0 && rpm[i] > 500.0) { moving += dt[i]; if (rpm[i] >= HIGH_RPM) high += dt[i] }
            if (tps[i] >= 85.0 && rpm[i] >= 4000.0) { wotSec += dt[i]; wotTop = max(wotTop, rpm[i]) }
            if (!warm(i)) continue
            val band = (v / 10).toInt() * 10
            if (i >= 8 && tps[i] in 8.0..40.0 && v > 20.0 && abs(v - spd[i - 8]) < 2.0 && tps[i - 8] in 8.0..40.0) {
                val a = cruiseSum.getOrPut(band) { DoubleArray(2) }; a[0] += rpm[i]; a[1] += 1.0
            }
            if (tps[i] >= 90.0 && rpm[i] > 4000.0 && v > 0.0) {
                val a = wotSum.getOrPut(band) { DoubleArray(2) }; a[0] += rpm[i]; a[1] += 1.0
                if (v in 60.0..100.0) settle += rpm[i]
            }
        }
        fun bands(m: Map<Int, DoubleArray>, min: Int) = m.filter { it.value[1] >= min }.map { Band(it.key, it.value[0] / it.value[1], it.value[1].toInt()) }.sortedBy { it.lo }

        // 頂到斷油：旗標亮的片段（中間斷不到 1.5 秒算同一段）
        var episodes = 0; var cutSec = 0.0; var cuts = 0
        if (os != null) {
            var i = 0
            while (i < n) {
                if (os[i] < 0.5) { i++; continue }
                val a = i; var last = i; var j = i
                while (j < n && time[j] - time[last] <= 1500.0) { if (os[j] >= 0.5) { if (j == a || os[j - 1] < 0.5) cuts++; last = j }; j++ }
                episodes++; cutSec += (time[last] - time[a]) / 1000.0
                i = last + 1
            }
        }

        // 全油門加速（GPS）：車速每秒才更新一次，取「數字變動的那一刻」當取樣點再內插
        var accel: Double? = null
        if (gpsSpd != null && tps != null) {
            var i = 0
            while (i < n) {
                if (tps[i] < 85.0) { i++; continue }
                var j = i
                val pts = ArrayList<Pair<Double, Double>>()
                // 全油門開始前最後一次車速變動當第一個點（開始那一刻的數字是之前留下來的）
                var k = i
                while (k > 0 && gpsSpd[k] == gpsSpd[k - 1] && time[i] - time[k] < 1500.0) k--
                pts += time[k] / 1000.0 to gpsSpd[i]
                while (j < n && tps[j] >= 85.0) { if (j > i && gpsSpd[j] != gpsSpd[j - 1]) pts += time[j] / 1000.0 to gpsSpd[j]; j++ }
                fun cross(v0: Double): Double? {
                    for (k in 1 until pts.size) { val (t1, v1) = pts[k - 1]; val (t2, v2) = pts[k]; if (v1 < v0 && v2 >= v0) return t1 + (v0 - v1) / (v2 - v1) * (t2 - t1) }
                    return null
                }
                val a = cross(ACC_LO.toDouble()); val b = cross(ACC_HI.toDouble())
                if (a != null && b != null && b > a) accel = accel?.let { minOf(it, b - a) } ?: (b - a)
                i = j
            }
        }

        // 全油門起步：車停著、油門一下開到 60% 以上；之後 3 秒內轉速從高點回落 500 轉以上算一下
        var launches = 0; var maxDips = 0
        val still = ecuSpd ?: spd
        if (tps != null && still != null) {
            var i = 1
            while (i < n) {
                if (!(still[i] < 3.0 && tps[i] >= 60.0 && tps[i - 1] < 60.0 && rpm[i] > 800.0)) { i++; continue }
                launches++
                var peak = rpm[i]; var trough = Double.NaN; var dips = 0
                var j = i
                while (j < n && time[j] - time[i] <= 3000.0 && tps[j] >= 50.0) {
                    val r = rpm[j]
                    if (trough.isNaN()) { if (r > peak) peak = r else if (peak - r >= 500.0) { dips++; trough = r } }
                    else { if (r < trough) trough = r else if (r - trough >= 300.0) { peak = r; trough = Double.NaN } }
                    j++
                }
                maxDips = max(maxDips, dips)
                i = j + 1
            }
        }

        // 熱車怠速
        var idleSum = 0.0; var idleN = 0
        if (tps != null) for (i in 0 until n) {
            if (warm(i, 70.0) && (ecuSpd == null || ecuSpd[i] < 1.0) && tps[i] < 1.5 && rpm[i] in 700.0..3000.0) { idleSum += rpm[i]; idleN++ }
        }

        val sorted = settle.sorted()
        return Report(
            gps = gpsSpd != null, cruise = bands(cruiseSum, 16), wot = bands(wotSum, 8),
            wotSettle = if (sorted.size >= 8) sorted[sorted.size / 2] else null, wotTop = wotTop.takeIf { it > 0 }, wotSec = wotSec,
            cutEpisodes = episodes, cutSec = cutSec, cutCount = cuts, accelSec = accel,
            launches = launches, launchDips = maxDips,
            highShare = if (moving >= 30.0) high / moving else null, movingSec = moving,
            idleRpm = if (idleN >= 80) idleSum / idleN else null,
        )
    }

    fun encode(r: Report): String = buildString {
        fun line(vararg f: Any?) { f.joinTo(this, "\t") { it?.toString() ?: "" }; append('\n') }
        line("rextune", VERSION)
        line("gps", if (r.gps) 1 else 0)
        r.cruise.forEach { line("cruise", it.lo, it.rpm, it.n) }
        r.wot.forEach { line("wot", it.lo, it.rpm, it.n) }
        line("wotSettle", r.wotSettle); line("wotTop", r.wotTop); line("wotSec", r.wotSec)
        line("cut", r.cutEpisodes, r.cutSec, r.cutCount)
        line("accel", r.accelSec)
        line("launch", r.launches, r.launchDips)
        line("high", r.highShare, r.movingSec)
        line("idle", r.idleRpm)
    }

    /** 存檔讀回來；版本不同（規則改過）或格式不對回 null，呼叫的人重算。 */
    fun decode(text: String): Report? {
        val lines = text.lines().filter { it.isNotEmpty() }.map { it.split('\t') }
        if (lines.firstOrNull()?.let { it.getOrNull(0) == "rextune" && it.getOrNull(1) == VERSION.toString() } != true) return null
        return runCatching {
            fun one(k: String) = lines.firstOrNull { it[0] == k }
            fun d(s: String?) = s?.toDoubleOrNull()
            fun bands(k: String) = lines.filter { it[0] == k }.map { Band(it[1].toInt(), it[2].toDouble(), it[3].toInt()) }
            val cut = one("cut")!!; val launch = one("launch")!!; val high = one("high")!!
            Report(one("gps")!![1] == "1", bands("cruise"), bands("wot"), d(one("wotSettle")?.getOrNull(1)), d(one("wotTop")?.getOrNull(1)), d(one("wotSec")?.getOrNull(1)) ?: 0.0,
                cut[1].toInt(), cut[2].toDouble(), cut[3].toInt(), d(one("accel")?.getOrNull(1)),
                launch[1].toInt(), launch[2].toInt(), d(high.getOrNull(1)), d(high.getOrNull(2)) ?: 0.0, d(one("idle")?.getOrNull(1)))
        }.getOrNull()
    }
}
