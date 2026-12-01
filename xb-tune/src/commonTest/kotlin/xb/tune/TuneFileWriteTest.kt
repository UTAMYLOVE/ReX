package xb.tune

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 「寫入調校檔」的檢查：身分要完全一樣、要寫的表內容要合理。 */
class TuneFileWriteTest {
    private fun tinf(id: Int, x: Int, y: Int, max: String = "100", gain: String = "1") =
        "$id,$x,$y,1,0,0,0,0,$max,0,1,$gain,0,_,u,G,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_"

    private fun tab(name: String, inf: String) =
        """<Tab name="$name" absid="${inf.substringBefore(',')}"><Tinf>$inf</Tinf><Ver c_version="7" status="Enable"><Model name="A" mid="10">1</Model></Ver></Tab>"""

    private val defs = """<ECUControlFile><ControlFileSerial sn="1"/><Parameters>
${tab("Map", tinf(10, 3, 2))}
${tab("Lim", tinf(14, 0, 0, max = "50"))}
</Parameters></ECUControlFile>"""

    private fun file(mapType: String = "ASX", tableId: String = "05_18_10_01", v: Int = 1, c: Int = 7, map: String = "1,2,3,\n4,5,6,", lim: String = "20") =
        """<?xml version="1.0" encoding="UTF-8"?><AMC_File>
<MAP_Type>$mapType</MAP_Type>
<V_Code>$v</V_Code>
<C_Code>$c</C_Code>
<A_Code>2</A_Code>
<Table_ID>$tableId</Table_ID>
<LastSaveTime>2026-12-01 10:00 AM</LastSaveTime>
<CarNote>
</CarNote>
<IO_Config>
55,AA,
</IO_Config>
<TableValue>
<Table name="Map" absid="10">
$map
</Table>
<Table name="Lim" absid="14">
$lim
</Table>
</TableValue>
</AMC_File>
"""

    private fun tune(text: String) = Tune(Definitions.parse(defs), ScaleData.parse("<TableScale><Version>1</Version></TableScale>"), TuneFile.parse(text))

    @Test fun identityMustMatchExactly() {
        val ecu = TuneFile.parse(file())
        assertTrue(TuneFileWrite.sameIdentity(TuneFile.parse(file()), ecu))
        assertTrue(TuneFileWrite.sameIdentity(TuneFile.parse(file(mapType = "asx", tableId = " 05_18_10_01 ")), ecu))
        assertFalse(TuneFileWrite.sameIdentity(TuneFile.parse(file(mapType = "AMX")), ecu))
        assertFalse(TuneFileWrite.sameIdentity(TuneFile.parse(file(tableId = "05_18_10_02")), ecu))
        assertFalse(TuneFileWrite.sameIdentity(TuneFile.parse(file(v = 2)), ecu))
        assertFalse(TuneFileWrite.sameIdentity(TuneFile.parse(file(c = 8)), ecu))
        assertEquals("ASX 05_18_10_01 V1 C7", TuneFileWrite.identity(ecu))
    }

    @Test fun reasonableTablesPass() {
        assertEquals(emptyList(), TuneFileWrite.unsafeTables(tune(file()), listOf(10, 14)))
    }

    @Test fun outOfRangeWrongSizeAndUnknownTablesAreRefused() {
        // 超出定義範圍（Lim 最大 50）
        assertEquals(listOf(14), TuneFileWrite.unsafeTables(tune(file(lim = "200")), listOf(10, 14)))
        // 格子大小跟定義不同（Map 應該 2×3）
        assertEquals(listOf(10), TuneFileWrite.unsafeTables(tune(file(map = "1,2,\n4,5,")), listOf(10, 14)))
        // 定義檔沒有的表
        assertEquals(listOf(99), TuneFileWrite.unsafeTables(tune(file()), listOf(10, 99)))
        // 只檢查要寫的表：不寫的表不合理也不影響
        assertEquals(emptyList(), TuneFileWrite.unsafeTables(tune(file(lim = "200")), listOf(10)))
    }
}
