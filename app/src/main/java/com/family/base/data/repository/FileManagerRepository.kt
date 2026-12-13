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
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 🆕 v23.4.9: репозиторий файлового менеджера.
 * Работает с локальным WebDAV-сервером (Rclone на ПК через ZeroTier).
 *
 * Отвечает за:
 * - Создание системной папки «📁 Файловый менеджер» в локальной БД (Room).
 * - Листинг папки через WebDAV PROPFIND (всё сразу, без пагинации).
 * - Скачивание файла с ПК потоком (без памяти).
 * - ЗАГРУЗКУ файла на ПК потоком (PUT) — 🆕 v24.2.9.
 * - Создание папок на ПК (MKCOL) — в том числе цепочкой — 🆕 v24.2.9.
 * - Удаление, переименование.
 *
 * Корневой путь на WebDAV: "/FileManager"
 * (Rclone маппит E:\BAZA-Sync как корень).
 *
 * 🆕 v24.2.9: личные папки (AppUser.privateItemNames → PAPA видит только Алексей),
 * 404 = пустая папка, normalizeHref для сравнения путей, пароль из TokenStorage.
 *
 * 🆕 v24.2.9-copy: КОПИРОВАНИЕ ТЕЛЕФОН → ПК.
 *  - uploadFile() — потоковый PUT с прогрессом (файл читается с диска порциями);
 *  - ensureRemoteFolders() — создаёт все папки по пути (MKCOL посегментно),
 *    чтобы копирование папки целиком не падало на несуществующих каталогах.
 */
class FileManagerRepository(
    private val db: AppDatabase,
    /**
     * 🆕 v24.1.12: хранилище секретов. Необязательное — если не передано,
     * пароль берётся из Config (обратная совместимость со старыми вызовами).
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

        /** Размер буфера при потоковой передаче (64 КБ). */
        private const val STREAM_BUFFER_SIZE = 64 * 1024

        /** Как часто сообщать о прогрессе (512 КБ). */
        private const val PROGRESS_STEP_BYTES = 512L * 1024L
    }

    /** Основной клиент: короткие операции (PROPFIND, DELETE, MOVE, MKCOL, мелкий GET). */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /** Клиент для больших передач: без таймаутов на чтение/запись (файлы идут минутами). */
    private val transferClient: OkHttpClient by lazy {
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
     * Пароль WebDAV.
     * Приоритет: значение из EncryptedSharedPreferences → Config (fallback).
     * В лог пишем только источник, сам пароль — никогда.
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
     * 🆕 v24.1.11: заголовок Basic Auth для плеера/просмотрщика.
     */
    fun getAuthorizationHeader(): String? = getBasicAuthHeader()

    // ============================================================
    // ЛОКАЛЬНАЯ СИСТЕМНАЯ ПАПКА «📁 ФАЙЛОВЫЙ МЕНЕДЖЕР»
    // ============================================================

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

            // 404 — папки нет на ПК (удалена или ещё не создана).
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

    /** Отрезаем схему/хост + Uri.decode + убираем хвостовой слэш. */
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

    private fun extractNameFromHref(href: String): String {
        val cleanHref = normalizeHref(href)
        return cleanHref.substringAfterLast('/')
    }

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
    // ССЫЛКИ И ПАПКИ
    // ============================================================

    /**
     * Полный URL файла на WebDAV. null — если креды не заданы.
     */
    fun buildFileUrl(path: String): String? {
        if (getBasicAuthHeader() == null) {
            Logger.log(TAG, "buildFileUrl: credentials not set")
            return null
        }
        val encodedPath = encodeWebDavPath(path)
        return "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"
    }

    /**
     * Создаёт папку на WebDAV методом MKCOL.
     * @return true при успехе (201 Created) или если папка уже есть (405).
     */
    suspend fun createFolder(path: String): Boolean = withContext(Dispatchers.IO) {
        mkcol(path)
    }

    /**
     * 🆕 v24.2.9: создаёт все папки по пути (например
     * "/FileManager/Фильмы/2024/Отпуск") — посегментно, сверху вниз.
     * Нужно при копировании папки целиком с телефона на ПК.
     */
    suspend fun ensureRemoteFolders(path: String): Boolean = withContext(Dispatchers.IO) {
        val normalized = if (path.startsWith("/")) path else "/$path"
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return@withContext true

        var current = ""
        for (segment in segments) {
            current = "$current/$segment"
            if (!mkcol(current)) {
                Logger.log(TAG, "ensureRemoteFolders: не удалось создать '$current'")
                return@withContext false
            }
        }
        Logger.log(TAG, "ensureRemoteFolders: готово $normalized")
        return@withContext true
    }

    /** Внутренний MKCOL: 201 — создано, 405 — уже есть, остальное — ошибка. */
    private fun mkcol(path: String): Boolean {
        return try {
            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "mkcol: no credentials")
                    return false
                }

            val encodedPath = encodeWebDavPath(path)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath/"

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .method("MKCOL", null)
                .build()

            val response = client.newCall(request).execute()
            val code = response.code
            response.close()

            val success = code == 201 || code == 405 || code == 200
            if (!success) {
                Logger.log(TAG, "mkcol: FAILED (HTTP $code) for $path")
            }
            success
        } catch (e: Exception) {
            Logger.log(TAG, "mkcol error for $path: ${e.message}", e)
            false
        }
    }

    // ============================================================
    // СКАЧИВАНИЕ С ПК (потоком)
    // ============================================================

    /**
     * Скачивание ПОТОКОМ в файл, без ByteArray.
     *
     * @param onProgress вызывается в фоновом потоке: (скачано, всего).
     * @return true при успехе. При ошибке недокачанный файл удаляется.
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

            val resp = transferClient.newCall(request).execute()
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

            val totalBytes = body.contentLength()
            var downloadedBytes = 0L
            var lastReported = 0L

            body.byteStream().use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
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

            onProgress(downloadedBytes, totalBytes)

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
    // 🆕 v24.2.9: ЗАГРУЗКА НА ПК (PUT, потоком)
    // ============================================================

    /**
     * 🆕 v24.2.9: загружает локальный файл на ПК методом PUT.
     * Тело запроса читается с диска порциями — память не растёт,
     * файл на 1.5 ГБ безопасен.
     *
     * @param localFile файл на телефоне.
     * @param remotePath путь на ПК (например "/FileManager/Фильмы/клип.mp4").
     * @param onProgress вызывается в фоновом потоке: (отправлено, всего).
     * @return true при успехе (200/201/204).
     */
    suspend fun uploadFile(
        localFile: File,
        remotePath: String,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!localFile.exists() || localFile.length() == 0L) {
                Logger.log(TAG, "uploadFile: файл пуст или не существует ${localFile.absolutePath}")
                return@withContext false
            }

            val auth = getBasicAuthHeader()
                ?: run {
                    Logger.log(TAG, "uploadFile: no credentials")
                    return@withContext false
                }

            val encodedPath = encodeWebDavPath(remotePath)
            val url = "${Config.LOCAL_WEBDAV_URL.trimEnd('/')}$encodedPath"

            val totalBytes = localFile.length()
            val mime = guessMimeType(localFile.name)
            val body = progressRequestBody(localFile, mime, onProgress)

            Logger.log(
                TAG,
                "uploadFile: PUT ${localFile.name} (${totalBytes / 1024} КБ) → $url"
            )

            val request = Request.Builder()
                .url(url)
                .header("Authorization", auth)
                .put(body)
                .build()

            val response = transferClient.newCall(request).execute()
            val code = response.code
            response.close()

            val success = code == 200 || code == 201 || code == 204
            Logger.log(
                TAG,
                "uploadFile: ${if (success) "OK" else "FAILED"} (HTTP $code) for $remotePath"
            )
            success
        } catch (e: Exception) {
            Logger.log(TAG, "uploadFile error for $remotePath: ${e.message}", e)
            false
        }
    }

    /** Тело запроса с прогрессом: читаем файл кусками и пишем в сокет. */
    private fun progressRequestBody(
        file: File,
        mediaType: MediaType?,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit
    ): RequestBody {
        return object : RequestBody() {
            override fun contentType(): MediaType? = mediaType

            override fun contentLength(): Long = file.length()

            override fun writeTo(sink: BufferedSink) {
                val total = file.length()
                var uploaded = 0L
                var lastReported = 0L

                FileInputStream(file).use { input ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        sink.write(buffer, 0, read)
                        uploaded += read

                        if (uploaded - lastReported >= PROGRESS_STEP_BYTES) {
                            lastReported = uploaded
                            onProgress(uploaded, total)
                        }
                    }
                }
                onProgress(uploaded, total)
            }
        }
    }

    private fun guessMimeType(fileName: String): MediaType {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        val type = when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "bmp" -> "image/bmp"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
        return type.toMediaType()
    }

    // ============================================================
    // УДАЛЕНИЕ И ПЕРЕИМЕНОВАНИЕ
    // ============================================================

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
    // ВСПОМОГАТЕЛЬНЫЕ
    // ============================================================

    /** Кодирует путь для WebDAV (URL-encoding сегментов). */
    private fun encodeWebDavPath(path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        val segments = normalized.split("/").filter { it.isNotEmpty() }
        val encodedSegments = segments.map { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return "/" + encodedSegments.joinToString("/")
    }
}
