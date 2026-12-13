package com.family.base.server

import android.net.Uri
import android.util.Base64
import com.family.base.Config
import com.family.base.util.Logger
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLConnection
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 🆕 v24.2.9: WebDAV-сервер на телефоне для папки /Pictures.
 *
 * Зачем: ПК должен видеть галерею телефона «вживую», без синхронизации.
 * Android сам файлы по сети не отдаёт, поэтому поднимаем маленький сервер
 * (NanoHTTPD) и монтируем его на ПК через `rclone mount`.
 *
 * Что умеет:
 *  - OPTIONS            — объявляет WebDAV (DAV: 1,2)
 *  - PROPFIND (0/1)     — листинг папки в XML (rclone без него не работает)
 *  - GET / HEAD         — отдача файла потоком, с поддержкой Range (перемотка)
 *  - PUT                — загрузка файла с ПК потоком (без памяти)
 *  - DELETE             — удаление файла/папки
 *  - MKCOL              — создание папки
 *  - MOVE               — переименование/перемещение
 *
 * Доступ: Basic Auth. Логин и пароль берутся из Config
 * (LOCAL_WEBDAV_USER / LOCAL_WEBDAV_PASSWORD) — один пароль для всех.
 *
 * Корень: /storage/emulated/0/Pictures. Выход за пределы корня запрещён
 * (проверка canonicalPath), попытки вида `../` отсекаются.
 *
 * ⚠️ ВНИМАНИЕ: доступ на запись включён по решению владельца.
 * Удаление файла с ПК удаляет его на телефоне навсегда (корзины в WebDAV нет).
 *
 * Сервер ничего не запускает сам: старт/стоп — снаружи (сервис, тумблер).
 *
 * 🆕 v24.2.9-fix1: 207 Multi-Status берётся из NanoHTTPD
 * (в этой библиотеке IStatus.getDescription() возвращает строку ВМЕСТЕ
 * с кодом, а send() пишет "HTTP/1.1 " + description).
 *
 * 🆕 v24.2.9-fix2: ВЫЧИТЫВАЕМ ТЕЛО ЗАПРОСА (кроме PUT).
 * PROPFIND от rclone приходит с XML-телом. Если его не прочитать,
 * остаток XML остаётся в сокете и при keep-alive разбирается как
 * следующий запрос: "BAD REQUEST: Syntax error. HTTP verb <?xml unhandled".
 * Из-за этого ломалось копирование файлов на телефон (mkParentDir).
 */
class GalleryWebDavServer(port: Int = PORT) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "GalleryWebDavServer"

        /** Порт сервера. Специально не 8080 — там сервер BAZA на ПК. */
        const val PORT = 8090

        /** Что расшариваем. */
        const val ROOT_DIR = "/storage/emulated/0/Pictures"

        private const val XML_HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"

        /** Проверка, что папка вообще существует (для UI/сервиса). */
        fun rootExists(): Boolean = File(ROOT_DIR).isDirectory
    }

    // ============================================================
    // ТОЧКА ВХОДА
    // ============================================================

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val method = session.method?.name?.uppercase(Locale.US) ?: "GET"
        val rawUri = (session.uri ?: "/").substringBefore('?')

        val response: NanoHTTPD.Response = try {
            // 🆕 fix2: без этого keep-alive ломается на PROPFIND.
            consumeRequestBody(session, method)

            if (!isAuthorized(session)) {
                unauthorized()
            } else {
                when (method) {
                    "OPTIONS" -> handleOptions()
                    "PROPFIND" -> handlePropfind(session, rawUri)
                    "GET", "HEAD" -> handleGet(session, rawUri)
                    "PUT" -> handlePut(session, rawUri)
                    "DELETE" -> handleDelete(rawUri)
                    "MKCOL" -> handleMkcol(rawUri)
                    "MOVE" -> handleMove(session, rawUri)
                    else -> simple(
                        NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED,
                        "Метод не поддерживается: $method"
                    )
                }
            }
        } catch (e: Exception) {
            Logger.log(TAG, "$method $rawUri → ИСКЛЮЧЕНИЕ: ${e.message}", e)
            simple(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Ошибка сервера")
        }

        Logger.log(TAG, "$method $rawUri → ${response.status.requestStatus}")
        return response
    }

    /**
     * 🆕 fix2: вычитывает тело запроса, чтобы оно не «протекало»
     * в следующий запрос при keep-alive.
     *
     * PUT НЕ трогаем: там тело — это сам файл, его читает handlePut
     * потоком (без буферизации в памяти).
     */
    private fun consumeRequestBody(session: NanoHTTPD.IHTTPSession, method: String) {
        if (method == "PUT") return

        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (length <= 0L) return

        try {
            val buffer = ByteArray(8 * 1024)
            var remaining = length
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = session.inputStream.read(buffer, 0, toRead)
                if (read <= 0) break
                remaining -= read
            }
        } catch (e: Exception) {
            Logger.log(TAG, "consumeRequestBody($method) error: ${e.message}")
        }
    }

    // ============================================================
    // АВТОРИЗАЦИЯ
    // ============================================================

    private fun isAuthorized(session: NanoHTTPD.IHTTPSession): Boolean {
        val header = session.headers["authorization"] ?: return false
        val expected = try {
            val credentials = "${Config.LOCAL_WEBDAV_USER}:${Config.LOCAL_WEBDAV_PASSWORD}"
            "Basic " + Base64.encodeToString(credentials.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Logger.log(TAG, "isAuthorized: cannot build credentials: ${e.message}")
            return false
        }
        return header.trim() == expected
    }

    private fun unauthorized(): NanoHTTPD.Response {
        val response = simple(NanoHTTPD.Response.Status.UNAUTHORIZED, "Требуется авторизация")
        response.addHeader("WWW-Authenticate", "Basic realm=\"BAZA Gallery\"")
        return response
    }

    // ============================================================
    // OPTIONS
    // ============================================================

    private fun handleOptions(): NanoHTTPD.Response {
        val response = simple(NanoHTTPD.Response.Status.OK, "")
        response.addHeader("DAV", "1,2")
        response.addHeader("Allow", "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE")
        response.addHeader("MS-Author-Via", "DAV")
        return response
    }

    // ============================================================
    // PROPFIND — листинг папки
    // ============================================================

    private fun handlePropfind(
        session: NanoHTTPD.IHTTPSession,
        uri: String
    ): NanoHTTPD.Response {
        val target = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (!target.exists()) {
            return simple(NanoHTTPD.Response.Status.NOT_FOUND, "Не найдено")
        }

        val depth = (session.headers["depth"] ?: "1").trim()
        val entries = mutableListOf<File>()
        entries.add(target)

        if (depth != "0" && target.isDirectory) {
            target.listFiles()
                ?.sortedBy { it.name.lowercase(Locale.US) }
                ?.let { entries.addAll(it) }
        }

        val xml = buildMultiStatus(entries)
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.MULTI_STATUS,
            "application/xml; charset=utf-8",
            xml
        )
    }

    private fun buildMultiStatus(files: List<File>): String {
        val rootPath = File(ROOT_DIR).absolutePath
        val builder = StringBuilder(XML_HEADER)
        builder.append("<D:multistatus xmlns:D=\"DAV:\">")

        for (file in files) {
            val relative = file.absolutePath
                .removePrefix(rootPath)
                .trimStart('/')

            val href = "/" + encodePath(relative) + if (file.isDirectory) "/" else ""

            builder.append("<D:response>")
            builder.append("<D:href>").append(href).append("</D:href>")
            builder.append("<D:propstat><D:prop>")
            builder.append("<D:displayname>")
                .append(escapeXml(file.name))
                .append("</D:displayname>")

            if (file.isDirectory) {
                builder.append("<D:resourcetype><D:collection/></D:resourcetype>")
                builder.append("<D:getcontentlength>0</D:getcontentlength>")
            } else {
                builder.append("<D:resourcetype/>")
                builder.append("<D:getcontentlength>").append(file.length()).append("</D:getcontentlength>")
            }

            builder.append("<D:getlastmodified>")
                .append(httpDate(file.lastModified()))
                .append("</D:getlastmodified>")

            builder.append("</D:prop>")
            builder.append("<D:status>HTTP/1.1 200 OK</D:status>")
            builder.append("</D:propstat>")
            builder.append("</D:response>")
        }

        builder.append("</D:multistatus>")
        return builder.toString()
    }

    // ============================================================
    // GET / HEAD — отдача файла (с Range)
    // ============================================================

    private fun handleGet(
        session: NanoHTTPD.IHTTPSession,
        uri: String
    ): NanoHTTPD.Response {
        val target = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (!target.exists()) {
            return simple(NanoHTTPD.Response.Status.NOT_FOUND, "Не найдено")
        }
        if (target.isDirectory) {
            return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Это папка")
        }

        val total = target.length()
        val mime = mimeTypeOf(target.name)
        val rangeHeader = session.headers["range"]

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
            val parts = spec.split('-', limit = 2)
            var start = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
            var end = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: (total - 1)

            if (start >= total || start > end || total == 0L) {
                val response = simple(
                    NanoHTTPD.Response.Status.RANGE_NOT_SATISFIABLE,
                    "Диапазон недоступен"
                )
                response.addHeader("Content-Range", "bytes */$total")
                return response
            }
            if (end >= total) end = total - 1

            val length = end - start + 1
            val stream = FileInputStream(target).apply { skipFully(start) }

            val response = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.PARTIAL_CONTENT,
                mime,
                stream,
                length
            )
            response.addHeader("Accept-Ranges", "bytes")
            response.addHeader("Content-Range", "bytes $start-$end/$total")
            return response
        }

        val stream = FileInputStream(target)
        val response = NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            mime,
            stream,
            total
        )
        response.addHeader("Accept-Ranges", "bytes")
        return response
    }

    // ============================================================
    // PUT — загрузка файла с ПК (потоком, без буферизации в памяти)
    // ============================================================

    private fun handlePut(
        session: NanoHTTPD.IHTTPSession,
        uri: String
    ): NanoHTTPD.Response {
        val target = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (target.isDirectory) {
            return simple(NanoHTTPD.Response.Status.CONFLICT, "Это папка")
        }

        val parent = target.parentFile
        if (parent == null || !parent.exists()) {
            return simple(NanoHTTPD.Response.Status.CONFLICT, "Родительской папки нет")
        }

        val existed = target.exists()
        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L

        try {
            FileOutputStream(target).use { output ->
                copyLimited(session.inputStream, output, contentLength)
                output.flush()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "PUT error for ${target.name}: ${e.message}", e)
            return simple(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Не удалось записать файл")
        }

        return if (existed) {
            simple(NanoHTTPD.Response.Status.NO_CONTENT, "")
        } else {
            simple(NanoHTTPD.Response.Status.CREATED, "")
        }
    }

    // ============================================================
    // DELETE
    // ============================================================

    private fun handleDelete(uri: String): NanoHTTPD.Response {
        val target = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (!target.exists()) {
            return simple(NanoHTTPD.Response.Status.NOT_FOUND, "Не найдено")
        }
        if (target.absolutePath == File(ROOT_DIR).absolutePath) {
            return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Нельзя удалить корневую папку")
        }

        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()

        return if (deleted) {
            simple(NanoHTTPD.Response.Status.NO_CONTENT, "")
        } else {
            simple(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Не удалось удалить")
        }
    }

    // ============================================================
    // MKCOL — создание папки
    // ============================================================

    private fun handleMkcol(uri: String): NanoHTTPD.Response {
        val target = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (target.exists()) {
            return simple(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "Уже существует")
        }

        val parent = target.parentFile
        if (parent == null || !parent.exists()) {
            return simple(NanoHTTPD.Response.Status.CONFLICT, "Родительской папки нет")
        }

        return if (target.mkdirs()) {
            simple(NanoHTTPD.Response.Status.CREATED, "")
        } else {
            simple(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Не удалось создать папку")
        }
    }

    // ============================================================
    // MOVE — переименование / перемещение
    // ============================================================

    private fun handleMove(
        session: NanoHTTPD.IHTTPSession,
        uri: String
    ): NanoHTTPD.Response {
        val source = resolve(uri)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        if (!source.exists()) {
            return simple(NanoHTTPD.Response.Status.NOT_FOUND, "Источник не найден")
        }

        val destinationHeader = session.headers["destination"]
            ?: return simple(NanoHTTPD.Response.Status.BAD_REQUEST, "Нет заголовка Destination")

        val destinationPath = pathFromDestination(destinationHeader)
            ?: return simple(NanoHTTPD.Response.Status.BAD_REQUEST, "Некорректный Destination")

        val destination = resolve(destinationPath)
            ?: return simple(NanoHTTPD.Response.Status.FORBIDDEN, "Выход за пределы папки запрещён")

        val overwrite = (session.headers["overwrite"] ?: "T").uppercase(Locale.US) == "T"

        if (destination.exists()) {
            if (!overwrite) {
                return simple(NanoHTTPD.Response.Status.PRECONDITION_FAILED, "Цель уже существует")
            }
            if (destination.isDirectory) destination.deleteRecursively() else destination.delete()
        }

        destination.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }

        return if (source.renameTo(destination)) {
            simple(NanoHTTPD.Response.Status.CREATED, "")
        } else {
            simple(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Не удалось переместить")
        }
    }

    /**
     * Из "http://host:8090/Camera/IMG.jpg" делает "/Camera/IMG.jpg".
     */
    private fun pathFromDestination(header: String): String? {
        var path = header.trim()
        val schemeIndex = path.indexOf("://")
        if (schemeIndex >= 0) {
            val afterScheme = path.substring(schemeIndex + 3)
            val slashIndex = afterScheme.indexOf('/')
            path = if (slashIndex >= 0) afterScheme.substring(slashIndex) else "/"
        }
        return path.ifEmpty { null }
    }

    // ============================================================
    // ПУТИ И ФАЙЛЫ
    // ============================================================

    /**
     * Превращает URI запроса в File внутри ROOT_DIR.
     * Возвращает null, если путь выходит за пределы корня.
     */
    private fun resolve(uri: String): File? {
        val decoded = if (uri.contains('%')) {
            try {
                Uri.decode(uri)
            } catch (e: Exception) {
                uri
            }
        } else {
            uri
        }

        val relative = decoded.trimStart('/')
        val root = File(ROOT_DIR)
        val target = File(root, relative)

        return try {
            val rootPath = root.canonicalPath
            val targetPath = target.canonicalPath
            if (targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
                target
            } else {
                Logger.log(TAG, "resolve: попытка выхода за корень: '$decoded'")
                null
            }
        } catch (e: Exception) {
            Logger.log(TAG, "resolve error for '$decoded': ${e.message}")
            null
        }
    }

    /** Копирует не больше contentLength байт (-1 = до конца). */
    private fun copyLimited(input: InputStream, output: OutputStream, contentLength: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = contentLength
        while (true) {
            val maxRead = if (remaining > 0) minOf(buffer.size.toLong(), remaining).toInt() else buffer.size
            val read = input.read(buffer, 0, maxRead)
            if (read <= 0) break
            output.write(buffer, 0, read)
            if (remaining > 0) {
                remaining -= read
                if (remaining <= 0L) break
            }
        }
    }

    /** Пропустить ровно N байт (FileInputStream.skip не гарантирует полноту). */
    private fun FileInputStream.skipFully(bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped <= 0) break
            remaining -= skipped
        }
    }

    // ============================================================
    // ВСПОМОГАТЕЛЬНОЕ
    // ============================================================

    private fun simple(status: NanoHTTPD.Response.IStatus, message: String): NanoHTTPD.Response {
        return NanoHTTPD.newFixedLengthResponse(status, "text/plain; charset=utf-8", message)
    }

    /** Кодирует путь посегментно: пробел → %20, кириллица → %D0%... */
    private fun encodePath(path: String): String {
        if (path.isEmpty()) return ""
        return path.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
    }

    private fun escapeXml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun httpDate(millis: Long): String {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        return format.format(Date(if (millis > 0) millis else System.currentTimeMillis()))
    }

    private fun mimeTypeOf(fileName: String): String {
        val guessed = URLConnection.guessContentTypeFromName(fileName)
        if (!guessed.isNullOrBlank()) return guessed

        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "3gp" -> "video/3gpp"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            else -> "application/octet-stream"
        }
    }
}
