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
import com.family.base.data.repository.LocalGalleryRepository
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 🆕 v23.4.9: ViewModel экрана файлового менеджера.
 *
 * Два источника:
 *  - ПК через WebDAV ([FileManagerRepository]) — папки и файлы на компьютере;
 *  - локальная галерея телефона ([LocalGalleryRepository]) — папка /Pictures.
 * Переключение: [openFolder] (ПК) и [openLocalFolder] (телефон).
 *
 * Состояние: items, isLoading, error, currentPath, isVpnConnected, isLocalMode.
 *
 * 🆕 v24.2.9: КОПИРОВАНИЕ В ОБЕ СТОРОНЫ.
 *  - buildLocalToPcPlan() / buildPcToLocalPlan() — собирают план (что куда);
 *  - countConflicts() — сколько файлов уже есть в месте назначения;
 *  - executeCopyPlan() — выполняет план с прогрессом, работает в
 *    BaseApplication.applicationScope (не обрывается при уходе с экрана).
 *  Папки копируются целиком, с сохранением структуры.
 */
class FileManagerViewModel(application: Application) : AndroidViewModel(application) {

    private val TAG = "FileManagerViewModel"
    private val db = AppDatabase.getInstance(application)

    /** Хранилище профиля и пароля WebDAV. */
    private val tokenStorage = TokenStorage(application)

    private val repository = FileManagerRepository(db, tokenStorage)

    /** 🆕 v24.2.9: локальная галерея телефона. */
    private val localRepository = LocalGalleryRepository()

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

    /** 🆕 v24.2.9: сейчас показываем телефон, а не ПК. */
    private val _isLocalMode = MutableLiveData(false)
    val isLocalMode: LiveData<Boolean> = _isLocalMode

    private var loadingInProgress: Boolean = false
    private var downloadInProgress: Boolean = false

    private val currentUserName: String?
        get() = try {
            tokenStorage.getCurrentUser()
        } catch (e: Exception) {
            Logger.log(TAG, "currentUserName error: ${e.message}")
            null
        }

    companion object {
        private const val CACHE_SUBDIR = "file_manager"
        private const val CACHE_MAX_AGE_DAYS = 3L
        private const val CACHE_MAX_BYTES = 1024L * 1024L * 1024L

        @Volatile
        private var downloadInProgressStatic: Boolean = false
    }

    // ============================================================
    // НАПРАВЛЕНИЕ И ПЛАН КОПИРОВАНИЯ
    // ============================================================

    enum class CopyDirection { LOCAL_TO_PC, PC_TO_LOCAL }

    data class CopyEntry(
        /** Путь на телефоне: источник для LOCAL_TO_PC, назначение для PC_TO_LOCAL. */
        val localPath: String,
        /** Путь на ПК: назначение для LOCAL_TO_PC, источник для PC_TO_LOCAL. */
        val remotePath: String,
        val sizeBytes: Long
    )

    data class CopyPlan(
        val direction: CopyDirection,
        val entries: List<CopyEntry>,
        val remoteDirs: List<String>,
        val localDirs: List<String>
    )

    // ============================================================
    // ИНИЦИАЛИЗАЦИЯ
    // ============================================================

    init {
        checkVpnConnectionAndLoad()
    }

    private fun checkVpnConnectionAndLoad() {
        viewModelScope.launch {
            val connected = withContext(Dispatchers.IO) { isVpnActive() }
            _isVpnConnected.value = connected
            Logger.log(TAG, "checkVpnConnectionAndLoad: connected=$connected")

            if (connected) {
                loadAll()
            } else {
                _error.value = "Нет подключения к ПК. Подключите ZeroTier."
            }
        }
    }

    private fun isVpnActive(): Boolean {
        return try {
            val context = getApplication<Application>().applicationContext
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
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
    // ОТКРЫТИЕ ПАПОК
    // ============================================================

    /** Открыть папку на ПК. */
    fun openFolder(path: String) {
        val targetPath = path.ifEmpty { FileManagerRepository.ROOT_PATH }

        if (_isLocalMode.value != true &&
            _currentPath.value == targetPath &&
            _items.value?.isNotEmpty() == true
        ) {
            Logger.log(TAG, "openFolder: already on $targetPath, skip")
            return
        }

        Logger.log(TAG, "openFolder (ПК): $targetPath")
        _isLocalMode.value = false
        _currentPath.value = targetPath
        _items.value = emptyList()
        _error.value = null

        checkVpnConnectionAndLoad()
    }

    /**
     * 🆕 v24.2.9: открыть папку в локальной галерее телефона.
     * Сеть и VPN не нужны.
     */
    fun openLocalFolder(path: String) {
        val targetPath = path.ifEmpty { LocalGalleryRepository.ROOT_DIR }

        Logger.log(TAG, "openLocalFolder (телефон): $targetPath")
        _isLocalMode.value = true
        _currentPath.value = targetPath
        _items.value = emptyList()
        _error.value = null

        loadLocal()
    }

    // ============================================================
    // ЗАГРУЗКА СПИСКА
    // ============================================================

    private fun loadAll() {
        if (_isLocalMode.value == true) {
            loadLocal()
            return
        }

        if (loadingInProgress) {
            Logger.log(TAG, "loadAll: already loading, skip")
            return
        }

        val path = _currentPath.value ?: return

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

    /** 🆕 v24.2.9: список локальной папки телефона. */
    private fun loadLocal() {
        if (loadingInProgress) {
            Logger.log(TAG, "loadLocal: already loading, skip")
            return
        }

        val path = _currentPath.value ?: LocalGalleryRepository.ROOT_DIR
        loadingInProgress = true
        _isLoading.value = true
        _error.value = null

        viewModelScope.launch {
            Logger.log(TAG, "loadLocal: path=$path")
            val result = localRepository.list(path)

            loadingInProgress = false
            _isLoading.value = false

            result.fold(
                onSuccess = { items ->
                    _items.value = items
                    Logger.log(TAG, "loadLocal OK: ${items.size} items")
                },
                onFailure = { e ->
                    val msg = e.message ?: "Не удалось прочитать папку телефона"
                    _error.value = msg
                    Logger.log(TAG, "loadLocal FAILED: $msg", e)
                }
            )
        }
    }

    // ============================================================
    // ПОВТОР И ОБНОВЛЕНИЕ
    // ============================================================

    fun retry() {
        Logger.log(TAG, "retry: path=${_currentPath.value}, local=${_isLocalMode.value}")
        _error.value = null
        if (_isLocalMode.value == true) {
            loadLocal()
        } else {
            checkVpnConnectionAndLoad()
        }
    }

    fun refresh() {
        Logger.log(TAG, "refresh: path=${_currentPath.value}, local=${_isLocalMode.value}")
        _items.value = emptyList()
        _error.value = null
        if (_isLocalMode.value == true) {
            loadLocal()
        } else {
            checkVpnConnectionAndLoad()
        }
    }

    // ============================================================
    // КЭШ (для открытия файлов ПК системными приложениями)
    // ============================================================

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

                dir.listFiles()?.forEach { file ->
                    if (now - file.lastModified() > maxAgeMs) {
                        val len = file.length()
                        if (file.delete()) {
                            deleted++
                            freed += len
                        }
                    }
                }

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
    // ИСТОЧНИК ДЛЯ ПРОСМОТРА (плеер, фото)
    // ============================================================

    fun getStreamUrl(item: FileManagerItem): String? {
        val url = repository.buildFileUrl(item.path)
        Logger.log(TAG, "getStreamUrl: '${item.name}' → ${if (url == null) "null" else "OK"}")
        return url
    }

    fun getAuthHeader(): String? = repository.getAuthorizationHeader()

    // ============================================================
    // СКАЧИВАНИЕ В «ЗАГРУЗКИ» (одна кнопка «Скачать»)
    // ============================================================

    fun downloadFile(item: FileManagerItem, onResult: (Boolean, String?) -> Unit) {
        downloadFileStreaming(item, null, onResult)
    }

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

        if (downloadInProgressStatic) {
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

        downloadInProgressStatic = true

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

            downloadInProgressStatic = false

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
                Logger.log(TAG, "downloadFile: result callback skipped (${e.message})")
            }
        }
    }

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
    // СОЗДАНИЕ ПАПКИ
    // ============================================================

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

        // 🆕 v24.2.9: локальный режим — папка на телефоне
        if (_isLocalMode.value == true) {
            val parent = _currentPath.value ?: LocalGalleryRepository.ROOT_DIR
            viewModelScope.launch {
                val ok = localRepository.createFolder(parent, trimmed)
                if (ok) {
                    loadLocal()
                    withContext(Dispatchers.Main) { onResult(true, null) }
                } else {
                    withContext(Dispatchers.Main) { onResult(false, "Не удалось создать папку") }
                }
            }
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
    // УДАЛЕНИЕ И ПЕРЕИМЕНОВАНИЕ
    // ============================================================

    fun deleteFile(item: FileManagerItem, onResult: (Boolean, String?) -> Unit) {
        if (_isLocalMode.value == true) {
            viewModelScope.launch {
                val ok = localRepository.delete(item.path)
                if (ok) {
                    loadLocal()
                    withContext(Dispatchers.Main) { onResult(true, null) }
                } else {
                    withContext(Dispatchers.Main) { onResult(false, "Не удалось удалить") }
                }
            }
            return
        }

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

    fun renameFile(item: FileManagerItem, newName: String, onResult: (Boolean, String?) -> Unit) {
        if (newName.isBlank()) {
            onResult(false, "Имя не может быть пустым")
            return
        }

        if (_isLocalMode.value == true) {
            viewModelScope.launch {
                val ok = localRepository.rename(item.path, newName)
                if (ok) {
                    loadLocal()
                    withContext(Dispatchers.Main) { onResult(true, null) }
                } else {
                    withContext(Dispatchers.Main) { onResult(false, "Не удалось переименовать") }
                }
            }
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
    // 🆕 v24.2.9: КОПИРОВАНИЕ ТЕЛЕФОН → ПК
    // ============================================================

    /**
     * Собирает план копирования с телефона на ПК.
     * Папки обходятся рекурсивно, структура сохраняется.
     */
    fun buildLocalToPcPlan(
        items: List<FileManagerItem>,
        destFolder: String,
        onDone: (CopyPlan) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val entries = mutableListOf<CopyEntry>()
            val remoteDirs = linkedSetOf<String>()

            for (item in items) {
                val remoteTarget = "$destFolder/${item.name}".replace("//", "/")

                if (item.isFolder) {
                    remoteDirs.add(remoteTarget)
                    walkLocal(File(item.path), remoteTarget, entries, remoteDirs)
                } else {
                    val file = File(item.path)
                    entries.add(CopyEntry(item.path, remoteTarget, file.length()))
                }
            }

            val plan = CopyPlan(
                direction = CopyDirection.LOCAL_TO_PC,
                entries = entries,
                remoteDirs = remoteDirs.toList(),
                localDirs = emptyList()
            )

            Logger.log(
                TAG,
                "buildLocalToPcPlan: файлов=${entries.size}, папок=${remoteDirs.size}, " +
                    "куда=$destFolder"
            )
            withContext(Dispatchers.Main) { onDone(plan) }
        }
    }

    private fun walkLocal(
        dir: File,
        destRemoteBase: String,
        entries: MutableList<CopyEntry>,
        remoteDirs: MutableSet<String>
    ) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(".")) continue

            val childRemote = "$destRemoteBase/${child.name}"

            if (child.isDirectory) {
                remoteDirs.add(childRemote)
                walkLocal(child, childRemote, entries, remoteDirs)
            } else if (child.isFile) {
                entries.add(CopyEntry(child.absolutePath, childRemote, child.length()))
            }
        }
    }

    // ============================================================
    // 🆕 v24.2.9: КОПИРОВАНИЕ ПК → ТЕЛЕФОН
    // ============================================================

    /**
     * Собирает план копирования с ПК в локальную папку телефона.
     * Папки на ПК обходятся рекурсивно (через WebDAV).
     */
    fun buildPcToLocalPlan(
        items: List<FileManagerItem>,
        destFolder: String,
        onDone: (CopyPlan) -> Unit
    ) {
        viewModelScope.launch {
            val entries = mutableListOf<CopyEntry>()
            val localDirs = linkedSetOf<String>()

            for (item in items) {
                val localTarget = "$destFolder/${item.name}".replace("//", "/")

                if (item.isFolder) {
                    localDirs.add(localTarget)
                    withContext(Dispatchers.IO) {
                        walkRemote(item.path, localTarget, entries, localDirs)
                    }
                } else {
                    entries.add(CopyEntry(localTarget, item.path, item.sizeBytes ?: 0L))
                }
            }

            val plan = CopyPlan(
                direction = CopyDirection.PC_TO_LOCAL,
                entries = entries,
                remoteDirs = emptyList(),
                localDirs = localDirs.toList()
            )

            Logger.log(
                TAG,
                "buildPcToLocalPlan: файлов=${entries.size}, папок=${localDirs.size}, " +
                    "куда=$destFolder"
            )
            withContext(Dispatchers.Main) { onDone(plan) }
        }
    }

    private suspend fun walkRemote(
        remotePath: String,
        destLocalBase: String,
        entries: MutableList<CopyEntry>,
        localDirs: MutableSet<String>
    ) {
        val list = repository.listAll(remotePath, currentUserName).getOrNull() ?: return

        for (child in list) {
            if (child.name.startsWith(".")) continue

            val childLocal = "$destLocalBase/${child.name}"

            if (child.isFolder) {
                localDirs.add(childLocal)
                walkRemote(child.path, childLocal, entries, localDirs)
            } else {
                entries.add(CopyEntry(childLocal, child.path, child.sizeBytes ?: 0L))
            }
        }
    }

    // ============================================================
    // 🆕 v24.2.9: КОНФЛИКТЫ И ВЫПОЛНЕНИЕ
    // ============================================================

    /**
     * Сколько файлов из плана уже существует в месте назначения.
     * Нужно для вопроса «Перезаписать N файлов?».
     */
    suspend fun countConflicts(plan: CopyPlan): Int = withContext(Dispatchers.IO) {
        var count = 0
        try {
            if (plan.direction == CopyDirection.LOCAL_TO_PC) {
                val grouped = plan.entries.groupBy { it.remotePath.substringBeforeLast('/') }
                for ((parent, group) in grouped) {
                    val existing = repository.listAll(parent, currentUserName)
                        .getOrNull()
                        ?.map { it.name }
                        ?.toSet()
                        ?: emptySet()
                    count += group.count { entry ->
                        entry.remotePath.substringAfterLast('/') in existing
                    }
                }
            } else {
                count = plan.entries.count { File(it.localPath).exists() }
            }
        } catch (e: Exception) {
            Logger.log(TAG, "countConflicts error: ${e.message}", e)
        }
        Logger.log(TAG, "countConflicts: $count из ${plan.entries.size}")
        count
    }

    /**
     * Выполняет план копирования.
     *
     * @param overwrite true — перезаписывать существующие, false — пропускать.
     * @param onProgress главный поток: (готово, всего, имя файла).
     * @param onResult главный поток: (успех, сообщение).
     */
    fun executeCopyPlan(
        plan: CopyPlan,
        overwrite: Boolean,
        onProgress: (done: Int, total: Int, fileName: String) -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (plan.entries.isEmpty()) {
            onResult(false, "Нечего копировать")
            return
        }

        BaseApplication.applicationScope.launch {
            var copied = 0
            var skipped = 0
            var failed = 0
            val total = plan.entries.size

            try {
                // 1. Создаём папки
                if (plan.direction == CopyDirection.LOCAL_TO_PC) {
                    for (dir in plan.remoteDirs.sortedBy { it.length }) {
                        repository.ensureRemoteFolders(dir)
                    }
                } else {
                    for (dir in plan.localDirs.sortedBy { it.length }) {
                        localRepository.ensureFolder(dir)
                    }
                }

                // 2. Копируем файлы
                plan.entries.forEachIndexed { index, entry ->
                    val displayName = File(entry.localPath).name.ifEmpty {
                        entry.remotePath.substringAfterLast('/')
                    }

                    val destinationExists = if (plan.direction == CopyDirection.LOCAL_TO_PC) {
                        remoteFileExists(entry.remotePath)
                    } else {
                        File(entry.localPath).exists()
                    }

                    if (destinationExists && !overwrite) {
                        skipped++
                        withContext(Dispatchers.Main) { onProgress(index + 1, total, displayName) }
                        return@forEachIndexed
                    }

                    val ok = if (plan.direction == CopyDirection.LOCAL_TO_PC) {
                        repository.uploadFile(File(entry.localPath), entry.remotePath)
                    } else {
                        repository.downloadFileToFile(entry.remotePath, File(entry.localPath))
                    }

                    if (ok) copied++ else failed++

                    withContext(Dispatchers.Main) { onProgress(index + 1, total, displayName) }
                }

                val message = buildString {
                    append("Скопировано: $copied")
                    if (skipped > 0) append(", пропущено: $skipped")
                    if (failed > 0) append(", ошибок: $failed")
                }

                Logger.log(TAG, "executeCopyPlan: $message")

                withContext(Dispatchers.Main) {
                    onResult(failed == 0, message)
                }
            } catch (e: Exception) {
                Logger.log(TAG, "executeCopyPlan error: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    onResult(false, "Ошибка копирования: ${e.message}")
                }
            }
        }
    }

    /** Есть ли файл по этому пути на ПК. */
    private suspend fun remoteFileExists(remotePath: String): Boolean {
        return try {
            val parent = remotePath.substringBeforeLast('/')
            val name = remotePath.substringAfterLast('/')
            val list = repository.listAll(parent, currentUserName).getOrNull() ?: return false
            list.any { !it.isFolder && it.name == name }
        } catch (e: Exception) {
            Logger.log(TAG, "remoteFileExists error: ${e.message}")
            false
        }
    }
}
