package com.family.base.data.sync

import com.family.base.BaseApplication
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.DeviceIdProvider
import com.family.base.data.local.entity.FolderEntity
import com.family.base.data.local.entity.ItemEntity
import com.family.base.data.local.entity.OutboxEntity
import com.family.base.data.local.entity.RecipeEntity
import com.family.base.data.local.entity.RecipeFolderEntity
import com.family.base.data.local.entity.RecipeMediaEntity
import com.family.base.data.local.entity.TaskEntity
import com.family.base.util.ImageUtils
import com.family.base.util.Logger
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException

/**
 * 🆕 v24.1.16 (10.12.2026): общие утилиты синхронизации через changelog.
 *
 * Выносит общую логику из SyncManager (который будет удалён).
 * Принимает параметры:
 *   - entityTypes: Set<String> — фильтр по типам сущностей
 *     (например, CATALOG_TYPES = {"item", "folder", "task", "history"}
 *      или RECIPE_TYPES = {"recipe", "recipe_media", "recipe_folder"})
 *   - batchIdPrefix: String — префикс для batchId ("catalog" или "recipe")
 *
 * Формат batchId: "${batchIdPrefix}_${deviceId}_${timestamp}"
 *
 * Обратная совместимость: если batchId не начинается с префикса,
 * считаем его "catalog" (старые батчи до разделения).
 *
 * Используется CatalogSyncManager и RecipeSyncManager.
 */
class SyncUtils(
    private val db: AppDatabase,
    private val parser: ChangelogParser,
    private val api: SyncManagerApi
) {
    private val gson = Gson()
    private val TAG = "SyncUtils"

    companion object {
        /** Свои пакеты старше этого возраста можно удалять с Диска */
        private const val OWN_BATCH_TTL_MS = 7L * 24 * 60 * 60 * 1000  // 7 дней
        /** Записи processed_changelogs старше этого возраста чистим */
        private const val PROCESSED_TTL_MS = 30L * 24 * 60 * 60 * 1000 // 30 дней
        /** Записи outbox со статусом synced старше этого возраста чистим */
        private const val OUTBOX_SYNCED_TTL_MS = 7L * 24 * 60 * 60 * 1000 // 7 дней
        /** Сколько хранить подтверждённые tombstones перед физическим удалением. 1 год. */
        private const val TOMBSTONE_RETENTION_MS = 365L * 24 * 60 * 60 * 1000
    }

    data class PushResult(
        val batches: Int,
        val entries: Int,
        val failed: Boolean
    )

    data class PullResult(
        val batches: Int,
        val applied: Int,
        val skipped: Int,
        val errors: Int,
        val failed: Boolean
    )

    // ============================================================
    // PUSH
    // ============================================================
    /**
     * Сформировать и отправить батч изменений только указанных типов.
     *
     * @param deviceId ID устройства
     * @param entityTypes типы сущностей (например, {"item", "folder", "task", "history"})
     * @param batchIdPrefix префикс для batchId ("catalog" или "recipe")
     * @return результат push
     */
    suspend fun pushBatch(
        deviceId: String,
        entityTypes: Set<String>,
        batchIdPrefix: String
    ): PushResult {
        val logPrefix = "[${batchIdPrefix.uppercase()}]"
        Logger.log(TAG, "$logPrefix pushBatch: START, types=$entityTypes")

        val pending = try {
            db.outboxDao().getPendingByTypes(entityTypes.toList())
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix pushBatch: cannot read outbox: ${e.message}")
            return PushResult(0, 0, failed = true)
        }

        if (pending.isEmpty()) {
            Logger.log(TAG, "$logPrefix pushBatch: nothing to push")
            return PushResult(0, 0, failed = false)
        }

        Logger.log(TAG, "$logPrefix pushBatch: ${pending.size} entries to push")

        val now = System.currentTimeMillis()
        // 🆕 v24.1.16: batchId с префиксом
        val batchId = "${batchIdPrefix}_${deviceId}_$now"
        val fileName = "$batchId.json"
        val changedBy = pending.firstOrNull()?.changedBy ?: "unknown"

        val entries = pending.map { out ->
            ChangelogEntry(
                entityType = out.entityType,
                entityId = out.entityId,
                action = out.action,
                payloadJson = out.payloadJson,
                changedAt = out.createdAt,
                changedBy = out.changedBy
            )
        }

        val batch = ChangelogBatch(
            schemaVersion = ChangelogBatch.SCHEMA_VERSION,
            deviceId = deviceId,
            batchId = batchId,
            createdAt = now,
            changedBy = changedBy,
            entries = entries
        )

        val json = gson.toJson(batch)
        val bytes = json.toByteArray(Charsets.UTF_8)

        val uploaded = api.uploadChangelogFile(fileName, bytes)
        if (!uploaded) {
            Logger.log(TAG, "$logPrefix pushBatch: upload FAILED for $fileName, keeping entries in outbox")
            return PushResult(0, 0, failed = true)
        }

        try {
            val ids = pending.map { it.id }
            db.outboxDao().markSyncedBatch(ids, now, batchId)
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix pushBatch: markSyncedBatch failed: ${e.message}")
        }

        markEntitiesSynced(pending, entityTypes)
        confirmTombstones(pending, entityTypes)

        Logger.log(TAG, "$logPrefix pushBatch: uploaded $fileName with ${entries.size} entries")
        return PushResult(1, entries.size, failed = false)
    }

    /**
     * Помечает синхронизированные сущности как synced в БД.
     * Работает только с указанными типами.
     */
    private suspend fun markEntitiesSynced(entries: List<OutboxEntity>, entityTypes: Set<String>) {
        try {
            if ("item" in entityTypes) {
                val itemIds = entries.filter { it.entityType == OutboxEntity.ENTITY_ITEM }.map { it.entityId }
                if (itemIds.isNotEmpty()) db.itemDao().markItemsSynced(itemIds)
            }
            if ("folder" in entityTypes) {
                val folderIds = entries.filter { it.entityType == OutboxEntity.ENTITY_FOLDER }.map { it.entityId }
                if (folderIds.isNotEmpty()) db.folderDao().markFoldersSynced(folderIds)
            }
            if ("task" in entityTypes) {
                val taskIds = entries.filter { it.entityType == OutboxEntity.ENTITY_TASK }.map { it.entityId }
                if (taskIds.isNotEmpty()) db.taskDao().markTasksSynced(taskIds)
            }
            if ("recipe" in entityTypes) {
                val recipeIds = entries.filter { it.entityType == OutboxEntity.ENTITY_RECIPE }.map { it.entityId }
                for (id in recipeIds) {
                    db.recipeDao().updateSyncStatus(id, RecipeEntity.SYNC_STATUS_SYNCED)
                }
            }
            if ("recipe_media" in entityTypes) {
                val recipeMediaIds = entries.filter { it.entityType == OutboxEntity.ENTITY_RECIPE_MEDIA }.map { it.entityId }
                for (id in recipeMediaIds) {
                    db.recipeMediaDao().updateSyncStatus(id, RecipeMediaEntity.SYNC_STATUS_SYNCED)
                }
            }
            if ("recipe_folder" in entityTypes) {
                val recipeFolderIds = entries.filter { it.entityType == OutboxEntity.ENTITY_RECIPE_FOLDER }.map { it.entityId }
                for (id in recipeFolderIds) {
                    db.recipeFolderDao().updateSyncStatus(id, RecipeFolderEntity.SYNC_STATUS_SYNCED)
                }
            }
        } catch (e: Exception) {
            Logger.log(TAG, "markEntitiesSynced error: ${e.message}")
        }
    }

    /**
     * После успешного PUSH подтверждаем tombstones.
     * Работает только с указанными типами.
     */
    private suspend fun confirmTombstones(entries: List<OutboxEntity>, entityTypes: Set<String>) {
        var itemsConfirmed = 0
        var foldersConfirmed = 0
        var tasksConfirmed = 0
        var recipesConfirmed = 0
        var recipeMediaConfirmed = 0
        var recipeFoldersConfirmed = 0

        try {
            for (out in entries) {
                when (out.entityType) {
                    OutboxEntity.ENTITY_ITEM -> {
                        if ("item" !in entityTypes) continue
                        val item = db.itemDao().getItemById(out.entityId)
                        if (item != null && item.isDeleted && !item.deleteConfirmed) {
                            db.itemDao().confirmItemDeleted(out.entityId)
                            itemsConfirmed++
                        }
                    }
                    OutboxEntity.ENTITY_FOLDER -> {
                        if ("folder" !in entityTypes) continue
                        val folder = db.folderDao().getFolderById(out.entityId)
                        if (folder != null && folder.isDeleted && !folder.deleteConfirmed) {
                            db.folderDao().confirmFolderDeleted(out.entityId)
                            foldersConfirmed++
                        }
                    }
                    OutboxEntity.ENTITY_TASK -> {
                        if ("task" !in entityTypes) continue
                        val task = db.taskDao().getById(out.entityId)
                        if (task != null && task.isDeleted && !task.deleteConfirmed) {
                            db.taskDao().confirmTaskDeleted(out.entityId)
                            tasksConfirmed++
                        }
                    }
                    OutboxEntity.ENTITY_RECIPE -> {
                        if ("recipe" !in entityTypes) continue
                        val recipe = db.recipeDao().getRecipeById(out.entityId)
                        if (recipe != null && recipe.isDeleted && !recipe.deleteConfirmed) {
                            db.recipeDao().confirmRecipeDeleted(out.entityId)
                            recipesConfirmed++
                        }
                    }
                    OutboxEntity.ENTITY_RECIPE_MEDIA -> {
                        if ("recipe_media" !in entityTypes) continue
                        val media = db.recipeMediaDao().getMediaById(out.entityId)
                        if (media != null && media.isDeleted && !media.deleteConfirmed) {
                            db.recipeMediaDao().confirmMediaDeleted(out.entityId)
                            recipeMediaConfirmed++
                        }
                    }
                    OutboxEntity.ENTITY_RECIPE_FOLDER -> {
                        if ("recipe_folder" !in entityTypes) continue
                        val folder = db.recipeFolderDao().getFolderById(out.entityId)
                        if (folder != null && folder.isDeleted && !folder.deleteConfirmed) {
                            db.recipeFolderDao().confirmFolderDeleted(out.entityId)
                            recipeFoldersConfirmed++
                        }
                    }
                }
            }

            if (itemsConfirmed + foldersConfirmed + tasksConfirmed +
                recipesConfirmed + recipeMediaConfirmed + recipeFoldersConfirmed > 0
            ) {
                Logger.log(
                    TAG,
                    "confirmTombstones: items=$itemsConfirmed, folders=$foldersConfirmed, " +
                        "tasks=$tasksConfirmed, recipes=$recipesConfirmed, " +
                        "recipeMedia=$recipeMediaConfirmed, recipeFolders=$recipeFoldersConfirmed"
                )
            }
        } catch (e: Exception) {
            Logger.log(TAG, "confirmTombstones error: ${e.message}")
        }
    }

    // ============================================================
    // PULL
    // ============================================================
    /**
     * Скачать и применить входящие батчи только указанных типов.
     *
     * @param deviceId ID устройства
     * @param entityTypes типы сущностей
     * @param batchIdPrefix префикс для batchId
     * @return результат pull
     */
    suspend fun pullBatch(
        deviceId: String,
        entityTypes: Set<String>,
        batchIdPrefix: String
    ): PullResult {
        val logPrefix = "[${batchIdPrefix.uppercase()}]"
        Logger.log(TAG, "$logPrefix pullBatch: START, types=$entityTypes")

        val files = api.listChangelogFiles()
        if (files == null) {
            Logger.log(TAG, "$logPrefix pullBatch: cannot list files (network error)")
            return PullResult(0, 0, 0, 0, failed = true)
        }

        if (files.isEmpty()) {
            Logger.log(TAG, "$logPrefix pullBatch: no files on disk")
            return PullResult(0, 0, 0, 0, failed = false)
        }

        Logger.log(TAG, "$logPrefix pullBatch: ${files.size} files on disk")

        val processedIds: Set<String> = try {
            db.processedChangelogDao().getAllBatchIds().toSet()
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix pullBatch: cannot read processed_changelogs: ${e.message}")
            return PullResult(0, 0, 0, 0, failed = true)
        }

        // 🆕 v24.1.16: фильтрация по префиксу + обратная совместимость
        val candidates: List<String> = files.filter { fileName ->
            val id = fileName.removeSuffix(".json")
            if (processedIds.contains(id)) return@filter false

            // Обратная совместимость: если batchId не начинается с префикса,
            // считаем его "catalog" (старые батчи до разделения)
            val hasPrefix = id.startsWith("${batchIdPrefix}_")
            val isLegacyCatalog = batchIdPrefix == "catalog" && !id.startsWith("recipe_")

            hasPrefix || isLegacyCatalog
        }

        if (candidates.isEmpty()) {
            Logger.log(TAG, "$logPrefix pullBatch: no new files to process")
            return PullResult(0, 0, 0, 0, failed = false)
        }

        Logger.log(TAG, "$logPrefix pullBatch: ${candidates.size} new files to process")

        var batches = 0
        var applied = 0
        var skipped = 0
        var errors = 0

        for (fileName in candidates) {
            val bytes = api.downloadChangelogFile(fileName)
            if (bytes == null) {
                Logger.log(TAG, "$logPrefix pullBatch: cannot download $fileName, skipping")
                continue
            }

            val batch: ChangelogBatch? = try {
                val json = String(bytes, Charsets.UTF_8)
                gson.fromJson(json, ChangelogBatch::class.java)
            } catch (e: JsonSyntaxException) {
                Logger.log(TAG, "$logPrefix pullBatch: JSON syntax error in $fileName: ${e.message}")
                errors++
                markProcessedBad(fileName, "syntax_error")
                null
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix pullBatch: parse error in $fileName: ${e.message}")
                errors++
                null
            }

            if (batch == null) {
                continue
            }

            try {
                val result = parser.apply(batch)
                batches++
                applied += result.appliedCount
                skipped += result.skippedCount
                errors += result.errorsCount
                Logger.log(
                    TAG,
                    "$logPrefix pullBatch: applied $fileName — entries=${result.totalEntries}, " +
                        "applied=${result.appliedCount}, skipped=${result.skippedCount}, errors=${result.errorsCount}"
                )
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix pullBatch: apply failed for $fileName: ${e.message}", e)
                errors++
            }
        }

        return PullResult(batches, applied, skipped, errors, failed = false)
    }

    private suspend fun markProcessedBad(fileName: String, reason: String) {
        try {
            val batchId = fileName.removeSuffix(".json")
            val now = System.currentTimeMillis()
            val deviceIdGuess = batchId.substringAfterLast('_', batchId)
            db.processedChangelogDao().insert(
                com.family.base.data.local.entity.ProcessedChangelogEntity(
                    batchId = batchId,
                    deviceId = deviceIdGuess,
                    changedBy = null,
                    createdAt = now,
                    processedAt = now,
                    entriesCount = 0,
                    appliedCount = 0,
                    isOwn = false
                )
            )
            Logger.log(TAG, "markProcessedBad: $fileName marked as $reason")
        } catch (e: Exception) {
            Logger.log(TAG, "markProcessedBad error for $fileName: ${e.message}")
        }
    }

    // ============================================================
    // CLEANUP
    // ============================================================
    /**
     * Очистка: outbox, processed_changelogs, файлы на Диске, tombstones.
     *
     * @param deviceId ID устройства
     * @param batchIdPrefix префикс для batchId
     */
    suspend fun cleanup(deviceId: String, batchIdPrefix: String) {
        val logPrefix = "[${batchIdPrefix.uppercase()}]"
        Logger.log(TAG, "$logPrefix cleanup: START")

        val now = System.currentTimeMillis()

        // 1. Локальный outbox
        try {
            val cutoff = now - OUTBOX_SYNCED_TTL_MS
            db.outboxDao().deleteSyncedOlderThan(cutoff)
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix cleanup outbox error: ${e.message}")
        }

        // 2. Локальный processed_changelogs
        try {
            val cutoff = now - PROCESSED_TTL_MS
            db.processedChangelogDao().deleteOlderThan(cutoff)
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix cleanup processed_changelogs error: ${e.message}")
        }

        // 3. Файлы changelog на Диске (только с нашим префиксом)
        try {
            val files = api.listChangelogFiles()
            if (files != null) {
                val ownCutoff = now - OWN_BATCH_TTL_MS
                val foreignCutoff = now - PROCESSED_TTL_MS

                val oldProcessedBatchIds: Set<String> = try {
                    db.processedChangelogDao()
                        .getProcessedOlderThan(foreignCutoff)
                        .toSet()
                } catch (e: Exception) {
                    Logger.log(TAG, "$logPrefix cleanup: cannot read getProcessedOlderThan: ${e.message}")
                    emptySet()
                }

                val toDelete = files.filter { fileName ->
                    val batchId = fileName.removeSuffix(".json")

                    // 🆕 v24.1.16: только файлы с нашим префиксом
                    val hasPrefix = batchId.startsWith("${batchIdPrefix}_")
                    val isLegacyCatalog = batchIdPrefix == "catalog" && !batchId.startsWith("recipe_")

                    if (!hasPrefix && !isLegacyCatalog) return@filter false

                    val isOwn = batchId.startsWith("${batchIdPrefix}_${deviceId}")
                    val timestamp = batchId.substringAfterLast('_').toLongOrNull()
                    val ownOld = isOwn && timestamp != null && timestamp < ownCutoff
                    val foreignOld = !isOwn && oldProcessedBatchIds.contains(batchId)

                    ownOld || foreignOld
                }

                var deletedCount = 0
                var failedCount = 0
                for (fileName in toDelete) {
                    val ok = api.deleteChangelogFile(fileName)
                    if (ok) deletedCount++ else failedCount++
                }

                if (toDelete.isNotEmpty()) {
                    Logger.log(
                        TAG,
                        "$logPrefix cleanup: disk files — candidates=${toDelete.size}, " +
                            "deleted=$deletedCount, failed=$failedCount"
                    )
                }
            }
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix cleanup disk files error: ${e.message}")
        }

        // 4. Физическое удаление подтверждённых tombstones
        cleanupConfirmedTombstones(now, batchIdPrefix)
    }

    /**
     * Физически удаляет подтверждённые tombstones.
     * Работает только с типами, соответствующими batchIdPrefix.
     */
    private suspend fun cleanupConfirmedTombstones(now: Long, batchIdPrefix: String) {
        val logPrefix = "[${batchIdPrefix.uppercase()}]"
        val cutoff = now - TOMBSTONE_RETENTION_MS
        val appContext = try {
            BaseApplication.getAppContext()
        } catch (e: Exception) {
            Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: cannot get app context: ${e.message}")
            return
        }

        if (batchIdPrefix == "catalog") {
            // --- ITEMS ---
            try {
                val itemIds = db.itemDao().getConfirmedItemsOlderThan(cutoff)
                if (itemIds.isNotEmpty()) {
                    var diskDeleted = 0
                    var diskFailed = 0
                    for (id in itemIds) {
                        if (api.deleteItemImageFile(id)) diskDeleted++ else diskFailed++
                        try {
                            ImageUtils.deleteLocalImage(appContext, id)
                        } catch (e: Exception) {
                            Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: local image delete error for $id: ${e.message}")
                        }
                    }
                    db.itemDao().hardDeleteConfirmedItems(itemIds)
                    Logger.log(
                        TAG,
                        "$logPrefix cleanupConfirmedTombstones: removed ${itemIds.size} items " +
                            "(disk images: deleted=$diskDeleted, failed=$diskFailed)"
                    )
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones items error: ${e.message}")
            }

            // --- FOLDERS ---
            try {
                val folderIds = db.folderDao().getConfirmedFoldersOlderThan(cutoff)
                if (folderIds.isNotEmpty()) {
                    var diskDeleted = 0
                    var diskFailed = 0
                    for (id in folderIds) {
                        if (api.deleteFolderImageFile(id)) diskDeleted++ else diskFailed++
                        try {
                            ImageUtils.deleteLocalImage(appContext, "folder_$id")
                        } catch (e: Exception) {
                            Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: local folder image delete error for $id: ${e.message}")
                        }
                    }
                    db.folderDao().hardDeleteConfirmedFolders(folderIds)
                    Logger.log(
                        TAG,
                        "$logPrefix cleanupConfirmedTombstones: removed ${folderIds.size} folders " +
                            "(disk icons: deleted=$diskDeleted, failed=$diskFailed)"
                    )
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones folders error: ${e.message}")
            }

            // --- TASKS (без фото) ---
            try {
                val taskIds = db.taskDao().getConfirmedTasksOlderThan(cutoff)
                if (taskIds.isNotEmpty()) {
                    db.taskDao().hardDeleteConfirmedTasks(taskIds)
                    Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: removed ${taskIds.size} tasks")
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones tasks error: ${e.message}")
            }
        } else if (batchIdPrefix == "recipe") {
            // --- RECIPE MEDIA ---
            try {
                val mediaIds = db.recipeMediaDao().getConfirmedMediaOlderThan(cutoff)
                if (mediaIds.isNotEmpty()) {
                    val allMedia = db.recipeMediaDao().getAllRaw()
                    val byId = allMedia.associateBy { it.id }
                    var diskDeleted = 0
                    var diskFailed = 0
                    for (id in mediaIds) {
                        val m = byId[id] ?: continue
                        val mainName = m.imageUrl
                        if (!mainName.isNullOrBlank()) {
                            if (api.deleteRecipeMediaFile(m.recipeId, mainName)) diskDeleted++ else diskFailed++
                        }
                        val thumbName = m.thumbnailUrl
                        if (!thumbName.isNullOrBlank()) {
                            if (api.deleteRecipeMediaFile(m.recipeId, thumbName)) diskDeleted++ else diskFailed++
                        }
                    }
                    db.recipeMediaDao().hardDeleteConfirmedMedia(mediaIds)
                    Logger.log(
                        TAG,
                        "$logPrefix cleanupConfirmedTombstones: removed ${mediaIds.size} recipe media " +
                            "(disk files: deleted=$diskDeleted, failed=$diskFailed)"
                    )
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones recipe media error: ${e.message}")
            }

            // --- RECIPES ---
            try {
                val recipeIds = db.recipeDao().getConfirmedRecipesOlderThan(cutoff)
                if (recipeIds.isNotEmpty()) {
                    db.recipeMediaDao().hardDeleteByRecipeIds(recipeIds)
                    db.recipeDao().hardDeleteConfirmedRecipes(recipeIds)
                    Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: removed ${recipeIds.size} recipes (with their media)")
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones recipes error: ${e.message}")
            }

            // --- RECIPE FOLDERS ---
            try {
                val folderIds = db.recipeFolderDao().getConfirmedFoldersOlderThan(cutoff)
                if (folderIds.isNotEmpty()) {
                    db.recipeFolderDao().hardDeleteConfirmedFolders(folderIds)
                    Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones: removed ${folderIds.size} recipe folders")
                }
            } catch (e: Exception) {
                Logger.log(TAG, "$logPrefix cleanupConfirmedTombstones recipe folders error: ${e.message}")
            }
        }
    }
}
