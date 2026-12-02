package io.github.xeno_hf.rex

import xb.container.DefinitionPack
import xb.container.Json
import xb.tune.Platform
import xb.tune.Scope
import xb.tune.TableDef
import xb.tune.TableKind

/**
 * 夜櫻：在手機上用匯入的 XTune 定義檔做油圖定義包（`rx-mapdefs-1`），不必先跟電腦上的 XenoBrex 同步。
 * 內容與做法照 XB 的 `xb.sync.MapDefs.build`（同一份格式、同一套挑表規則），只是不照版本／機型篩（手機匯入時還不知道是哪台車），
 * 所以油圖頁可能列出這台 ECU 沒有的表：讀不到的表照油圖頁原本的方式顯示讀取失敗。
 */
object MapDefsBuilder {
    private val LANGS = listOf("en-US", "zh-TW", "zh-CN", "ja-JP")

    /** 做一個平台的油圖定義包；這個平台沒有定義檔、沒有刻度檔、或一張有準星的表都沒有就回 null。 */
    fun build(pack: DefinitionPack, platform: Platform, app: String): String? {
        val defs = pack.definitions(platform.definition) ?: return null
        val scales = pack.scales ?: return null
        val labels = pack.labels(platform.labelSet)
        val tables = ArrayList<Map<String, Any?>>()
        val axisTables = LinkedHashMap<Int, TableDef>()
        for (def in defs.tables.values.sortedBy { it.absId }) {
            if (!wanted(def)) continue
            val (sx, sy) = Scope.vars(def) ?: continue
            fun axis(key: String): Map<String, Any?>? {
                if (key == "0") return null
                if (key.contains("Dyna-")) {
                    val parts = key.trim().split('-')
                    val id = parts.getOrNull(1)?.toIntOrNull() ?: return null
                    val ref = defs.tables[id]?.takeIf { it.cellBytes in 1..4 } ?: return null
                    axisTables[id] = ref
                    return mapOf("name" to (parts.getOrNull(2) ?: ""), "table" to id)
                }
                val values = scales.find(key) ?: return null
                return mapOf("name" to key.substring(0, key.lastIndexOf('-').coerceAtLeast(0)), "values" to values.map { it.toDouble() })
            }
            val x = axis(def.scaleX)
            val y = axis(def.scaleY)
            // 有準星的方向一定要有軸，不然畫不出來
            if ((sx != null && x == null) || (sy != null && y == null)) continue
            tables += linkedMapOf(
                "id" to def.absId, "name" to def.name,
                // 定義檔沒有短名時用調校選單的項目名（[CalTitles]）
                "title" to LANGS.mapNotNull { l -> (labels.shortName(def.absId, l) ?: CalTitles.of(def.absId, CalTitles.nodeOf(platform.definition), l))?.let { l to it } }.toMap(),
                "group" to def.group,
                "cols" to def.storedColumns, "rows" to def.storedRows, "bytes" to def.cellBytes,
                "gain" to def.gain, "offset" to def.offset, "min" to def.min, "max" to def.max, "dec" to def.decimals, "unit" to def.unit,
                "scope" to listOf(sx ?: 0, sy ?: 0),
                "x" to x, "y" to y,
            )
        }
        if (tables.isEmpty()) return null
        val axes = axisTables.values.map { a ->
            linkedMapOf("id" to a.absId, "cols" to a.storedColumns, "bytes" to a.cellBytes,
                "gain" to a.gain, "offset" to a.offset, "min" to a.min, "max" to a.max, "dec" to a.decimals)
        }
        return Json.write(linkedMapOf(
            "format" to rx.session.MapDefs.FORMAT, "app" to app, "serial" to defs.serial,
            "platform" to platform.definition, "map_type" to platform.mapTypes.first(), "c" to null, "model" to null,
            "tables" to tables, "axes" to axes,
        ))
    }

    /** ECU 本體上、有物件可讀的表（同 XB）。 */
    private fun wanted(def: TableDef): Boolean =
        !def.isEeprom && def.absId in 0 until 0x1000 && def.cellBytes in 1..4 && def.kind != TableKind.D1
}
