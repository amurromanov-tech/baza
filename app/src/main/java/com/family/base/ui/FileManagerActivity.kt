package com.family.base.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.family.base.R
import com.family.base.data.model.FileManagerItem
import com.family.base.data.repository.FileManagerRepository
import com.family.base.databinding.ActivityFileManagerBinding
import com.family.base.ui.adapter.FileManagerAdapter
import com.family.base.ui.viewmodel.FileManagerViewModel
import com.family.base.util.Logger
import java.io.File
import java.util.Locale

/**
 * 🆕 v23.4.9: экран файлового менеджера «📁 Файловый менеджер».
 * 
 * Отличия от GalleryActivity:
 * - Простой список (LinearLayoutManager), а не сетка
 * - Проверка VPN-подключения (ZeroTier) при старте
 * - Меню действий для файлов/папок (скачать/переименовать/удалить)
 * - Открытие файлов через FileProvider (временный файл в cacheDir)
 * 
 * Навигация:
 * - Клик по папке → новая FileManagerActivity с путём подпапки
 * - Клик по видео → VideoPlayerActivity, играет ПО URL (без скачивания)
 * - Клик по прочим файлам → скачивание потоком в cacheDir + FileProvider
 * - Долгий клик → меню действий
 * - Кнопка "Назад" в toolbar → родительская папка (или finish, если в корне)
 * 
 * 🆕 v24.1.11: потоковое видео, скачивание без памяти (проверено на 1.6 ГБ).
 * 🆕 v24.1.12 (04.12.2026) — закрытие техдолгов:
 *  - кнопка «＋» в тулбаре — создание папки на ПК (WebDAV MKCOL);
 *  - открытие не-видео файлов показывает ПРОГРЕСС (раньше качалось молча);
 *  - при старте экрана чистится кэш (старше 3 дней / сверх 1 ГБ);
 *  - Activity больше не создаёт свой репозиторий — всё через ViewModel.
 */
class FileManagerActivity : AppCompatActivity() {
    
    companion object {
        private const val TAG = "FileManagerActivity"
        const val EXTRA_PATH = "file_manager_path"
        private const val ZEROTIER_PACKAGE = "com.zerotier.one"
        
        /**
         * 🆕 v24.1.12: контейнеры, которые ExoPlayer играет напрямую из сети.
         * AVI включён — проверено 04.12.2026, AVI-extractor Media3 играет
         * файлы «Новые приключения Леопольда» стримом.
         */
        private val STREAMABLE_VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts", "m3u8", "avi"
        )
    }
    
    private lateinit var binding: ActivityFileManagerBinding
    private lateinit var viewModel: FileManagerViewModel
    private lateinit var adapter: FileManagerAdapter
    
    private var currentPath: String = FileManagerRepository.ROOT_PATH
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== FileManagerActivity onCreate START ===")
        
        try {
            binding = ActivityFileManagerBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to inflate layout", e)
            finish()
            return
        }
        
        viewModel = ViewModelProvider(this)[FileManagerViewModel::class.java]
        
        currentPath = intent.getStringExtra(EXTRA_PATH)
            ?.takeIf { it.isNotEmpty() }
            ?: FileManagerRepository.ROOT_PATH
        
        Logger.log(TAG, "onCreate: path=$currentPath")
        
        setupToolbar()
        setupRecyclerView()
        setupSwipeRefresh()
        setupListeners()
        observeViewModel()
        
        viewModel.openFolder(currentPath)
        
        // 🆕 v24.1.12: чистка кэша в фоне — старые файлы удаляются,
        // лимит 1 ГБ. Не мешает загрузке списка.
        viewModel.cleanupCache()
        
        Logger.log(TAG, "=== FileManagerActivity onCreate FINISHED ===")
    }
    
    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        
        // Заголовок: если в корне — "📁 Файловый менеджер", иначе — имя папки
        val title = if (currentPath == FileManagerRepository.ROOT_PATH) {
            getString(R.string.file_manager_title)
        } else {
            currentPath.substringAfterLast('/')
        }
        supportActionBar?.title = title
        
        binding.toolbar.setNavigationOnClickListener {
            Logger.log(TAG, "toolbar up clicked")
            navigateUp()
        }
        
        binding.btnRefresh.setOnClickListener {
            Logger.log(TAG, "refresh clicked")
            viewModel.refresh()
        }
        
        // 🆕 v24.1.12: создание папки на ПК
        binding.btnAddFolder.setOnClickListener {
            Logger.log(TAG, "btnAddFolder clicked")
            showCreateFolderDialog()
        }
    }
    
    private fun navigateUp() {
        if (currentPath == FileManagerRepository.ROOT_PATH) {
            finish()
        } else {
            val parentPath = currentPath.substringBeforeLast('/')
                .ifEmpty { FileManagerRepository.ROOT_PATH }
            val intent = Intent(this, FileManagerActivity::class.java).apply {
                putExtra(EXTRA_PATH, parentPath)
            }
            startActivity(intent)
            finish()
        }
    }
    
    private fun setupRecyclerView() {
        adapter = FileManagerAdapter(
            onFolderClick = { item -> openSubfolder(item) },
            onFileClick = { item -> openFile(item) },
            onFolderLongClick = { item -> showFolderActions(item) },
            onFileLongClick = { item -> showFileActions(item) }
        )
        
        val layoutManager = LinearLayoutManager(this)
        binding.rvFiles.layoutManager = layoutManager
        binding.rvFiles.adapter = adapter
    }
    
    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            Logger.log(TAG, "swipe refresh")
            viewModel.refresh()
        }
    }
    
    private fun setupListeners() {
        binding.btnRetry.setOnClickListener {
            Logger.log(TAG, "retry (empty) clicked")
            viewModel.retry()
        }
        binding.btnErrorRetry.setOnClickListener {
            Logger.log(TAG, "retry (error) clicked")
            viewModel.retry()
        }
        binding.btnConnectZeroTier.setOnClickListener {
            Logger.log(TAG, "connect ZeroTier clicked")
            openZeroTier()
        }
    }
    
    private fun observeViewModel() {
        viewModel.items.observe(this) { items ->
            Logger.log(TAG, "items observed: ${items.size}")
            adapter.submitList(items)
            updateUiState(items)
        }
        
        viewModel.isLoading.observe(this) { loading ->
            Logger.log(TAG, "isLoading=$loading")
            val itemsEmpty = viewModel.items.value.isNullOrEmpty()
            binding.progressBar.visibility = if (loading && itemsEmpty) View.VISIBLE else View.GONE
            if (!loading && binding.swipeRefresh.isRefreshing) {
                binding.swipeRefresh.isRefreshing = false
            }
        }
        
        viewModel.error.observe(this) { error ->
            if (!error.isNullOrEmpty()) {
                Logger.log(TAG, "error observed: $error")
                val itemsEmpty = viewModel.items.value.isNullOrEmpty()
                if (itemsEmpty) {
                    binding.errorState.visibility = View.VISIBLE
                    binding.tvErrorText.text = getString(R.string.file_manager_load_error, error)
                    binding.emptyState.visibility = View.GONE
                    binding.vpnErrorState.visibility = View.GONE
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.file_manager_load_error, error),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        
        viewModel.isVpnConnected.observe(this) { connected ->
            Logger.log(TAG, "isVpnConnected=$connected")
            if (!connected) {
                val itemsEmpty = viewModel.items.value.isNullOrEmpty()
                if (itemsEmpty) {
                    binding.vpnErrorState.visibility = View.VISIBLE
                    binding.emptyState.visibility = View.GONE
                    binding.errorState.visibility = View.GONE
                }
            } else {
                binding.vpnErrorState.visibility = View.GONE
            }
        }
    }
    
    private fun updateUiState(items: List<FileManagerItem>) {
        val isEmpty = items.isEmpty()
        val isLoading = viewModel.isLoading.value == true
        val hasError = !viewModel.error.value.isNullOrEmpty()
        val isVpnConnected = viewModel.isVpnConnected.value == true
        
        when {
            !isVpnConnected -> {
                binding.vpnErrorState.visibility = View.VISIBLE
                binding.emptyState.visibility = View.GONE
                binding.errorState.visibility = View.GONE
            }
            isEmpty && hasError -> {
                binding.emptyState.visibility = View.GONE
                binding.errorState.visibility = View.VISIBLE
                binding.vpnErrorState.visibility = View.GONE
            }
            isEmpty && !isLoading -> {
                binding.emptyState.visibility = View.VISIBLE
                binding.errorState.visibility = View.GONE
                binding.vpnErrorState.visibility = View.GONE
            }
            else -> {
                binding.emptyState.visibility = View.GONE
                binding.errorState.visibility = View.GONE
                binding.vpnErrorState.visibility = View.GONE
            }
        }
    }
    
    private fun openSubfolder(item: FileManagerItem) {
        Logger.log(TAG, "openSubfolder: ${item.name} → ${item.path}")
        val intent = Intent(this, FileManagerActivity::class.java).apply {
            putExtra(EXTRA_PATH, item.path)
        }
        startActivity(intent)
    }
    
    // ============================================================
    // ОТКРЫТИЕ ФАЙЛА
    // ============================================================
    
    private fun openFile(item: FileManagerItem) {
        Logger.log(TAG, "openFile: ${item.name} (${item.path})")
        
        if (viewModel.isVpnConnected.value != true) {
            Toast.makeText(this, "Нет подключения к ПК", Toast.LENGTH_SHORT).show()
            return
        }
        
        val ext = item.name.substringAfterLast('.', "").lowercase()
        
        // 🆕 v24.1.11: видео — сразу в плеер по URL, без скачивания.
        if (ext in STREAMABLE_VIDEO_EXTENSIONS) {
            openVideoStream(item)
            return
        }
        
        // Остальные файлы — потоком в cacheDir, с прогрессом, затем FileProvider.
        openLocalFile(item)
    }
    
    /**
     * 🆕 v24.1.11 (04.12.2026): открыть видео в ExoPlayer по URL WebDAV.
     * Файл НЕ скачивается: 1.6 ГБ играет стримом, seek работает.
     */
    private fun openVideoStream(item: FileManagerItem) {
        val url = viewModel.getStreamUrl(item)
        if (url.isNullOrEmpty()) {
            Logger.log(TAG, "openVideoStream: url is null, fallback to download")
            openLocalFile(item)
            return
        }
        
        Logger.log(TAG, "openVideoStream: '${item.name}' → VideoPlayerActivity")
        
        val intent = Intent(this, VideoPlayerActivity::class.java).apply {
            putExtra(VideoPlayerActivity.EXTRA_URL, url)
            putExtra(VideoPlayerActivity.EXTRA_TITLE, item.name)
            putExtra(VideoPlayerActivity.EXTRA_MIME, getMimeType(item.name))
            putExtra(VideoPlayerActivity.EXTRA_AUTH_HEADER, viewModel.getAuthHeader())
            // galleryPath НЕ передаём: «Сохранить видео» в этом экране не нужно —
            // скачивание доступно из долгого нажатия в файловом менеджере.
        }
        startActivity(intent)
    }
    
    /**
     * 🆕 v24.1.12 (04.12.2026): открыть не-видео файл.
     * Скачивание идёт через ViewModel и показывает прогресс — раньше
     * файл на 100 МБ качался молча и выглядел как «зависло».
     */
    private fun openLocalFile(item: FileManagerItem) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("Открытие файла")
            .setMessage("0 %")
            .setCancelable(false)
            .setNegativeButton("Скрыть", null)
            .create()
        dialog.show()
        
        viewModel.prepareFileForOpen(
            item = item,
            onProgress = { downloaded, total ->
                // Колбэк из фонового потока — обновляем UI через runOnUiThread.
                runOnUiThread {
                    if (dialog.isShowing) {
                        dialog.setMessage(formatProgress(downloaded, total))
                    }
                }
            },
            onResult = { file ->
                if (dialog.isShowing) dialog.dismiss()
                
                if (file == null) {
                    Toast.makeText(
                        this,
                        "Не удалось скачать файл",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@prepareFileForOpen
                }
                
                openWithSystemApp(file, item)
            }
        )
    }
    
    /**
     * 🆕 v24.1.12: отдать готовый файл системному приложению через FileProvider.
     */
    private fun openWithSystemApp(file: File, item: FileManagerItem) {
        try {
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file
            )
            
            val mime = getMimeType(item.name)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            
            try {
                startActivity(intent)
                Logger.log(TAG, "openWithSystemApp: launched for '${item.name}' (mime=$mime)")
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Нет приложения для открытия файла",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "openWithSystemApp error: ${e.message}", e)
            Toast.makeText(this, "Ошибка открытия файла", Toast.LENGTH_SHORT).show()
        }
    }
    
    private fun getMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "pdf" -> "application/pdf"
            "doc", "docx" -> "application/msword"
            "xls", "xlsx" -> "application/vnd.ms-excel"
            "txt" -> "text/plain"
            "html", "htm" -> "text/html"
            "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            else -> "*/*"
        }
    }
    
    // ============================================================
    // 🆕 v24.1.12: СОЗДАНИЕ ПАПКИ
    // ============================================================
    
    private fun showCreateFolderDialog() {
        if (viewModel.isVpnConnected.value != true) {
            Toast.makeText(this, "Нет подключения к ПК", Toast.LENGTH_SHORT).show()
            return
        }
        
        val editText = EditText(this).apply {
            hint = "Имя папки"
            requestFocus()
        }
        
        AlertDialog.Builder(this)
            .setTitle("Новая папка")
            .setView(editText)
            .setPositiveButton("Создать") { _, _ ->
                val name = editText.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Имя не может быть пустым", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                
                viewModel.createFolder(name) { success, error ->
                    runOnUiThread {
                        if (success) {
                            Toast.makeText(
                                this,
                                "Папка «$name» создана",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this,
                                error ?: "Не удалось создать папку",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
    
    // ============================================================
    // МЕНЮ ДЕЙСТВИЙ
    // ============================================================
    
    private fun showFolderActions(item: FileManagerItem) {
        val items = arrayOf("Переименовать", "Удалить")
        AlertDialog.Builder(this)
            .setTitle("📁 ${item.name}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showRenameDialog(item)
                    1 -> confirmDelete(item)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
    
    private fun showFileActions(item: FileManagerItem) {
        val items = arrayOf("💾 Скачать", "✏️ Переименовать", "🗑 Удалить")
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> downloadFile(item)
                    1 -> showRenameDialog(item)
                    2 -> confirmDelete(item)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
    
    /**
     * 🆕 v24.1.11 (04.12.2026): скачивание ПОТОКОМ с прогрессом.
     * 🆕 v24.1.12: загрузка идёт в applicationScope — ушёл с экрана,
     * загрузка продолжится (файл появится в Downloads/BAZA).
     */
    private fun downloadFile(item: FileManagerItem) {
        Logger.log(TAG, "downloadFile: ${item.name}")
        
        val dialog = AlertDialog.Builder(this)
            .setTitle("Скачивание")
            .setMessage("0 %")
            .setCancelable(false)
            .setNegativeButton("Скрыть", null)
            .create()
        dialog.show()
        
        viewModel.downloadFileStreaming(
            item = item,
            onProgress = { downloaded, total ->
                runOnUiThread {
                    if (dialog.isShowing) {
                        dialog.setMessage(formatProgress(downloaded, total))
                    }
                }
            },
            onResult = { success, error ->
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (success) {
                        Toast.makeText(
                            this,
                            "Файл сохранён в Downloads/BAZA",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            error ?: "Не удалось скачать",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }
    
    /**
     * Текст прогресса — «45 % (312 из 1600 МБ)».
     */
    private fun formatProgress(downloadedBytes: Long, totalBytes: Long): String {
        val downloadedMb = downloadedBytes / (1024.0 * 1024.0)
        return if (totalBytes > 0) {
            val totalMb = totalBytes / (1024.0 * 1024.0)
            val percent = (downloadedBytes * 100 / totalBytes).toInt()
            String.format(
                Locale.getDefault(),
                "%d %% (%.0f из %.0f МБ)",
                percent,
                downloadedMb,
                totalMb
            )
        } else {
            String.format(Locale.getDefault(), "%.0f МБ", downloadedMb)
        }
    }
    
    private fun showRenameDialog(item: FileManagerItem) {
        val editText = EditText(this).apply {
            setText(item.name)
            setSelection(item.name.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Переименовать")
            .setView(editText)
            .setPositiveButton("OK") { _, _ ->
                val newName = editText.text.toString().trim()
                if (newName.isNotEmpty() && newName != item.name) {
                    viewModel.renameFile(item, newName) { success, error ->
                        runOnUiThread {
                            if (success) {
                                Toast.makeText(this, "Переименовано", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, error ?: "Не удалось переименовать", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else {
                    Toast.makeText(this, "Имя не изменилось", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
    
    private fun confirmDelete(item: FileManagerItem) {
        val type = if (item.isFolder) "папку" else "файл"
        AlertDialog.Builder(this)
            .setTitle("Удалить $type «${item.name}»?")
            .setMessage("Это действие нельзя отменить.")
            .setPositiveButton("Удалить") { _, _ ->
                viewModel.deleteFile(item) { success, error ->
                    runOnUiThread {
                        if (success) {
                            Toast.makeText(this, "Удалено", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, error ?: "Не удалось удалить", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
    
    private fun openZeroTier() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(ZEROTIER_PACKAGE)
            if (intent != null) {
                Logger.log(TAG, "openZeroTier: launching ZeroTier")
                startActivity(intent)
            } else {
                Logger.log(TAG, "openZeroTier: not installed, opening Play Store")
                val marketIntent = Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse("https://play.google.com/store/apps/details?id=$ZEROTIER_PACKAGE")
                }
                startActivity(marketIntent)
            }
        } catch (e: Exception) {
            Logger.log(TAG, "openZeroTier error: ${e.message}", e)
            Toast.makeText(this, "Ошибка открытия ZeroTier", Toast.LENGTH_SHORT).show()
        }
    }
}
