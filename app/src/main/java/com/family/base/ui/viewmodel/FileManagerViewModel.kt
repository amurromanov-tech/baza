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
import com.family.base.data.TokenStorage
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
 * - Проверка VPN-подключения (ZeroTier) перед каждой загрузкой
 * 
 * Состояние:
 * - items: список элементов (папки + файлы)
 * - isLoading: идёт загрузка
 * - error: текст ошибки
 * - currentPath: текущий путь на WebDAV
 * - isVpnConnected: есть ли VPN-подключение
 * 
 * 🆕 v23.4.9 (03.12.2026): в листинг передаётся имя текущего пользователя
 * приложения (TokenStorage.getCurrentUser()), чтобы репозиторий отфильтровал
 * личные папки (PAPA видит только Алексей).
 */
class FileManagerViewModel(application: Application) : AndroidViewModel(application) {
    
    private val TAG = "FileManagerViewModel"
    private val db = AppDatabase.getInstance(application)
    private val repository = FileManagerRepository(db)
    
    /**
     * 🆕 v23.4.9 (03.12.2026): хранилище профиля приложения.
     * Нужно только для определения «кто смотрит» — фильтр личных папок.
     * ⚠️ Используем getCurrentUser() (имя профиля приложения: "Алексей"),
     * НЕ getUserDisplayName() (это имя Яндекс OAuth, к AppUser не относится).
     */
    private val tokenStorage = TokenStorage(application)
    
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
    
    /**
     * 🆕 v23.4.9 (03.12.2026): текущий пользователь приложения.
     * Читаем на каждый вызов (не кэшируем в поле) — профиль может
     * смениться между экранами без пересоздания процесса.
     * null → личные папки не показываются (безопасный дефолт).
     */
    private val currentUserName: String?
        get() = try {
            tokenStorage.getCurrentUser()
        } catch (e: Exception) {
            Logger.log(TAG, "currentUserName error: ${e.message}")
            null
        }
    
    // ============================================================
    // ИНИЦИАЛИЗАЦИЯ
    // ============================================================
    
    init {
        checkVpnConnectionAndLoad()
    }
    
    /**
     * Проверяет наличие VPN-подключения (ZeroTier) и, если оно есть, загружает данные.
     * Если VPN нет — устанавливает ошибку.
     * 🆕 Исправление: теперь это единый асинхронный поток, исключающий гонку 
     * между инициализацией и вызовом openFolder из Activity.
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
     * Открыть папку. Вызывается из onCreate Activity.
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
        
        // 🆕 Теперь загрузка ждёт завершения проверки VPN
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
     * Повторить загрузку после ошибки.
     */
    fun retry() {
        Logger.log(TAG, "retry: currentPath=${_currentPath.value}")
        _error.value = null
        checkVpnConnectionAndLoad()
    }
    
    /**
     * Принудительное обновление (pull-to-refresh).
     */
    fun refresh() {
        val path = _currentPath.value ?: return
        Logger.log(TAG, "refresh: path=$path")
        _items.value = emptyList()
        _error.value = null
        checkVpnConnectionAndLoad()
    }
    
    // ============================================================
    // СКАЧИВАНИЕ ФАЙЛА
    // ============================================================
    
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
}
