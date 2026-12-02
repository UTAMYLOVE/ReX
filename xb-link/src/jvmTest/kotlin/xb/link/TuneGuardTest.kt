package xb.link

import xb.tune.Definitions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 夜櫻的調校保險：自動調校鎖與保險絲（只擋往危險方向的大幅修改）。 */
class TuneGuardTest {
    private fun tinf(id: Int, gain: String = "1", max: String = "255", min: String = "0") =
        "$id,0,0,1,0,0,0,0,$max,$min,1,$gain,0,_,u,G,1,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_"

    private fun tab(name: String, inf: String) =
        """<Tab name="$name" absid="${inf.substringBefore(',')}"><Tinf>$inf</Tinf><Ver c_version="7" status="Enable"><Model name="A" mid="10">1</Model></Ver></Tab>"""

    private val defs = Definitions.parse("""<ECUControlFile><ControlFileSerial sn="1"/><Parameters>
${tab("D1AT_Enable", tinf(14))}
${tab("D1WBO2_CL", tinf(1059))}
${tab("D3SA_Base", tinf(74))}
${tab("D3Cyl1_VM", tinf(1))}
${tab("D3AFR_1", tinf(54, gain = "10", max = "25.5"))}
${tab("D1Idle_Desir", tinf(84))}
${tab("X_Spark_M1", tinf(133))}
${tab("X_FuelAdj", tinf(4))}
${tab("X_TempComp", tinf(41, max = "200").replace(",u,G,", ",%,G,"))}
</Parameters></ECUControlFile>""")

    private fun d(id: Int) = defs.tables.getValue(id)
    private fun one(v: Long) = listOf(longArrayOf(v))
    private val L = TuneGuard.Limits()
    private fun check(id: Int, now: Long, was: Long, lock: Boolean = true, limits: TuneGuard.Limits? = L) =
        TuneGuard.check(id, d(id), null, one(now), one(was), lock, limits)

    @Test fun kindsByName() {
        assertEquals(TuneGuard.Kind.IGNITION, TuneGuard.kind("D3SA_Base"))
        assertEquals(TuneGuard.Kind.IGNITION, TuneGuard.kind("D2Race_SA_Idle"))
        assertEquals(TuneGuard.Kind.IGNITION, TuneGuard.kind("D2SA_CRK"))
        assertEquals(TuneGuard.Kind.FUEL, TuneGuard.kind("D3Cyl1_VM"))
        assertEquals(TuneGuard.Kind.FUEL, TuneGuard.kind("D2Cold_Cyl1_FC_FactorRide"))
        assertEquals(TuneGuard.Kind.AFR, TuneGuard.kind("D3AFR_1"))
        assertEquals(TuneGuard.Kind.AFR, TuneGuard.kind("D2AFR_CRK"))
        assertEquals(TuneGuard.Kind.OTHER, TuneGuard.kind("D2Idle_Desir_RPM"))
        assertEquals(TuneGuard.Kind.OTHER, TuneGuard.kind("D3Inj_Angle_Seq_Run"))
    }

    @Test fun autoTuneCannotBeTurnedOnWhileLocked() {
        assertEquals(TuneGuard.AUTOTUNE, check(14, now = 1, was = 0)?.code)
        assertEquals(TuneGuard.AUTOTUNE, check(1059, now = 1, was = 0)?.code)
        assertNull(check(14, now = 0, was = 1))             // 關掉一定可以
        assertNull(check(14, now = 1, was = 1))             // 本來就開著：不是這次打開的
        assertNull(check(14, now = 1, was = 0, lock = false))
    }

    @Test fun ignitionAdvanceFuse() {
        assertNull(check(74, now = 23, was = 20))           // +3° 剛好可以
        assertEquals(TuneGuard.BIG, check(74, now = 24, was = 20)?.code)
        assertNull(check(74, now = 10, was = 20))           // 退點火不管多少都可以
        assertNull(check(74, now = 30, was = 20, limits = null))
    }

    @Test fun fuelLeanFuse() {
        assertNull(check(1, now = 91, was = 100))           // −9%
        assertEquals(TuneGuard.BIG, check(1, now = 89, was = 100)?.code)
        assertNull(check(1, now = 150, was = 100))          // 加油可以
    }

    @Test fun afrLeanFuse() {
        assertNull(check(54, now = 136, was = 128))         // 12.8 → 13.6（+0.8）
        assertEquals(TuneGuard.BIG, check(54, now = 137, was = 128)?.code)
        assertNull(check(54, now = 110, was = 128))         // 調濃可以
    }

    @Test fun otherTablesAreNotFused() {
        assertNull(check(84, now = 200, was = 20))
    }

    @Test fun wholeFileHelpers() {
        val targets = mapOf(74 to one(30), 1 to one(120), 14 to one(1))
        val base = mapOf(74 to one(20), 1 to one(100), 14 to one(0))
        val big = TuneGuard.bigChanges({ d(it) }, targets, { base[it] }, L)
        assertEquals(1, big.size); assertNotNull(big.single().detail.takeIf { it.startsWith("D3SA_Base") })
        assertEquals(listOf(14), TuneGuard.turnsOnLearning(null, targets, { base[it] }))
    }

    @Test fun superXTablesAreFusedByNumberEvenWithOtherNames() {
        val sx = rx.protocol.EcuPlatform.SUPER_X
        assertEquals(TuneGuard.Kind.IGNITION, TuneGuard.kind("X_Spark_M1", 133, sx))
        assertEquals(TuneGuard.Kind.OTHER, TuneGuard.kind("X_Spark_M1", 133, rx.protocol.EcuPlatform.SUPER_XX))
        assertEquals(TuneGuard.BIG, TuneGuard.check(133, d(133), sx, one(30), one(20), true, L)?.code)
        assertNull(TuneGuard.check(133, d(133), null, one(30), one(20), true, L))      // 別的平台：表名不像點火就不管
        assertEquals(TuneGuard.BIG, TuneGuard.check(4, d(4), sx, one(80), one(100), true, L)?.code)
        // 單位 % 的補償表用百分點比：10 → 5 只少 5 點，可以；10 → −1（存成 0）… 這裡用 30 → 15 少 15 點，擋
        assertNull(TuneGuard.check(41, d(41), sx, one(5), one(10), true, L))
        assertEquals(TuneGuard.BIG, TuneGuard.check(41, d(41), sx, one(15), one(30), true, L)?.code)
    }
}
