package rx.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import rx.defs.Loga
import rx.session.EngineHealth.Area
import rx.session.EngineHealth.Level

/** 規則第 2 版：冷車拉轉、熄火瞬間的曲軸計數、雙噴、沒有含氧訊號。全是人工編的紀錄。 */
class EngineHealthRulesTest {
    private val names = listOf("Time", "RPM", "T_Eng", "Volt_Batt", "TPS_Percent", "Vehicle_Speed", "AFR_WBO2", "AFR_Target", "Fuel_CL",
        "Cyl1_Injector_Period_Rate", "Cyl1_Comn_FuelPW", "Cyl1s_Comn_FuelPW", "NBO2_Volt", "Miss_CRK_Cnt")

    /** 10 Hz、5 分鐘、熱車、巡航 5000 轉；含氧拆掉（電壓固定 400、修正 0、沒有 AF2）。 */
    private fun ride(seconds: Int = 300, edit: (i: Int, t: Double, row: MutableMap<String, Double>) -> Unit = { _, _, _ -> }): Loga {
        val sb = StringBuilder("<aRacer MX APP Log File>\nCreated Date:2026-01-01 00:00:00\n\n<VAR ID>\n")
        sb.append(names.indices.joinToString(",")).append("\n<VAR GROUP>\n").append(names.joinToString(",") { "Stage_1" })
        sb.append("\n<VAR NAME>\n").append(names.joinToString(",")).append("\n<DATA START>\n")
        for (i in 0 until seconds * 10) {
            val t = i / 10.0
            val row = linkedMapOf("Time" to t * 1000, "RPM" to 5000.0, "T_Eng" to 85.0, "Volt_Batt" to 14.2, "TPS_Percent" to 30.0, "Vehicle_Speed" to 60.0,
                "AFR_WBO2" to 25.6, "AFR_Target" to 13.3, "Fuel_CL" to 0.0, "Cyl1_Injector_Period_Rate" to 30.0, "Cyl1_Comn_FuelPW" to 4.0,
                "Cyl1s_Comn_FuelPW" to 0.0, "NBO2_Volt" to 400.0 + (i % 3), "Miss_CRK_Cnt" to 0.0)
            edit(i, t, row)
            sb.append(names.joinToString(",") { row.getValue(it).toString() }).append('\n')
        }
        return Loga.parse(sb.toString().encodeToByteArray())
    }
    private fun codes(r: EngineHealth.Report) = r.findings.map { it.code }

    @Test fun missingOxygenSensorIsInfoNotAProblem() {
        val r = EngineHealth.analyze(ride())
        val f = r.findings.single { it.code == "no_o2" }
        assertEquals(Level.INFO, f.level)
        assertEquals(100, r.score); assertEquals(Level.OK, r.level)
        // 有在跳的含氧（閉迴路正常）不說沒訊號
        val live = EngineHealth.analyze(ride { i, _, row -> row["NBO2_Volt"] = if (i % 10 < 5) 150.0 else 750.0; row["Fuel_CL"] = 2.0 })
        assertFalse("no_o2" in codes(live))
    }

    @Test fun crankCountAtShutdownAndStartIsNotAMiss() {
        // 熄火：最後 2 秒轉速掉到 0，計數加 1
        val off = EngineHealth.analyze(ride { _, t, row -> if (t >= 298) { row["RPM"] = 0.0; row["Volt_Batt"] = 0.5; row["Miss_CRK_Cnt"] = 1.0 } else if (t >= 297.5) { row["RPM"] = 900.0; row["Miss_CRK_Cnt"] = 1.0 } })
        assertFalse("miss_crk" in codes(off)); assertEquals(100, off.score)
        // 發動：前 5 秒引擎沒轉，一發動計數就加 1
        val start = EngineHealth.analyze(ride { _, t, row -> if (t < 5) row["RPM"] = 0.0 else row["Miss_CRK_Cnt"] = 1.0 })
        assertFalse("miss_crk" in codes(start))
        // 關鑰匙：ECU 斷電，轉速停在最後一個值、電壓掉到 0.5 V，計數加 1
        val keyOff = EngineHealth.analyze(ride { _, t, row -> if (t >= 290) { row["RPM"] = 533.0; row["Volt_Batt"] = 0.5; row["Miss_CRK_Cnt"] = 1.0 } })
        assertFalse("miss_crk" in codes(keyOff))
        // 紀錄中斷 45 秒（關鑰匙再發動），接回來時計數多 1：中間看不到，不算
        val gap = EngineHealth.analyze(ride { _, t, row -> if (t >= 150) { row["Time"] = (t + 45) * 1000; row["Miss_CRK_Cnt"] = 1.0 } })
        assertFalse("miss_crk" in codes(gap))
        // 騎到一半、引擎一直在轉：算
        val mid = EngineHealth.analyze(ride { _, t, row -> if (t >= 150) row["Miss_CRK_Cnt"] = 2.0 })
        assertEquals(listOf("2"), mid.findings.single { it.code == "miss_crk" }.args)
    }

    @Test fun revvingAColdEngineIsFlagged() {
        // 發動 30°C、每秒升 0.2°C；第 20～30 秒（34～36°C）拉到 8500 轉
        val cold = EngineHealth.analyze(ride { _, t, row -> row["T_Eng"] = minOf(85.0, 30.0 + t * 0.2); if (t in 20.0..30.0) row["RPM"] = 8500.0 })
        val f = cold.findings.single { it.code == "cold_rev" }
        assertEquals(Area.WARMUP, f.area); assertEquals(Level.DANGER, f.level)
        assertEquals("8500", f.args[1])
        // 55°C 時拉到 9500（建議上限 7500）幾秒：注意
        val cool = EngineHealth.analyze(ride { _, t, row -> row["T_Eng"] = if (t < 100) 55.0 else 85.0; if (t in 50.0..54.0) row["RPM"] = 9500.0 })
        assertEquals(Level.WARN, cool.findings.single { it.code == "cold_rev" }.level)
        // 65°C（差一點就熱了）拉到 9500：只提醒，不扣分
        val nearly = EngineHealth.analyze(ride { _, t, row -> row["T_Eng"] = if (t < 100) 65.0 else 85.0; if (t in 50.0..54.0) row["RPM"] = 9500.0 })
        assertEquals(Level.INFO, nearly.findings.single { it.code == "cold_rev_near" }.level)
        assertFalse("cold_rev" in codes(nearly)); assertEquals(100, nearly.score)
        // 熱車後才拉、或冷車時乖乖騎：沒事
        assertFalse("cold_rev" in codes(EngineHealth.analyze(ride { _, t, row -> if (t in 200.0..220.0) row["RPM"] = 10_000.0 })))
        assertFalse("cold_rev" in codes(EngineHealth.analyze(ride { _, t, row -> row["T_Eng"] = minOf(85.0, 30.0 + t * 0.2) })))
        // 熱過以後停一下掉到 60°C 再拉：不算冷車（要掉回 55°C 以下才再算）
        assertFalse("cold_rev" in codes(EngineHealth.analyze(ride { _, t, row -> if (t in 100.0..200.0) row["T_Eng"] = 60.0; if (t in 150.0..160.0) row["RPM"] = 9500.0 })))
    }

    @Test fun secondInjectorCountsTowardsDuty() {
        // 主噴嘴只有 30%，第二噴嘴 10 ms × 10800 rpm ÷ 1200 ＝ 90%
        val r = EngineHealth.analyze(ride { _, t, row -> if (t in 200.0..210.0) { row["RPM"] = 10_800.0; row["Cyl1s_Comn_FuelPW"] = 10.0 } })
        assertEquals(90.0, r.metrics.first { it.key == "inj_duty" }.value!!, 0.01)
        assertTrue("inj_duty" in codes(r))
    }

    @Test fun digestStatesEquipmentAsFacts() {
        val d = EngineDigest.build(ride { _, t, row -> if (t >= 280) { row["TPS_Percent"] = 100.0; row["RPM"] = 9800.0; row["Cyl1_Comn_FuelPW"] = 4.0; row["Cyl1s_Comn_FuelPW"] = 5.5 } })
        for (s in listOf("雙噴嘴：有", "總噴油時間（主＋第二）9.50 ms", "原廠含氧感知器：沒有訊號", "寬頻空燃比機（AF2／AF3）：沒有")) assertTrue(s in d, "missing '$s' in:\n$d")
        for (s in listOf("原廠含氧感知器電壓", "燃油修正（閉迴路）", "估計馬力", "寬頻空燃比（AF2）")) assertFalse(s in d, "should not mention '$s' in:\n$d")
    }

    @Test fun storedReportsRememberTheirRulesVersion() {
        val r = EngineHealth.analyze(ride())
        assertEquals(EngineHealth.RULES, HealthStore.decode(HealthStore.encode(r))!!.rules)
        // 舊版存檔沒有 rules 這行：當成第 1 版，要重算
        val old = HealthStore.encode(r).lines().filterNot { it.startsWith("rules\t") }.joinToString("\n")
        assertEquals(1, HealthStore.decode(old)!!.rules)
    }
}
