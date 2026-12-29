package com.family.base.data.sync

import com.family.base.BaseApplication
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.DeviceIdProvider
import com.family.base.data.local.OutboxHelper
import com.family.base.data.local.entity.OutboxEntity
import com.family.base.util.Logger

/**
 * 🆕 v24.1.16 (10.12.2026): менеджер синхронизации РЕЦЕПТОВ.
 *
 * Обрабатывает только сущности рецептов:
 *   - recipe (рецепты)
 *   - recipe_media (медиа рецептов)
 *   - recipe_folder (папки рецептов)
 *
 * Использует SyncUtils для общих операций (push/pull/cleanup).
 * Формат batchId: "recipe_{deviceId}_{timestamp}".
 *
 * 🆕 v24.3.19 (29.12.2026): одноразовая перезаливка ВСЕХ рецептов
 * в outbox (см. resyncAllRecipesOnce) — чтобы рецепты, созданные до
 * появления синка рецептов, тоже уехали в changelog.
 *
 * Логи с префиксом [RECIPE_SYNC].
 *
 * Используется из SyncViewModel вместо старого SyncManager.
 */
class RecipeSyncManager(
    private val db: AppDatabase,
    private val parser: ChangelogParser,
    private val api: SyncManagerApi
) {
    private val TAG = "RecipeSyncManager"

    companion object {
        /** Типы сущностей рецептов. */
        val RECIPE_TYPES: Set<String> = setOf(
            OutboxEntity.ENTITY_RECIPE,
            OutboxEntity.ENTITY_RECIPE_MEDIA,
            OutboxEntity.ENTITY_RECIPE_FOLDER
        )

        /** Префикс для batchId рецептов. */
        const val BATCH_ID_PREFIX = "recipe"

        /** 🆕 v24.3.19: одноразовая перезаливка всех рецептов уже выполнена. */
        private const val PREF_RECIPE_RESYNC_DONE = "recipe_resync_all_done_v1"
    }

    private val syncUtils = SyncUtils(db, parser, api)

    /**
     * Результат синхронизации рецептов.
     * Совместим с тем, что использовался в SyncManager.
     */
    data class SyncResult(
        val pushedBatches: Int,
        val pushedEntries: Int,
        val pulledBatches: Int,
        val pulledEntriesApplied: Int,
        val pulledEntriesSkipped: Int,
        val pulledErrors: Int,
        val pullFailed: Boolean,
        val pushFailed: Boolean
    ) {
        val hasChanges: Boolean get() = pushedBatches > 0 || pulledBatches > 0
    }

    // ============================================================
    // ГЛАВНЫЙ ВХОД
    // ============================================================
    /**
     * Синхронизировать рецепты через changelog.
     *
     * Порядок:
     * 0. Одноразово положить в outbox все рецепты (resyncAllRecipesOnce)
     * 1. Убедиться, что папка changelog существует на Диске
     * 2. PUSH: отправить локальные изменения (только рецепты)
     * 3. PULL: скачать и применить входящие изменения (только рецепты)
     * 4. CLEANUP: удалить старые батчи и tombstones
     *
     * @return SyncResult с метриками push/pull
     */
    suspend fun syncRecipes(): SyncResult {
        Logger.log(TAG, "[RECIPE_SYNC] === syncRecipes START ===")

        val deviceId: String = try {
            val ctx = BaseApplication.getAppContext()
            DeviceIdProvider.get(ctx)
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_SYNC] cannot get deviceId: ${e.message}")
            return SyncResult(0, 0, 0, 0, 0, 0, pullFailed = true, pushFailed = true)
        }

        Logger.log(TAG, "[RECIPE_SYNC] deviceId=$deviceId, types=$RECIPE_TYPES")

        // 0. 🆕 v24.3.19: одноразовая перезаливка всех рецептов в outbox
        try {
            resyncAllRecipesOnce()
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_RESYNC] error: ${e.message}", e)
        }

        // 1. Убедиться, что папка changelog существует
        val folderReady = try {
            api.ensureChangelogFolder()
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_SYNC] ensureChangelogFolder threw: ${e.message}", e)
            false
        }

        if (!folderReady) {
            Logger.log(TAG, "[RECIPE_SYNC] changelog folder not ready, push will be skipped")
        }

        // 2. PUSH: отправить локальные изменения
        val pushResult: SyncUtils.PushResult = if (folderReady) {
            try {
                syncUtils.pushBatch(deviceId, RECIPE_TYPES, BATCH_ID_PREFIX)
            } catch (e: Exception) {
                Logger.log(TAG, "[RECIPE_SYNC] pushBatch threw: ${e.message}", e)
                SyncUtils.PushResult(0, 0, failed = true)
            }
        } else {
            SyncUtils.PushResult(0, 0, failed = true)
        }

        Logger.log(
            TAG,
            "[RECIPE_SYNC] PUSH: batches=${pushResult.batches}, " +
                "entries=${pushResult.entries}, failed=${pushResult.failed}"
        )

        // 3. PULL: скачать и применить входящие изменения
        val pullResult: SyncUtils.PullResult = try {
            syncUtils.pullBatch(deviceId, RECIPE_TYPES, BATCH_ID_PREFIX)
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_SYNC] pullBatch threw: ${e.message}", e)
            SyncUtils.PullResult(0, 0, 0, 0, failed = true)
        }

        Logger.log(
            TAG,
            "[RECIPE_SYNC] PULL: batches=${pullResult.batches}, " +
                "applied=${pullResult.applied}, skipped=${pullResult.skipped}, " +
                "errors=${pullResult.errors}, failed=${pullResult.failed}"
        )

        // 4. CLEANUP: удалить старые батчи и tombstones
        try {
            syncUtils.cleanup(deviceId, BATCH_ID_PREFIX)
            Logger.log(TAG, "[RECIPE_SYNC] CLEANUP: done")
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_SYNC] cleanup threw: ${e.message}", e)
        }

        val result = SyncResult(
            pushedBatches = pushResult.batches,
            pushedEntries = pushResult.entries,
            pulledBatches = pullResult.batches,
            pulledEntriesApplied = pullResult.applied,
            pulledEntriesSkipped = pullResult.skipped,
            pulledErrors = pullResult.errors,
            pullFailed = pullResult.failed,
            pushFailed = pushResult.failed
        )

        Logger.log(
            TAG,
            "[RECIPE_SYNC] === syncRecipes DONE === " +
                "pushed batches=${result.pushedBatches} entries=${result.pushedEntries}, " +
                "pulled batches=${result.pulledBatches} applied=${result.pulledEntriesApplied} " +
                "skipped=${result.pulledEntriesSkipped} errors=${result.pulledErrors} " +
                "pushFailed=${result.pushFailed} pullFailed=${result.pullFailed}"
        )

        return result
    }

    // ============================================================
    // 🆕 v24.3.19: ОДНОРАЗОВАЯ ПЕРЕЗАЛИВКА ВСЕХ РЕЦЕПТОВ
    // ============================================================
    /**
     * Однократно кладёт в outbox ACTION_UPDATE для всех живых рецептов,
     * их медиа и папок рецептов.
     *
     * Зачем: pushBatch отправляет только то, что лежит в outbox.
     * Рецепты, созданные до появления синка рецептов (v24.1.16),
     * в outbox никогда не попадали — поэтому их нет на других устройствах.
     * После этой операции обычный pushBatch отправит их одним батчем
     * recipe_<deviceId>_<ts>.json.
     *
     * Безопасность:
     *  - данные рецептов НЕ изменяются (только чтение таблиц recipes,
     *    recipe_media, recipe_folders);
     *  - пишутся только строки в outbox (то же самое делает обычное
     *    редактирование рецепта через OutboxHelper);
     *  - выполняется один раз — флаг в SharedPreferences;
     *  - удалённые (isDeleted = true) записи пропускаются.
     */
    private suspend fun resyncAllRecipesOnce() {
        val ctx = try {
            BaseApplication.getAppContext()
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_RESYNC] cannot get app context: ${e.message}")
            return
        }

        val prefs = ctx.getSharedPreferences(
            BaseApplication.PREFS_NAME,
            android.content.Context.MODE_PRIVATE
        )
        if (prefs.getBoolean(PREF_RECIPE_RESYNC_DONE, false)) {
            return
        }

        try {
            val recipes = db.recipeDao().getAllRecipesRaw().filter { !it.isDeleted }
            val media = db.recipeMediaDao().getAllRaw().filter { !it.isDeleted }
            val folders = db.recipeFolderDao().getAllRecipeFoldersRaw().filter { !it.isDeleted }

            Logger.log(
                TAG,
                "[RECIPE_RESYNC] enqueue: recipes=${recipes.size}, " +
                    "media=${media.size}, folders=${folders.size}"
            )

            folders.forEach { folder ->
                OutboxHelper.logRecipeFolder(
                    db,
                    folder,
                    OutboxEntity.ACTION_UPDATE,
                    folder.createdBy.ifBlank { "system" }
                )
            }

            recipes.forEach { recipe ->
                OutboxHelper.logRecipe(
                    db,
                    recipe,
                    OutboxEntity.ACTION_UPDATE,
                    recipe.createdBy.ifBlank { "system" }
                )
            }

            media.forEach { m ->
                OutboxHelper.logRecipeMedia(
                    db,
                    m,
                    OutboxEntity.ACTION_UPDATE,
                    m.createdBy.ifBlank { "system" }
                )
            }

            prefs.edit().putBoolean(PREF_RECIPE_RESYNC_DONE, true).apply()
            Logger.log(TAG, "[RECIPE_RESYNC] done: entries added to outbox")
        } catch (e: Exception) {
            Logger.log(TAG, "[RECIPE_RESYNC] ERROR: ${e.message}", e)
        }
    }
}
