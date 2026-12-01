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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.family.base.R
import com.family.base.data.local.AppDatabase
import com.family.base.data.model.FileManagerItem
import com.family.base.data.repository.FileManagerRepository
import com.family.base.databinding.ActivityFileManagerBinding
import com.family.base.ui.adapter.FileManagerAdapter
import com.family.base.ui.viewmodel.FileManagerViewModel
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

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
 * - Клик по файлу → скачать в cacheDir + открыть через FileProvider
 * - Долгий клик → меню действий
 * - Кнопка "Назад" в toolbar → родительская папка (или finish, если в корне)
 * 
 * ⚠️ Для открытия файлов через FileProvider нужно, чтобы FileProvider
 * был настроен в AndroidManifest.xml. Если его нет — добавим отдельным шагом.
 */
class FileManagerActivity : AppCompatActivity() {
    
    companion object {
        private const val TAG = "FileManagerActivity"
        const val EXTRA_PATH = "file_manager_path"
        private const val ZEROTIER_PACKAGE = "com.zerotier.one"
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
    
    private fun openFile(item: FileManagerItem) {
        Logger.log(TAG, "openFile: ${item.name} (${item.path})")
        
        if (viewModel.isVpnConnected.value != true) {
            Toast.makeText(this, "Нет подключения к ПК", Toast.LENGTH_SHORT).show()
            return
        }
        
        // Скачиваем во временный файл в cacheDir и открываем через FileProvider
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                FileManagerRepository(AppDatabase.getInstance(applicationContext))
                    .downloadFile(item.path)
            }
            
            if (bytes == null) {
                Toast.makeText(this@FileManagerActivity, "Не удалось скачать файл", Toast.LENGTH_SHORT).show()
                return@launch
            }
            
            try {
                val cacheDir = File(cacheDir, "file_manager")
                if (!cacheDir.exists()) cacheDir.mkdirs()
                
                val tempFile = File(cacheDir, item.name)
                withContext(Dispatchers.IO) {
                    FileOutputStream(tempFile).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                }
                
                val uri = FileProvider.getUriForFile(
                    this@FileManagerActivity,
                    "${packageName}.fileprovider",
                    tempFile
                )
                
                val mime = getMimeType(item.name)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                
                try {
                    startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this@FileManagerActivity, "Нет приложения для открытия файла", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "openFile error: ${e.message}", e)
                Toast.makeText(this@FileManagerActivity, "Ошибка открытия файла", Toast.LENGTH_SHORT).show()
            }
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
    
    private fun downloadFile(item: FileManagerItem) {
        Logger.log(TAG, "downloadFile: ${item.name}")
        viewModel.downloadFile(item) { success, error ->
            runOnUiThread {
                if (success) {
                    Toast.makeText(this, "Файл сохранён в Downloads/BAZA", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, error ?: "Не удалось скачать", Toast.LENGTH_SHORT).show()
                }
            }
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
