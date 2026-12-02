package io.github.xeno_hf.rex

import io.github.xeno_hf.rex.res.R
import rx.protocol.EcuPlatform
import xb.link.TuneGuard

/**
 * 夜櫻：每張表的白話說明（這張表管什麼、往哪邊改會怎樣、哪個方向危險）。
 * 只分大類：點火、油量、目標空燃比照 [TuneGuard.kind]（跟保險絲同一套判斷），其他用 Mini X／Super X／X2 調校選單的表號。
 * 認不出來的表回 null（畫面上只顯示 aRacer 定義檔自己的說明，有的話）。
 */
object TableGuide {
    // 調校選單（[xb.tune.CalItems]）上的表號：X 與 X2 世代相同
    private const val RPM_LIMIT = 8
    private const val IDLE_RPM = 20
    private const val DFCO = 22
    private const val ACC_FUEL = 21
    private const val TEMP_COMP = 41
    private const val INJ_ANGLE = 61
    private val CRANK = setOf(1005, 1006, 1007)
    private val LEARN = setOf(14, 1500)
    private val CLOSED_LOOP = setOf(1059, 60, 842)

    /** [platform]：null＝不知道（只看表名）。 */
    fun of(absId: Int, name: String, platform: EcuPlatform?): Int? {
        val known = platform == EcuPlatform.MINI_X || platform == EcuPlatform.SUPER_X ||
            platform == EcuPlatform.MINI_XX || platform == EcuPlatform.SUPER_XX
        if (known) when (absId) {
            RPM_LIMIT -> return R.string.guide_rpm_limit
            IDLE_RPM -> return R.string.guide_idle
            DFCO -> return R.string.guide_dfco
            ACC_FUEL -> return R.string.guide_acc
            TEMP_COMP -> return R.string.guide_temp
            INJ_ANGLE -> return R.string.guide_inj_angle
            in CRANK -> return R.string.guide_crank
            in LEARN -> return R.string.guide_learn
            in CLOSED_LOOP -> return R.string.guide_closed_loop
        }
        // X2 的表號沒在保險絲的 S3 清單裡：當成不知道平台，照表名判斷
        return when (TuneGuard.kind(name, absId, platform.takeIf { it == EcuPlatform.MINI_X || it == EcuPlatform.SUPER_X })) {
            TuneGuard.Kind.IGNITION -> R.string.guide_ignition
            TuneGuard.Kind.FUEL -> R.string.guide_fuel
            TuneGuard.Kind.AFR -> R.string.guide_afr
            TuneGuard.Kind.OTHER -> null
        }
    }

    /** 油圖定義的平台代號（S3、X2…）推平台：同一代號的 Mini／Super 表號相同，挑一個就好。 */
    fun platformOf(definition: String?): EcuPlatform? = when (definition) {
        "S3" -> EcuPlatform.SUPER_X
        "X2" -> EcuPlatform.SUPER_XX
        else -> null
    }
}

/**
 * 夜櫻：定義檔沒有短名（表名只有 D3Cyl1_VM 這種代號）時，用調校選單（[xb.tune.CalItems]）的項目名當中文表名。
 * 只用在單值頁與油圖頁（同一項目好幾張表時是 MAP 1、2、3）；彈射起步這種一頁好幾個不同參數的，不拿項目名代替。
 */
object CalTitles {
    fun of(absId: Int, node: Int?, lang: String): String? {
        node ?: return null
        val item = xb.tune.CalItems.items(node).firstOrNull { absId in it.tables } ?: return null
        val name = xb.tune.CalItems.name(item.key, lang).takeIf { it != item.key } ?: return null
        return when {
            item.tables.size == 1 && item.page.generic -> name
            item.page == xb.tune.CalItems.Page.D3 -> "$name MAP ${item.tables.indexOf(absId) + 1}"
            else -> null
        }
    }

    /** 油圖定義的平台代號推 ECU node（同一代號 Mini／Super 表號相同）。 */
    fun nodeOf(definition: String?): Int? = when (definition) { "S3" -> 2; "X2" -> 34; else -> null }
}
