package rx.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import rx.defs.Loga

/** 人工編的紀錄：16 Hz。 */
class RideTuneTest {
    private val names = listOf("Time", "RPM", "TPS_Percent", "T_Eng", "Vehicle_Speed", "Phone_GPS_Speed", "Fuel1.OS_FC_En")

    private fun ride(seconds: Int, edit: (t: Double, row: MutableMap<String, Double>) -> Unit): Loga {
        val sb = StringBuilder("<aRacer MX APP Log File>\nCreated Date:2026-01-01 00:00:00\n\n<VAR ID>\n")
        sb.append(names.indices.joinToString(",")).append("\n<VAR GROUP>\n").append(names.joinToString(",") { "Stage_1" })
        sb.append("\n<VAR NAME>\n").append(names.joinToString(",")).append("\n<DATA START>\n")
        for (i in 0 until seconds * 16) {
            val t = i / 16.0
            val row = linkedMapOf("Time" to t * 1000, "RPM" to 1600.0, "TPS_Percent" to 0.0, "T_Eng" to 80.0, "Vehicle_Speed" to 0.0, "Phone_GPS_Speed" to 0.0, "Fuel1.OS_FC_En" to 0.0)
            edit(t, row)
            sb.append(names.joinToString(",") { row.getValue(it).toString() }).append('\n')
        }
        return Loga.parse(sb.toString().encodeToByteArray())
    }

    /** 0–100 秒怠速、100–200 秒 50 km/h 巡航 7000 轉、200–260 秒全油門從 60 加速到 120（每秒 +1），最後 10 秒頂斷油。 */
    private fun typical() = ride(300) { t, r ->
        when {
            t < 100 -> {}
            t < 200 -> { r["RPM"] = 7000.0; r["TPS_Percent"] = 15.0; r["Vehicle_Speed"] = 56.0; r["Phone_GPS_Speed"] = 50.0 }
            t < 260 -> {
                val v = 60.0 + kotlin.math.floor(t - 200)
                r["RPM"] = 10200.0; r["TPS_Percent"] = 100.0; r["Vehicle_Speed"] = v * 1.13; r["Phone_GPS_Speed"] = v
                if (t >= 250) { r["RPM"] = 10600.0; if (((t * 16).toInt() % 4) < 2) r["Fuel1.OS_FC_En"] = 1.0 }
            }
            else -> { r["RPM"] = 3000.0; r["Vehicle_Speed"] = 30.0; r["Phone_GPS_Speed"] = 30.0; r["TPS_Percent"] = 0.0 }
        }
    }

    @Test fun cruiseWotCutAndAccel() {
        val r = RideTune.analyze(typical())
        assertTrue(r.gps)
        assertEquals(7000.0, r.cruise.single { it.lo == 50 }.rpm, 1.0)
        assertEquals(10200.0, r.wotSettle!!, 1.0)
        assertEquals(10600.0, r.wotTop!!, 1.0)
        assertEquals(10200.0, r.wot.first { it.lo == 80 }.rpm, 1.0)
        assertEquals(1, r.cutEpisodes); assertEquals(40, r.cutCount); assertEquals(9.8, r.cutSec, 0.3)
        // 每秒 +1 km/h：80→110 要 30 秒
        assertEquals(30.0, r.accelSec!!, 0.2)
        assertEquals(1630.0, r.idleRpm!!, 40.0)
        // 行進中（巡航 100 秒＋全油門 60 秒＋滑行 40 秒）有 160 秒在 7000 轉以上
        assertEquals(0.8, r.highShare!!, 0.02)
    }

    @Test fun launchDipsAreCounted() {
        // 第 10 秒全油門起步：轉速衝到 9000，掉到 7000，再上去，再掉到 7500，再上去 → 回落 2 下
        val r = RideTune.analyze(ride(30) { t, row ->
            if (t >= 10) {
                row["TPS_Percent"] = 100.0
                val s = t - 10
                row["RPM"] = when { s < 0.3 -> 9000.0; s < 0.6 -> 7000.0; s < 1.0 -> 9500.0; s < 1.3 -> 7500.0; else -> 10000.0 }
                row["Vehicle_Speed"] = if (s < 0.5) 0.0 else s * 20; row["Phone_GPS_Speed"] = kotlin.math.floor(s) * 18
            }
        })
        assertEquals(1, r.launches); assertEquals(2, r.launchDips)
        // 順順地上去：0 下
        val smooth = RideTune.analyze(ride(30) { t, row -> if (t >= 10) { row["TPS_Percent"] = 100.0; row["RPM"] = minOf(10000.0, 5000.0 + (t - 10) * 3000); row["Vehicle_Speed"] = (t - 10) * 20 } })
        assertEquals(1, smooth.launches); assertEquals(0, smooth.launchDips)
    }

    @Test fun missingDataGivesNullsNotGuesses() {
        val idleOnly = RideTune.analyze(ride(60) { _, _ -> })
        assertNull(idleOnly.wotSettle); assertNull(idleOnly.accelSec); assertNull(idleOnly.highShare)
        assertTrue(idleOnly.cruise.isEmpty()); assertEquals(0, idleOnly.cutEpisodes)
        assertNotNull(idleOnly.idleRpm)
    }

    @Test fun encodeDecodeRoundTrip() {
        val r = RideTune.analyze(typical())
        assertEquals(r, RideTune.decode(RideTune.encode(r)))
        assertNull(RideTune.decode("rextune\t0\n"))
        assertNull(RideTune.decode("garbage"))
    }
}
