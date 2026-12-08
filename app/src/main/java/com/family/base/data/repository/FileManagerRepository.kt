package com.family.base.data.repository

import android.net.Uri
import android.util.Base64
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import com.family.base.AppUser
import com.family.base.BaseApplication
import com.family.base.Config
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.OutboxLogger
import com.family.base.data.local.entity.FolderEntity
import com.family.base.data.local.entity.OutboxEntity
import com.family.base.data.model.FileManagerItem
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
🆕 v23.4.9: репозиторий файлового менеджера.
Работает с локальным WebDAV-сервером (Rclone на ПК через ZeroTier).
Отвечает за:
Создание системной папки «📁 Файловый менеджер» в локальной БД (Room).
Листинг папки через WebDAV PROPFIND (всё сразу, без пагинации).
Скачивание файла через WebDAV GET (потоком, без памяти).
Удаление файла/папки через WebDAV DELETE.
Переименование через WebDAV MOVE.
Создание папки через WebDAV MKCOL.
Корневой путь на WebDAV: "/FileManager"
(Rclone маппит E:\BAZA-Sync как корень, поэтому путь без префикса BAZA-Sync).
🆕 v24.1.12 (04.12.2026) — закрытие техдолгов:
ПАРОЛЬ ИЗ ЗАЩИЩЁННОГО ХРАНИЛИЩА. Раньше брался только
Config.LOCAL_WEBDAV_PASSWORD (открытый текст в репозитории).
Теперь приоритет: TokenStorage.getWebDavPassword(), а Config —
только fallback для первого запуска. Сменил пароль в приложении —
пересборка не нужна.
УДАЛЁН downloadFile(): ByteArray — метод тянул файл целиком в память
и был главной причиной OOM. Остался только downloadFileToFile().
ДОБАВЛЕН createFolder() — WebDAV MKCOL, создание папки с телефона.
🆕 v24.1.17 (08.12.2026):
moveFolder() — WebDAV MOVE для перемещения папки в другую директорию.
listFoldersOnly() — список только папок (для диалога выбора цели).
*/
class FileManagerRepository(
    private val db: AppDatabase,
    /*
    🆕 v24.1.12: хранилище секретов. Необязательное — если не передано,
    пароль берётся из Config (обратная совместимость со старыми вызовами).
    */
    private val tokenStorage: TokenStorage? = null
) {
    private val TAG = "FileManagerRepository"

    companion object {
        /** Корневой путь файлового менеджера на WebDAV. */
        const val ROOT_PATH = "/FileManager"

        /** Таймауты для OkHttp (ZeroTier может быть медленным). */
        private const val CONNECT_TIMEOUT_SEC = 15L
        private const val READ_TIMEOUT_SEC = 30L
        private const val WRITE_TIMEOUT_SEC = 30L

        /** Размер буфера при потоковом скачивании (64 КБ). */
        private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024

        /** Как часто сообщать о прогрессе (512 КБ) — чтобы не дёргать UI на каждом блоке. */
        private const val PROGRESS_STEP_BYTES = 512L * 1024L
    }

    /**
    Основной клиент: короткие операции (PROPFIND, DELETE, MOVE, MKCOL, мелкий GET).
    */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /**
    🆕 v24.1.11: клиент для больших загрузок.
    readTimeout = 0 — файл на 1.6 ГБ идёт минутами, таймаут на чтение
    здесь недопустим (именно он обрывал бы соединение посреди файла).
    */
    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    // ============================================================
    // АВТОРИЗАЦИЯ
    // ============================================================

    /**
    🆕 v24.1.12: пароль WebDAV.
    Приоритет: значение из EncryptedSharedPreferences → Config (fallback).
    В лог пишем только источник, сам пароль — никогда.
    */
    private fun resolveWebDavPassword(): String {
        val stored = try {
            tokenStorage?.getWebDavPassword()
        } catch (e: Exception) {
            Logger.log(TAG, "resolveWebDavPassword: storage error: ${e.message}")
            null
        }
        if (!stored.isNullOrBlank()) {
            Logger.log(TAG, "resolveWebDavPassword: пароль из защищённого хранилища")
            return stored
        }
        Logger.log(TAG, "resolveWebDavPassword: пароль из Config (fallback)")
        return Config.LOCAL_WEBDAV_PASSWORD
    }

    /**
    Basic-аутентификация для локального WebDAV.
    Возвращает "Basic base64(login:password)" или null, если креды пустые.
    */
    private fun getBasicAuthHeader(): String? {
        val login = Config.LOCAL_WEBDAV_USER
        val password = resolveWebDavPassword()
        if (login.isEmpty() || password.isEmpty()) {
            Logger.log(TAG, "getBasicAuthHeader: credentials not set")
            return null
        }
        return try {
            val credentials = "$login:$password"
            val encoded = Base64.encodeToString(credentials.toByteArray(), Base64.NO_WRAP)
            "Basic $encoded"
        } catch (e: Exception) {
            Logger.log(TAG, "getBasicAuthHeader error: ${e.message}")
            null
        }
    }

    /**
    🆕 v24.1.11 (04.12.2026): заголовок Basic Auth для плеера.
    ExoPlayer передаёт его в DefaultHttpDataSource, иначе WebDAV ответит 401.
    */
    fun getAuthorizationHeader(): String? = getBasicAuthHeader()

    // ============================================================
    // ЛОКАЛЬНАЯ СИСТЕМНАЯ ПАПКА «📁 ФАЙЛОВЫЙ МЕНЕДЖЕР»
    // ============================================================

    /**
    Создаёт системную папку «📁 Файловый менеджер» в локальной БД.
    Идемпотентно: если папка уже есть — ничего не делает.
    Вызывается при первом запуске приложения (в MainViewModel.checkFirstLaunch).
    */
    suspend fun ensureFileManagerFolder(createdBy: String) = withContext(Dispatchers.IO) {
        val existing = db.folderDao().getFolderById(FolderEntity.SYSTEM_ID_FILE_MANAGER)
        if (existing != null) {
            Logger.log(TAG, "ensureFileManagerFolder: already exists")
            return@withContext
        }
        val folder = FolderEntity(
            id = FolderEntity.SYSTEM_ID_FILE_MANAGER,
            name = FolderEntity.SYSTEM_NAME_FILE_MANAGER,
            parentId = null,
            parentItemId = null,
            createdBy = createdBy,
            path = "/📁 Файловый менеджер",
            isSystem = true,
            systemKey = FolderEntity.SYSTEM_KEY_FILE_MANAGER
        )
        db.folderDao().insertFolder(folder)
        OutboxLogger.folderChanged(
            db = db,
            folder = folder,
            action = OutboxEntity.ACTION_CREATE,
            changedBy = createdBy
        )
        Logger.log(TAG, "ensureFileManagerFolder: created ${folder.id}")
    }

    // ============================================================
    // ЛИСТИНГ ПАПКИ (WebDAV PROPFIND)
    // ============================================================

    /**
    Листинг папки через WebDAV PROPFIND.
    Возвращает ВСЕ элементы сразу (без пагинации).
    🆕 v23.4.9 (03.12.2026): из результата выкидываются личные папки,
    которые этому пользователю видеть нельзя (см. AppUser.canSeePrivateItem).
    🆕 v24.1.11-fix (04.12.2026): HTTP 404 → папка пуста (не ошибка).
    @param path абсолютный путь на WebDAV, например "/FileManager" или "/FileManager/Документы".
    @param viewerName имя текущего пользователя приложения — значение
       TokenStorage.getCurrentUser() (НЕ getUserDisplayName()).
       null / неизвестное имя → личные папки не показываются (безопасный дефолт).
    @return список элементов (папки + файлы) или ошибка.
    */
    suspend fun listAll(
        path: String,
        viewerName: String? = null
    ): Result<List<FileManagerItem>> = withContext(Dispatchers.IO) {
        try {
            val auth = getBasicAuthHeader()
                ?: return@withContext Result.failure(
                    IllegalStateException("Нет учётных данных для локального WebDAV")
                )

            val encodedPath = encodeWebDavPath(path)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"
            Logger.log(TAG, "listAll: url=$url, viewer=${viewerName ?: "неизвестен"}")

            // PROPFIND-запрос с XML-телом
            val propfindBody = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:propfind xmlns:D="DAV:">
                    <D:prop>
                        <D:displayname/>
                        <D:getcontentlength/>
                        <D:getlastmodified/>
                        <D:resourcetype/>
                    </D:prop>
                </D:propfind>
            """.trimIndent()

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .header("Depth", "1")
                .header("Content-Type", "application/xml; charset=utf-8")
                .method("PROPFIND", propfindBody.toRequestBody("application/xml".toMediaType()))
                .build()

            val response = client.newCall(request).execute()

            // 🆕 v24.1.11-fix: 404 — папки нет на ПК (удалена или ещё не создана).
            // Показываем пустую папку, а не красную ошибку загрузки.
            if (response.code == 404) {
                Logger.log(TAG, "listAll: HTTP 404 for path=$path → пустая папка")
                response.close()
                return@withContext Result.success(emptyList())
            }

            if (!response.isSuccessful) {
                Logger.log(TAG, "listAll: HTTP ${response.code} for path=$path")
                response.close()
                return@withContext Result.failure(
                    IllegalStateException("WebDAV вернул HTTP ${response.code}")
                )
            }

            val body = response.body?.string()
            response.close()

            if (body.isNullOrEmpty()) {
                Logger.log(TAG, "listAll: empty response for path=$path")
                return@withContext Result.failure(
                    IllegalStateException("Пустой ответ от WebDAV")
                )
            }

            val parsedItems = parsePropfindResponse(body, path)

            // 🆕 v23.4.9 (03.12.2026): скрываем личные папки от остальных.
            // Фильтр ДО сортировки, чтобы не тратить время на ненужные элементы.
            val visibleItems = parsedItems.filter { item ->
                AppUser.canSeePrivateItem(item.name, viewerName)
            }

            val hiddenCount = parsedItems.size - visibleItems.size
            if (hiddenCount > 0) {
                Logger.log(
                    TAG,
                    "listAll: скрыто личных элементов: $hiddenCount " +
                        "(viewer=${viewerName ?: "неизвестен"})"
                )
            }

            // Сортировка: папки первыми, потом файлы, внутри — по имени (case-insensitive)
            val sorted = visibleItems.sortedWith(
                compareBy<FileManagerItem> { if (it.isFolder) 0 else 1 }
                    .thenBy { it.name.lowercase() }
            )

            Logger.log(
                TAG,
                "listAll: path=$path → ${sorted.size} items " +
                    "(folders=${sorted.count { it.isFolder }}, files=${sorted.count { !it.isFolder }})"
            )

            Result.success(sorted)
        } catch (e: Exception) {
            Logger.log(TAG, "listAll error for $path: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
    🆕 v24.1.17 (08.12.2026): список только папок (без файлов).
    Используется в диалоге выбора целевой папки при перемещении.
    @param path абсолютный путь на WebDAV.
    @param viewerName имя текущего пользователя (для фильтрации личных папок).
    @return список папок или ошибка.
    */
    suspend fun listFoldersOnly(
        path: String,
        viewerName: String? = null
    ): Result<List<FileManagerItem>> = withContext(Dispatchers.IO) {
        val result = listAll(path, viewerName)
        result.map { items ->
            items.filter { it.isFolder }
        }
    }

    /**
    Парсит XML-ответ PROPFIND в список FileManagerItem.
    🆕 v24.1.11-fix: сама папка отбрасывается по НОРМАЛИЗОВАННОМУ href
    (Uri.decode + без схемы/хоста). Раньше сравнивали кодированный href
    с обычным путём — для кириллицы не совпадало, и папка попадала
    в собственный список как «двойник».
    */
    private fun parsePropfindResponse(xml: String, parentPath: String): List<FileManagerItem> {
        val items = mutableListOf<FileManagerItem>()
        val selfPath = parentPath.trimEnd('/')
        var skippedSelf = 0

        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))

            var currentHref: String? = null
            var currentDisplayName: String? = null
            var currentSize: Long? = null
            var currentLastModified: Long? = null
            var isCollection = false
            var inResponse = false
            var inProp = false
            var eventType = parser.eventType

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val tagName = parser.name
                        when {
                            tagName == "response" -> {
                                inResponse = true
                                currentHref = null
                                currentDisplayName = null
                                currentSize = null
                                currentLastModified = null
                                isCollection = false
                            }
                            tagName == "prop" -> inProp = true
                            tagName == "href" && inResponse -> {
                                currentHref = parser.nextText()
                            }
                            tagName == "displayname" && inProp -> {
                                currentDisplayName = parser.nextText()
                            }
                            tagName == "getcontentlength" && inProp -> {
                                currentSize = parser.nextText().toLongOrNull()
                            }
                            tagName == "getlastmodified" && inProp -> {
                                currentLastModified = parseHttpDate(parser.nextText())
                            }
                            tagName == "collection" && inProp -> {
                                isCollection = true
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tagName = parser.name
                        if (tagName == "response" && inResponse) {
                            inResponse = false
                            val href = currentHref
                            if (href == null) {
                                // запись без href — пропускаем
                            } else if (normalizeHref(href) == selfPath) {
                                // 🆕 v24.1.11-fix: это сама папка, а не её содержимое
                                skippedSelf++
                            } else {
                                val name = currentDisplayName ?: extractNameFromHref(href)
                                if (name.isNotEmpty()) {
                                    val fullPath = if (parentPath.endsWith("/")) {
                                        "$parentPath$name"
                                    } else {
                                        "$parentPath/$name"
                                    }
                                    items.add(
                                        FileManagerItem(
                                            name = name,
                                            path = fullPath,
                                            isFolder = isCollection,
                                            sizeBytes = currentSize,
                                            lastModifiedMillis = currentLastModified
                                        )
                                    )
                                }
                            }
                        } else if (tagName == "prop") {
                            inProp = false
                        }
                    }
                }
                eventType = parser.next()
            }

            if (skippedSelf > 0) {
                Logger.log(TAG, "parsePropfindResponse: отброшено записей «сама папка»: $skippedSelf")
            }
        } catch (e: Exception) {
            Logger.log(TAG, "parsePropfindResponse error: ${e.message}", e)
        }

        return items
    }

    /**
    🆕 v24.1.11-fix: нормализация href для сравнения с путём.
    Отрезаем схему и хост, если сервер вернул абсолютный URL
    ("http://10.251.135.94:8080/FileManager/..." → "/FileManager/...").
    Раскодируем проценты: "%D0%9C%D1%83..." → "Му...".
    Uri.decode не превращает '+' в пробел (в отличие от URLDecoder),
    поэтому имена с плюсом не пострадают.
    Убираем хвостовой слэш.
    */
    private fun normalizeHref(href: String): String {
        var path = href.trim()
        val schemeIdx = path.indexOf("://")
        if (schemeIdx >= 0) {
            val afterScheme = path.substring(schemeIdx + 3)
            val firstSlash = afterScheme.indexOf('/')
            path = if (firstSlash >= 0) afterScheme.substring(firstSlash) else "/"
        }
        val decoded = try {
            Uri.decode(path)
        } catch (e: Exception) {
            Logger.log(TAG, "normalizeHref decode error: ${e.message}")
            path
        }
        return decoded.trimEnd('/')
    }

    /** Извлекает имя файла из href (последний сегмент пути). */
    private fun extractNameFromHref(href: String): String {
        val cleanHref = normalizeHref(href)
        return cleanHref.substringAfterLast('/')
    }

    /** Парсит HTTP-дату (RFC 1123) в timestamp millis. */
    private fun parseHttpDate(dateStr: String): Long? {
        return try {
            val formats = arrayOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEE, dd MMM yyyy HH:mm:ss z",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy"
            )
            for (format in formats) {
                try {
                    val sdf = java.text.SimpleDateFormat(format, java.util.Locale.US)
                    sdf.timeZone = java.util.TimeZone.getTimeZone("GMT")
                    val date = sdf.parse(dateStr) ?: continue
                    return date.time
                } catch (_: Exception) {
                    // пробуем следующий формат
                }
            }
            null
        } catch (e: Exception) {
            Logger.log(TAG, "parseHttpDate error for '$dateStr': ${e.message}")
            null
        }
    }

    // ============================================================
    // 🆕 v24.1.12: СОЗДАНИЕ ПАПКИ (WebDAV MKCOL)
    // ============================================================

    /**
    Создаёт папку на WebDAV методом MKCOL.
    Родительская папка должна существовать — MKCOL не создаёт цепочку.
    @param path полный путь новой папки, например "/FileManager/Заметки".
    @return true при успехе (201 Created) или если папка уже есть (405).
    */
    suspend fun createFolder(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "createFolder: no credentials")
                    return@withContext false
                }

            val encodedPath = encodeWebDavPath(path)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath/"
            Logger.log(TAG, "createFolder: url=$url")

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .method("MKCOL", null)
                .build()

            val response = client.newCall(request).execute()
            val code = response.code
            response.close()

            // 201 — создано, 405 — уже существует (для нас это успех).
            val success = code == 201 || code == 405
            Logger.log(TAG, "createFolder: ${if (success) "OK" else "FAILED"} (HTTP $code) for $path")
            success
        } catch (e: Exception) {
            Logger.log(TAG, "createFolder error for $path: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // 🆕 v24.1.11: ИСТОЧНИК ДЛЯ СТРИМИНГА (ExoPlayer)
    // ============================================================

    /**
    🆕 v24.1.11 (04.12.2026): полный URL файла на WebDAV.
    ExoPlayer играет прямо по нему — файл не скачивается на телефон.
    @param path путь элемента, например "/FileManager/Клипы/клип.mp4".
    @return закодированный URL или null, если креды не заданы.
    */
    fun buildFileUrl(path: String): String? {
        if (getBasicAuthHeader() == null) {
            Logger.log(TAG, "buildFileUrl: credentials not set")
            return null
        }
        val encodedPath = encodeWebDavPath(path)
        return "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"
    }

    // ============================================================
    // СКАЧИВАНИЕ ФАЙЛА (WebDAV GET) — ТОЛЬКО ПОТОКОМ
    // ============================================================

    /**
    🆕 v24.1.11 (04.12.2026): скачивание ПОТОКОМ в файл, без ByteArray.
    Файл на 1.6 ГБ проходит через буфер 64 КБ — память не растёт.
    ⚠️ v24.1.12: метод downloadFile(): ByteArray УДАЛЁН — он держал весь
    файл в памяти и был главной причиной OutOfMemoryError. Любая загрузка
    (и открытие, и «Скачать») идёт только через этот метод.
    @param path путь на WebDAV, например "/FileManager/Клипы/клип.mp4".
    @param targetFile файл назначения (родительские папки создаются автоматически).
    @param onProgress колбэк прогресса: (скачано байт, всего байт).
       total == -1, если сервер не прислал Content-Length.
       Вызывается в фоновом потоке (Dispatchers.IO) — UI обновляй через runOnUiThread.
    @return true при успехе. При ошибке недокачанный файл удаляется.
    */
    suspend fun downloadFileToFile(
        path: String,
        targetFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Boolean = withContext(Dispatchers.IO) {
        var response: okhttp3.Response? = null
        try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "downloadFileToFile: no credentials")
                    return@withContext false
                }

            val encodedPath = encodeWebDavPath(path)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"
            Logger.log(TAG, "downloadFileToFile: url=$url → ${targetFile.absolutePath}")

            targetFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    Logger.log(TAG, "downloadFileToFile: cannot create dir ${parent.absolutePath}")
                    return@withContext false
                }
            }

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .get()
                .build()

            val resp = downloadClient.newCall(request).execute()
            response = resp

            if (!resp.isSuccessful) {
                Logger.log(TAG, "downloadFileToFile: HTTP ${resp.code} for path=$path")
                return@withContext false
            }

            val body = resp.body
            if (body == null) {
                Logger.log(TAG, "downloadFileToFile: empty body for path=$path")
                return@withContext false
            }

            val totalBytes = body.contentLength() // -1, если сервер не прислал размер
            var downloadedBytes = 0L
            var lastReported = 0L

            body.byteStream().use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (downloadedBytes - lastReported >= PROGRESS_STEP_BYTES) {
                            lastReported = downloadedBytes
                            onProgress(downloadedBytes, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            // Финальный прогресс — чтобы индикатор дошёл до 100%.
            onProgress(downloadedBytes, totalBytes)

            // Проверка недокачки: сервер сказал одно, пришло меньше.
            if (totalBytes > 0 && downloadedBytes < totalBytes) {
                Logger.log(
                    TAG,
                    "downloadFileToFile: INCOMPLETE $downloadedBytes/$totalBytes — deleting"
                )
                targetFile.delete()
                return@withContext false
            }

            Logger.log(TAG, "downloadFileToFile: OK $downloadedBytes bytes → ${targetFile.name}")
            true
        } catch (e: Exception) {
            Logger.log(TAG, "downloadFileToFile error for $path: ${e.message}", e)
            try {
                if (targetFile.exists()) targetFile.delete()
            } catch (_: Exception) {
                // нечего делать
            }
            false
        } finally {
            try {
                response?.close()
            } catch (_: Exception) {
                // нечего делать
            }
        }
    }

    // ============================================================
    // УДАЛЕНИЕ ФАЙЛА/ПАПКИ (WebDAV DELETE)
    // ============================================================

    /**
    Удаляет файл или папку через WebDAV DELETE.
    @param path абсолютный путь на WebDAV, например "/FileManager/old_file.txt".
    @return true при успехе, false при ошибке.
    */
    suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "deleteFile: no credentials")
                    return@withContext false
                }

            val encodedPath = encodeWebDavPath(path)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"
            Logger.log(TAG, "deleteFile: url=$url")

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .delete()
                .build()

            val response = client.newCall(request).execute()
            val success = response.isSuccessful
            response.close()

            Logger.log(TAG, "deleteFile: ${if (success) "OK" else "FAILED (HTTP ${response.code})"} for path=$path")
            success
        } catch (e: Exception) {
            Logger.log(TAG, "deleteFile error for $path: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // ПЕРЕИМЕНОВАНИЕ (WebDAV MOVE)
    // ============================================================

    /**
    Переименовывает файл или папку через WebDAV MOVE.
    @param oldPath старый абсолютный путь, например "/FileManager/old_name.txt".
    @param newName новое имя (без пути), например "new_name.txt".
    @return true при успехе, false при ошибке.
    */
    suspend fun renameFile(oldPath: String, newName: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "renameFile: no credentials")
                    return@withContext false
                }

            val encodedOldPath = encodeWebDavPath(oldPath)
            val parentPath = oldPath.substringBeforeLast('/')
            val newPath = if (parentPath.isEmpty()) "/$newName" else "$parentPath/$newName"
            val encodedNewPath = encodeWebDavPath(newPath)

            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedOldPath"
            val destination = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedNewPath"
            Logger.log(TAG, "renameFile: url=$url, destination=$destination")

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .header("Destination", destination)
                .header("Overwrite", "F")
                .method("MOVE", null)
                .build()

            val response = client.newCall(request).execute()
            val success = response.isSuccessful
            response.close()

            Logger.log(TAG, "renameFile: ${if (success) "OK" else "FAILED (HTTP ${response.code})"} for $oldPath → $newName")
            success
        } catch (e: Exception) {
            Logger.log(TAG, "renameFile error for $oldPath → $newName: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // 🆕 v24.1.17: ПЕРЕМЕЩЕНИЕ ПАПКИ (WebDAV MOVE)
    // ============================================================

    /**
    🆕 v24.1.17 (08.12.2026): перемещает папку в другую директорию через WebDAV MOVE.
    В отличие от renameFile() (который меняет только имя в той же папке),
    этот метод меняет родительскую директорию.
    @param sourcePath полный путь исходной папки, например "/FileManager/Старая_папка".
    @param targetParentPath полный путь целевой родительской папки, например "/FileManager/Документы".
    @return true при успехе, false при ошибке.
    */
    suspend fun moveFolder(sourcePath: String, targetParentPath: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "moveFolder: no credentials")
                    return@withContext false
                }

            // Извлекаем имя папки из sourcePath
            val folderName = sourcePath.substringAfterLast('/')
            if (folderName.isEmpty()) {
                Logger.log(TAG, "moveFolder: cannot extract folder name from $sourcePath")
                return@withContext false
            }

            // Формируем новый путь: targetParentPath + "/" + folderName
            val newPath = if (targetParentPath.endsWith("/")) {
                "$targetParentPath$folderName"
            } else {
                "$targetParentPath/$folderName"
            }

            val encodedOldPath = encodeWebDavPath(sourcePath)
            val encodedNewPath = encodeWebDavPath(newPath)

            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedOldPath"
            val destination = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedNewPath"
            Logger.log(TAG, "moveFolder: url=$url, destination=$destination")

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .header("Destination", destination)
                .header("Overwrite", "F")
                .method("MOVE", null)
                .build()

            val response = client.newCall(request).execute()
            val success = response.isSuccessful
            response.close()

            Logger.log(TAG, "moveFolder: ${if (success) "OK" else "FAILED (HTTP ${response.code})"} for $sourcePath → $newPath")
            success
        } catch (e: Exception) {
            Logger.log(TAG, "moveFolder error for $sourcePath → $targetParentPath: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ
    // ============================================================

    /**
    Кодирует путь для WebDAV (URL-encoding сегментов).
    */
    private fun encodeWebDavPath(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        val segments = normalized.split("/").filter { it.isNotEmpty() }
        val encodedSegments = segments.map { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return "/" + encodedSegments.joinToString("/")
    }
}
