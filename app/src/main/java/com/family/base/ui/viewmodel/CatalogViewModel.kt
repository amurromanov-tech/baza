package com.family.base.ui.viewmodel

import android.content.Context
import android.widget.Toast
import com.family.base.AppUser
import com.family.base.util.ImageUtils
import com.family.base.util.PurchaseFolderHelper
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.OutboxLogger
import com.family.base.data.local.dao.NestedItemsStats
import com.family.base.data.local.entity.ItemEntity
import com.family.base.data.local.entity.OutboxEntity
import com.family.base.data.local.entity.FolderEntity
import com.family.base.data.model.SubtypeCatalog
import com.family.base.data.repository.CatalogRepository
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Делегат MainViewModel: всё, что связано с папками и предметами.
 * 🆕 v20.3.8: writeOffItem(...) принимает onDone(archived: Boolean).
 * 🆕 v20.3.9: запрет удаления для Римы и Димы.
 * canDelete() читает AppUser.canDelete(currentUserProvider()).
 * Заблокированы: deleteItem, deleteItemSafely, deleteFolder,
 * deleteFolderSafely, detachAllChildrenAndDelete, detachAllFolderChildrenAndDelete.
 * НЕ заблокированы: writeOffItem, unarchiveItem — там markItemDeleted
 * используется как внутренняя механика (списание/слияние), не удаление.
 * 🆕 v20.6.7: createItem() сразу проставляет imageUrl = "images/<id>.jpg"
 * локально, если переданы imageBytes. Раньше imageUrl выставлялся только
 * после uploadItemImage (синка) — и в списке/карточке фото не было до синка.
 * Синк это не ломает: uploadItemImage пишет то же значение.
 * 🆕 v20.7.5 (миграция 20→21): createItem/createFolder теперь явно
 * выставляют imageSynced = false / iconSynced = false при локальном
 * сохранении фото/иконки. Это разделяет «файл в кэше» (imageUrl)
 * и «файл залит на Диск» (imageSynced). uploadUnsyncedImages будет
 * фильтровать по imageSynced, поэтому новые фото больше не будут
 * отсекаться фильтром imageUrl.isNullOrEmpty() (баг v20.6.13–20.7.4).
 */
class CatalogViewModel(
    private val db: AppDatabase,
    private val repository: CatalogRepository,
    private val historyViewModel: HistoryViewModel,
    private val currentUserProvider: () -> String,
    private val currentFolderIdProvider: () -> String?,
    private val appContextProvider: () -> Context,
    private val onContentsChanged: () -> Unit
) {
    private val TAG = "CatalogViewModel"
    private val currentUser: String
        get() = currentUserProvider()
    private fun appContext(): Context = appContextProvider()

    /**
     * 🆕 v20.3.9: может ли текущий пользователь удалять?
     * Удаление разрешено только Алексею (см. AppUser.canDelete).
     */
    private fun canDelete(): Boolean = AppUser.canDelete(currentUser)

    /**
     * 🆕 v20.3.9: Toast «Удалять может только Алексей».
     */
    private suspend fun showDeleteDenied() {
        withContext(Dispatchers.Main) {
            Toast.makeText(
                appContext(),
                "Удалять может только Алексей",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ============================================================
    // ИСТОРИЯ (прокси в HistoryViewModel)
    // ============================================================
    private suspend fun writeHistory(
        itemId: String,
        itemName: String?,
        action: String,
        oldValue: String?,
        newValue: String?
    ) {
        historyViewModel.writeHistory(itemId, itemName, action, oldValue, newValue)
    }

    // ============================================================
    // ПРЕДМЕТЫ — СОЗДАНИЕ
    // ============================================================
    suspend fun createItem(item: ItemEntity, imageBytes: ByteArray? = null) {
        // 🆕 v20.6.7: если есть байты и ещё нет imageUrl — проставляем локально,
        // чтобы фото было видно в списке/карточке сразу, не дожидаясь синка.
        // 🆕 v20.7.5: imageSynced принудительно false — файл на Диске ещё не залит.
        val hasBytes = imageBytes != null && imageBytes.isNotEmpty()
        val inserted: ItemEntity = if (hasBytes) {
            // imageUrl нужен для UI (Coil). Если уже стоит — не трогаем,
            // но imageSynced всё равно false: файл на Диске не подтверждён.
            val url = if (item.imageUrl.isNullOrBlank()) "images/${item.id}.jpg" else item.imageUrl
            item.copy(imageUrl = url, imageSynced = false)
        } else {
            // Байтов нет — imageUrl/imageSynced оставляем как пришло.
            // Если предмет пришёл с imageUrl (например, скопирован из шаблона
            // с imageBytes — они уже сохранены отдельно), imageSynced уже false
            // в копии выше. Если imageUrl = null — тоже imageSynced = false.
            item
        }
        withContext(Dispatchers.IO) { db.itemDao().insertItem(inserted) }
        if (hasBytes) {
            try {
                ImageUtils.saveImageLocally(appContext(), inserted.id, imageBytes!!)
            } catch (e: Exception) {
                Logger.log(TAG, "createItem: saveImageLocally error: ${e.message}", e)
            }
        }
        OutboxLogger.itemChanged(db, inserted, OutboxEntity.ACTION_CREATE, currentUser)
        writeHistory(
            itemId = inserted.id,
            itemName = inserted.name,
            action = "create",
            oldValue = null,
            newValue = "${inserted.quantity} шт."
        )
        onContentsChanged()
    }

    suspend fun createItemsBatch(items: List<ItemEntity>, folderId: String?): Int {
        if (items.isEmpty()) return 0
        Logger.log(TAG, "createItemsBatch: ${items.size} items, folderId=$folderId")
        return try {
            // 🆕 v20.7.5: партия из чека/импорта — imageSynced по умолчанию
            // false (в ItemEntity defaultValue = false). Если у позиции есть
            // imageUrl (из шаблона), но нет локального файла и нет заливки —
            // uploadUnsyncedImages не тронет (нет локального файла),
            // а syncImages (download) попробует скачать. Это безопасно.
            val prepared = items.map {
                it.copy(
                    parentId = folderId,
                    parentItemId = null,
                    imageSynced = false
                )
            }
            withContext(Dispatchers.IO) {
                db.itemDao().insertItems(prepared)
            }
            withContext(Dispatchers.IO) {
                OutboxLogger.itemsBatchCreated(db, prepared, currentUser)
            }
            prepared.forEach { item ->
                writeHistory(
                    itemId = item.id,
                    itemName = item.name,
                    action = "create",
                    oldValue = "Импорт из чека",
                    newValue = "${item.quantity} шт."
                )
            }
            Logger.log(TAG, "createItemsBatch: inserted ${prepared.size} items")
            onContentsChanged()
            prepared.size
        } catch (e: Exception) {
            Logger.log(TAG, "createItemsBatch error: ${e.message}", e)
            0
        }
    }

    // ============================================================
    // ДЕТИ ПРЕДМЕТА
    // ============================================================
    suspend fun getChildrenCount(itemId: String): Pair<Int, Int> {
        return try {
            repository.countChildren(itemId)
        } catch (e: Exception) {
            Logger.log(TAG, "Error getChildrenCount: ${e.message}")
            Pair(0, 0)
        }
    }

    suspend fun detachAllChildren(itemId: String): Int {
        return try {
            val count = repository.detachAllChildren(itemId)
            db.itemDao().getItemById(itemId)?.let { parent ->
                val freshParent = db.itemDao().getItemById(itemId)
                if (freshParent != null) {
                    OutboxLogger.itemChanged(db, freshParent, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = itemId,
                    itemName = parent.name,
                    action = "detach_children",
                    oldValue = null,
                    newValue = "Отвязано детей: $count"
                )
            }
            Logger.log(TAG, "detachAllChildren: item=$itemId, count=$count")
            onContentsChanged()
            count
        } catch (e: Exception) {
            Logger.log(TAG, "Error detachAllChildren: ${e.message}")
            0
        }
    }

    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun detachAllChildrenAndDelete(itemId: String): Boolean {
        if (!canDelete()) {
            Logger.log(TAG, "detachAllChildrenAndDelete: DENIED for $currentUser")
            showDeleteDenied()
            return false
        }
        return try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                return false
            }
            val detached = repository.detachAllChildren(itemId)
            Logger.log(TAG, "detachAllChildrenAndDelete: detached $detached children from $itemId")
            val now = System.currentTimeMillis()
            db.itemDao().markItemDeleted(itemId, now, currentUser)
            db.itemDao().getItemById(itemId)?.let { fresh ->
                OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "delete",
                oldValue = "Было детей: $detached",
                newValue = null
            )
            Logger.log(TAG, "detachAllChildrenAndDelete: parent $itemId tombstoned")
            onContentsChanged()
            true
        } catch (e: Exception) {
            Logger.log(TAG, "Error detachAllChildrenAndDelete: ${e.message}")
            false
        }
    }

    suspend fun detachAllChildrenAndArchive(itemId: String, reason: String, note: String?): Boolean {
        return try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                return false
            }
            val detached = repository.detachAllChildren(itemId)
            Logger.log(TAG, "detachAllChildrenAndArchive: detached $detached children from $itemId")
            val now = System.currentTimeMillis()
            db.itemDao().archiveItem(itemId, reason, now, note)
            db.itemDao().getItemById(itemId)?.let { fresh ->
                OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "archive",
                oldValue = "В базе (отвязано детей: $detached)",
                newValue = "В архиве (${getArchiveReasonText(reason)}${if (!note.isNullOrEmpty()) ": $note" else ""})"
            )
            Logger.log(TAG, "detachAllChildrenAndArchive: parent $itemId archived")
            onContentsChanged()
            true
        } catch (e: Exception) {
            Logger.log(TAG, "Error detachAllChildrenAndArchive: ${e.message}")
            false
        }
    }

    // ============================================================
    // 🆕 v24.2.8: ВЛОЖЕННОЕ СОДЕРЖИМОЕ + СТАТИСТИКА
    // ============================================================
    suspend fun getNestedContent(parentItemId: String): NestedContentResult {
        return try {
            val folders = withContext(Dispatchers.IO) {
                repository.getNestedFolders(parentItemId)
            }
            val items = withContext(Dispatchers.IO) {
                repository.getNestedItems(parentItemId)
            }
            val stats = withContext(Dispatchers.IO) {
                repository.getNestedItemsStats(parentItemId)
            }
            NestedContentResult(folders, items, stats)
        } catch (e: Exception) {
            Logger.log(TAG, "Error getNestedContent: ${e.message}")
            NestedContentResult(emptyList(), emptyList(), null)
        }
    }

    suspend fun createFolderInItem(
        name: String,
        parentItemId: String
    ): String? {
        return try {
            val parentItem = withContext(Dispatchers.IO) { db.itemDao().getItemById(parentItemId) }
            if (parentItem == null) {
                Logger.log(TAG, "createFolderInItem: parent item not found $parentItemId")
                return null
            }
            val parentFolderId = parentItem.parentId
            val folder = withContext(Dispatchers.IO) {
                repository.createFolderInItem(
                    name = name,
                    parentItemId = parentItemId,
                    parentFolderId = parentFolderId,
                    creator = currentUser
                )
            }
            OutboxLogger.folderChanged(db, folder, OutboxEntity.ACTION_CREATE, currentUser)
            writeHistory(
                itemId = parentItemId,
                itemName = parentItem.name,
                action = "add_nested_folder",
                oldValue = null,
                newValue = "📁 $name"
            )
            Logger.log(TAG, "createFolderInItem: created folder ${folder.id} '${folder.name}' in item $parentItemId")
            onContentsChanged()
            folder.id
        } catch (e: Exception) {
            Logger.log(TAG, "Error createFolderInItem: ${e.message}")
            null
        }
    }

    // ============================================================
    // ПАПКИ — ДЕТИ И ОТВЯЗКА
    // ============================================================
    suspend fun getFolderChildrenCount(folderId: String): Pair<Int, Int> {
        return try {
            val folderCount = withContext(Dispatchers.IO) {
                db.folderDao().getSubfolderCountInFolder(folderId)
            }
            val itemCount = withContext(Dispatchers.IO) {
                db.folderDao().getItemCountInFolder(folderId)
            }
            Pair(folderCount, itemCount)
        } catch (e: Exception) {
            Pair(0, 0)
        }
    }

    suspend fun detachAllFolderChildren(folderId: String): Int {
        return try {
            val folder = withContext(Dispatchers.IO) { db.folderDao().getFolderById(folderId) }
            if (folder == null) {
                return 0
            }
            val subfolders = withContext(Dispatchers.IO) {
                db.folderDao().getFoldersByParent(folderId)
            }
            val items = withContext(Dispatchers.IO) {
                db.itemDao().getItemsByParent(folderId)
            }
            val now = System.currentTimeMillis()
            subfolders.forEach { sub ->
                val updated = sub.copy(parentId = null, updatedAt = now)
                withContext(Dispatchers.IO) { db.folderDao().updateFolder(updated) }
                OutboxLogger.folderChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            items.forEach { item ->
                val updated = item.copy(parentId = null, updatedDate = now, updatedBy = currentUser)
                updated.computeExpiryFields()
                withContext(Dispatchers.IO) { db.itemDao().updateItem(updated) }
                OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            val total = subfolders.size + items.size
            Logger.log(
                TAG,
                "detachAllFolderChildren: folder=$folderId, subfolders=${subfolders.size}, items=${items.size}"
            )
            onContentsChanged()
            total
        } catch (e: Exception) {
            Logger.log(TAG, "Error detachAllFolderChildren: ${e.message}")
            0
        }
    }

    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun detachAllFolderChildrenAndDelete(folderId: String): Boolean {
        if (!canDelete()) {
            Logger.log(TAG, "detachAllFolderChildrenAndDelete: DENIED for $currentUser")
            showDeleteDenied()
            return false
        }
        return try {
            detachAllFolderChildren(folderId)
            val folder = withContext(Dispatchers.IO) { db.folderDao().getFolderById(folderId) }
            if (folder != null) {
                val now = System.currentTimeMillis()
                db.folderDao().markFolderDeleted(folderId, now, currentUser)
                db.folderDao().getFolderById(folderId)?.let { fresh ->
                    OutboxLogger.folderChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = folderId,
                    itemName = folder.name,
                    action = "delete_folder",
                    oldValue = "Папка",
                    newValue = null
                )
            }
            onContentsChanged()
            true
        } catch (e: Exception) {
            Logger.log(TAG, "Error detachAllFolderChildrenAndDelete: ${e.message}")
            false
        }
    }

    suspend fun buildArchiveBlockMessage(itemId: String): String? {
        return try {
            val children = repository.countChildren(itemId)
            val foldersCount = children.first
            val itemsCount = children.second
            val total = foldersCount + itemsCount
            if (total == 0) null
            else buildString {
                val item = db.itemDao().getItemById(itemId)
                val name = item?.name ?: "предмет"
                append("У предмета «$name» есть вложенные:\n\n")
                if (foldersCount > 0) append("📁 Папок: $foldersCount\n")
                if (itemsCount > 0) append("📦 Предметов: $itemsCount\n")
                append("\nНельзя архивировать, пока есть вложенные.\n")
                append("Сначала отвяжите их — они поднимутся в ту же папку, где лежит этот предмет.")
            }
        } catch (e: Exception) {
            Logger.log(TAG, "buildArchiveBlockMessage error: ${e.message}")
            null
        }
    }

    // ============================================================
    // ЗАЙМ
    // ============================================================
    suspend fun lendItem(itemId: String, personName: String, note: String? = null) {
        Logger.log(TAG, "lendItem: $itemId to $personName")
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                val updated = item.copy(
                    isLent = true,
                    lentTo = personName,
                    lentDate = System.currentTimeMillis(),
                    lentNote = note,
                    updatedDate = System.currentTimeMillis(),
                    updatedBy = currentUser
                )
                db.itemDao().updateItem(updated)
                OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "lend",
                    oldValue = "В базе",
                    newValue = "Выдан: $personName${if (!note.isNullOrEmpty()) " ($note)" else ""}"
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error lending item: ${e.message}")
        }
    }

    suspend fun returnItem(itemId: String) {
        Logger.log(TAG, "returnItem: $itemId")
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                val updated = item.copy(
                    isLent = false,
                    lentTo = null,
                    lentDate = null,
                    lentNote = null,
                    returnDate = null,
                    updatedDate = System.currentTimeMillis(),
                    updatedBy = currentUser
                )
                db.itemDao().updateItem(updated)
                OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "return",
                    oldValue = "Выдан: ${item.lentTo}",
                    newValue = "Возвращён в базу"
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error returning item: ${e.message}")
        }
    }

    suspend fun getLentItems(): List<ItemEntity> {
        return withContext(Dispatchers.IO) {
            db.itemDao().getLentItems()
        }
    }

    // ============================================================
    // АРХИВ
    // ============================================================
    suspend fun archiveItem(
        itemId: String,
        reason: String,
        note: String?,
        onBlocked: ((String) -> Unit)? = null
    ) {
        try {
            val blockMsg = buildArchiveBlockMessage(itemId)
            if (blockMsg != null) {
                Logger.log(TAG, "archiveItem: BLOCKED for $itemId (has children)")
                onBlocked?.invoke(blockMsg)
                return
            }
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                db.itemDao().archiveItem(itemId, reason, System.currentTimeMillis(), note)
                db.itemDao().getItemById(itemId)?.let { fresh ->
                    OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "archive",
                    oldValue = "В базе",
                    newValue = "В архиве (${getArchiveReasonText(reason)}${if (!note.isNullOrEmpty()) ": $note" else ""})"
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error archiving item: ${e.message}")
        }
    }

    suspend fun unarchiveItem(itemId: String) {
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                Logger.log(TAG, "unarchiveItem: item not found $itemId")
                return
            }
            val originalId = item.originalId
            val safeParentId: String? = resolveSafeParentId(item.parentId)
            if (originalId == null) {
                db.itemDao().unarchiveItem(itemId, System.currentTimeMillis())
                val fresh = db.itemDao().getItemById(itemId)
                if (fresh != null && fresh.parentId != safeParentId) {
                    val fixed = fresh.copy(parentId = safeParentId)
                    db.itemDao().updateItem(fixed)
                    OutboxLogger.itemChanged(db, fixed, OutboxEntity.ACTION_UPDATE, currentUser)
                } else if (fresh != null) {
                    OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "unarchive",
                    oldValue = "В архиве",
                    newValue = "Вернули в базу"
                )
                Logger.log(TAG, "unarchiveItem: обычный возврат $itemId (parentId=$safeParentId)")
            } else {
                val original = db.itemDao().getItemById(originalId)
                if (original != null && !original.isArchived) {
                    val newQty = original.quantity + item.quantity
                    val updatedOriginal = original.copy(
                        quantity = newQty,
                        updatedDate = System.currentTimeMillis(),
                        updatedBy = currentUser
                    )
                    updatedOriginal.computeExpiryFields()
                    db.itemDao().updateItem(updatedOriginal)
                    OutboxLogger.itemChanged(db, updatedOriginal, OutboxEntity.ACTION_UPDATE, currentUser)
                    // ⚠️ Это НЕ пользовательское удаление — это внутренняя
                    // механика слияния частей при возврате из архива.
                    // Проверку canDelete здесь НЕ ставим.
                    val now = System.currentTimeMillis()
                    db.itemDao().markItemDeleted(itemId, now, currentUser)
                    db.itemDao().getItemById(itemId)?.let { fresh ->
                        OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                    }
                    writeHistory(
                        itemId = originalId,
                        itemName = original.name,
                        action = "unarchive_part",
                        oldValue = "${original.quantity} шт.",
                        newValue = "$newQty шт. (возвращено ${item.quantity})"
                    )
                    Logger.log(TAG, "unarchiveItem: часть возвращена в оригинал $originalId, qty=$newQty")
                } else {
                    val restored = item.copy(
                        isArchived = false,
                        archivedReason = null,
                        archivedDate = null,
                        archivedNote = null,
                        originalId = null,
                        parentId = safeParentId,
                        updatedDate = System.currentTimeMillis(),
                        updatedBy = currentUser
                    )
                    restored.computeExpiryFields()
                    db.itemDao().updateItem(restored)
                    OutboxLogger.itemChanged(db, restored, OutboxEntity.ACTION_UPDATE, currentUser)
                    writeHistory(
                        itemId = itemId,
                        itemName = item.name,
                        action = "unarchive",
                        oldValue = "В архиве",
                        newValue = "Вернули в базу (оригинал не найден)"
                    )
                    Logger.log(TAG, "unarchiveItem: оригинал не найден, часть становится активной $itemId (parentId=$safeParentId)")
                }
            }
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error unarchiving item: ${e.message}", e)
        }
    }

    private suspend fun resolveSafeParentId(parentId: String?): String? {
        if (parentId == null) return null
        val exists = try {
            db.itemDao().folderExists(parentId)
        } catch (e: Exception) {
            Logger.log(TAG, "resolveSafeParentId: folderExists error for $parentId: ${e.message}")
            true
        }
        return if (exists) parentId else FolderEntity.SYSTEM_ID_SHOPPING_LIST
    }

    suspend fun getArchivedItems(): List<ItemEntity> {
        return withContext(Dispatchers.IO) { db.itemDao().getArchivedItems() }
    }

    suspend fun getArchivedItemsByReason(reason: String): List<ItemEntity> {
        return withContext(Dispatchers.IO) { db.itemDao().getArchivedItemsByReason(reason) }
    }

    // ============================================================
    // СПИСАНИЕ
    // ============================================================
    suspend fun writeOffItem(
        itemId: String,
        count: Int,
        reason: String?,
        note: String?,
        onBlocked: ((String) -> Unit)? = null,
        onDone: ((archived: Boolean) -> Unit)? = null
    ) {
        Logger.log(TAG, "writeOffItem: itemId=$itemId, count=$count, reason=$reason")
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                Logger.log(TAG, "writeOffItem: item not found: $itemId")
                return
            }
            if (count <= 0) {
                Logger.log(TAG, "writeOffItem: count <= 0, ignoring")
                return
            }
            if (count > item.quantity) {
                Logger.log(TAG, "writeOffItem: count ($count) > quantity (${item.quantity}), ignoring")
                return
            }
            val isFullWriteOff = (count == item.quantity)
            if (isFullWriteOff) {
                val blockMsg = buildArchiveBlockMessage(itemId)
                if (blockMsg != null) {
                    Logger.log(TAG, "writeOffItem: BLOCKED for $itemId (full write-off = archive, has children)")
                    onBlocked?.invoke(blockMsg)
                    return
                }
            }
            val now = System.currentTimeMillis()
            val reasonKey = reason ?: "used_up"
            val oldParentId = item.parentId
            if (count == item.quantity) {
                db.itemDao().archiveItem(itemId, reasonKey, now, note)
                db.itemDao().getItemById(itemId)?.let { fresh ->
                    OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "write_off",
                    oldValue = "${item.quantity} шт.",
                    newValue = "Списано всё → в архиве (${getArchiveReasonText(reasonKey)}${if (!note.isNullOrEmpty()) ": $note" else ""})"
                )
                Logger.log(TAG, "writeOffItem: fully written off → archived ($reasonKey)")
                if (!oldParentId.isNullOrBlank()) {
                    val deleted = PurchaseFolderHelper.deletePurchaseFolderIfEmpty(
                        db = db,
                        folderId = oldParentId,
                        changedBy = currentUser
                    )
                    if (deleted) {
                        Logger.log(TAG, "writeOffItem: опустевшая папка покупки $oldParentId удалена")
                    }
                }
                onDone?.invoke(true)
            } else {
                val newId = UUID.randomUUID().toString()
                // 🆕 v20.7.5: копия для архива — imageSynced = false,
                // потому что файл фото будет скопирован локально ниже,
                // но на Диск ещё не залит. uploadUnsyncedImages подхватит.
                val archivedPart = item.copy(
                    id = newId,
                    quantity = count,
                    isArchived = true,
                    archivedReason = reasonKey,
                    archivedDate = now,
                    archivedNote = note,
                    originalId = itemId,
                    imageUrl = null,
                    imageSynced = false,
                    addedDate = now,
                    updatedDate = now,
                    updatedBy = currentUser
                )
                archivedPart.computeExpiryFields()
                withContext(Dispatchers.IO) {
                    db.itemDao().insertItem(archivedPart)
                }
                OutboxLogger.itemChanged(db, archivedPart, OutboxEntity.ACTION_CREATE, currentUser)
                try {
                    val localFile = ImageUtils.getLocalImageFile(appContext(), item.id)
                    if (localFile != null && localFile.exists()) {
                        val bytes = localFile.readBytes()
                        ImageUtils.saveImageLocally(appContext(), newId, bytes)
                        // 🆕 v20.7.5: после копирования файла проставляем
                        // imageUrl, чтобы UI показал фото. imageSynced = false
                        // (уже так), uploadUnsyncedImages зальёт на Диск.
                        val archivedWithUrl = archivedPart.copy(
                            imageUrl = "images/$newId.jpg",
                            imageSynced = false
                        )
                        withContext(Dispatchers.IO) {
                            db.itemDao().updateItem(archivedWithUrl)
                        }
                        Logger.log(TAG, "writeOffItem: photo copied to $newId (imageSynced=false)")
                    }
                } catch (e: Exception) {
                    Logger.log(TAG, "writeOffItem: failed to copy photo: ${e.message}")
                }
                val newQty = item.quantity - count
                if (newQty == 0) {
                    // ⚠️ Внутренняя механика списания — canDelete НЕ проверяем.
                    db.itemDao().markItemDeleted(itemId, now, currentUser)
                    db.itemDao().getItemById(itemId)?.let { fresh ->
                        OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                    }
                    writeHistory(
                        itemId = newId,
                        itemName = item.name,
                        action = "write_off",
                        oldValue = "Отделено от «${item.name}»",
                        newValue = "Списано $count шт. (оригинал удалён, ${getArchiveReasonText(reasonKey)})"
                    )
                    Logger.log(TAG, "writeOffItem: partial → original tombstoned (qty was $count)")
                } else {
                    val updatedOriginal = item.copy(
                        quantity = newQty,
                        updatedDate = now,
                        updatedBy = currentUser
                    )
                    updatedOriginal.computeExpiryFields()
                    withContext(Dispatchers.IO) {
                        db.itemDao().updateItem(updatedOriginal)
                    }
                    OutboxLogger.itemChanged(db, updatedOriginal, OutboxEntity.ACTION_UPDATE, currentUser)
                    writeHistory(
                        itemId = newId,
                        itemName = item.name,
                        action = "write_off",
                        oldValue = "Отделено от «${item.name}»",
                        newValue = "Списано $count шт. (${getArchiveReasonText(reasonKey)}${if (!note.isNullOrEmpty()) ": $note" else ""})"
                    )
                    writeHistory(
                        itemId = itemId,
                        itemName = item.name,
                        action = "write_off_part",
                        oldValue = "${item.quantity} шт.",
                        newValue = "$newQty шт. (списано $count)"
                    )
                    Logger.log(TAG, "writeOffItem: partial → new archive entry $newId ($count шт.), original=$newQty шт.")
                }
                onDone?.invoke(false)
            }
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error writing off item: ${e.message}", e)
        }
    }

    // ============================================================
    // РЕВИЗИЯ
    // ============================================================
    suspend fun markRevision(itemId: String) {
        Logger.log(TAG, "markRevision: itemId=$itemId")
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                Logger.log(TAG, "markRevision: item not found: $itemId")
                return
            }
            val now = System.currentTimeMillis()
            val updated = item.copy(
                lastRevisionDate = now,
                updatedDate = now,
                updatedBy = currentUser
            )
            updated.computeExpiryFields()
            db.itemDao().updateItem(updated)
            OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "revision",
                oldValue = item.lastRevisionDate?.let { formatDateShort(it) } ?: "не проводилась",
                newValue = formatDateShort(now)
            )
            Logger.log(TAG, "markRevision: done for $itemId")
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error marking revision: ${e.message}", e)
        }
    }

    // ============================================================
    // РАЗДЕЛЕНИЕ И ПЕРЕМЕЩЕНИЕ
    // ============================================================
    suspend fun splitAndMoveItem(
        itemId: String,
        count: Int,
        newParentId: String?,
        newParentItemId: String? = null
    ) {
        Logger.log(
            TAG,
            "splitAndMoveItem: itemId=$itemId, count=$count, " +
            "newParentId=$newParentId, newParentItemId=$newParentItemId"
        )
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                Logger.log(TAG, "splitAndMoveItem: item not found: $itemId")
                return
            }
            if (count <= 0) {
                Logger.log(TAG, "splitAndMoveItem: count <= 0, ignoring")
                return
            }
            if (count >= item.quantity) {
                Logger.log(TAG, "splitAndMoveItem: count >= quantity → full move")
                moveItem(itemId, newParentId, newParentItemId)
                return
            }
            val resolvedParentId: String? = if (newParentItemId != null) {
                val targetItem = db.itemDao().getItemById(newParentItemId)
                targetItem?.parentId
            } else {
                newParentId
            }
            if (newParentItemId != null && isItemDescendantOf(newParentItemId, itemId)) {
                Logger.log(TAG, "splitAndMoveItem: CYCLE detected (item=$itemId → item=$newParentItemId), aborting")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        appContext(),
                        "Нельзя переместить предмет в себя или в своего потомка",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
            val ctx = appContext()
            val now = System.currentTimeMillis()
            val newId = UUID.randomUUID().toString()
            // 🆕 v20.7.5: новая копия — imageSynced = false по умолчанию
            // (если файл фото будет скопирован ниже — он не залит на Диск).
            // Если у исходного imageSynced = true и фото НЕ копируется
            // (нет локального файла) — оставляем false: на Диске оно
            // есть, но с другим id; uploadUnsyncedImages не тронет
            // (нет локального файла для newId), syncImages не тронет
            // (imageUrl = null → фильтр отсеивает).
            val copy = item.copy(
                id = newId,
                quantity = count,
                parentId = resolvedParentId,
                parentItemId = newParentItemId,
                imageUrl = null,
                imageSynced = false,
                addedDate = now,
                updatedDate = now,
                updatedBy = currentUser
            )
            copy.computeExpiryFields()
            withContext(Dispatchers.IO) {
                db.itemDao().insertItem(copy)
            }
            OutboxLogger.itemChanged(db, copy, OutboxEntity.ACTION_CREATE, currentUser)
            try {
                val localFile = ImageUtils.getLocalImageFile(ctx, item.id)
                if (localFile != null && localFile.exists()) {
                    val bytes = localFile.readBytes()
                    ImageUtils.saveImageLocally(ctx, newId, bytes)
                    // 🆕 v20.7.5: после копирования файла проставляем imageUrl,
                    // imageSynced оставляем false — uploadUnsyncedImages зальёт.
                    val copyWithUrl = copy.copy(
                        imageUrl = "images/$newId.jpg",
                        imageSynced = false
                    )
                    withContext(Dispatchers.IO) {
                        db.itemDao().updateItem(copyWithUrl)
                    }
                }
            } catch (e: Exception) {
                Logger.log(TAG, "splitAndMoveItem: failed to copy photo: ${e.message}")
            }
            val newQty = item.quantity - count
            val updated = item.copy(
                quantity = newQty,
                updatedDate = now,
                updatedBy = currentUser
            )
            updated.computeExpiryFields()
            withContext(Dispatchers.IO) {
                db.itemDao().updateItem(updated)
            }
            OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            val placeName = resolvePlaceName(resolvedParentId, newParentItemId)
            writeHistory(
                itemId = newId,
                itemName = item.name,
                action = "split_in",
                oldValue = "Отделено от «${item.name}»",
                newValue = "$count шт. → $placeName"
            )
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "split_out",
                oldValue = "${item.quantity} шт.",
                newValue = "$newQty шт. (отделено $count → $placeName)"
            )
            Logger.log(TAG, "splitAndMoveItem: done. new=$newId ($count шт.), original=$newQty шт.")
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error in splitAndMoveItem: ${e.message}", e)
        }
    }

    suspend fun resolvePlaceName(parentId: String?, parentItemId: String?): String {
        if (parentItemId != null) {
            val item = db.itemDao().getItemById(parentItemId)
            return if (item != null) "📦 ${item.name}" else "предмет"
        }
        if (parentId == null) return "Корень"
        return db.folderDao().getFolderById(parentId)?.name ?: "Корень"
    }

    fun getArchiveReasonText(reason: String): String {
        return when (reason) {
            "used_up" -> "🧴 Израсходовано"
            "eaten" -> "Съедено"
            "broken" -> "Сломано"
            "thrown" -> "Выброшено"
            "gifted" -> "Подарено"
            "sold" -> "Продано"
            "expired" -> "Истёк срок"
            else -> "Другое"
        }
    }

    // ============================================================
    // КОПИРОВАНИЕ
    // ============================================================
    suspend fun copyItem(itemId: String) {
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                // 🆕 v20.7.5: копия — imageSynced = false (файл фото
                // будет скопирован локально ниже, но на Диск ещё не залит).
                val copy = item.copy(
                    id = UUID.randomUUID().toString(),
                    name = "${item.name} (копия)",
                    imageSynced = false,
                    addedDate = System.currentTimeMillis(),
                    updatedDate = System.currentTimeMillis()
                )
                db.itemDao().insertItem(copy)
                val ctx = appContext()
                val localFile = ImageUtils.getLocalImageFile(ctx, item.id)
                if (localFile != null && localFile.exists()) {
                    val bytes = localFile.readBytes()
                    ImageUtils.saveImageLocally(ctx, copy.id, bytes)
                    // 🆕 v20.7.5: после копирования файла проставляем imageUrl,
                    // imageSynced оставляем false — uploadUnsyncedImages зальёт.
                    val copyWithUrl = copy.copy(
                        imageUrl = "images/${copy.id}.jpg",
                        imageSynced = false
                    )
                    withContext(Dispatchers.IO) {
                        db.itemDao().updateItem(copyWithUrl)
                    }
                }
                OutboxLogger.itemChanged(db, copy, OutboxEntity.ACTION_CREATE, currentUser)
                writeHistory(
                    itemId = copy.id,
                    itemName = copy.name,
                    action = "create",
                    oldValue = "Копия «${item.name}»",
                    newValue = "${copy.quantity} шт."
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error copying item: ${e.message}")
        }
    }

    // ============================================================
    // ПАПКИ — CRUD
    // ============================================================
    suspend fun createFolder(name: String) {
        val parentId = currentFolderIdProvider()
        // 🆕 v20.7.5: iconSynced = false по умолчанию (иконки ещё нет).
        // Если пользователь потом поставит иконку — uploadUnsyncedFolderImages
        // подхватит её (фильтр по iconSynced, а не iconUrl).
        val folder = FolderEntity(
            name = name,
            parentId = parentId,
            parentItemId = null,
            createdBy = currentUser,
            path = name,
            iconSynced = false
        )
        withContext(Dispatchers.IO) { db.folderDao().insertFolder(folder) }
        OutboxLogger.folderChanged(db, folder, OutboxEntity.ACTION_CREATE, currentUser)
        writeHistory(
            itemId = folder.id,
            itemName = folder.name,
            action = "create_folder",
            oldValue = null,
            newValue = "📁 $name"
        )
        onContentsChanged()
    }

    suspend fun renameFolder(folderId: String, newName: String) {
        try {
            val folder = db.folderDao().getFolderById(folderId)
            if (folder != null) {
                if (folder.isSystem) {
                    Logger.log(TAG, "renameFolder: BLOCKED for system folder $folderId")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext(),
                            "Системную папку нельзя переименовать",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
                val oldName = folder.name
                val updated = folder.copy(name = newName, updatedAt = System.currentTimeMillis())
                db.folderDao().updateFolder(updated)
                OutboxLogger.folderChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
                writeHistory(
                    itemId = folderId,
                    itemName = newName,
                    action = "rename_folder",
                    oldValue = oldName,
                    newValue = newName
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error renaming folder: ${e.message}")
        }
    }

    suspend fun getFolderStats(folderId: String): Pair<Int, Int> {
        return try {
            val itemCount = db.folderDao().getItemCountInFolder(folderId)
            val folderCount = db.folderDao().getSubfolderCountInFolder(folderId)
            Pair(itemCount, folderCount)
        } catch (e: Exception) {
            Pair(0, 0)
        }
    }

    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun deleteFolder(folderId: String) {
        if (!canDelete()) {
            Logger.log(TAG, "deleteFolder: DENIED for $currentUser")
            showDeleteDenied()
            return
        }
        try {
            val folder = db.folderDao().getFolderById(folderId)
            if (folder?.isSystem == true) {
                Logger.log(TAG, "deleteFolder: BLOCKED for system folder $folderId")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        appContext(),
                        "Системную папку нельзя удалить",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
            val folderName = folder?.name
            val isPurchaseSubfolder = folder?.parentId == FolderEntity.SYSTEM_ID_PURCHASES
            val now = System.currentTimeMillis()
            if (isPurchaseSubfolder) {
                val moved = db.itemDao().moveAllItemsToFolder(
                    folderId = folderId,
                    newParentId = FolderEntity.SYSTEM_ID_SHOPPING_LIST,
                    date = now
                )
                Logger.log(
                    TAG,
                    "deleteFolder: purchase subfolder $folderId → moved $moved items to ShoppingList root"
                )
                db.folderDao().moveSubfoldersToRoot(folderId)
                val movedItems = db.itemDao().getItemsByParentRaw(FolderEntity.SYSTEM_ID_SHOPPING_LIST)
                movedItems.forEach { item ->
                    if (item.updatedDate == now) {
                        OutboxLogger.itemChanged(db, item, OutboxEntity.ACTION_UPDATE, currentUser)
                    }
                }
                db.folderDao().markFolderDeleted(folderId, now, currentUser)
                db.folderDao().getFolderById(folderId)?.let { fresh ->
                    OutboxLogger.folderChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = folderId,
                    itemName = folderName,
                    action = "delete_folder",
                    oldValue = "Папка покупки (содержимое → корень «Списка покупок»)",
                    newValue = null
                )
            } else {
                db.itemDao().moveItemsToRoot(folderId)
                db.folderDao().moveSubfoldersToRoot(folderId)
                Logger.log(TAG, "deleteFolder: moved items/subfolders to root, folderId=$folderId")
                db.folderDao().markFolderDeleted(folderId, now, currentUser)
                db.folderDao().getFolderById(folderId)?.let { fresh ->
                    OutboxLogger.folderChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = folderId,
                    itemName = folderName,
                    action = "delete_folder",
                    oldValue = "Папка (содержимое поднято в корень)",
                    newValue = null
                )
            }
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error deleting folder: ${e.message}")
        }
    }

    // ============================================================
    // ПЕРЕМЕЩЕНИЯ
    // ============================================================
    suspend fun isFolderDescendantOf(folderId: String, potentialAncestorId: String): Boolean {
        if (folderId == potentialAncestorId) return true
        var currentId: String? = potentialAncestorId
        var depth = 0
        while (currentId != null && depth < 50) {
            if (currentId == folderId) return true
            val folder = db.folderDao().getFolderById(currentId) ?: break
            currentId = folder.parentId
            depth++
        }
        return false
    }

    suspend fun isItemDescendantOf(itemId: String, potentialAncestorItemId: String): Boolean {
        if (itemId == potentialAncestorItemId) return true
        var currentId: String? = potentialAncestorItemId
        var depth = 0
        while (currentId != null && depth < 50) {
            if (currentId == itemId) return true
            val item = db.itemDao().getItemById(currentId) ?: break
            currentId = item.parentItemId
            depth++
        }
        return false
    }

    suspend fun moveFolder(
        folderId: String,
        newParentId: String?,
        newParentItemId: String? = null
    ) {
        Logger.log(
            TAG,
            "moveFolder: folderId=$folderId, newParentId=$newParentId, newParentItemId=$newParentItemId"
        )
        try {
            val folder = db.folderDao().getFolderById(folderId)
            if (folder == null) {
                Logger.log(TAG, "moveFolder: folder not found $folderId")
                return
            }
            if (folder.isSystem) {
                Logger.log(TAG, "moveFolder: BLOCKED for system folder $folderId")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        appContext(),
                        "Системную папку нельзя переместить",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
            if (newParentItemId == null && newParentId != null) {
                if (isFolderDescendantOf(folderId, newParentId)) {
                    Logger.log(TAG, "moveFolder: CYCLE (folder→folder), aborting")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext(),
                            "Нельзя переместить папку в себя или в свою подпапку",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
            }
            if (newParentItemId != null) {
                val ancestorItems = collectAncestorItemIdsForFolder(folderId)
                if (newParentItemId in ancestorItems) {
                    Logger.log(TAG, "moveFolder: CYCLE (folder→item), aborting")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext(),
                            "Нельзя переместить папку внутрь связанного предмета",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
            }
            val resolvedParentId: String? = if (newParentItemId != null) {
                db.itemDao().getItemById(newParentItemId)?.parentId
            } else {
                newParentId
            }
            val updated = folder.copy(
                parentId = resolvedParentId,
                parentItemId = newParentItemId,
                updatedAt = System.currentTimeMillis()
            )
            db.folderDao().updateFolder(updated)
            OutboxLogger.folderChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            val placeName = resolvePlaceName(resolvedParentId, newParentItemId)
            writeHistory(
                itemId = folderId,
                itemName = folder.name,
                action = "move_folder",
                oldValue = null,
                newValue = "📁 ${folder.name} → $placeName"
            )
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error moving folder: ${e.message}")
        }
    }

    private suspend fun collectAncestorItemIdsForFolder(folderId: String): Set<String> {
        val result = mutableSetOf<String>()
        var currentFolderId: String? = folderId
        var depth = 0
        while (currentFolderId != null && depth < 50) {
            depth++
            val folder = db.folderDao().getFolderById(currentFolderId) ?: break
            if (folder.parentItemId != null) {
                result.add(folder.parentItemId)
                var itemId: String? = folder.parentItemId
                var itemDepth = 0
                while (itemId != null && itemDepth < 50) {
                    itemDepth++
                    result.add(itemId)
                    val item = db.itemDao().getItemById(itemId) ?: break
                    itemId = item.parentItemId
                }
                currentFolderId = folder.parentId
            } else {
                currentFolderId = folder.parentId
            }
        }
        return result
    }

    suspend fun moveItem(
        itemId: String,
        newParentId: String?,
        newParentItemId: String? = null
    ) {
        Logger.log(
            TAG,
            "moveItem: itemId=$itemId, newParentId=$newParentId, newParentItemId=$newParentItemId"
        )
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                Logger.log(TAG, "moveItem: item not found $itemId")
                return
            }
            if (newParentItemId != null) {
                if (isItemDescendantOf(newParentItemId, itemId)) {
                    Logger.log(TAG, "moveItem: CYCLE detected (item=$itemId → item=$newParentItemId), aborting")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext(),
                            "Нельзя переместить предмет в себя или в своего потомка",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }
            }
            val resolvedParentId: String? = if (newParentItemId != null) {
                db.itemDao().getItemById(newParentItemId)?.parentId
            } else {
                newParentId
            }
            val updated = item.copy(
                parentId = resolvedParentId,
                parentItemId = newParentItemId,
                updatedDate = System.currentTimeMillis(),
                updatedBy = currentUser
            )
            updated.computeExpiryFields()
            db.itemDao().updateItem(updated)
            OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            val placeName = resolvePlaceName(resolvedParentId, newParentItemId)
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "move",
                oldValue = "Из предыдущего места",
                newValue = "$placeName"
            )
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error moving item: ${e.message}")
        }
    }

    // ============================================================
    // ОБНОВЛЕНИЕ ПРЕДМЕТА
    // ============================================================
    suspend fun updateItemQuantity(itemId: String, newQty: Int) {
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                val oldQty = item.quantity
                if (oldQty == newQty) return
                val updated = item.copy(
                    quantity = newQty,
                    updatedDate = System.currentTimeMillis(),
                    updatedBy = currentUser
                )
                updated.computeExpiryFields()
                db.itemDao().updateItem(updated)
                OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "quantity_change",
                    oldValue = "$oldQty шт.",
                    newValue = "$newQty шт."
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error updating quantity: ${e.message}")
        }
    }

    suspend fun updateItemFull(item: ItemEntity) {
        try {
            val old = db.itemDao().getItemById(item.id)
            if (old == null) {
                Logger.log(TAG, "updateItemFull: item not found ${item.id}")
                return
            }
            val updated = item.copy(
                updatedDate = System.currentTimeMillis(),
                updatedBy = currentUser
            )
            updated.computeExpiryFields()
            db.itemDao().updateItem(updated)
            OutboxLogger.itemChanged(db, updated, OutboxEntity.ACTION_UPDATE, currentUser)
            val diffs = buildDiff(old, updated)
            if (diffs.isNotEmpty()) {
                writeHistory(
                    itemId = item.id,
                    itemName = updated.name,
                    action = "update",
                    oldValue = null,
                    newValue = diffs.joinToString("\n")
                )
            }
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error updating item: ${e.message}")
        }
    }

    fun buildDiff(old: ItemEntity, new: ItemEntity): List<String> {
        val diffs = mutableListOf<String>()
        if (old.name != new.name) {
            diffs.add("Название: «${old.name}» → «${new.name}»")
        }
        if (old.quantity != new.quantity) {
            diffs.add("Количество: ${old.quantity} → ${new.quantity}")
        }
        if ((old.price ?: 0.0) != (new.price ?: 0.0)) {
            diffs.add("Цена: ${formatPrice(old.price)} → ${formatPrice(new.price)}")
        }
        if (old.expiryDate != new.expiryDate) {
            diffs.add("Срок годности: ${formatDateOrDash(old.expiryDate)} → ${formatDateOrDash(new.expiryDate)}")
        }
        if (old.purchaseDate != new.purchaseDate) {
            diffs.add("Дата покупки: ${formatDateOrDash(old.purchaseDate)} → ${formatDateOrDash(new.purchaseDate)}")
        }
        if (old.itemType != new.itemType) {
            diffs.add("Тип: ${typeName(old.itemType)} → ${typeName(new.itemType)}")
        }
        if (old.itemSubtype != new.itemSubtype) {
            diffs.add("Подтип: ${subtypeName(old.itemType, old.itemSubtype)} → ${subtypeName(new.itemType, new.itemSubtype)}")
        }
        if (old.barcode != new.barcode) {
            diffs.add("Штрих-код: ${old.barcode ?: "—"} → ${new.barcode ?: "—"}")
        }
        if (old.description != new.description) {
            val oldDesc = if (old.description.isNullOrEmpty()) "—" else "«${truncate(old.description!!, 60)}»"
            val newDesc = if (new.description.isNullOrEmpty()) "—" else "«${truncate(new.description!!, 60)}»"
            diffs.add("Описание: $oldDesc → $newDesc")
        }
        return diffs
    }

    fun formatPrice(p: Double?): String =
        if (p == null || p == 0.0) "—" else "$p ₽"

    fun formatDateOrDash(ts: Long?): String =
        if (ts == null) "—" else formatDateShort(ts)

    fun formatDateShort(timestamp: Long): String {
        val sdf = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.getDefault())
        return sdf.format(java.util.Date(timestamp))
    }

    fun typeName(t: String?): String = when (t) {
        "food" -> "🍎 Еда"
        "medicine" -> "💊 Лекарство"
        "thing" -> "📦 Предмет"
        "other" -> "🗂 Другое"
        else -> "—"
    }

    fun subtypeName(type: String?, subtype: String?): String {
        if (subtype.isNullOrEmpty()) return "—"
        return try {
            SubtypeCatalog.getDisplayName(type ?: "", subtype) ?: subtype
        } catch (e: Exception) {
            subtype
        }
    }

    fun truncate(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "…"

    // ============================================================
    // УДАЛЕНИЕ (TOMBSTONE, №10 v19)
    // ============================================================
    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun deleteItem(itemId: String) {
        if (!canDelete()) {
            Logger.log(TAG, "deleteItem: DENIED for $currentUser")
            showDeleteDenied()
            return
        }
        try {
            val item = db.itemDao().getItemById(itemId)
            if (item != null) {
                val now = System.currentTimeMillis()
                db.itemDao().markItemDeleted(itemId, now, currentUser)
                db.itemDao().getItemById(itemId)?.let { fresh ->
                    OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
                }
                writeHistory(
                    itemId = itemId,
                    itemName = item.name,
                    action = "delete",
                    oldValue = "${item.quantity} шт.",
                    newValue = null
                )
                onContentsChanged()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error deleting item: ${e.message}")
        }
    }

    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun deleteItemSafely(
        itemId: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!canDelete()) {
            Logger.log(TAG, "deleteItemSafely: DENIED for $currentUser")
            showDeleteDenied()
            onError("Удалять может только Алексей")
            return
        }
        try {
            val children = repository.countChildren(itemId)
            val total = children.first + children.second
            if (total > 0) {
                val msg = "Нельзя удалить: вложенных ${children.first} папок, ${children.second} предметов"
                Logger.log(TAG, "deleteItemSafely: BLOCKED for $itemId — $msg")
                onError(msg)
                return
            }
            val item = db.itemDao().getItemById(itemId)
            if (item == null) {
                onError("Предмет не найден")
                return
            }
            val now = System.currentTimeMillis()
            db.itemDao().markItemDeleted(itemId, now, currentUser)
            db.itemDao().getItemById(itemId)?.let { fresh ->
                OutboxLogger.itemChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            writeHistory(
                itemId = itemId,
                itemName = item.name,
                action = "delete",
                oldValue = "${item.quantity} шт.",
                newValue = null
            )
            Logger.log(TAG, "deleteItemSafely: tombstone set for $itemId")
            onSuccess()
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error deleteItemSafely: ${e.message}")
            onError("Ошибка удаления: ${e.message}")
        }
    }

    /**
     * 🆕 v20.3.9: запрещено для не-Алексея.
     */
    suspend fun deleteFolderSafely(
        folderId: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!canDelete()) {
            Logger.log(TAG, "deleteFolderSafely: DENIED for $currentUser")
            showDeleteDenied()
            onError("Удалять может только Алексей")
            return
        }
        try {
            val folder = db.folderDao().getFolderById(folderId)
            if (folder?.isSystem == true) {
                Logger.log(TAG, "deleteFolderSafely: BLOCKED for system folder $folderId")
                onError("Системную папку нельзя удалить")
                return
            }
            val folderCount = withContext(Dispatchers.IO) {
                db.folderDao().getSubfolderCountInFolder(folderId)
            }
            val itemCount = withContext(Dispatchers.IO) {
                db.folderDao().getItemCountInFolder(folderId)
            }
            val total = folderCount + itemCount
            if (total > 0) {
                val msg = "Нельзя удалить: внутри $folderCount подпапок, $itemCount предметов"
                Logger.log(TAG, "deleteFolderSafely: BLOCKED for $folderId — $msg")
                onError(msg)
                return
            }
            if (folder == null) {
                onError("Папка не найдена")
                return
            }
            val now = System.currentTimeMillis()
            db.folderDao().markFolderDeleted(folderId, now, currentUser)
            db.folderDao().getFolderById(folderId)?.let { fresh ->
                OutboxLogger.folderChanged(db, fresh, OutboxEntity.ACTION_UPDATE, currentUser)
            }
            writeHistory(
                itemId = folderId,
                itemName = folder.name,
                action = "delete_folder",
                oldValue = "Папка",
                newValue = null
            )
            Logger.log(TAG, "deleteFolderSafely: tombstone set for $folderId")
            onSuccess()
            onContentsChanged()
        } catch (e: Exception) {
            Logger.log(TAG, "Error deleteFolderSafely: ${e.message}")
            onError("Ошибка удаления: ${e.message}")
        }
    }
}

// ============================================================
// 🆕 v24.2.8 (14.12.2026): РЕЗУЛЬТАТ ЗАПРОСА ВЛОЖЕННОГО СОДЕРЖИМОГО
// ============================================================
/**
 * Контейнер для результата запроса вложенного содержимого предмета.
 * Включает в себя список папок, список предметов и агрегированную
 * статистику по всем вложениям (на любую глубину).
 */
data class NestedContentResult(
    val folders: List<FolderEntity>,
    val items: List<ItemEntity>,
    val stats: NestedItemsStats?
)
