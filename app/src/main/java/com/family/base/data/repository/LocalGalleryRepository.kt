package com.family.base.data.repository

import com.family.base.data.model.FileManagerItem
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 🆕 v24.2.9: репозиторий ЛОКАЛЬНОЙ галереи телефона — папка /Pictures.
 *
 * Зачем: в «Файловом менеджере» должен быть пункт «📱 Галерея телефона»
 * (закреплён, не удаляется). Внутри — обычный список папок и файлов
 * из памяти телефона, как в проводнике.
 *
 * Отличия от [FileManagerRepository]:
 *  - работает без сети и БД — только файловая система;
 *  - корень жёстко ограничен: /storage/emulated/0/Pictures;
 *  - скрывает служебные папки и файлы, начинающиеся с точки
 *    (.thumbnails, .nomedia и т.п.);
 *  - те же [FileManagerItem], поэтому UI и адаптер менять не нужно.
 *
 * Доступ к /storage/emulated/0 разрешён приложению (MANAGE_EXTERNAL_STORAGE
 * уже запрашивается для полного бэкапа), поэтому отдельные разрешения
 * на чтение здесь не нужны.
 */
class LocalGalleryRepository {

    companion object {
        private const val TAG = "LocalGalleryRepository"

        /** Корень локальной галереи. */
        const val ROOT_DIR = "/storage/emulated/0/Pictures"

        /** Проверка, что папка существует (для UI/сервиса). */
        fun rootExists(): Boolean = File(ROOT_DIR).isDirectory

        /** Проверка, что путь находится внутри корня (защита от ../). */
        fun isInsideRoot(path: String): Boolean {
            return try {
                val root = File(ROOT_DIR).canonicalPath
                val target = File(path).canonicalPath
                target == root || target.startsWith(root + File.separator)
            } catch (e: Exception) {
                false
            }
        }
    }

    // ============================================================
    // СПИСОК
    // ============================================================

    /**
     * Содержимое папки: сначала папки, потом файлы, внутри — по алфавиту.
     * Скрывает всё, что начинается с точки.
     *
     * @param path абсолютный путь внутри Pictures (например ROOT_DIR или ROOT_DIR/Camera).
     */
    suspend fun list(path: String): Result<List<FileManagerItem>> = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)

            if (!dir.exists()) {
                Logger.log(TAG, "list: папки нет '$path'")
                return@withContext Result.success(emptyList())
            }
            if (!dir.isDirectory) {
                Logger.log(TAG, "list: это не папка '$path'")
                return@withContext Result.failure(IllegalStateException("Это не папка"))
            }
            if (!isInsideRoot(path)) {
                Logger.log(TAG, "list: выход за пределы корня '$path'")
                return@withContext Result.failure(IllegalStateException("Выход за пределы галереи"))
            }

            val children = dir.listFiles() ?: emptyArray()

            val items = children
                .filter { !it.name.startsWith(".") }
                .map { file ->
                    FileManagerItem(
                        name = file.name,
                        path = file.absolutePath,
                        isFolder = file.isDirectory,
                        sizeBytes = if (file.isFile) file.length() else null,
                        lastModifiedMillis = file.lastModified()
                    )
                }
                .sortedWith(
                    compareBy<FileManagerItem> { if (it.isFolder) 0 else 1 }
                        .thenBy { it.name.lowercase(Locale.US) }
                )

            Logger.log(
                TAG,
                "list: '$path' → ${items.size} items " +
                    "(folders=${items.count { it.isFolder }}, files=${items.count { !it.isFolder }})"
            )

            Result.success(items)
        } catch (e: Exception) {
            Logger.log(TAG, "list error for '$path': ${e.message}", e)
            Result.failure(e)
        }
    }

    // ============================================================
    // СОЗДАНИЕ ПАПКИ
    // ============================================================

    /**
     * Создаёт папку внутри указанного родителя.
     * @return true при успехе или если папка уже существует.
     */
    suspend fun createFolder(parentPath: String, name: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val cleanName = name.trim()

            if (cleanName.isEmpty()) {
                Logger.log(TAG, "createFolder: пустое имя")
                return@withContext false
            }
            if (cleanName.contains('/') || cleanName.contains('\\')) {
                Logger.log(TAG, "createFolder: имя содержит разделитель пути: '$cleanName'")
                return@withContext false
            }
            if (!isInsideRoot(parentPath)) {
                Logger.log(TAG, "createFolder: родитель вне галереи '$parentPath'")
                return@withContext false
            }

            val parent = File(parentPath)
            if (!parent.isDirectory) {
                Logger.log(TAG, "createFolder: родитель не папка '$parentPath'")
                return@withContext false
            }

            val target = File(parent, cleanName)
            if (target.exists()) {
                Logger.log(TAG, "createFolder: уже существует '${target.absolutePath}'")
                return@withContext true
            }

            val created = target.mkdirs()
            Logger.log(TAG, "createFolder: ${if (created) "OK" else "FAILED"} '${target.absolutePath}'")
            created
        } catch (e: Exception) {
            Logger.log(TAG, "createFolder error: ${e.message}", e)
            false
        }
    }

    /**
     * 🆕 для копирования с ПК: создаёт папку по полному пути (со всей цепочкой),
     * например "/storage/emulated/0/Pictures/Из ПК/Фильмы".
     */
    suspend fun ensureFolder(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!isInsideRoot(path)) {
                Logger.log(TAG, "ensureFolder: путь вне галереи '$path'")
                return@withContext false
            }
            val dir = File(path)
            if (dir.isDirectory) return@withContext true
            val created = dir.mkdirs()
            Logger.log(TAG, "ensureFolder: ${if (created) "OK" else "FAILED"} '$path'")
            created
        } catch (e: Exception) {
            Logger.log(TAG, "ensureFolder error: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // УДАЛЕНИЕ И ПЕРЕИМЕНОВАНИЕ
    // ============================================================

    /** Удаляет файл или папку (папка — со всем содержимым). */
    suspend fun delete(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!isInsideRoot(path)) {
                Logger.log(TAG, "delete: путь вне галереи '$path'")
                return@withContext false
            }

            val file = File(path)
            if (!file.exists()) {
                Logger.log(TAG, "delete: нет такого '$path'")
                return@withContext false
            }
            if (file.canonicalPath == File(ROOT_DIR).canonicalPath) {
                Logger.log(TAG, "delete: корень галереи удалять нельзя")
                return@withContext false
            }

            val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
            Logger.log(TAG, "delete: ${if (deleted) "OK" else "FAILED"} '$path'")
            deleted
        } catch (e: Exception) {
            Logger.log(TAG, "delete error for '$path': ${e.message}", e)
            false
        }
    }

    /** Переименовывает файл или папку (новое имя без пути). */
    suspend fun rename(path: String, newName: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val cleanName = newName.trim()

            if (cleanName.isEmpty()) {
                Logger.log(TAG, "rename: пустое имя")
                return@withContext false
            }
            if (cleanName.contains('/') || cleanName.contains('\\')) {
                Logger.log(TAG, "rename: имя содержит разделитель пути: '$cleanName'")
                return@withContext false
            }
            if (!isInsideRoot(path)) {
                Logger.log(TAG, "rename: путь вне галереи '$path'")
                return@withContext false
            }

            val source = File(path)
            if (!source.exists()) {
                Logger.log(TAG, "rename: нет такого '$path'")
                return@withContext false
            }

            val target = File(source.parentFile, cleanName)
            if (target.exists()) {
                Logger.log(TAG, "rename: имя уже занято '${target.absolutePath}'")
                return@withContext false
            }

            val renamed = source.renameTo(target)
            Logger.log(TAG, "rename: ${if (renamed) "OK" else "FAILED"} '$path' → '$cleanName'")
            renamed
        } catch (e: Exception) {
            Logger.log(TAG, "rename error for '$path': ${e.message}", e)
            false
        }
    }
}
