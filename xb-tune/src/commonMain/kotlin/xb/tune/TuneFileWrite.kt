package xb.tune

/**
 * 把一份調校檔整份寫進 ECU 之前的檢查（夜櫻「寫入調校檔」）。只看檔案內容，不碰 ECU。
 *
 * - 身分要完全一樣：車種（MAP_Type）、Table_ID、V、C。不同版本、不同車種的同一個表號可能是別的東西，格子也可能不一樣大。
 * - 要寫的表內容要合理：格子大小跟定義相同、原始值放得進格子、數值在定義的範圍內、定義檔裡有這張表。
 *   有一張不合理就整份不寫（寫一半的調校比不寫更危險）。
 */
object TuneFileWrite {
    /** 給人看的身分字串。 */
    fun identity(f: TuneFile): String = "${f.mapType.trim()} ${f.tableId.trim()} V${f.vCode} C${f.cCode}"

    fun sameIdentity(file: TuneFile, ecu: TuneFile): Boolean =
        file.mapType.trim().equals(ecu.mapType.trim(), ignoreCase = true) &&
            file.tableId.trim() == ecu.tableId.trim() && file.vCode == ecu.vCode && file.cCode == ecu.cCode

    /** [targets]（要寫的表）裡內容不能寫的表，由小到大。空的＝都可以寫。 */
    fun unsafeTables(tune: Tune, targets: Collection<Int>): List<Int> {
        val r = tune.check()
        val bad = HashSet<Int>().apply { addAll(r.sizeMismatch); addAll(r.rawOverCell); addAll(r.tablesOutOfRange) }
        return targets.filter { it in bad || tune.definition(it) == null || tune.rows(it) == null }.distinct().sorted()
    }

    /** 檔案大小上限（一般調校檔幾百 KB；比這大的不是調校檔）。 */
    const val MAX_BYTES = 16 shl 20
}
