package rx.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import rx.defs.Loga
import rx.session.LogView.Kind

/** 人工編的紀錄：16 Hz、60 秒。 */
class LogViewTest {
    private val names = listOf("Time", "RPM", "TPS_Percent", "Volt_Batt", "Vehicle_Speed", "Phone_GPS_Speed", "Phone_GPS_Latitude",
        "Cyl1_Comn_FuelPW", "Cyl1s_Comn_FuelPW", "Miss_CRK_Cnt", "MapNum", "Fuel1.OS_FC_En", "Fuel1.Dec_FC_En", "Malf0.P0117", "Mode9.Unused")

    private fun ride(edit: (t: Double, row: MutableMap<String, Double>) -> Unit): Loga {
        val sb = StringBuilder("<aRacer MX APP Log File>\nCreated Date:2026-01-01 00:00:00\n\n<VAR ID>\n")
        sb.append(names.indices.joinToString(",")).append("\n<VAR GROUP>\n").append(names.joinToString(",") { "Stage_1" })
        sb.append("\n<VAR NAME>\n").append(names.joinToString(",")).append("\n<DATA START>\n")
        for (i in 0 until 60 * 16) {
            val t = i / 16.0
            val row = linkedMapOf("Time" to 5000 + t * 1000, "RPM" to 5000.0, "TPS_Percent" to 20.0, "Volt_Batt" to 14.2, "Vehicle_Speed" to 50.0,
                "Phone_GPS_Speed" to 45.0, "Phone_GPS_Latitude" to 25.04, "Cyl1_Comn_FuelPW" to 3.0, "Cyl1s_Comn_FuelPW" to 0.0, "Miss_CRK_Cnt" to 0.0,
                "MapNum" to 1.0, "Fuel1.OS_FC_En" to 0.0, "Fuel1.Dec_FC_En" to 0.0, "Malf0.P0117" to 0.0, "Mode9.Unused" to 0.0)
            edit(t, row)
            sb.append(names.joinToString(",") { row.getValue(it).toString() }).append('\n')
        }
        return Loga.parse(sb.toString().encodeToByteArray())
    }

    @Test fun columnsTimeAndPrivacy() {
        val v = LogView.from(ride { t, r -> if (t >= 30) r["Cyl1s_Comn_FuelPW"] = 2.0 })
        assertEquals(0f, v.t[0]); assertEquals(59.9375f, v.duration, 0.01f)
        assertFalse(v.has("Phone_GPS_Latitude"), "GPS position must not be read")
        assertTrue(v.has("Phone_GPS_Speed"))
        assertFalse(v.has("Mode9.Unused"), "flags that never light are dropped")
        assertTrue(v.has(LogView.OS_FC), "rev-cut flag is always kept")
        assertEquals(5f, v.col(LogView.PW_TOTAL)!![v.indexAt(40f)], 0.001f)
        assertEquals(v.indexAt(10f), 160)
    }

    @Test fun revCutEpisodesCountEachCut() {
        // 20.0–23.0 秒：每 0.25 秒斷一次（亮 2 筆、暗 2 筆，頭尾都算）→ 13 次，算同一段
        val v = LogView.from(ride { t, r ->
            if (t in 18.0..24.0) { r["TPS_Percent"] = 100.0; r["RPM"] = 10500.0 }
            if (t in 20.0..23.0 && ((t * 16).toInt() % 4) < 2) { r["Fuel1.OS_FC_En"] = 1.0; r["RPM"] = 10650.0 }
        })
        val e = v.events().filter { it.kind == Kind.REV_CUT }
        assertEquals(1, e.size)
        assertEquals(20f, e[0].t, 0.01f); assertEquals(13.0, e[0].a); assertEquals(10650.0, e[0].b)
        val wot = v.events().single { it.kind == Kind.WOT }
        assertEquals(18f, wot.t, 0.07f)
    }

    @Test fun launchVoltDropCrankFaultMap() {
        val v = LogView.from(ride { t, r ->
            if (t < 5) { r["Vehicle_Speed"] = 0.0; r["Phone_GPS_Speed"] = 0.0; r["TPS_Percent"] = 0.0; r["RPM"] = 1600.0 }
            if (t in 5.0..8.0) { r["TPS_Percent"] = 60.0; r["Phone_GPS_Speed"] = (t - 5) * 5 }
            if (t in 30.0..30.1) r["Volt_Batt"] = 13.4
            if (t >= 40) r["Miss_CRK_Cnt"] = 1.0
            if (t >= 45) r["Malf0.P0117"] = 1.0
            if (t >= 50) r["MapNum"] = 2.0
        })
        val ev = v.events()
        assertTrue(ev.any { it.kind == Kind.LAUNCH && kotlin.math.abs(it.t - 5f) < 0.1f })
        assertTrue(ev.any { it.kind == Kind.VOLT_DROP && kotlin.math.abs(it.t - 30f) < 0.1f })
        assertEquals(1, ev.count { it.kind == Kind.CRANK })
        assertEquals("P0117", ev.single { it.kind == Kind.FAULT }.label)
        assertEquals(2.0, ev.single { it.kind == Kind.MAP }.b)
    }

    @Test fun quietRideHasNoEvents() {
        assertTrue(LogView.from(ride { _, _ -> }).events().isEmpty())
    }
}
