package com.family.base.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.family.base.BaseApplication
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.model.FileManagerItem
import com.family.base.data.repository.FileManagerRepository
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
🆕 v23.4.9: ViewModel экрана файлового менеджера.
Один экземпляр на один экран FileManagerActivity.
При переходе в подпапку создаётся НОВАЯ Activity → новый ViewModel.
Состояние:
items: список элементов (папки + файлы)
isLoading: идёт загрузка списка
error: текст ошибки
currentPath: текущий путь на WebDAV
isVpnConnected: есть ли VPN-подключение
🆕 v24.1.11 (04.12.2026): потоковое видео + скачивание потоком.
🆕 v24.1.12 (04.12.2026) — закрытие техдолгов:
В репозиторий передаётся TokenStorage → пароль WebDAV берётся из
защищённого хранилища, Config остаётся fallback'ом.
«Скачать» выполняется в BaseApplication.applicationScope: ушёл
с экрана — загрузка НЕ обрывается (раньше умирала с Activity).
prepareFileForOpen() — открытие не-видео файла с прогрессом,
через ViewModel (в Activity больше нет своего репозитория).
cleanupCache() — кэш чистится: старше 3 дней или сверх 1 ГБ.
createFolder() — создание папки на ПК (WebDAV MKCOL).
🆕 v24.1.17 (08.12.2026):
listFoldersOnly() — список только папок (для диалога выбора цели).
moveFolder() — перемещение папки на ПК (WebDAV MOVE).
downloadFolderStreaming() — рекурсивное скачивание папки с прогрессом
(файлы + байты), суффиксы _1/_2 при конфликте имён.
*/
class FileManagerViewModel(application: Application) : AndroidViewModel(application) {

    private val TAG = "FileManagerViewModel"

    private val db = AppDatabase.getInstance(application)

    /**
    🆕 v23.4.9 (03.12.2026): хранилище профиля и секретов.
    getCurrentUser() — «кто смотрит» (фильтр личных папок);
    getWebDavPassword() — пароль WebDAV (🆕 v24.1.12).
    ⚠️ НЕ getUserDisplayName() — это имя Яндекс OAuth, к AppUser не относится.
    */
    private val tokenStorage = TokenStorage(application)

    /** 🆕 v24.1.12: репозиторий получает хранилище секретов. */
    private val repository = FileManagerRepository(db, tokenStorage)

    /**
    🆕 v24.1.17: файл, который нужно скачать при обходе папки.
    @param remotePath полный путь на WebDAV.
    @param relativePath путь относительно корня скачиваемой папки.
    @param sizeBytes размер из PROPFIND (0, если сервер не прислал).
    */
    private data class PendingFile(
        val remotePath: String,
        val relativePath: String,
        val sizeBytes: Long
    )

    // ============================================================
    // СОСТОЯНИЕ
    // ============================================================

    private val _items = MutableLiveData<List<FileManagerItem>>(emptyList())
    val items: LiveData<List<FileManagerItem>> = _items

    private val _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    private val _error = MutableLiveData<String?>(null)
    val error: LiveData<String?> = _error

    private val _currentPath = MutableLiveData(FileManagerRepository.ROOT_PATH)
    val currentPath: LiveData<String> = _currentPath

    private val _isVpnConnected = MutableLiveData(false)
    val isVpnConnected: LiveData<Boolean> = _isVpnConnected

    /** Защита от параллельных загрузок списка. */
    private var loadingInProgress: Boolean = false

    /**
    🆕 v23.4.9 (03.12.2026): текущий пользователь приложения.
    Читаем на каждый вызов — профиль может смениться между экранами.
    null → личные папки не показываются (безопасный дефолт).
    */
    private val currentUserName: String?
        get() = try {
            tokenStorage.getCurrentUser()
        } catch (e: Exception) {
            Logger.log(TAG, "currentUserName error: ${e.message}")
            null
        }

    companion object {
        /** 🆕 v24.1.12: подпапка кэша внутри cacheDir. */
        private const val CACHE_SUBDIR = "file_manager"

        /** 🆕 v24.1.12: файлы старше этого срока удаляются из кэша. */
        private const val CACHE_MAX_AGE_DAYS = 3L

        /** 🆕 v24.1.12: общий лимит кэша — 1 ГБ. */
        private const val CACHE_MAX_BYTES = 1024L * 1024L * 1024L

        /**
         * 🆕 v24.1.12: флаг загрузки — статический, чтобы пережил
         * пересоздание ViewModel (загрузка теперь идёт в applicationScope).
         */
        @Volatile
        private var downloadInProgress: Boolean = false

        /** 🆕 v24.1.17: флаг скачивания папки — статический. */
        @Volatile
        private var folderDownloadInProgress: Boolean = false
    }

    // ============================================================
    // ИНИЦИАЛИЗАЦИЯ
    // ============================================================

    init {
        checkVpnConnectionAndLoad()
    }

    /**
    Проверяет наличие VPN-подключения (ZeroTier) и, если оно есть, загружает данные.
    Если VPN нет — устанавливает ошибку.
    */
    private fun checkVpnConnectionAndLoad() {
        viewModelScope.launch {
            val connected = withContext(Dispatchers.IO) {
                isVpnActive()
            }
            _isVpnConnected.value = connected
            Logger.log(TAG, "checkVpnConnectionAndLoad: connected=$connected")

            if (connected) {
                loadAll()
            } else {
                _error.value = "Нет подключения к ПК. Подключите ZeroTier."
            }
        }
    }

    /**
    Проверяет, есть ли активное VPN-подключение.
    */
    private fun isVpnActive(): Boolean {
        return try {
            val context = getApplication<Application>().applicationContext
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = connectivityManager.activeNetwork ?: return false
                val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } else {
                @Suppress("DEPRECATION")
                val networkInfo = connectivityManager.activeNetworkInfo
                networkInfo?.type == java.net.Proxy.Type.SOCKS.ordinal
            }
        } catch (e: Exception) {
            Logger.log(TAG, "isVpnActive error: ${e.message}")
            false
        }
    }

    // ============================================================
    // ОТКРЫТИЕ ПАПКИ
    // ============================================================

    /**
    Открыть папку. Вызывается из onCreate Activity.
    @param path абсолютный путь на WebDAV, например "/FileManager".
            Если пусто — берём корень из FileManagerRepository.ROOT_PATH.
    */
    fun openFolder(path: String) {
        val targetPath = path.ifEmpty { FileManagerRepository.ROOT_PATH }
        if (_currentPath.value == targetPath && _items.value?.isNotEmpty() == true) {
            Logger.log(TAG, "openFolder: already on $targetPath, skip")
            return
        }
        Logger.log(TAG, "openFolder: $targetPath")
        _currentPath.value = targetPath
        _items.value = emptyList()
        _error.value = null
        checkVpnConnectionAndLoad()
    }

    // ============================================================
    // ЗАГРУЗКА ВСЕГО СПИСКА (БЕЗ ПАГИНАЦИИ)
    // ============================================================

    private fun loadAll() {
        if (loadingInProgress) {
            Logger.log(TAG, "loadAll: already loading, skip")
            return
        }
        val path = _currentPath.value ?: return

        // Дополнительная защита: если VPN отвалился прямо во время навигации
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "loadAll: VPN not connected, showing error")
            _error.value = "Нет подключения к ПК. Подключите ZeroTier."
            return
        }

        loadingInProgress = true
        _isLoading.value = true
        _error.value = null

        viewModelScope.launch {
            Logger.log(TAG, "loadAll: path=$path")
            // 🆕 v23.4.9 (03.12.2026): передаём, кто смотрит — репозиторий
            // отфильтрует личные папки (PAPA видит только Алексей).
            val result = repository.listAll(path, currentUserName)
            loadingInProgress = false
            _isLoading.value = false

            result.fold(
                onSuccess = { items ->
                    _items.value = items
                    Logger.log(TAG, "loadAll OK: ${items.size} items")
                },
                onFailure = { e ->
                    val msg = e.message ?: "Не удалось загрузить файлы"
                    _error.value = msg
                    Logger.log(TAG, "loadAll FAILED: $msg", e)
                }
            )
        }
    }

    // ============================================================
    // ПОВТОР И ОБНОВЛЕНИЕ
    // ============================================================

    /**
    Повторить загрузку после ошибки.
    */
    fun retry() {
        Logger.log(TAG, "retry: currentPath=${_currentPath.value}")
        _error.value = null
        checkVpnConnectionAndLoad()
    }

    /**
    Принудительное обновление (pull-to-refresh).
    */
    fun refresh() {
        val path = _currentPath.value ?: return
        Logger.log(TAG, "refresh: path=$path")
        _items.value = emptyList()
        _error.value = null
        checkVpnConnectionAndLoad()
    }

    // ============================================================
    // 🆕 v24.1.12: КЭШ ФАЙЛОВ (открытие не-видео)
    // ============================================================

    /**
    🆕 v24.1.12 (04.12.2026): скачать файл в кэш для открытия другим
    приложением, с колбэком прогресса.
    Раньше это делала Activity своим репозиторием, молча и без прогресса:
    PDF на 100 МБ выглядел как «зависло».
    @param onProgress вызывается в фоновом потоке: (скачано, всего).
    @param onResult вызывается в главном потоке: File — готов, null — ошибка.
    */
    fun prepareFileForOpen(
        item: FileManagerItem,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
        onResult: (File?) -> Unit
    ) {
        if (item.isFolder) {
            Logger.log(TAG, "prepareFileForOpen: '${item.name}' is a folder")
            onResult(null)
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "prepareFileForOpen: VPN not connected")
            onResult(null)
            return
        }

        viewModelScope.launch {
            val target = buildCacheTarget(item.name)
            if (target == null) {
                withContext(Dispatchers.Main) { onResult(null) }
                return@launch
            }

            Logger.log(TAG, "prepareFileForOpen: '${item.name}' → ${target.absolutePath}")

            val ok = repository.downloadFileToFile(
                path = item.path,
                targetFile = target,
                onProgress = { downloaded, total ->
                    try {
                        onProgress?.invoke(downloaded, total)
                    } catch (e: Exception) {
                        Logger.log(TAG, "prepareFileForOpen: progress callback error: ${e.message}")
                    }
                }
            )

            withContext(Dispatchers.Main) {
                onResult(if (ok) target else null)
            }
        }
    }

    /**
    🆕 v24.1.12: файл назначения в кэше — cacheDir/file_manager/<имя>.
    */
    private fun buildCacheTarget(fileName: String): File? {
        return try {
            val ctx = getApplication<Application>()
            val dir = File(ctx.cacheDir, CACHE_SUBDIR)
            if (!dir.exists() && !dir.mkdirs()) {
                Logger.log(TAG, "buildCacheTarget: cannot create ${dir.absolutePath}")
                return null
            }
            File(dir, fileName)
        } catch (e: Exception) {
            Logger.log(TAG, "buildCacheTarget error: ${e.message}", e)
            null
        }
    }

    /**
    🆕 v24.1.12 (04.12.2026): чистка кэша файлового менеджера.
    Удаляет файлы старше 3 дней, затем при необходимости — самые старые,
    пока общий размер не уложится в 1 ГБ.
    Вызывается при открытии экрана, работает в фоне.
    */
    fun cleanupCache() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ctx = getApplication<Application>()
                val dir = File(ctx.cacheDir, CACHE_SUBDIR)
                if (!dir.exists()) {
                    Logger.log(TAG, "cleanupCache: кэша нет")
                    return@launch
                }

                val now = System.currentTimeMillis()
                val maxAgeMs = CACHE_MAX_AGE_DAYS * 24L * 60L * 60L * 1000L
                var deleted = 0
                var freed = 0L

                // 1. По возрасту
                dir.listFiles()?.forEach { file ->
                    if (now - file.lastModified() > maxAgeMs) {
                        val len = file.length()
                        if (file.delete()) {
                            deleted++
                            freed += len
                        }
                    }
                }

                // 2. По размеру — от самых старых
                var total = dir.listFiles()?.sumOf { it.length() } ?: 0L
                if (total > CACHE_MAX_BYTES) {
                    val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
                    for (file in files) {
                        if (total <= CACHE_MAX_BYTES) break
                        val len = file.length()
                        if (file.delete()) {
                            total -= len
                            freed += len
                            deleted++
                        }
                    }
                }

                Logger.log(
                    TAG,
                    "cleanupCache: удалено $deleted файлов, " +
                        "освобождено ${freed / (1024 * 1024)} МБ, осталось ${total / (1024 * 1024)} МБ"
                )
            } catch (e: Exception) {
                Logger.log(TAG, "cleanupCache error: ${e.message}", e)
            }
        }
    }

    // ============================================================
    // 🆕 v24.1.12: СОЗДАНИЕ ПАПКИ НА ПК
    // ============================================================

    /**
    🆕 v24.1.12 (04.12.2026): создать папку в текущей (WebDAV MKCOL).
    @param name имя новой папки без пути.
    */
    fun createFolder(name: String, onResult: (Boolean, String?) -> Unit) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            onResult(false, "Имя не может быть пустым")
            return
        }
        if (trimmed.contains('/') || trimmed.contains('\\')) {
            onResult(false, "Имя не может содержать / или \\")
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "createFolder: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }

        val current = _currentPath.value ?: FileManagerRepository.ROOT_PATH
        val newPath = if (current.endsWith("/")) "$current$trimmed" else "$current/$trimmed"
        Logger.log(TAG, "createFolder: '$trimmed' → $newPath")

        viewModelScope.launch {
            val success = repository.createFolder(newPath)

            if (success) {
                Logger.log(TAG, "createFolder OK: $newPath")
                loadAll()
                withContext(Dispatchers.Main) { onResult(true, null) }
            } else {
                Logger.log(TAG, "createFolder FAILED: $newPath")
                withContext(Dispatchers.Main) { onResult(false, "Не удалось создать папку") }
            }
        }
    }

    // ============================================================
    // 🆕 v24.1.11: ИСТОЧНИК ДЛЯ СТРИМИНГА (плеер без скачивания)
    // ============================================================

    /**
    🆕 v24.1.11 (04.12.2026): URL файла для ExoPlayer.
    null — если креды WebDAV не заданы.
    */
    fun getStreamUrl(item: FileManagerItem): String? {
        val url = repository.buildFileUrl(item.path)
        Logger.log(TAG, "getStreamUrl: '${item.name}' → ${if (url == null) "null" else "OK"}")
        return url
    }

    /**
    🆕 v24.1.11 (04.12.2026): заголовок Basic Auth для ExoPlayer.
    */
    fun getAuthHeader(): String? = repository.getAuthorizationHeader()

    // ============================================================
    // СКАЧИВАНИЕ ФАЙЛА
    // ============================================================

    /**
    Скачивание файла в Downloads/BAZA без прогресса — обёртка.
    */
    fun downloadFile(item: FileManagerItem, onResult: (Boolean, String?) -> Unit) {
        downloadFileStreaming(item, null, onResult)
    }

    /**
    🆕 v24.1.11 (04.12.2026): скачивание ПОТОКОМ с прогрессом.
    Файл пишется на диск кусками — память не растёт, 1.6 ГБ безопасно.
    🆕 v24.1.12: загрузка идёт в BaseApplication.applicationScope.
    Ушёл с экрана / повернул телефон — загрузка ПРОДОЛЖАЕТСЯ
    (раньше умирала вместе с Activity: viewModelScope). Колбэки при этом
    могут уже не дойти до UI — это нормально, файл всё равно сохранится.
    @param onProgress в ФОНОВОМ потоке: (скачано, всего). total == -1 — размер неизвестен.
    @param onResult в ГЛАВНОМ потоке: (успех, текст ошибки).
    */
    fun downloadFileStreaming(
        item: FileManagerItem,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (item.isFolder) {
            Logger.log(TAG, "downloadFile: cannot download folder '${item.name}'")
            onResult(false, "Нельзя скачать папку")
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "downloadFile: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }
        if (downloadInProgress) {
            Logger.log(TAG, "downloadFile: already downloading, skip")
            onResult(false, "Уже идёт скачивание")
            return
        }

        val targetFile = buildDownloadsTarget(item.name)
        if (targetFile == null) {
            Logger.log(TAG, "downloadFile: cannot create target for '${item.name}'")
            onResult(false, "Не удалось создать папку Downloads/BAZA")
            return
        }

        downloadInProgress = true

        // 🆕 v24.1.12: applicationScope вместо viewModelScope — загрузка
        // не отменяется при уничтожении Activity.
        BaseApplication.applicationScope.launch {
            Logger.log(TAG, "downloadFile START: '${item.name}' → ${targetFile.absolutePath}")

            val success = repository.downloadFileToFile(
                path = item.path,
                targetFile = targetFile,
                onProgress = { downloaded, total ->
                    try {
                        onProgress?.invoke(downloaded, total)
                    } catch (e: Exception) {
                        Logger.log(TAG, "downloadFile: progress callback error: ${e.message}")
                    }
                }
            )

            downloadInProgress = false

            if (success) {
                scanFile(targetFile)
                Logger.log(TAG, "downloadFile OK: '${item.name}' (${targetFile.length()} bytes)")
            } else {
                Logger.log(TAG, "downloadFile FAILED: '${item.name}'")
            }

            try {
                withContext(Dispatchers.Main) {
                    onResult(success, if (success) null else "Не удалось скачать файл")
                }
            } catch (e: Exception) {
                // Activity уже уничтожена — UI-колбэк не нужен, файл сохранён.
                Logger.log(TAG, "downloadFile: result callback skipped (${e.message})")
            }
        }
    }

    /**
    🆕 v24.1.11: цель для скачивания — Downloads/BAZA/<имя>.
    */
    private fun buildDownloadsTarget(fileName: String): File? {
        return try {
            val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            val bazaDir = File(downloadsDir, "BAZA")
            if (!bazaDir.exists() && !bazaDir.mkdirs()) {
                Logger.log(TAG, "buildDownloadsTarget: cannot create ${bazaDir.absolutePath}")
                return null
            }
            File(bazaDir, fileName)
        } catch (e: Exception) {
            Logger.log(TAG, "buildDownloadsTarget error: ${e.message}", e)
            null
        }
    }

    /**
    🆕 v24.1.11: чтобы файл сразу появился в «Загрузках» и галерее.
    */
    private fun scanFile(file: File) {
        try {
            val context = getApplication<Application>().applicationContext
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                null,
                null
            )
            Logger.log(TAG, "scanFile: OK ${file.absolutePath}")
        } catch (e: Exception) {
            Logger.log(TAG, "scanFile error: ${e.message}", e)
        }
    }

    // ============================================================
    // УДАЛЕНИЕ ФАЙЛА/ПАПКИ
    // ============================================================

    fun deleteFile(item: FileManagerItem, onResult: (Boolean, String?) -> Unit) {
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "deleteFile: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }

        viewModelScope.launch {
            _isLoading.value = true
            val success = repository.deleteFile(item.path)
            _isLoading.value = false

            if (success) {
                Logger.log(TAG, "deleteFile OK: '${item.name}'")
                loadAll()
                onResult(true, null)
            } else {
                Logger.log(TAG, "deleteFile FAILED: '${item.name}'")
                onResult(false, "Не удалось удалить")
            }
        }
    }

    // ============================================================
    // ПЕРЕИМЕНОВАНИЕ
    // ============================================================

    fun renameFile(item: FileManagerItem, newName: String, onResult: (Boolean, String?) -> Unit) {
        if (newName.isBlank()) {
            onResult(false, "Имя не может быть пустым")
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "renameFile: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }

        viewModelScope.launch {
            _isLoading.value = true
            val success = repository.renameFile(item.path, newName)
            _isLoading.value = false

            if (success) {
                Logger.log(TAG, "renameFile OK: '${item.name}' → '$newName'")
                loadAll()
                onResult(true, null)
            } else {
                Logger.log(TAG, "renameFile FAILED: '${item.name}' → '$newName'")
                onResult(false, "Не удалось переименовать")
            }
        }
    }

    // ============================================================
    // 🆕 v24.1.17: СПИСОК ТОЛЬКО ПАПОК (для диалога выбора цели)
    // ============================================================

    /**
    🆕 v24.1.17 (08.12.2026): список только папок на указанном пути.
    Используется в диалоге выбора целевой папки при перемещении.
    @param path абсолютный путь на WebDAV.
    @param onResult в ГЛАВНОМ потоке: список папок или null при ошибке.
    */
    fun listFoldersOnly(
        path: String,
        onResult: (List<FileManagerItem>?) -> Unit
    ) {
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "listFoldersOnly: VPN not connected")
            viewModelScope.launch {
                withContext(Dispatchers.Main) { onResult(null) }
            }
            return
        }

        viewModelScope.launch {
            val result = repository.listFoldersOnly(path, currentUserName)
            result.fold(
                onSuccess = { folders ->
                    Logger.log(TAG, "listFoldersOnly OK: ${folders.size} folders at $path")
                    withContext(Dispatchers.Main) { onResult(folders) }
                },
                onFailure = { e ->
                    Logger.log(TAG, "listFoldersOnly FAILED at $path: ${e.message}", e)
                    withContext(Dispatchers.Main) { onResult(null) }
                }
            )
        }
    }

    // ============================================================
    // 🆕 v24.1.17: ПЕРЕМЕЩЕНИЕ ПАПКИ НА ПК
    // ============================================================

    /**
    🆕 v24.1.17 (08.12.2026): перемещает папку в другую директорию на ПК.
    Защита: нельзя переместить папку в саму себя или в свою вложенную папку
    (иначе WebDAV MOVE зациклится).
    @param item папка, которую перемещаем.
    @param targetParentPath полный путь целевой родительской папки на WebDAV.
    @param onResult в ГЛАВНОМ потоке: (успех, текст ошибки).
    */
    fun moveFolder(
        item: FileManagerItem,
        targetParentPath: String,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (!item.isFolder) {
            Logger.log(TAG, "moveFolder: '${item.name}' is not a folder")
            onResult(false, "Это не папка")
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "moveFolder: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }

        // Защита от перемещения в саму себя или в вложенную папку.
        // Если targetParentPath начинается с item.path + "/" — это вложенная папка.
        // Если targetParentPath == item.path — это сама папка.
        val normalizedSource = item.path.trimEnd('/')
        val normalizedTarget = targetParentPath.trimEnd('/')
        if (normalizedTarget == normalizedSource ||
            normalizedTarget.startsWith("$normalizedSource/")
        ) {
            Logger.log(
                TAG,
                "moveFolder: cannot move folder into itself or nested: $normalizedSource → $normalizedTarget"
            )
            onResult(false, "Нельзя переместить папку в саму себя или в вложенную папку")
            return
        }

        // Нельзя перемещать в ту же родительскую папку — это не операция.
        val currentParent = normalizedSource.substringBeforeLast('/', missingDelimiterValue = "")
        if (normalizedTarget == currentParent) {
            Logger.log(TAG, "moveFolder: target is same parent, skip")
            onResult(false, "Папка уже находится в этой директории")
            return
        }

        Logger.log(TAG, "moveFolder: '${item.name}' from ${item.path} → $targetParentPath")

        viewModelScope.launch {
            _isLoading.value = true
            val success = repository.moveFolder(item.path, targetParentPath)
            _isLoading.value = false

            if (success) {
                Logger.log(TAG, "moveFolder OK: '${item.name}' → $targetParentPath")
                loadAll()
                withContext(Dispatchers.Main) { onResult(true, null) }
            } else {
                Logger.log(TAG, "moveFolder FAILED: '${item.name}'")
                withContext(Dispatchers.Main) { onResult(false, "Не удалось переместить папку") }
            }
        }
    }

    // ============================================================
    // 🆕 v24.1.17: РЕКУРСИВНОЕ СКАЧИВАНИЕ ПАПКИ
    // ============================================================

    /**
    🆕 v24.1.17 (08.12.2026): рекурсивное скачивание папки в Downloads/BAZA/Имя_папки/.
    При конфликте имён добавляет суффикс _1, _2 и т.д.
    Прогресс: (скачано файлов, всего файлов, скачано байт, всего байт).
    Общий размер берётся из PROPFIND (sizeBytes). Если сервер не отдал
    размеры — bytesTotal == 0, и UI покажет только мегабайты без процентов.
    Загрузка идёт в applicationScope — ушёл с экрана, загрузка продолжается.
    @param onProgress в ФОНОВОМ потоке: (filesDone, filesTotal, bytesDone, bytesTotal).
    @param onResult в ГЛАВНОМ потоке: (успех, текст ошибки).
    */
    fun downloadFolderStreaming(
        item: FileManagerItem,
        onProgress: ((filesDone: Int, filesTotal: Int, bytesDone: Long, bytesTotal: Long) -> Unit)?,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (!item.isFolder) {
            Logger.log(TAG, "downloadFolderStreaming: '${item.name}' is not a folder")
            onResult(false, "Это не папка")
            return
        }
        if (_isVpnConnected.value != true) {
            Logger.log(TAG, "downloadFolderStreaming: VPN not connected")
            onResult(false, "Нет подключения к ПК")
            return
        }
        if (folderDownloadInProgress) {
            Logger.log(TAG, "downloadFolderStreaming: already downloading folder, skip")
            onResult(false, "Уже идёт скачивание папки")
            return
        }

        folderDownloadInProgress = true

        BaseApplication.applicationScope.launch {
            try {
                Logger.log(TAG, "downloadFolderStreaming START: '${item.name}'")

                // 1. Собираем все файлы рекурсивно.
                val pendingFiles = mutableListOf<PendingFile>()
                val collectOk = collectFilesRecursive(item.path, "", pendingFiles)

                if (!collectOk) {
                    folderDownloadInProgress = false
                    withContext(Dispatchers.Main) {
                        onResult(false, "Не удалось получить список файлов папки")
                    }
                    return@launch
                }

                if (pendingFiles.isEmpty()) {
                    folderDownloadInProgress = false
                    withContext(Dispatchers.Main) {
                        onResult(false, "В папке нет файлов")
                    }
                    return@launch
                }

                val filesTotal = pendingFiles.size
                // 🆕 v24.1.17-fix: реальный общий размер из PROPFIND (0, если неизвестен).
                val bytesTotal = pendingFiles.sumOf { it.sizeBytes }
                Logger.log(
                    TAG,
                    "downloadFolderStreaming: collected $filesTotal files, " +
                        "${bytesTotal / (1024 * 1024)} МБ"
                )

                // 2. Создаём корневую папку на телефоне с суффиксом при конфликте.
                val rootLocalDir = buildUniqueFolderDir(item.name)
                if (rootLocalDir == null) {
                    folderDownloadInProgress = false
                    withContext(Dispatchers.Main) {
                        onResult(false, "Не удалось создать папку Downloads/BAZA")
                    }
                    return@launch
                }

                // 3. Скачиваем каждый файл.
                var filesDone = 0
                var bytesDone = 0L
                var anyFailed = false

                for (pending in pendingFiles) {
                    val localFile = File(rootLocalDir, pending.relativePath)

                    // 🆕 v24.1.17-fix: без ?.let — continue внутри лямбды запрещён в Kotlin.
                    val parent = localFile.parentFile
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        Logger.log(
                            TAG,
                            "downloadFolderStreaming: cannot create dir ${parent.absolutePath}"
                        )
                        anyFailed = true
                        filesDone++
                        continue
                    }

                    val ok = repository.downloadFileToFile(
                        path = pending.remotePath,
                        targetFile = localFile,
                        onProgress = { downloaded, _ ->
                            // Промежуточный прогресс по байтам текущего файла.
                            // filesDone ещё не увеличен — текущий файл в процессе.
                            try {
                                onProgress?.invoke(
                                    filesDone,
                                    filesTotal,
                                    bytesDone + downloaded,
                                    bytesTotal
                                )
                            } catch (e: Exception) {
                                Logger.log(
                                    TAG,
                                    "downloadFolderStreaming: progress callback error: ${e.message}"
                                )
                            }
                        }
                    )

                    if (ok) {
                        bytesDone += localFile.length()
                        scanFile(localFile)
                    } else {
                        Logger.log(TAG, "downloadFolderStreaming: FAILED ${pending.remotePath}")
                        anyFailed = true
                    }

                    filesDone++
                    try {
                        onProgress?.invoke(filesDone, filesTotal, bytesDone, bytesTotal)
                    } catch (e: Exception) {
                        Logger.log(
                            TAG,
                            "downloadFolderStreaming: progress callback error: ${e.message}"
                        )
                    }
                }

                folderDownloadInProgress = false

                val success = !anyFailed && filesDone == filesTotal
                Logger.log(
                    TAG,
                    "downloadFolderStreaming FINISHED: $filesDone/$filesTotal files, " +
                        "${bytesDone / (1024 * 1024)} МБ, success=$success"
                )

                try {
                    withContext(Dispatchers.Main) {
                        onResult(
                            success,
                            if (success) null else "Не все файлы удалось скачать"
                        )
                    }
                } catch (e: Exception) {
                    Logger.log(
                        TAG,
                        "downloadFolderStreaming: result callback skipped (${e.message})"
                    )
                }
            } catch (e: Exception) {
                Logger.log(TAG, "downloadFolderStreaming error: ${e.message}", e)
                folderDownloadInProgress = false
                try {
                    withContext(Dispatchers.Main) {
                        onResult(false, "Ошибка: ${e.message}")
                    }
                } catch (_: Exception) {
                    // Activity уничтожена
                }
            }
        }
    }

    /**
    🆕 v24.1.17: рекурсивно собирает все файлы папки.
    @param remotePath путь на WebDAV.
    @param relativePath относительный путь от корня скачиваемой папки.
    @param out список, в который добавляются найденные файлы.
    @return true при успехе.
    */
    private suspend fun collectFilesRecursive(
        remotePath: String,
        relativePath: String,
        out: MutableList<PendingFile>
    ): Boolean {
        val result = repository.listAll(remotePath, currentUserName)
        val items = result.getOrNull() ?: return false

        for (child in items) {
            val childRelative = if (relativePath.isEmpty()) {
                child.name
            } else {
                "$relativePath/${child.name}"
            }
            if (child.isFolder) {
                // Рекурсия в подпапку.
                val ok = collectFilesRecursive(child.path, childRelative, out)
                if (!ok) return false
            } else {
                out.add(
                    PendingFile(
                        remotePath = child.path,
                        relativePath = childRelative,
                        sizeBytes = child.sizeBytes ?: 0L
                    )
                )
            }
        }
        return true
    }

    /**
    🆕 v24.1.17: создаёт уникальную папку в Downloads/BAZA/.
    Если папка с таким именем уже есть — добавляет суффикс _1, _2 и т.д.
    */
    private fun buildUniqueFolderDir(folderName: String): File? {
        return try {
            val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            val bazaDir = File(downloadsDir, "BAZA")
            if (!bazaDir.exists() && !bazaDir.mkdirs()) {
                Logger.log(TAG, "buildUniqueFolderDir: cannot create ${bazaDir.absolutePath}")
                return null
            }

            var candidate = File(bazaDir, folderName)
            var suffix = 1
            while (candidate.exists()) {
                candidate = File(bazaDir, "${folderName}_$suffix")
                suffix++
                if (suffix > 1000) {
                    // Защита от бесконечного цикла.
                    Logger.log(TAG, "buildUniqueFolderDir: too many conflicts for '$folderName'")
                    return null
                }
            }

            if (!candidate.mkdirs()) {
                Logger.log(TAG, "buildUniqueFolderDir: cannot create ${candidate.absolutePath}")
                return null
            }

            Logger.log(TAG, "buildUniqueFolderDir: created ${candidate.absolutePath}")
            candidate
        } catch (e: Exception) {
            Logger.log(TAG, "buildUniqueFolderDir error: ${e.message}", e)
            null
        }
    }
}
