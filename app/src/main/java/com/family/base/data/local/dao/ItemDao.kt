package com.family.base.data.local.dao

import androidx.room.*
import com.family.base.data.local.entity.ItemEntity
import com.family.base.data.stats.StatsItem

@Dao
interface ItemDao {

    // ============================================================
    // ОСНОВНЫЕ ОПЕРАЦИИ
    // ============================================================

    @Insert
    suspend fun insertItem(item: ItemEntity)

    @Insert
    suspend fun insertItems(items: List<ItemEntity>)

    @Update
    suspend fun updateItem(item: ItemEntity)

    @Update
    suspend fun updateItems(items: List<ItemEntity>)

    @Delete
    suspend fun deleteItem(item: ItemEntity)

    @Query("SELECT * FROM items WHERE id = :id")
    suspend fun getItemById(id: String): ItemEntity?

    @Query("DELETE FROM items WHERE id = :itemId")
    suspend fun deleteItemById(itemId: String)

    // ============================================================
    // ЗАПРОСЫ БЕЗ АРХИВА (ДЛЯ ОСНОВНОГО СПИСКА)
    // ============================================================

    @Query("SELECT * FROM items WHERE isArchived = 0 AND isDeleted = 0")
    suspend fun getAllItems(): List<ItemEntity>

    /**
     * 🆕 v24.3.19 (27.12.2026): лёгкая проекция для расчёта статистики
     * (CatalogStatsCalculator). Читаются только нужные поля — без полной
     * сущности. Условия те же, что у getAllItems: без архива и без удалённых.
     * Вызывается один раз на загрузку списка.
     */
    @Query("SELECT id, parentId, parentItemId, price, quantity FROM items WHERE isArchived = 0 AND isDeleted = 0")
    suspend fun getItemsForStats(): List<StatsItem>

    @Query("SELECT * FROM items WHERE parentId = :parentId AND isArchived = 0 AND isDeleted = 0")
    suspend fun getItemsByParent(parentId: String?): List<ItemEntity>

    @Query("SELECT * FROM items WHERE addedDate BETWEEN :startDate AND :endDate AND isArchived = 0 AND isDeleted = 0")
    suspend fun getItemsByDateRange(startDate: Long, endDate: Long): List<ItemEntity>

    // ============================================================
    // ЗАПРОСЫ БЕЗ ФИЛЬТРОВ (ДЛЯ СИНХРОНИЗАЦИИ)
    // ============================================================

    @Query("SELECT * FROM items")
    suspend fun getAllItemsRaw(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE parentId = :parentId")
    suspend fun getItemsByParentRaw(parentId: String?): List<ItemEntity>

    // ============================================================
    // СИНХРОНИЗАЦИЯ
    // ============================================================

    @Query("SELECT * FROM items WHERE syncStatus = 'pending'")
    suspend fun getItemsBySyncStatusPending(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE syncStatus = 'synced'")
    suspend fun getItemsBySyncStatusSynced(): List<ItemEntity>

    @Query("UPDATE items SET syncStatus = :status WHERE id = :itemId")
    suspend fun updateSyncStatus(itemId: String, status: String)

    @Query("UPDATE items SET syncStatus = 'synced' WHERE id IN (:ids)")
    suspend fun markItemsSynced(ids: List<String>)

    @Query("UPDATE items SET syncStatus = 'pending' WHERE id IN (:ids)")
    suspend fun markItemsPending(ids: List<String>)

    // ============================================================
    // ВЛОЖЕННОСТЬ (parentItemId) — предмет внутри предмета
    // ============================================================

    @Query("""
        SELECT * FROM items 
        WHERE parentItemId = :parentItemId 
          AND isArchived = 0 
          AND isDeleted = 0
        ORDER BY name ASC
    """)
    suspend fun getItemsByParentItem(parentItemId: String): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE parentItemId = :parentItemId 
        ORDER BY name ASC
    """)
    suspend fun getItemsByParentItemRaw(parentItemId: String): List<ItemEntity>

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM items 
            WHERE parentItemId = :itemId 
              AND isArchived = 0
              AND isDeleted = 0
        )
    """)
    suspend fun hasItemChildren(itemId: String): Boolean

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE parentItemId = :itemId 
          AND isArchived = 0
          AND isDeleted = 0
    """)
    suspend fun getItemChildCount(itemId: String): Int

    @Query("""
        UPDATE items 
        SET parentItemId = NULL, updatedDate = :date 
        WHERE parentItemId = :parentItemId
    """)
    suspend fun clearItemParentItem(parentItemId: String, date: Long)

    @Query("""
        WITH RECURSIVE descendants(id) AS (
            SELECT id FROM items WHERE parentItemId = :rootId
            UNION ALL
            SELECT i.id FROM items i
            INNER JOIN descendants d ON i.parentItemId = d.id
        )
        SELECT id FROM descendants
    """)
    suspend fun getAllItemDescendantIds(rootId: String): List<String>

    // ============================================================
    // ОБНОВЛЕНИЕ КОЛИЧЕСТВА
    // ============================================================

    @Query("UPDATE items SET quantity = :qty WHERE id = :itemId")
    suspend fun updateQuantity(itemId: String, qty: Int)

    // ============================================================
    // АРХИВАЦИЯ
    // ============================================================

    @Query("""
        UPDATE items SET 
            isArchived = 1, 
            archivedReason = :reason, 
            archivedDate = :date, 
            archivedNote = :note,
            updatedDate = :date,
            syncStatus = 'pending'
        WHERE id = :itemId
    """)
    suspend fun archiveItem(itemId: String, reason: String, date: Long, note: String?)

    @Query("""
        UPDATE items SET 
            isArchived = 0, 
            archivedReason = NULL, 
            archivedDate = NULL, 
            archivedNote = NULL,
            updatedDate = :date,
            syncStatus = 'pending'
        WHERE id = :itemId
    """)
    suspend fun unarchiveItem(itemId: String, date: Long)

    @Query("SELECT * FROM items WHERE isArchived = 1 AND isDeleted = 0 ORDER BY archivedDate DESC")
    suspend fun getArchivedItems(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE isArchived = 1 AND archivedReason = :reason AND isDeleted = 0 ORDER BY archivedDate DESC")
    suspend fun getArchivedItemsByReason(reason: String): List<ItemEntity>

    // ============================================================
    // ЧАСТИЧНОЕ СПИСАНИЕ (originalId)
    // ============================================================

    @Query("SELECT * FROM items WHERE originalId = :originalId AND isArchived = 1 AND isDeleted = 0")
    suspend fun getItemsByOriginalId(originalId: String): List<ItemEntity>

    @Query("SELECT * FROM items WHERE originalId = :originalId AND isArchived = 0 AND isDeleted = 0")
    suspend fun getActiveItemsByOriginalId(originalId: String): List<ItemEntity>

    // ============================================================
    // ЗАЙМ (ВЫДАЧА)
    // ============================================================

    @Query("SELECT * FROM items WHERE isLent = 1 AND isArchived = 0 AND isDeleted = 0 ORDER BY lentDate DESC")
    suspend fun getLentItems(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE isLent = 1 AND lentTo = :personName AND isDeleted = 0 ORDER BY lentDate DESC")
    suspend fun getLentItemsByPerson(personName: String): List<ItemEntity>

    @Query("SELECT COUNT(*) FROM items WHERE isLent = 1 AND isArchived = 0 AND isDeleted = 0")
    suspend fun getLentItemsCount(): Int

    // ============================================================
    // СТАТИСТИКА АРХИВА
    // ============================================================

    @Query("SELECT SUM(price * quantity) FROM items WHERE isArchived = 1 AND price IS NOT NULL AND isDeleted = 0")
    suspend fun getTotalArchivedSum(): Double?

    @Query("SELECT SUM(price * quantity) FROM items WHERE isArchived = 0 AND price IS NOT NULL AND isDeleted = 0")
    suspend fun getTotalActiveSum(): Double?

    @Query("""
        SELECT archivedReason, SUM(price * quantity) as total
        FROM items 
        WHERE isArchived = 1 AND price IS NOT NULL AND isDeleted = 0
        GROUP BY archivedReason
    """)
    suspend fun getArchivedStatsByReason(): List<ArchiveStatsRow>

    @Query("SELECT COUNT(*) FROM items WHERE isArchived = 1 AND isDeleted = 0")
    suspend fun getArchivedItemsCount(): Int

    @Query("SELECT COUNT(*) FROM items WHERE isArchived = 0 AND isDeleted = 0")
    suspend fun getActiveItemsCount(): Int

    // ============================================================
    // СТАТИСТИКА ЗАЙМА
    // ============================================================

    @Query("SELECT SUM(price * quantity) FROM items WHERE isLent = 1 AND isArchived = 0 AND price IS NOT NULL AND isDeleted = 0")
    suspend fun getTotalLentSum(): Double?

    @Query("SELECT DISTINCT lentTo FROM items WHERE isLent = 1 AND lentTo IS NOT NULL AND isArchived = 0 AND isDeleted = 0")
    suspend fun getLentPersons(): List<String>

    // ============================================================
    // ПОИСК ПО ШТРИХ-КОДУ / QR-КОДУ
    // ============================================================

    @Query("SELECT * FROM items WHERE barcode = :barcode AND isArchived = 0 AND isDeleted = 0")
    suspend fun getItemsByBarcode(barcode: String): List<ItemEntity>

    @Query("SELECT * FROM items WHERE barcode = :barcode AND isDeleted = 0")
    suspend fun getItemsByBarcodeRaw(barcode: String): List<ItemEntity>

    // ============================================================
    // ЧЕКИ: ПОИСК ПО НАЗВАНИЮ
    // ============================================================

    @Query("""
        SELECT * FROM items
        WHERE isDeleted = 0
          AND name = :name COLLATE NOCASE
        ORDER BY
          CASE WHEN isArchived = 1 THEN 1 ELSE 0 END,
          updatedDate DESC
        LIMIT :limit
    """)
    suspend fun findItemsByNameExact(name: String, limit: Int = 5): List<ItemEntity>

    @Query("""
        SELECT * FROM items
        WHERE isDeleted = 0
          AND name LIKE '%' || :query || '%' COLLATE NOCASE
        ORDER BY
          CASE WHEN isArchived = 1 THEN 1 ELSE 0 END,
          updatedDate DESC
        LIMIT :limit
    """)
    suspend fun findItemsByNameLike(query: String, limit: Int = 20): List<ItemEntity>

    // ============================================================
    // АУДИТ БАЗЫ
    // ============================================================

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (price IS NULL OR price = 0)
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutPrice(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND expiryDate IS NULL
          AND (itemType = 'food' OR itemType = 'medicine')
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutExpiry(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (barcode IS NULL OR barcode = '')
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutBarcode(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (description IS NULL OR description = '')
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutDescription(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (itemType IS NULL OR itemType = '')
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutType(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND isLent = 1 
          AND lentDate IS NOT NULL 
          AND lentDate < :thresholdDate
        ORDER BY lentDate ASC
    """)
    suspend fun getItemsLentLongAgo(thresholdDate: Long): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND expiryDate IS NOT NULL 
          AND expiryDate < :now
        ORDER BY expiryDate ASC
    """)
    suspend fun getExpiredItems(now: Long): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND lastRevisionDate IS NULL
        ORDER BY name ASC
    """)
    suspend fun getItemsWithoutRevision(): List<ItemEntity>

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND lastRevisionDate IS NOT NULL 
          AND lastRevisionDate < :thresholdDate
        ORDER BY lastRevisionDate ASC
    """)
    suspend fun getItemsWithOldRevision(thresholdDate: Long): List<ItemEntity>

    @Query("""
        SELECT barcode FROM items
        WHERE isArchived = 0 AND isDeleted = 0
          AND barcode IS NOT NULL
          AND barcode != ''
        GROUP BY barcode
        HAVING COUNT(*) > 1
    """)
    suspend fun getDuplicateBarcodes(): List<String>

    @Query("""
        SELECT * FROM items
        WHERE isArchived = 0 AND isDeleted = 0
          AND barcode = :barcode
        ORDER BY addedDate ASC
    """)
    suspend fun getItemsBySameBarcode(barcode: String): List<ItemEntity>

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (price IS NULL OR price = 0)
    """)
    suspend fun countItemsWithoutPrice(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND expiryDate IS NULL
          AND (itemType = 'food' OR itemType = 'medicine')
    """)
    suspend fun countItemsWithoutExpiry(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (barcode IS NULL OR barcode = '')
    """)
    suspend fun countItemsWithoutBarcode(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (description IS NULL OR description = '')
    """)
    suspend fun countItemsWithoutDescription(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND (itemType IS NULL OR itemType = '')
    """)
    suspend fun countItemsWithoutType(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND isLent = 1 
          AND lentDate IS NOT NULL 
          AND lentDate < :thresholdDate
    """)
    suspend fun countItemsLentLongAgo(thresholdDate: Long): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND expiryDate IS NOT NULL 
          AND expiryDate < :now
    """)
    suspend fun countExpiredItems(now: Long): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND lastRevisionDate IS NULL
    """)
    suspend fun countItemsWithoutRevision(): Int

    @Query("""
        SELECT COUNT(*) FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND lastRevisionDate IS NOT NULL 
          AND lastRevisionDate < :thresholdDate
    """)
    suspend fun countItemsWithOldRevision(thresholdDate: Long): Int

    @Query("""
        SELECT COUNT(*) FROM items
        WHERE isArchived = 0 AND isDeleted = 0
          AND barcode IS NOT NULL
          AND barcode != ''
          AND barcode IN (
              SELECT barcode FROM items
              WHERE isArchived = 0 AND isDeleted = 0
                AND barcode IS NOT NULL
                AND barcode != ''
              GROUP BY barcode
              HAVING COUNT(*) > 1
          )
    """)
    suspend fun countDuplicateBarcodeItems(): Int

    // ============================================================
    // РЕМОНТ БАЗЫ: ОСИРОТЕВШИЕ ПРЕДМЕТЫ
    // ============================================================

    @Query("UPDATE items SET parentId = NULL WHERE parentId = :folderId AND isDeleted = 0")
    suspend fun moveItemsToRoot(folderId: String)

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND parentId IS NOT NULL 
          AND parentId NOT IN (SELECT id FROM folders)
    """)
    suspend fun getOrphanItems(): List<ItemEntity>

    @Query("""
        UPDATE items 
        SET parentId = NULL 
        WHERE isArchived = 0 AND isDeleted = 0
          AND parentId IS NOT NULL 
          AND parentId NOT IN (SELECT id FROM folders)
    """)
    suspend fun fixOrphanItems()

    // ============================================================
    // РЕМОНТ БАЗЫ: ОСИРОТЕВШИЕ ВЛОЖЕННЫЕ
    // ============================================================

    @Query("""
        SELECT * FROM items 
        WHERE isArchived = 0 AND isDeleted = 0
          AND parentItemId IS NOT NULL 
          AND parentItemId NOT IN (SELECT id FROM items WHERE isDeleted = 0)
    """)
    suspend fun getOrphanNestedItems(): List<ItemEntity>

    @Query("""
        UPDATE items 
        SET parentItemId = NULL 
        WHERE isArchived = 0 AND isDeleted = 0
          AND parentItemId IS NOT NULL 
          AND parentItemId NOT IN (SELECT id FROM items WHERE isDeleted = 0)
    """)
    suspend fun fixOrphanNestedItems()

    // ============================================================
    // РЕМОНТ БАЗЫ: НЕПРАВИЛЬНЫЕ imageUrl
    // ============================================================

    @Query("SELECT * FROM items WHERE imageUrl IS NOT NULL AND imageUrl != '' AND isDeleted = 0")
    suspend fun getAllItemsWithImageUrl(): List<ItemEntity>

    @Query("UPDATE items SET imageUrl = NULL WHERE id = :itemId")
    suspend fun clearImageUrl(itemId: String)

    // ============================================================
    // СЧЁТЧИКИ ДЛЯ СИСТЕМНЫХ ПАПОК
    // ============================================================

    @Query("""
        SELECT COUNT(*) FROM items
        WHERE parentId = :folderId
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
    """)
    suspend fun countItemsInFolderShallow(folderId: String): Int

    @Query("""
        WITH RECURSIVE folder_tree(id) AS (
            SELECT :folderId
            UNION ALL
            SELECT f.id FROM folders f
            INNER JOIN folder_tree ft ON f.parentId = ft.id
        )
        SELECT COUNT(*) FROM items
        WHERE parentId IN (SELECT id FROM folder_tree)
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
    """)
    suspend fun countItemsInFolderRecursive(folderId: String): Int

    @Query("""
        SELECT * FROM items
        WHERE parentId = :folderId
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
        ORDER BY name COLLATE NOCASE ASC
    """)
    suspend fun getItemsInFolderShallow(folderId: String): List<ItemEntity>

    @Query("""
        SELECT * FROM items
        WHERE parentId IN (:folderIds)
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
        ORDER BY name COLLATE NOCASE ASC
    """)
    suspend fun getItemsByParentIds(folderIds: List<String>): List<ItemEntity>

    // ============================================================
    // СТАТИСТИКА ПАПОК (количество + сумма)
    // ============================================================

    @Query("""
        SELECT parentId AS folderId,
               COUNT(*) AS itemCount,
               COALESCE(SUM(price * quantity), 0.0) AS totalPrice
        FROM items
        WHERE parentId IN (:folderIds)
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
        GROUP BY parentId
    """)
    suspend fun getFolderStatsShallow(folderIds: List<String>): List<FolderStatsRow>

    @Query("""
        WITH RECURSIVE folder_tree(id) AS (
            SELECT :folderId
            UNION ALL
            SELECT f.id FROM folders f
            INNER JOIN folder_tree ft ON f.parentId = ft.id
        )
        SELECT :folderId AS folderId,
               COUNT(*) AS itemCount,
               COALESCE(SUM(price * quantity), 0.0) AS totalPrice
        FROM items
        WHERE parentId IN (SELECT id FROM folder_tree)
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
    """)
    suspend fun getFolderStatsRecursive(folderId: String): FolderStatsRow?

    @Query("""
        WITH RECURSIVE folder_tree(root_id, id) AS (
            SELECT id, id FROM folders WHERE id IN (:folderIds)
            UNION ALL
            SELECT ft.root_id, f.id
            FROM folders f
            INNER JOIN folder_tree ft ON f.parentId = ft.id
        )
        SELECT ft.root_id AS folderId,
               COUNT(i.id) AS itemCount,
               COALESCE(SUM(i.price * i.quantity), 0.0) AS totalPrice
        FROM folder_tree ft
        LEFT JOIN items i
               ON i.parentId = ft.id
              AND i.parentItemId IS NULL
              AND i.isArchived = 0
              AND i.isDeleted = 0
        GROUP BY ft.root_id
    """)
    suspend fun getFolderStatsRecursiveBatch(folderIds: List<String>): List<FolderStatsRow>

    @Query("""
        WITH RECURSIVE
        folder_tree(root_id, folder_id) AS (
            SELECT id, id FROM folders WHERE id IN (:folderIds)
            UNION
            SELECT ft.root_id, f.id
            FROM folders f
            INNER JOIN folder_tree ft ON f.parentId = ft.folder_id
            WHERE f.isDeleted = 0
        ),
        item_tree(root_id, item_id) AS (
            SELECT ft.root_id, i.id
            FROM items i
            INNER JOIN folder_tree ft ON i.parentId = ft.folder_id
            WHERE i.isArchived = 0 AND i.isDeleted = 0
            UNION
            SELECT it.root_id, c.id
            FROM items c
            INNER JOIN item_tree it ON c.parentItemId = it.item_id
            WHERE c.isArchived = 0 AND c.isDeleted = 0
            UNION
            SELECT it.root_id, f.id
            FROM folders f
            INNER JOIN item_tree it ON f.parentItemId = it.item_id
            WHERE f.isDeleted = 0
        ),
        folder_tree2(root_id, folder_id) AS (
            SELECT root_id, folder_id FROM folder_tree
            UNION
            SELECT it.root_id, f.id
            FROM folders f
            INNER JOIN item_tree it ON f.parentItemId = it.item_id
            WHERE f.isDeleted = 0
        ),
        item_tree2(root_id, item_id) AS (
            SELECT ft.root_id, i.id
            FROM items i
            INNER JOIN folder_tree2 ft ON i.parentId = ft.folder_id
            WHERE i.isArchived = 0 AND i.isDeleted = 0
            UNION
            SELECT it.root_id, c.id
            FROM items c
            INNER JOIN item_tree2 it ON c.parentItemId = it.item_id
            WHERE c.isArchived = 0 AND c.isDeleted = 0
        )
        SELECT it.root_id AS folderId,
               COUNT(*) AS itemCount,
               COALESCE(SUM(i.price * i.quantity), 0.0) AS totalPrice
        FROM item_tree2 it
        INNER JOIN items i ON i.id = it.item_id
        GROUP BY it.root_id
    """)
    suspend fun getFolderStatsDeep(folderIds: List<String>): List<FolderStatsRow>

    // ============================================================
    // ПРОВЕРКА ПАПКИ НА ПУСТОТУ + ОТВЯЗКА АРХИВНЫХ
    // ============================================================

    @Query("""
        SELECT COUNT(*) FROM items
        WHERE parentId = :folderId
          AND parentItemId IS NULL
          AND isDeleted = 0
    """)
    suspend fun countItemsInFolderIncludingArchived(folderId: String): Int

    @Query("""
        UPDATE items
        SET parentId = :newParentId,
            parentItemId = NULL,
            updatedDate = :date,
            syncStatus = 'pending'
        WHERE parentId = :folderId
          AND isArchived = 1
          AND isDeleted = 0
    """)
    suspend fun moveArchivedItemsFromFolder(folderId: String, newParentId: String, date: Long): Int

    @Query("""
        UPDATE items
        SET parentId = :newParentId,
            parentItemId = NULL,
            updatedDate = :date,
            syncStatus = 'pending'
        WHERE parentId = :folderId
          AND isDeleted = 0
    """)
    suspend fun moveAllItemsToFolder(folderId: String, newParentId: String, date: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM folders WHERE id = :folderId AND isDeleted = 0)")
    suspend fun folderExists(folderId: String): Boolean

    // ============================================================
    // TOMBSTONES
    // ============================================================

    @Query("""
        UPDATE items SET
            isDeleted = 1,
            deletedAt = :date,
            deletedBy = :user,
            deleteConfirmed = 0,
            updatedDate = :date,
            syncStatus = 'pending'
        WHERE id = :itemId
    """)
    suspend fun markItemDeleted(itemId: String, date: Long, user: String?)

    @Query("UPDATE items SET deleteConfirmed = 1 WHERE id = :itemId")
    suspend fun confirmItemDeleted(itemId: String)

    @Query("""
        SELECT id FROM items
        WHERE isDeleted = 1
          AND deleteConfirmed = 1
          AND deletedAt IS NOT NULL
          AND deletedAt < :thresholdMs
    """)
    suspend fun getConfirmedItemsOlderThan(thresholdMs: Long): List<String>

    @Query("DELETE FROM items WHERE id IN (:ids)")
    suspend fun hardDeleteConfirmedItems(ids: List<String>)

    @Query("SELECT * FROM items WHERE isDeleted = 1")
    suspend fun getAllTombstones(): List<ItemEntity>

    // ============================================================
    // ПРЕДМЕТЫ С ВЛОЖЕНИЯМИ (для сортировки верхнего блока)
    // ============================================================

    @Query("""
        SELECT id FROM items
        WHERE isDeleted = 0
          AND (
              EXISTS (SELECT 1 FROM folders f WHERE f.parentItemId = items.id AND f.isDeleted = 0)
              OR
              EXISTS (SELECT 1 FROM items i WHERE i.parentItemId = items.id AND i.isDeleted = 0 AND i.isArchived = 0)
          )
    """)
    suspend fun getItemIdsWithChildren(): List<String>

    // ============================================================
    // 🆕 v24.3.20 (28.12.2026): ПРОДУКТЫ ДЛЯ AI-ИДЕЙ БЛЮД
    // ============================================================

    /**
     * Все активные предметы папки + всех её подпапок (на любую глубину).
     * Используется для AI-идей блюд: берём папку «Продукты» и получаем всё,
     * что в ней лежит, включая вложенные папки-категории.
     * Вложенные в предметы (parentItemId IS NOT NULL) не берём.
     */
    @Query("""
        WITH RECURSIVE folder_tree(id) AS (
            SELECT :folderId
            UNION
            SELECT f.id FROM folders f
            INNER JOIN folder_tree ft ON f.parentId = ft.id
            WHERE f.isDeleted = 0
        )
        SELECT * FROM items
        WHERE parentId IN (SELECT id FROM folder_tree)
          AND parentItemId IS NULL
          AND isArchived = 0
          AND isDeleted = 0
        ORDER BY name COLLATE NOCASE ASC
    """)
    suspend fun getActiveItemsInFolderTree(folderId: String): List<ItemEntity>

    // ============================================================
    // 🆕 v24.2.8 (15.12.2026): СТАТИСТИКА ВЛОЖЕНИЙ (ЛЮБАЯ ГЛУБИНА, С УЧЁТОМ ПАПОК)
    // ============================================================

    @Query("""
        WITH RECURSIVE
        descendants(type, id, depth) AS (
            -- База: прямые дети корневого предмета (и папки, и предметы)
            SELECT 'folder', id, 0 FROM folders 
            WHERE parentItemId = :rootItemId AND isDeleted = 0
            UNION
            SELECT 'item', id, 0 FROM items 
            WHERE parentItemId = :rootItemId AND isArchived = 0 AND isDeleted = 0
            
            UNION ALL
            
            -- Для папок: находим предметы внутри
            SELECT 'item', i.id, d.depth + 1 FROM descendants d
            INNER JOIN items i ON d.type = 'folder' AND i.parentId = d.id
            WHERE i.isDeleted = 0 AND i.isArchived = 0 AND d.depth < 10
            
            UNION ALL
            
            -- Для папок: находим подпапки внутри
            SELECT 'folder', f.id, d.depth + 1 FROM descendants d
            INNER JOIN folders f ON d.type = 'folder' AND f.parentId = d.id
            WHERE f.isDeleted = 0 AND d.depth < 10
            
            UNION ALL
            
            -- Для предметов: находим предметы, вложенные в них
            SELECT 'item', i.id, d.depth + 1 FROM descendants d
            INNER JOIN items i ON d.type = 'item' AND i.parentItemId = d.id
            WHERE i.isDeleted = 0 AND i.isArchived = 0 AND d.depth < 10
            
            UNION ALL
            
            -- Для предметов: находим папки, вложенные в них
            SELECT 'folder', f.id, d.depth + 1 FROM descendants d
            INNER JOIN folders f ON d.type = 'item' AND f.parentItemId = d.id
            WHERE f.isDeleted = 0 AND d.depth < 10
        )
        SELECT
            COALESCE(SUM(i.quantity), 0) AS totalCount,
            COALESCE(SUM(i.price * i.quantity), 0.0) AS totalPrice
        FROM (SELECT DISTINCT type, id FROM descendants) d
        INNER JOIN items i ON d.type = 'item' AND d.id = i.id
    """)
    suspend fun getNestedItemsStats(rootItemId: String): NestedItemsStats
}

// ============================================================
// МОДЕЛИ ДАННЫХ (вне интерфейса ItemDao)
// ============================================================

data class ArchiveStatsRow(
    val archivedReason: String?,
    val total: Double?
)

data class FolderStatsRow(
    val folderId: String,
    val itemCount: Int,
    val totalPrice: Double
)

data class CountryCountRow(
    val country: String,
    val count: Int
)

// ============================================================
// 🆕 v24.2.8 (14.12.2026): СТАТИСТИКА ВЛОЖЕНИЙ ПРЕДМЕТА
// ============================================================

/**
 * Результат подсчёта всех вложений предмета.
 * @property totalCount Общее количество физических единиц
 * (с учётом quantity каждого потомка).
 * @property totalPrice Суммарная стоимость всех вложений
 * (price × quantity для каждого потомка).
 */
data class NestedItemsStats(
    val totalCount: Int,
    val totalPrice: Double
)
