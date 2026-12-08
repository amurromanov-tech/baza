package com.family.base.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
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
🆕 v23.4.9: экран файлового менеджера «📁 Файловый менеджер».
Навигация:
Клик по папке → новая FileManagerActivity с путём подпапки
Клик по видео → VideoPlayerActivity с ПЛЕЙЛИСТОМ папки (стриминг)
Клик по фото → FullscreenImageActivity со СПИСКОМ фото папки
Клик по прочему файлу → скачивание потоком в cacheDir + FileProvider
Долгий клик → меню действий
🆕 v24.1.11: потоковое видео, скачивание без памяти (проверено на 1.6 ГБ).
🆕 v24.1.12 (04.12.2026):
кнопка «＋» — создание папки на ПК (WebDAV MKCOL);
прогресс при открытии не-видео файлов;
чистка кэша при старте (старше 3 дней / сверх 1 ГБ);
ЛИСТАНИЕ: видео и фото открываются с плейлистом текущей папки —
свайп влево/вправо переключает на следующее/предыдущее.
Листаем только файлы того же типа (видео среди видео, фото среди фото).
🆕 v24.1.17 (08.12.2026):
Меню папки расширено: «💾 Копировать на телефон» (рекурсивное скачивание),
«📂 Переместить на ПК» (диалог выбора целевой папки), «✏️ Переименовать», «🗑 Удалить».
Прогресс скачивания папки: «Скачано 3 из 10 файлов (45 % · 120 из 265 МБ)».
*/
class FileManagerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "FileManagerActivity"
        const val EXTRA_PATH = "file_manager_path"
        private const val ZEROTIER_PACKAGE = "com.zerotier.one"

        /**
         * Контейнеры, которые ExoPlayer играет напрямую из сети.
         * AVI включён — проверено 04.12.2026, AVI-extractor Media3 работает.
         */
        private val STREAMABLE_VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts", "m3u8", "avi"
        )

        /** 🆕 v24.1.12: расширения картинок для полноэкранного просмотра. */
        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif"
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
        // 🆕 v24.1.12: видео — плеер с плейлистом папки.
        if (ext in STREAMABLE_VIDEO_EXTENSIONS) {
            openVideoStream(item)
            return
        }
        // 🆕 v24.1.12: фото — полноэкранный просмотр со свайпом.
        if (ext in IMAGE_EXTENSIONS) {
            openImageList(item)
            return
        }
        // Остальное — потоком в cacheDir, затем FileProvider.
        openLocalFile(item)
    }

    /**
     * 🆕 v24.1.12 (04.12.2026): открыть видео с плейлистом текущей папки.
     * Свайп влево/вправо в плеере — следующее/предыдущее видео,
     * по окончании включается следующее автоматически.
     */
    private fun openVideoStream(item: FileManagerItem) {
        val allItems = viewModel.items.value ?: emptyList()
        val videos = allItems.filter { candidate ->
            !candidate.isFolder &&
                candidate.name.substringAfterLast('.', "").lowercase() in STREAMABLE_VIDEO_EXTENSIONS
        }
        val urls = ArrayList<String>()
        val titles = ArrayList<String>()
        var startIndex = 0
        for (video in videos) {
            val url = viewModel.getStreamUrl(video) ?: continue
            if (video.path == item.path) {
                startIndex = urls.size
            }
            urls.add(url)
            titles.add(video.name)
        }
        if (urls.isEmpty()) {
            Logger.log(TAG, "openVideoStream: no urls, fallback to download")
            openLocalFile(item)
            return
        }
        Logger.log(
            TAG,
            "openVideoStream: '${item.name}' — плейлист ${urls.size}, старт=$startIndex"
        )
        val intent = Intent(this, VideoPlayerActivity::class.java).apply {
            putStringArrayListExtra(VideoPlayerActivity.EXTRA_PLAYLIST, urls)
            putStringArrayListExtra(VideoPlayerActivity.EXTRA_TITLES, titles)
            putExtra(VideoPlayerActivity.EXTRA_START_INDEX, startIndex)
            // Совместимость с одиночным режимом
            putExtra(VideoPlayerActivity.EXTRA_URL, urls[startIndex])
            putExtra(VideoPlayerActivity.EXTRA_TITLE, item.name)
            putExtra(VideoPlayerActivity.EXTRA_MIME, getMimeType(item.name))
            putExtra(VideoPlayerActivity.EXTRA_AUTH_HEADER, viewModel.getAuthHeader())
            // galleryPath НЕ передаём: «Сохранить видео» тут не нужно —
            // скачивание доступно из долгого нажатия в файловом менеджере.
        }
        startActivity(intent)
    }

    /**
     * 🆕 v24.1.12 (04.12.2026): открыть фото со списком всех фото папки.
     * Свайп влево/вправо — следующее/предыдущее, зум двумя пальцами.
     */
    private fun openImageList(item: FileManagerItem) {
        val allItems = viewModel.items.value ?: emptyList()
        val images = allItems.filter { candidate ->
            !candidate.isFolder &&
                candidate.name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
        }
        val urls = ArrayList<String>()
        val titles = ArrayList<String>()
        var startIndex = 0
        for (image in images) {
            val url = viewModel.getStreamUrl(image) ?: continue
            if (image.path == item.path) {
                startIndex = urls.size
            }
            urls.add(url)
            titles.add(image.name)
        }
        if (urls.isEmpty()) {
            Logger.log(TAG, "openImageList: no urls, fallback to download")
            openLocalFile(item)
            return
        }
        Logger.log(
            TAG,
            "openImageList: '${item.name}' — список ${urls.size}, старт=$startIndex"
        )
        val intent = Intent(this, FullscreenImageActivity::class.java).apply {
            putStringArrayListExtra(FullscreenImageActivity.EXTRA_URLS, urls)
            putStringArrayListExtra(FullscreenImageActivity.EXTRA_TITLES, titles)
            putExtra(FullscreenImageActivity.EXTRA_START_INDEX, startIndex)
            putExtra(FullscreenImageActivity.EXTRA_AUTH_HEADER, viewModel.getAuthHeader())
            putExtra(FullscreenImageActivity.EXTRA_TITLE, item.name)
        }
        startActivity(intent)
    }

    /**
     * Открыть не-видео/не-фото файл: скачивание с прогрессом + системное приложение.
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
     * Отдать готовый файл системному приложению через FileProvider.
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
            "heic", "heif" -> "image/heic"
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

    /**
     * 🆕 v24.1.17 (08.12.2026): меню папки — 4 пункта.
     * Порядок: Копировать → Переместить → Переименовать → Удалить.
     */
    private fun showFolderActions(item: FileManagerItem) {
        val items = arrayOf(
            "💾 Копировать на телефон",
            "📂 Переместить на ПК",
            "✏️ Переименовать",
            "🗑 Удалить"
        )
        AlertDialog.Builder(this)
            .setTitle("📁 ${item.name}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> downloadFolderToDevice(item)
                    1 -> showMoveFolderDialog(item)
                    2 -> showRenameDialog(item)
                    3 -> confirmDelete(item)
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
     * Скачивание ПОТОКОМ с прогрессом (загрузка идёт в applicationScope).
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

    // ============================================================
    // 🆕 v24.1.17: СКАЧИВАНИЕ ПАПКИ НА ТЕЛЕФОН
    // ============================================================

    /**
     * 🆕 v24.1.17 (08.12.2026): рекурсивное скачивание папки в Downloads/BAZA/Имя_папки/.
     * Прогресс: «Скачано 3 из 10 файлов (45 % · 120 из 265 МБ)».
     */
    private fun downloadFolderToDevice(item: FileManagerItem) {
        Logger.log(TAG, "downloadFolderToDevice: ${item.name}")
        val dialog = AlertDialog.Builder(this)
            .setTitle("Скачивание папки")
            .setMessage("Подготовка…")
            .setCancelable(false)
            .setNegativeButton("Скрыть", null)
            .create()
        dialog.show()

        viewModel.downloadFolderStreaming(
            item = item,
            onProgress = { filesDone, filesTotal, bytesDone, bytesTotal ->
                runOnUiThread {
                    if (dialog.isShowing) {
                        dialog.setMessage(formatFolderProgress(filesDone, filesTotal, bytesDone, bytesTotal))
                    }
                }
            },
            onResult = { success, error ->
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (success) {
                        Toast.makeText(
                            this,
                            "Папка сохранена в Downloads/BAZA/${item.name}",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            error ?: "Не удалось скачать папку",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }

    /**
     * 🆕 v24.1.17: формат прогресса папки — «Скачано 3 из 10 файлов (45 % · 120 из 265 МБ)».
     */
    private fun formatFolderProgress(
        filesDone: Int,
        filesTotal: Int,
        bytesDone: Long,
        bytesTotal: Long
    ): String {
        val bytesDoneMb = bytesDone / (1024.0 * 1024.0)
        return if (bytesTotal > 0) {
            val bytesTotalMb = bytesTotal / (1024.0 * 1024.0)
            val percent = if (bytesTotal > 0) (bytesDone * 100 / bytesTotal).toInt() else 0
            String.format(
                Locale.getDefault(),
                "Скачано %d из %d файлов (%d %% · %.0f из %.0f МБ)",
                filesDone,
                filesTotal,
                percent,
                bytesDoneMb,
                bytesTotalMb
            )
        } else {
            String.format(
                Locale.getDefault(),
                "Скачано %d из %d файлов (%.0f МБ)",
                filesDone,
                filesTotal,
                bytesDoneMb
            )
        }
    }

    // ============================================================
    // 🆕 v24.1.17: ПЕРЕМЕЩЕНИЕ ПАПКИ НА ПК
    // ============================================================

    /**
     * 🆕 v24.1.17 (08.12.2026): диалог выбора целевой папки для перемещения.
     * Навигатор по папкам ПК: список папок + кнопка "⬆️ Вверх" + кнопка "🏠 В корень".
     * Хлебные крошки сверху показывают текущий путь.
     * Кнопка "📂 Переместить сюда" — подтверждение.
     */
    private fun showMoveFolderDialog(item: FileManagerItem) {
        Logger.log(TAG, "showMoveFolderDialog: ${item.name}")

        // Диалог выбора целевой папки
        val dialogView = layoutInflater.inflate(R.layout.dialog_move_webdav, null, false)
        val tvBreadcrumbs = dialogView.findViewById<TextView>(R.id.tvBreadcrumbs)
        val rvFolders = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvFolders)
        val btnGoUp = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnGoUp)
        val btnGoRoot = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnGoRoot)
        val btnMoveHere = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnMoveHere)
        val btnCancel = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnCancel)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Переместить «${item.name}»")
            .setView(dialogView)
            .setCancelable(true)
            .create()

        // Текущий путь в навигаторе (начинаем с корня)
        var currentNavPath = FileManagerRepository.ROOT_PATH

        // Адаптер для списка папок
        val folderAdapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<FolderViewHolder>() {
            private var folders: List<FileManagerItem> = emptyList()

            fun submitList(newFolders: List<FileManagerItem>) {
                folders = newFolders
                notifyDataSetChanged()
            }

            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): FolderViewHolder {
                val view = layoutInflater.inflate(R.layout.item_move_folder_webdav, parent, false)
                return FolderViewHolder(view)
            }

            override fun onBindViewHolder(holder: FolderViewHolder, position: Int) {
                val folder = folders[position]
                holder.tvFolderName.text = "📁 ${folder.name}"
                holder.itemView.setOnClickListener {
                    // Переход в подпапку
                    currentNavPath = folder.path
                    loadFoldersForMove(currentNavPath, tvBreadcrumbs, this, btnGoUp, btnGoRoot)
                }
            }

            override fun getItemCount(): Int = folders.size
        }

        rvFolders.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        rvFolders.adapter = folderAdapter

        // Кнопка "Вверх"
        btnGoUp.setOnClickListener {
            if (currentNavPath == FileManagerRepository.ROOT_PATH) {
                Toast.makeText(this, "Уже в корне", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parentPath = currentNavPath.substringBeforeLast('/')
                .ifEmpty { FileManagerRepository.ROOT_PATH }
            currentNavPath = parentPath
            loadFoldersForMove(currentNavPath, tvBreadcrumbs, folderAdapter, btnGoUp, btnGoRoot)
        }

        // Кнопка "В корень"
        btnGoRoot.setOnClickListener {
            currentNavPath = FileManagerRepository.ROOT_PATH
            loadFoldersForMove(currentNavPath, tvBreadcrumbs, folderAdapter, btnGoUp, btnGoRoot)
        }

        // Кнопка "Переместить сюда"
        btnMoveHere.setOnClickListener {
            // Нельзя перемещать в саму себя или в вложенную папку
            if (currentNavPath == item.path || currentNavPath.startsWith("${item.path}/")) {
                Toast.makeText(this, "Нельзя переместить папку в саму себя", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // Подтверждение
            AlertDialog.Builder(this)
                .setTitle("Переместить папку?")
                .setMessage("Переместить «${item.name}» в «$currentNavPath»?")
                .setPositiveButton("Переместить") { _, _ ->
                    viewModel.moveFolder(item, currentNavPath) { success, error ->
                        runOnUiThread {
                            if (success) {
                                Toast.makeText(this, "Папка перемещена", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            } else {
                                Toast.makeText(this, error ?: "Не удалось переместить", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }

        // Кнопка "Отмена"
        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()

        // Первоначальная загрузка списка папок
        loadFoldersForMove(currentNavPath, tvBreadcrumbs, folderAdapter, btnGoUp, btnGoRoot)
    }

    /**
     * 🆕 v24.1.17: загружает список папок для диалога перемещения.
     */
    private fun loadFoldersForMove(
        path: String,
        tvBreadcrumbs: TextView,
        adapter: androidx.recyclerview.widget.RecyclerView.Adapter<*>,
        btnGoUp: com.google.android.material.button.MaterialButton,
        btnGoRoot: com.google.android.material.button.MaterialButton
    ) {
        viewModel.listFoldersOnly(path) { folders ->
            runOnUiThread {
                if (folders == null) {
                    Toast.makeText(this, "Не удалось загрузить список папок", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }

                // Обновляем адаптер
                @Suppress("UNCHECKED_CAST")
                (adapter as? FolderAdapter)?.submitList(folders)

                // Обновляем хлебные крошки
                tvBreadcrumbs.text = if (path == FileManagerRepository.ROOT_PATH) {
                    "📂 Корень"
                } else {
                    "📂 Корень / ${path.substringAfterLast('/')}"
                }

                // Кнопка "Вверх" — скрыта в корне
                btnGoUp.visibility = if (path == FileManagerRepository.ROOT_PATH) View.GONE else View.VISIBLE
            }
        }
    }

    /**
     * 🆕 v24.1.17: ViewHolder для списка папок в диалоге перемещения.
     */
    inner class FolderViewHolder(view: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(view) {
        val tvFolderName: TextView = view.findViewById(R.id.tvFolderName)
    }

    /**
     * 🆕 v24.1.17: интерфейс адаптера для списка папок.
     */
    interface FolderAdapter {
        fun submitList(folders: List<FileManagerItem>)
    }
}
