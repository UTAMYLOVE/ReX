package rx.session

import rx.defs.Loga
import kotlin.math.abs
import kotlin.math.max

/**
 * 夜櫻「數據」頁用的紀錄：每個通道一條 FloatArray（欄優先，省記憶體），時間以秒算、從 0 開始。
 * 加一個算出來的通道 [PW_TOTAL]（主＋第二噴嘴噴油時間）。手機 GPS 的位置欄不讀（只留 GPS 車速）。
 * [events] 找出值得看的片段：頂到斷油、全油門、起步、電壓突然掉、曲軸訊號遺失、故障碼、切換油圖。
 */
class LogView(val names: List<String>, val t: FloatArray, private val cols: Map<String, FloatArray>) {
    val size: Int get() = t.size
    val duration: Float get() = if (t.isEmpty()) 0f else t.last()
    fun col(name: String): FloatArray? = cols[name]
    fun has(name: String): Boolean = name in cols

    /** 時間 [sec] 的那一筆（之前最接近的一筆）。 */
    fun indexAt(sec: Float): Int {
        var lo = 0; var hi = t.size - 1
        if (hi < 0) return 0
        while (lo < hi) { val m = (lo + hi + 1) ushr 1; if (t[m] <= sec) lo = m else hi = m - 1 }
        return lo
    }

    /** 旗標（狀態燈號）：名稱有「.」的位元欄（Fuel1.OS_FC_En…），值只有 0／1。 */
    fun isFlag(name: String): Boolean = '.' in name

    enum class Kind { REV_CUT, WOT, LAUNCH, VOLT_DROP, CRANK, FAULT, MAP }

    /**
     * 一個事件。[a]、[b] 依種類：REV_CUT＝斷油次數、最高轉速；WOT＝最高轉速、最高車速；LAUNCH＝油門 %、起步後 2 秒的轉速；
     * VOLT_DROP＝掉之前、掉之後的電壓；CRANK＝增加幾次；MAP＝從、到。[label]：FAULT 的故障碼。
     */
    data class Event(val kind: Kind, val t: Float, val dur: Float, val a: Double = 0.0, val b: Double = 0.0, val label: String = "")

    fun events(): List<Event> {
        val out = ArrayList<Event>()
        val n = size
        if (n < 2) return out
        val rpm = col("RPM"); val tps = col("TPS_Percent"); val volt = col("Volt_Batt")
        val spd = col("Phone_GPS_Speed")?.takeIf { c -> c.any { it > 1f } } ?: col("Vehicle_Speed")
        fun running(i: Int) = rpm == null || rpm[i] > 500f

        // 頂到斷油：旗標亮的片段，中間斷不到 1.5 秒算同一次
        col(OS_FC)?.let { f ->
            var i = 0
            while (i < n) {
                if (f[i] < 0.5f) { i++; continue }
                val a = i; var last = i; var cuts = 0; var top = 0f
                var j = i
                while (j < n && t[j] - t[last] <= 1.5f) {
                    if (f[j] >= 0.5f) { if (j == a || f[j - 1] < 0.5f) cuts++; last = j }
                    rpm?.let { top = max(top, it[j]) }
                    j++
                }
                out += Event(Kind.REV_CUT, t[a], t[last] - t[a], cuts.toDouble(), top.toDouble())
                i = last + 1
            }
        }
        // 全油門：節氣門 85% 以上、4,000 轉以上，持續 1 秒以上
        if (tps != null && rpm != null) {
            var i = 0
            while (i < n) {
                if (!(tps[i] >= 85f && rpm[i] >= 4000f)) { i++; continue }
                var j = i; var top = 0f; var vmax = 0f
                while (j < n && tps[j] >= 85f && rpm[j] >= 4000f) { top = max(top, rpm[j]); spd?.let { vmax = max(vmax, it[j]) }; j++ }
                val dur = t[j - 1] - t[i]
                if (dur >= 1f) out += Event(Kind.WOT, t[i], dur, top.toDouble(), vmax.toDouble())
                i = j
            }
        }
        // 起步：車停著（< 3 km/h）油門一下開到 30% 以上
        if (tps != null && spd != null) for (i in 1 until n) {
            if (spd[i] < 3f && tps[i - 1] < 10f && tps[i] >= 30f && running(i)) {
                val k = indexAt(t[i] + 2f)
                if (out.none { it.kind == Kind.LAUNCH && t[i] - it.t < 3f }) out += Event(Kind.LAUNCH, t[i], 0f, tps[i].toDouble(), (rpm?.get(k) ?: 0f).toDouble())
            }
        }
        // 電壓突然掉：引擎 2,000 轉以上時，比前 1 秒的最高值掉 0.5 V 以上（熄火、關鑰匙那種不算）
        if (volt != null && rpm != null) {
            var lastAt = -10f
            for (i in 1 until n) {
                if (rpm[i] < 2000f || volt[i] < 10f) continue
                var hi = 0f; var k = i - 1
                while (k >= 0 && t[i] - t[k] <= 1f) { if (rpm[k] >= 2000f) hi = max(hi, volt[k]); k-- }
                if (hi - volt[i] >= 0.5f && t[i] - lastAt > 2f) { out += Event(Kind.VOLT_DROP, t[i], 0f, hi.toDouble(), volt[i].toDouble()); lastAt = t[i] }
            }
        }
        // 曲軸訊號遺失：引擎在轉、紀錄沒中斷時計數增加
        col("Miss_CRK_Cnt")?.let { m ->
            for (i in 1 until n) {
                val d = m[i] - m[i - 1]
                if (d > 0 && d < 100 && running(i) && running(i - 1) && t[i] - t[i - 1] < 1.5f) out += Event(Kind.CRANK, t[i], 0f, d.toDouble())
            }
        }
        // 故障碼：亮起來的那一刻
        for (name in names) if (DecodedLayout.isFaultCode(name)) col(name)?.let { f ->
            for (i in 0 until n) if (f[i] >= 0.5f && (i == 0 || f[i - 1] < 0.5f)) out += Event(Kind.FAULT, t[i], 0f, label = name.substringAfter('.'))
        }
        // 切換油圖
        col("MapNum")?.let { m ->
            for (i in 1 until n) if (m[i] != m[i - 1] && m[i] in 1f..3f && m[i - 1] in 1f..3f) out += Event(Kind.MAP, t[i], 0f, m[i - 1].toDouble(), m[i].toDouble())
        }
        return out.sortedBy { it.t }
    }

    companion object {
        const val OS_FC = "Fuel1.OS_FC_En"
        const val PW_TOTAL = "總噴油時間"
        /** 會畫出來的旗標（其他旗標太多、多半用不到；故障碼另外全部讀）。 */
        val FLAGS = listOf(OS_FC, "Fuel1.Dec_FC_En", "Mode1.Inj_Cut", "Mode1.Eng_Over_Heat", "Fuel5.WBO2_Ready")
        private val PRIVATE = setOf("Phone_GPS_Latitude", "Phone_GPS_Longitude", "Phone_GPS_Altitude")

        /** 讀紀錄時要留的欄位：數值通道、上面幾個旗標、故障碼。 */
        fun keep(name: String): Boolean = name !in PRIVATE && ('.' !in name || name in FLAGS || DecodedLayout.isFaultCode(name))

        fun from(loga: Loga): LogView {
            val n = loga.rows.size
            val t0 = if (n > 0) loga.rows[0][0] else 0.0
            val t = FloatArray(n) { ((loga.rows[it][0] - t0) / 1000.0).toFloat() }
            val cols = LinkedHashMap<String, FloatArray>()
            val names = ArrayList<String>()
            for ((j, name) in loga.names.withIndex()) {
                if (j == 0 || !keep(name)) continue
                val c = FloatArray(n) { loga.rows[it][j].toFloat() }
                // 整趟都是 0 的旗標、故障碼不列（幾十個永遠不亮的位元只會讓清單很長）
                if ('.' in name && name != OS_FC && c.all { it == 0f }) continue
                cols[name] = c; names += name
            }
            val p1 = cols["Cyl1_Comn_FuelPW"]; val p2 = cols["Cyl1s_Comn_FuelPW"]
            if (p1 != null && p2 != null && p2.any { it > 0f }) {
                cols[PW_TOTAL] = FloatArray(n) { p1[it] + p2[it].coerceIn(0f, 50f) }
                names.add(names.indexOf("Cyl1_Comn_FuelPW").coerceAtLeast(0), PW_TOTAL)
            }
            return LogView(names, t, cols)
        }

        /** 數值的範圍（畫圖用）：一段裡的最小、最大，太窄就撐開一點。 */
        fun range(c: FloatArray, from: Int, to: Int): Pair<Float, Float> {
            var lo = Float.POSITIVE_INFINITY; var hi = Float.NEGATIVE_INFINITY
            for (i in from..to) { val v = c[i]; if (v.isFinite()) { if (v < lo) lo = v; if (v > hi) hi = v } }
            if (lo > hi) return 0f to 1f
            val pad = max((hi - lo) * 0.08f, max(abs(hi), 1f) * 0.01f)
            return (lo - pad) to (hi + pad)
        }
    }
}
