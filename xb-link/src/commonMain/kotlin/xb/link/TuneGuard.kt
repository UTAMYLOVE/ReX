package xb.link

import rx.protocol.EcuPlatform
import xb.tune.Convert
import xb.tune.TableDef

/**
 * 夜櫻的調校保險：寫進 ECU 之前，對「這次要寫的整張值」做的規則檢查（[LiveTuning] 的 guard 每張表問一次）。
 * 只擋「往危險方向」的大幅修改，往安全方向（加油、退點火、空燃比調濃）不管。
 *
 * - 自動調校鎖：會讓 ECU 自己改油表的學習開關（[Learning.tables]：自動調校、寬域閉迴路、超級自動調校）不准從關改成開。
 * - 保險絲：跟「開始調校時的備份」比，每一格不能超過：
 *   點火提前 +[Limits.ignitionUpDeg] 度、油量（VM 油表、冷車補償係數）減少 [Limits.fuelDownPct]%、目標空燃比變稀 +[Limits.afrUp]。
 *   跟備份比、不是跟上一次比：分好幾次小改也會累積到上限。
 */
object TuneGuard {
    enum class Kind { IGNITION, FUEL, AFR, OTHER }

    data class Limits(val ignitionUpDeg: Double = 3.0, val fuelDownPct: Double = 10.0, val afrUp: Double = 0.8)

    /** 擋下的原因：[code] 給畫面翻譯，[detail] 是哪一格、差多少。 */
    data class Refusal(val code: String, val detail: String) {
        override fun toString() = "$code $detail"
    }

    const val AUTOTUNE = "autotune-locked"
    const val BIG = "big-change"

    private val ignition = Regex("(^D\\d?SA)|(_SA(_|$))", RegexOption.IGNORE_CASE)
    private val fuel = Regex("(_VM($|_))|(FC_Factor)", RegexOption.IGNORE_CASE)
    private val afr = Regex("^D\\d?AFR", RegexOption.IGNORE_CASE)

    /**
     * Mini X／Super X（定義檔 S3）調校選單裡的表號（同 [xb.tune.CalItems]）：表名對不上規則時也照表號分類，保險絲不會漏掉。
     * 其他平台的表號意思不同，只用表名。
     */
    private val S3_IGNITION = setOf(133, 967, 150)                       // 點火角度（MAP 1–3）
    private val S3_FUEL = setOf(1, 4, 19, 21, 41, 1005, 1006, 1007)       // 油表、燃油調整、基礎燃油、加速燃油、溫度補償、啟動補償
    private val S3_AFR = setOf(54, 966, 933)                             // 目標空燃比（MAP 1–3）

    /** 依表號（S3）或表名分類。 */
    fun kind(name: String, absId: Int, platform: EcuPlatform?): Kind {
        if (platform == EcuPlatform.MINI_X || platform == EcuPlatform.SUPER_X) when (absId) {
            in S3_IGNITION -> return Kind.IGNITION
            in S3_AFR -> return Kind.AFR
            in S3_FUEL -> return Kind.FUEL
        }
        return kind(name)
    }

    /** 依表名分類（aRacer 定義檔的命名：D3SA_Base、D2Race_SA_Idle、D3Cyl1_VM、D2Cold_Cyl1_FC_FactorRide、D3AFR_1…）。 */
    fun kind(name: String): Kind = when {
        afr.containsMatchIn(name) -> Kind.AFR
        ignition.containsMatchIn(name) -> Kind.IGNITION
        fuel.containsMatchIn(name) -> Kind.FUEL
        else -> Kind.OTHER
    }

    /**
     * [rows]：要寫進 ECU 的整張值。[base]：開始調校時備份的這張表（沒有就只做自動調校鎖）。
     * [autoTuneLock]、[limits]（null＝不檢查保險絲）由使用者的設定決定。回 null＝可以寫。
     */
    fun check(
        absId: Int, def: TableDef, platform: EcuPlatform?, rows: List<LongArray>, base: List<LongArray>?,
        autoTuneLock: Boolean, limits: Limits?,
    ): Refusal? {
        if (autoTuneLock && absId in Learning.tables(platform)) {
            for (r in rows.indices) for (c in rows[r].indices) {
                val was = base?.getOrNull(r)?.getOrNull(c) ?: 0L
                if (rows[r][c] != 0L && was == 0L) return Refusal(AUTOTUNE, def.name)
            }
        }
        if (limits == null || base == null || def.gain == 0f) return null
        val k = kind(def.name, absId, platform)
        if (k == Kind.OTHER) return null
        // 單位是 % 的補償表（溫度補償、加速燃油…）值可能在 0 附近：用「少了幾個百分點」比，不用比例
        val pointsUnit = def.unit.contains('%')
        for (r in rows.indices) for (c in rows[r].indices) {
            val b = base.getOrNull(r)?.getOrNull(c) ?: continue
            if (rows[r][c] == b) continue
            val now = Convert.rawToPhysicalExact(def, rows[r][c])
            val was = Convert.rawToPhysicalExact(def, b)
            when (k) {
                Kind.IGNITION -> if (now - was > limits.ignitionUpDeg + 1e-9) return Refusal(BIG, "${def.name} [${r + 1},${c + 1}] ${fmt(was)}→${fmt(now)}°")
                Kind.AFR -> if (now - was > limits.afrUp + 1e-9) return Refusal(BIG, "${def.name} [${r + 1},${c + 1}] ${fmt(was)}→${fmt(now)}")
                Kind.FUEL -> {
                    val drop = if (pointsUnit) was - now else if (was > 0) (was - now) / was * 100 else 0.0
                    if (drop > limits.fuelDownPct + 1e-9) return Refusal(BIG, "${def.name} [${r + 1},${c + 1}] ${fmt(was)}→${fmt(now)}")
                }
                Kind.OTHER -> Unit
            }
        }
        return null
    }

    /** 整份比較（寫入調校檔前給使用者看）：每張要寫的表第一個超過保險絲的格子。 */
    fun bigChanges(defs: (Int) -> TableDef?, targets: Map<Int, List<LongArray>>, base: (Int) -> List<LongArray>?, limits: Limits,
                   platform: EcuPlatform? = null): List<Refusal> =
        targets.mapNotNull { (id, rows) ->
            val def = defs(id) ?: return@mapNotNull null
            check(id, def, platform, rows, base(id), autoTuneLock = false, limits = limits)
        }

    /** 整份檔案會不會把學習開關打開。 */
    fun turnsOnLearning(platform: EcuPlatform?, targets: Map<Int, List<LongArray>>, base: (Int) -> List<LongArray>?): List<Int> =
        Learning.tables(platform).filter { id ->
            val rows = targets[id] ?: return@filter false
            val b = base(id)
            rows.indices.any { r -> rows[r].indices.any { c -> rows[r][c] != 0L && (b?.getOrNull(r)?.getOrNull(c) ?: 0L) == 0L } }
        }

    private fun fmt(v: Double): String = (kotlin.math.round(v * 100) / 100).toString()
}
