package rx.session

import rx.defs.Loga
import rx.protocol.Fmt

/**
 * 給 AI 看的「引擎數據詳細摘要」（純文字、繁體中文），比 [EngineHealth.Report] 的十個數字多很多：
 * 從數據看得出來的配備（雙噴、有沒有含氧訊號）、各引擎數值的統計、各工況平均、溫度變化、轉速分布、油圖、故障碼。
 * 怠速與曲軸訊號遺失在健檢的關鍵數值裡（同一套算法），這裡不重複，免得兩邊數字不同。
 *
 * 只放引擎本身的數據：**不放**車速、GPS、時間戳以外的任何身分或位置資訊。
 * 長度控制在約 3,000 字以內（AI 計費按字數算）。
 */
object EngineDigest {
    /** 一個要統計的通道：紀錄欄名、中文名、單位、小數位、合理範圍（範圍外的讀數當成沒有）。 */
    private class Ch(val col: String, val label: String, val unit: String, val dec: Int, val lo: Double, val hi: Double)

    private val STATS = listOf(
        Ch("RPM", "轉速", "rpm", 0, 1.0, 20_000.0),
        Ch("TPS_Percent", "節氣門開度", "%", 0, 0.0, 100.0),
        Ch("T_Eng", "引擎溫度", "°C", 0, -30.0, 200.0),
        Ch("T_Air", "進氣溫度", "°C", 0, -30.0, 120.0),
        Ch("SA", "點火角度", "°", 1, -30.0, 70.0),
        Ch("Cyl1_Comn_FuelPW", "主噴嘴噴油時間", "ms", 2, 0.01, 50.0),
        Ch("Cyl1s_Comn_FuelPW", "第二噴嘴噴油時間（只在噴的時候算）", "ms", 2, 0.01, 50.0),
        Ch("Cyl1_Injector_Period_Rate", "噴油嘴開度", "%", 0, 0.0, 100.0),
        Ch("Cyl1_Eng_AP", "歧管壓力", "kPa", 0, 5.0, 150.0),
        Ch("Volt_Batt", "電瓶電壓", "V", 1, 5.0, 20.0),
        Ch("AFR_Target", "目標空燃比", "", 1, 9.0, 19.0),
        Ch("AFR_WBO2", "寬頻空燃比（AF2）", "", 1, 9.0, 19.0),
        Ch("NBO2_Volt", "原廠含氧感知器電壓", "mV", 0, 1.0, 1200.0),
        Ch("Fuel_CL", "燃油修正（閉迴路）", "%", 1, -50.0, 50.0),
        Ch("Acc_Fuel_Mult", "加速增量倍數", "", 2, 0.0, 20.0),
        Ch("Cyl1_Final_VM", "最終容積效率係數", "", 2, 0.0, 5.0),
        Ch("Horsepower", "估計馬力", "hp", 1, 0.1, 300.0),
        Ch("Torque", "估計扭力", "Nm", 1, 0.1, 500.0),
        Ch("Avg_Fuel_Consump", "平均油耗", "km/L", 1, 0.5, 150.0),
    )

    /** 分工況平均用的通道（用上面同一組範圍）。 */
    private val REGION_COLS = listOf("RPM", "T_Eng", "SA", "Cyl1_Comn_FuelPW", "Cyl1_Eng_AP", "NBO2_Volt", "Fuel_CL", "AFR_WBO2")

    /** 沒有就不提的通道（沒設定、沒裝很常見；列進「讀數無效」只會讓 AI 多講一句沒用的話）。 */
    private val QUIET = setOf("Horsepower", "Torque", "Cyl1s_Comn_FuelPW", "Avg_Fuel_Consump", "Acc_Fuel_Mult", "Cyl1_Final_VM", "NBO2_Volt", "Fuel_CL")

    fun build(loga: Loga): String {
        val n = loga.rows.size
        if (n < 2) return "（紀錄太短，沒有引擎數據）"
        fun col(name: String): DoubleArray? = loga.names.indexOf(name).takeIf { it >= 0 }?.let { j -> DoubleArray(n) { loga.rows[it][j] } }
        val time = DoubleArray(n) { loga.rows[it][0] }
        val dt = DoubleArray(n) { i -> if (i + 1 < n) ((time[i + 1] - time[i]) / 1000.0).coerceIn(0.0, 1.0) else 0.0 }
        val rpm = col("RPM") ?: return "（紀錄裡沒有轉速，沒有引擎數據）"
        val tps = col("TPS_Percent")
        val running = BooleanArray(n) { rpm[it] > 500.0 }
        val runSec = (0 until n).sumOf { if (running[it]) dt[it] else 0.0 }
        if (runSec < 1.0) return "（這趟引擎沒有發動）"
        val chs = STATS.associateBy { it.col }
        val cols = HashMap<String, DoubleArray>()
        STATS.forEach { c -> col(c.col)?.let { cols[c.col] = it } }

        fun ok(c: Ch, v: Double) = v.isFinite() && v >= c.lo && v <= c.hi
        fun f(v: Double, d: Int) = Fmt.fixed(v, d)
        fun pct(s: Double) = "${f(100 * s / runSec, 0)}%"

        // ── 從數據看得出來的配備（給 AI 當事實，不要它自己猜） ──
        val tEngAll = cols["T_Eng"]
        val pw1 = cols["Cyl1_Comn_FuelPW"]
        val pw2 = cols["Cyl1s_Comn_FuelPW"]
        // 雙噴：第二噴嘴真的有在噴（累計 1 秒以上）
        val dual = pw2 != null && (0 until n).sumOf { if (running[it] && pw2[it] in 0.05..50.0) dt[it] else 0.0 } >= 1.0
        // 含氧感知器沒訊號：熱車後電壓幾乎不動、燃油修正一直是 0
        val o2Flat = cols["NBO2_Volt"]?.let { v ->
            EngineHealth.flatO2((0 until n).filter { running[it] && (tEngAll == null || tEngAll[it] >= EngineHealth.T_ENG_WARM) }.map { v[it] })
        }?.takeIf { cols["Fuel_CL"]?.let { c -> (0 until n).none { i -> running[i] && c[i] != 0.0 } } != false }
        val hasWb = cols["AFR_WBO2"]?.let { a -> (0 until n).count { running[it] && a[it] in 9.0..19.0 } >= 10 } == true
        if (o2Flat != null) { cols.remove("NBO2_Volt"); cols.remove("Fuel_CL") }

        val sb = StringBuilder()
        sb.appendLine("【引擎數據詳細摘要】（只算引擎運轉中的資料；運轉 ${f(runSec / 60, 1)} 分鐘）")
        sb.appendLine("從數據看得出來的配備（當成事實）：")
        sb.appendLine(when {
            dual -> "- 雙噴嘴：有。高轉大負載時第二噴嘴接手、主噴嘴的噴油時間會變短，這是正常的；油量要看「總噴油時間（主＋第二）」。"
            pw2 == null -> "- 雙噴嘴：這份紀錄沒有錄第二噴嘴，看不出有沒有。主噴嘴的噴油時間在高轉全油門變短時，可能只是第二噴嘴接手，不要判斷成油量變少或偏稀。"
            else -> "- 雙噴嘴：這趟沒看到第二噴嘴噴油。"
        })
        if (o2Flat != null) sb.appendLine("- 原廠含氧感知器：沒有訊號（熱車後電壓固定在約 ${f(o2Flat, 0)} mV、燃油修正一直是 0）。當成沒裝或沒啟用，是已知狀態，不是故障。")
        if (!hasWb) sb.appendLine("- 寬頻空燃比機（AF2／AF3）：沒有。" + if (o2Flat != null) "所以這趟完全看不出混合比偏濃或偏稀。" else "")

        // ── 各數值統計 ──
        sb.appendLine("各數值（最低／平均／最高／95% 時在這以下）：")
        val missing = ArrayList<String>()
        for (c in STATS) {
            val a = cols[c.col]
            val xs = if (a == null) null else (0 until n).filter { running[it] && ok(c, a[it]) }.map { a[it] }
            if (xs == null || xs.size < 10) { if (c.col !in QUIET && !(c.col == "AFR_WBO2" && !hasWb)) missing += c.label; continue }
            val sorted = xs.sorted()
            val p95 = sorted[((sorted.size - 1) * 0.95).toInt()]
            sb.appendLine("- ${c.label}：${f(sorted.first(), c.dec)}／${f(xs.average(), c.dec)}／${f(sorted.last(), c.dec)}／${f(p95, c.dec)} ${c.unit}".trimEnd())
        }
        if (missing.isNotEmpty()) sb.appendLine("- 紀錄裡沒有或讀數無效：${missing.joinToString("、")}")
        col("P_Atm")?.let { a -> val xs = (0 until n).map { a[it] }.filter { it in 50.0..110.0 }; if (xs.isNotEmpty()) sb.appendLine("- 大氣壓力：平均 ${f(xs.average(), 0)} kPa") }

        // ── 工況分布 ──
        if (tps != null) {
            fun region(i: Int) = when {
                !running[i] -> -1
                tps[i] < 3 && rpm[i] < 2500 -> 0
                tps[i] < 60 -> 1
                tps[i] < 85 -> 2
                else -> 3
            }
            val names = listOf("怠速", "一般巡航（節氣門 3–60%）", "大油門（60–85%）", "全油門（85% 以上）")
            val reg = IntArray(n) { region(it) }
            sb.appendLine("各工況（時間占比；平均值）：")
            for (r in 0..3) {
                val idx = (0 until n).filter { reg[it] == r }
                val sec = idx.sumOf { dt[it] }
                if (sec < 1.0) { sb.appendLine("- ${names[r]}：0%"); continue }
                // 時間太短（<3% 或 <20 秒）：樣本少，平均值不可靠
                val thin = sec / runSec < 0.03 || sec < 20.0
                val parts = REGION_COLS.mapNotNull { name ->
                    val c = chs[name] ?: return@mapNotNull null
                    val a = cols[name] ?: return@mapNotNull null
                    val xs = idx.filter { ok(c, a[it]) }.map { a[it] }
                    if (xs.size < 5) null else "${c.label} ${f(xs.average(), c.dec)}${c.unit.let { u -> if (u.isEmpty()) "" else " $u" }}"
                }
                val total = if (dual && pw1 != null && pw2 != null) idx.filter { pw1[it] in 0.01..50.0 }.map { pw1[it] + pw2[it].coerceIn(0.0, 50.0) }.takeIf { it.size >= 5 }
                    ?.let { "總噴油時間（主＋第二）${f(it.average(), 2)} ms" } else null
                sb.appendLine("- ${names[r]}：${pct(sec)}（${f(sec, 0)} 秒）${if (thin) "【樣本太少，僅供參考】" else ""}；${(parts + listOfNotNull(total)).joinToString("，")}")
            }
        }

        // ── 轉速分布 ──
        val bins = listOf(0.0 to 3000.0, 3000.0 to 5000.0, 5000.0 to 7000.0, 7000.0 to 9000.0, 9000.0 to 1e9)
        sb.appendLine("轉速分布：" + bins.joinToString("，") { (a, b) ->
            val s = (0 until n).sumOf { if (running[it] && rpm[it] >= a && rpm[it] < b) dt[it] else 0.0 }
            val label = if (b > 1e8) "${f(a / 1000, 0)}k 以上" else "${f(a / 1000, 0)}–${f(b / 1000, 0)}k"
            "$label ${pct(s)}"
        })

        // ── 溫度變化 ──
        cols["T_Eng"]?.let { t ->
            val c = chs.getValue("T_Eng")
            val first = (0 until n).firstOrNull { running[it] && ok(c, t[it]) }
            if (first != null) {
                val t0 = time[first]
                val warm = (first until n).firstOrNull { ok(c, t[it]) && t[it] >= 60.0 }
                if (t[first] < 50.0) sb.appendLine("暖車：發動時 ${f(t[first], 0)}°C，" +
                    (warm?.let { "${f((time[it] - t0) / 60_000, 1)} 分鐘到 60°C" } ?: "整趟沒到 60°C"))
                // 每 2 分鐘的最高溫（最多 30 段）
                val bucketMs = maxOf(120_000.0, (time[n - 1] - t0) / 30)
                val maxes = LinkedHashMap<Int, Double>()
                for (i in first until n) if (ok(c, t[i])) {
                    val b = ((time[i] - t0) / bucketMs).toInt()
                    maxes[b] = maxOf(maxes[b] ?: -999.0, t[i])
                }
                sb.appendLine("引擎溫度每 ${f(bucketMs / 60_000, 0)} 分鐘的最高：${maxes.values.joinToString(", ") { f(it, 0) }} °C")
            }
        }

        // 怠速的平均、波動在健檢的關鍵數值裡（同一套算法），這裡不再另外算一次；曲軸訊號遺失也是
        // ── 曲軸訊號、油圖、故障碼 ──
        col("MapNum")?.let { m ->
            val used = (0 until n).map { m[it].toInt() }.filter { it in 1..3 }
            if (used.isNotEmpty()) {
                var changes = 0
                for (i in 1 until used.size) if (used[i] != used[i - 1]) changes++
                sb.appendLine("油圖：用過 MAP ${used.distinct().sorted().joinToString("、")}，切換 $changes 次")
            }
        }
        val faults = loga.names.withIndex().filter { (_, name) -> DecodedLayout.isFaultCode(name) }.mapNotNull { (j, name) ->
            val first = (0 until n).firstOrNull { loga.rows[it][j] > 0.5 } ?: return@mapNotNull null
            "${name.substringAfter('.')}（第 ${f((time[first] - time[0]) / 60_000, 1)} 分鐘起）"
        }
        sb.append("故障碼：" + if (faults.isEmpty()) "這趟沒有出現" else faults.joinToString("、"))
        return sb.toString()
    }
}
