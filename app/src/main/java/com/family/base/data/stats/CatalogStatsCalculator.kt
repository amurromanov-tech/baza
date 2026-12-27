package com.family.base.data.stats

import com.family.base.data.local.dao.FolderStatsRow
import com.family.base.data.local.dao.NestedItemsStats

/**
 * 🆕 v24.3.19 (27.12.2026): РАСЧЁТ СТАТИСТИКИ В ПАМЯТИ (без рекурсивных SQL).
 *
 * Зачем: на каждый переход в папку выполнялись
 *   getItemIdsWithChildren()  ≈ 340 мс
 *   getFolderStatsDeep()      ≈ 0,5–0,8 с (иногда дважды)
 * — рекурсивные CTE по всей базе; чем ближе к корню, тем крупнее поддеревья.
 *
 * Теперь из БД читаются только лёгкие проекции (id, parentId, parentItemId,
 * price, quantity), а все агрегаты считаются здесь — за один проход с
 * мемоизацией (O(N)). При 10 000 предметов это тысячи записей в HashMap,
 * а не рекурсивные проходы SQLite на каждый экран.
 *
 * Что считается:
 *  - idsWithChildren — предметы, у которых есть вложенные (папки или предметы);
 *  - folderStats     — по каждой папке: количество предметов (строк) и сумма
 *                      price*quantity по всему поддереву (как в getFolderStatsDeep);
 *  - nestedStats     — по каждому предмету: сумма quantity вложенных и
 *                      сумма price*quantity (как в getNestedItemsStats).
 *
 * Отличия от прежних SQL:
 *  - нет ограничения глубины 10 (раньше более глубокая вложенность не считалась);
 *  - циклы отсекаются защитой visited (битые данные не приведут к вечному циклу).
 */

/** Лёгкая проекция предмета для расчёта статистики. */
data class StatsItem(
    val id: String,
    val parentId: String?,
    val parentItemId: String?,
    val price: Double?,
    val quantity: Int
)

/** Лёгкая проекция папки для расчёта статистики. */
data class StatsFolder(
    val id: String,
    val parentId: String?,
    val parentItemId: String?
)

data class CatalogStatsResult(
    /** Предметы, у которых есть вложенные (папки или предметы) — для верхнего блока. */
    val idsWithChildren: Set<String>,
    /** Статистика по папкам: folderId → (кол-во предметов, сумма). */
    val folderStats: Map<String, FolderStatsRow>,
    /** Статистика вложений по предметам: itemId → (сумма количеств, сумма денег). */
    val nestedStats: Map<String, NestedItemsStats>
)

object CatalogStatsCalculator {

    /** Итоги по поддереву. */
    private data class Totals(
        val itemRows: Int = 0,
        val quantity: Int = 0,
        val priceSum: Double = 0.0
    )

    /**
     * Основной расчёт. Вызывается один раз на загрузку списка.
     */
    fun compute(items: List<StatsItem>, folders: List<StatsFolder>): CatalogStatsResult {
        val itemById = HashMap<String, StatsItem>(items.size * 2)
        val itemsByFolder = HashMap<String, MutableList<StatsItem>>()
        val itemsByItem = HashMap<String, MutableList<StatsItem>>()

        for (item in items) {
            itemById[item.id] = item
            item.parentId?.let { pid ->
                itemsByFolder.getOrPut(pid) { ArrayList() }.add(item)
            }
            item.parentItemId?.let { pid ->
                itemsByItem.getOrPut(pid) { ArrayList() }.add(item)
            }
        }

        val foldersByFolder = HashMap<String, MutableList<String>>()
        val foldersByItem = HashMap<String, MutableList<String>>()

        for (folder in folders) {
            folder.parentId?.let { pid ->
                foldersByFolder.getOrPut(pid) { ArrayList() }.add(folder.id)
            }
            folder.parentItemId?.let { pid ->
                foldersByItem.getOrPut(pid) { ArrayList() }.add(folder.id)
            }
        }

        // 1. Предметы, у которых есть вложенные
        val idsWithChildren = HashSet<String>(itemsByItem.size + foldersByItem.size)
        idsWithChildren.addAll(itemsByItem.keys)
        idsWithChildren.addAll(foldersByItem.keys)

        // 2. Поддеревья
        val computer = Computer(
            itemsByFolder = itemsByFolder,
            itemsByItem = itemsByItem,
            foldersByFolder = foldersByFolder,
            foldersByItem = foldersByItem
        )

        val folderStats = HashMap<String, FolderStatsRow>(folders.size * 2)
        for (folder in folders) {
            val totals = computer.folderTotals(folder.id)
            folderStats[folder.id] = FolderStatsRow(
                folderId = folder.id,
                itemCount = totals.itemRows,
                totalPrice = totals.priceSum
            )
        }

        val nestedStats = HashMap<String, NestedItemsStats>(items.size * 2)
        for (item in items) {
            val totals = computer.itemTotals(item.id)
            val selfQty = item.quantity
            val selfPrice = (item.price ?: 0.0) * item.quantity
            val nestedQty = totals.quantity - selfQty
            if (nestedQty > 0) {
                nestedStats[item.id] = NestedItemsStats(
                    totalCount = nestedQty,
                    totalPrice = totals.priceSum - selfPrice
                )
            }
        }

        return CatalogStatsResult(
            idsWithChildren = idsWithChildren,
            folderStats = folderStats,
            nestedStats = nestedStats
        )
    }

    // ============================================================
    // РЕКУРСИВНЫЙ ОБХОД С МЕМОИЗАЦИЕЙ
    // ============================================================
    private class Computer(
        private val itemsByFolder: Map<String, List<StatsItem>>,
        private val itemsByItem: Map<String, List<StatsItem>>,
        private val foldersByFolder: Map<String, List<String>>,
        private val foldersByItem: Map<String, List<String>>
    ) {
        private val itemMemo = HashMap<String, Totals>()
        private val folderMemo = HashMap<String, Totals>()
        private val visiting = HashSet<String>()

        /** Предмет + всё, что внутри него. */
        fun itemTotals(id: String): Totals {
            itemMemo[id]?.let { return it }
            val mark = "i:$id"
            if (!visiting.add(mark)) return Totals() // защита от циклов

            var rows = 1
            var quantity = 0
            var priceSum = 0.0

            // сам предмет берём из списка детей «по папке»/«по предмету» не получится —
            // поэтому его данные ищутся в переданных списках ниже (см. findItem).
            val self = findItem(id)
            if (self == null) {
                visiting.remove(mark)
                return Totals()
            }

            quantity = self.quantity
            priceSum = (self.price ?: 0.0) * self.quantity

            itemsByItem[id]?.forEach { child ->
                val t = itemTotals(child.id)
                rows += t.itemRows
                quantity += t.quantity
                priceSum += t.priceSum
            }
            foldersByItem[id]?.forEach { folderId ->
                val t = folderTotals(folderId)
                rows += t.itemRows
                quantity += t.quantity
                priceSum += t.priceSum
            }

            visiting.remove(mark)
            val result = Totals(rows, quantity, priceSum)
            itemMemo[id] = result
            return result
        }

        /** Папка + всё, что внутри неё (предметы, вложенные предметы, подпапки). */
        fun folderTotals(id: String): Totals {
            folderMemo[id]?.let { return it }
            val mark = "f:$id"
            if (!visiting.add(mark)) return Totals() // защита от циклов

            var rows = 0
            var quantity = 0
            var priceSum = 0.0

            itemsByFolder[id]?.forEach { child ->
                val t = itemTotals(child.id)
                rows += t.itemRows
                quantity += t.quantity
                priceSum += t.priceSum
            }
            foldersByFolder[id]?.forEach { folderId ->
                val t = folderTotals(folderId)
                rows += t.itemRows
                quantity += t.quantity
                priceSum += t.priceSum
            }

            visiting.remove(mark)
            val result = Totals(rows, quantity, priceSum)
            folderMemo[id] = result
            return result
        }

        /**
         * Данные самого предмета. Хранятся в отдельной карте, чтобы
         * itemTotals мог начать с «себя».
         */
        private val itemById: HashMap<String, StatsItem> = HashMap()

        init {
            // заполняется через регистрацию — см. registerItem
        }

        private fun findItem(id: String): StatsItem? = itemById[id]

        fun registerItem(item: StatsItem) {
            itemById[item.id] = item
        }
    }
}
