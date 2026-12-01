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
import com.family.base.data.local.AppDatabase
import com.family.base.data.model.FileManagerItem
import com.family.base.data.repository.FileManagerRepository
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 🆕 v23.4.9: ViewModel экрана файлового менеджера.
 * Один экземпляр на один экран FileManagerActivity.
 * При переходе в подпапку создаётся НОВАЯ Activity → новый ViewModel.
 * 
 * Отличия от GalleryViewModel:
 * - Нет пагинации (всё загружается сразу — файлы на ПК обычно небольшие)
 * - Добавлены методы: downloadFile, deleteFile, renameFile
 * - Проверка VPN-подключения (ZeroTier)
 * - Состояние isVpnConnected для UI
 * 
 * Состояние:
 * - items: список элементов (папки + файлы)
 * - isLoading: идёт загрузка
 * - error: текст ошибки
 * - currentPath: текущий путь на WebDAV
 * - isVpnConnected: есть ли VPN-подключение
 */
class FileManagerViewModel(application: Application) : AndroidViewModel(application) {
    
    private val TAG = "FileManagerViewModel"
    private val db = AppDatabase.getInstance(application)
    private val repository = FileManagerRepository(db)
    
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
    
    /** Защита от параллельных загрузок. */
    private var loadingInProgress: Boolean = false
    
    // ============================================================
    // ИНИЦИАЛИЗАЦИЯ
    // ============================================================
    
    init {
        checkVpnConnection()
    }
    
    /**
     * Проверяет наличие VPN-подключения (ZeroTier).
     * Вызывается при создании ViewModel и перед каждой загрузкой.
     */
    private fun checkVpnConnection() {
        viewModelScope.launch {
            val connected = withContext(Dispatchers.IO) {
                isVpnActive()
            }
            _isVpnConnected.value = connected
            Logger.log(TAG, "checkVpnConnection: connected=$connected")
        }
    }
    
    /**
     * Проверяет, есть ли активное VPN-подключение.
     * Аналог метода из MainActivity.
     */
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
    // ОТКРЫТИЕ ПАПКИ
    // ============================================================
    
    /**
     * Открыть папку. Вызывается ОДИН раз из onCreate Activity.
     * @param path абсолютный путь на WebDAV, например "/FileManager".
     *             Если пусто — берём корень из FileManagerRepository.ROOT_PATH.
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
        
        loadAll()
    }
    
    // ============================================================
    // ЗАГРУЗКА ВСЕГО СПИСКА (БЕЗ ПАГИНАЦИИ)
    // ============================================================
    
    /**
     * Загрузить все элементы папки сразу (без пагинации).
     * Вызывается из openFolder() и refresh().
     */
    private fun loadAll() {
        if (loadingInProgress) {
            Logger.log(TAG, "loadAll: already loading, skip")
            return
        }
        
        val path = _currentPath.value ?: return
        
        // Проверяем VPN перед загрузкой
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
            
            val result = repository.listAll(path)
            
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
    // ПОВТОР ПОСЛЕ ОШИБКИ
    // ============================================================
    
    /**
     * Повторить загрузку после ошибки.
     * Используется кнопкой «Повторить» в состоянии ошибки.
     */
    fun retry() {
        Logger.log(TAG, "retry: currentPath=${_currentPath.value}")
        _error.value = null
        checkVpnConnection()
        loadAll()
    }
    
    /**
     * Принудительное обновление (pull-to-refresh).
     * Сбрасывает список и грузит заново.
     */
    fun refresh() {
        val path = _currentPath.value ?: return
        Logger.log(TAG, "refresh: path=$path")
        _items.value = emptyList()
        _error.value = null
        checkVpnConnection()
        loadAll()
    }
    
    // ============================================================
    // СКАЧИВАНИЕ ФАЙЛА
    // ============================================================
    
    /**
     * Скачать файл на устройство.
     * @param item элемент (файл) для скачивания.
     * @return callback с результатом: true — успех, false — ошибка.
     */
    fun downloadFile(item: FileManagerItem, onResult: (Boolean, String?) -> Unit) {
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
        
        viewModelScope.launch {
            _isLoading.value = true
            
            val bytes = repository.downloadFile(item.path)
            
            _isLoading.value = false
            
            if (bytes != null) {
                // Сохраняем в Downloads
                val saved = withContext(Dispatchers.IO) {
                    saveToDownloads(bytes, item.name)
                }
                if (saved) {
                    Logger.log(TAG, "downloadFile OK: '${item.name}' (${bytes.size} bytes)")
                    onResult(true, null)
                } else {
                    Logger.log(TAG, "downloadFile: failed to save '${item.name}'")
                    onResult(false, "Не удалось сохранить файл")
                }
            } else {
                Logger.log(TAG, "downloadFile: bytes is null for '${item.name}'")
                onResult(false, "Не удалось скачать файл")
            }
        }
    }
    
    /**
     * Сохраняет байты в папку Downloads.
     */
    private fun saveToDownloads(bytes: ByteArray, fileName: String): Boolean {
        return try {
            val context = getApplication<Application>().applicationContext
            val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            val bazaDir = java.io.File(downloadsDir, "BAZA")
            if (!bazaDir.exists()) bazaDir.mkdirs()
            
            val targetFile = java.io.File(bazaDir, fileName)
            java.io.FileOutputStream(targetFile).use { out ->
                out.write(bytes)
                out.flush()
            }
            
            // Уведомляем систему о новом файле
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                null,
                null
            )
            
            Logger.log(TAG, "saveToDownloads: OK ${targetFile.absolutePath}")
            true
        } catch (e: Exception) {
            Logger.log(TAG, "saveToDownloads error: ${e.message}", e)
            false
        }
    }
    
    // ============================================================
    // УДАЛЕНИЕ ФАЙЛА/ПАПКИ
    // ============================================================
    
    /**
     * Удалить файл или папку.
     * @param item элемент для удаления.
     * @return callback с результатом: true — успех, false — ошибка.
     */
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
                // Обновляем список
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
    
    /**
     * Переименовать файл или папку.
     * @param item элемент для переименования.
     * @param newName новое имя.
     * @return callback с результатом: true — успех, false — ошибка.
     */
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
                // Обновляем список
                loadAll()
                onResult(true, null)
            } else {
                Logger.log(TAG, "renameFile FAILED: '${item.name}' → '$newName'")
                onResult(false, "Не удалось переименовать")
            }
        }
    }
}
