package com.family.base.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.family.base.R
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.model.FileManagerItem
import com.family.base.data.repository.FileManagerRepository
import com.family.base.data.repository.LocalGalleryRepository
import com.family.base.databinding.ActivityFileManagerBinding
import com.family.base.ui.adapter.FileManagerAdapter
import com.family.base.ui.viewmodel.FileManagerViewModel
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 🆕 v23.4.9: экран файлового менеджера «📁 Файловый менеджер».
 *
 * Два режима в одном экране: ПК (WebDAV) и ТЕЛЕФОН (/Pictures).
 * Навигация внутри одного экрана, «Назад» — на уровень выше.
 *
 * 🆕 v24.2.9: галерея телефона, копирование в обе стороны, выбор папки.
 * 🆕 v24.2.9-actions: ДЕЙСТВИЯ ИЗ ПРОСМОТРА (фото/видео на весь экран).
 *
 *   Просмотрщики (FullscreenImageActivity, VideoPlayerActivity) при долгом
 *   нажатии показывают меню и возвращают сюда команду через setResult:
 *     Copy   — копировать в другую сторону (выбор папки);
 *     Move   — копировать + удалить исходник;
 *     Delete — удалить с подтверждением;
 *     Download — (ПК) скачать в Downloads/BAZA.
 *
 *   Здесь же — вся обработка: выбор папки, прогресс, удаление, обновление списка.
 */
class FileManagerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "FileManagerActivity"
        const val EXTRA_PATH = "file_manager_path"
        const val EXTRA_LOCAL_MODE = "file_manager_local_mode"
        private const val ZEROTIER_PACKAGE = "com.zerotier.one"

        /** Виртуальный путь пункта «Галерея телефона» (в ПК-листе). */
        private const val LOCAL_GALLERY_MARKER = "local://gallery"

        private const val LOCAL_GALLERY_TITLE = "📱 Галерея телефона"

        private val STREAMABLE_VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts", "m3u8", "avi"
        )

        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif"
        )
    }

    private lateinit var binding: ActivityFileManagerBinding
    private lateinit var viewModel: FileManagerViewModel
    private lateinit var adapter: FileManagerAdapter

    private lateinit var pcRepository: FileManagerRepository
    private val localRepository = LocalGalleryRepository()

    private var currentPath: String = FileManagerRepository.ROOT_PATH
    private var localMode: Boolean = false

    /**
     * 🆕 v24.2.9-actions: результат из просмотрщика фото/видео.
     * Просмотрщик ничего не делает сам — возвращает команду сюда.
     */
    private val viewerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult

        val action = data.getStringExtra(FullscreenImageActivity.EXTRA_RESULT_ACTION)
        val path = data.getStringExtra(FullscreenImageActivity.EXTRA_RESULT_PATH)
        val isLocal = data.getBooleanExtra(FullscreenImageActivity.EXTRA_RESULT_IS_LOCAL, false)

        Logger.log(TAG, "viewer result: action=$action, path=$path, isLocal=$isLocal")

        if (action.isNullOrBlank() || path.isNullOrBlank()) return@registerForActivityResult
        handleViewerAction(action, path, isLocal)
    }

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
        pcRepository = FileManagerRepository(
            AppDatabase.getInstance(applicationContext),
            TokenStorage(this)
        )

        localMode = intent.getBooleanExtra(EXTRA_LOCAL_MODE, false)
        currentPath = intent.getStringExtra(EXTRA_PATH)?.takeIf { it.isNotEmpty() }
            ?: if (localMode) LocalGalleryRepository.ROOT_DIR else FileManagerRepository.ROOT_PATH

        Logger.log(TAG, "onCreate: path=$currentPath, localMode=$localMode")

        setupToolbar()
        setupRecyclerView()
        setupSwipeRefresh()
        setupListeners()
        setupBackHandler()
        observeViewModel()

        loadCurrentFolder()
        viewModel.cleanupCache()

        Logger.log(TAG, "=== FileManagerActivity onCreate FINISHED ===")
    }

    // ============================================================
    // НАВИГАЦИЯ
    // ============================================================

    private fun loadCurrentFolder() {
        if (localMode) {
            viewModel.openLocalFolder(currentPath)
        } else {
            viewModel.openFolder(currentPath)
        }
    }

    private fun openInPlace(path: String, local: Boolean) {
        Logger.log(TAG, "openInPlace: path=$path, local=$local")

        localMode = local
        currentPath = path
        supportActionBar?.title = buildTitle()

        loadCurrentFolder()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        supportActionBar?.title = buildTitle()

        binding.toolbar.setNavigationOnClickListener {
            Logger.log(TAG, "toolbar up clicked")
            navigateUp()
        }

        binding.btnRefresh.setOnClickListener {
            Logger.log(TAG, "refresh clicked")
            viewModel.refresh()
        }

        binding.btnAddFolder.setOnClickListener {
            Logger.log(TAG, "btnAddFolder clicked")
            showCreateFolderDialog()
        }
    }

    private fun buildTitle(): String {
        return when {
            localMode && currentPath == LocalGalleryRepository.ROOT_DIR -> LOCAL_GALLERY_TITLE
            localMode -> currentPath.substringAfterLast('/')
            currentPath == FileManagerRepository.ROOT_PATH -> getString(R.string.file_manager_title)
            else -> currentPath.substringAfterLast('/')
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Logger.log(TAG, "system back pressed")
                if (canGoUp()) {
                    navigateUp()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun canGoUp(): Boolean {
        val root = if (localMode) LocalGalleryRepository.ROOT_DIR else FileManagerRepository.ROOT_PATH
        return currentPath.trimEnd('/') != root.trimEnd('/')
    }

    private fun navigateUp() {
        if (!canGoUp()) {
            finish()
            return
        }

        val root = if (localMode) LocalGalleryRepository.ROOT_DIR else FileManagerRepository.ROOT_PATH
        val parent = currentPath.trimEnd('/').substringBeforeLast('/').ifEmpty { root }

        Logger.log(TAG, "navigateUp: $currentPath → $parent")
        openInPlace(parent, localMode)
    }

    // ============================================================
    // СПИСОК
    // ============================================================

    private fun setupRecyclerView() {
        adapter = FileManagerAdapter(
            onFolderClick = { item -> onFolderClick(item) },
            onFileClick = { item -> openFile(item) },
            onFolderLongClick = { item -> showFolderActions(item) },
            onFileLongClick = { item -> showFileActions(item) }
        )

        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = adapter
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            Logger.log(TAG, "swipe refresh")
            viewModel.refresh()
        }
    }

    private fun setupListeners() {
        binding.btnRetry.setOnClickListener { viewModel.retry() }
        binding.btnErrorRetry.setOnClickListener { viewModel.retry() }
        binding.btnConnectZeroTier.setOnClickListener { openZeroTier() }
    }

    private fun observeViewModel() {
        viewModel.items.observe(this) { items ->
            val display = buildDisplayList(items)
            Logger.log(TAG, "items observed: ${items.size} (с виртуальными: ${display.size})")
            adapter.submitList(display)
            updateUiState(items)
        }

        viewModel.isLoading.observe(this) { loading ->
            val itemsEmpty = viewModel.items.value.isNullOrEmpty()
            binding.progressBar.visibility = if (loading && itemsEmpty) View.VISIBLE else View.GONE
            if (!loading && binding.swipeRefresh.isRefreshing) {
                binding.swipeRefresh.isRefreshing = false
            }
        }

        viewModel.error.observe(this) { error ->
            if (!error.isNullOrEmpty()) {
                Logger.log(TAG, "error observed: $error")
                if (viewModel.items.value.isNullOrEmpty()) {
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
            if (!connected && !localMode) {
                if (viewModel.items.value.isNullOrEmpty()) {
                    binding.vpnErrorState.visibility = View.VISIBLE
                    binding.emptyState.visibility = View.GONE
                    binding.errorState.visibility = View.GONE
                }
            } else {
                binding.vpnErrorState.visibility = View.GONE
            }
        }
    }

    private fun buildDisplayList(items: List<FileManagerItem>): List<FileManagerItem> {
        if (localMode) return items
        if (currentPath != FileManagerRepository.ROOT_PATH) return items

        val gallery = FileManagerItem(
            name = LOCAL_GALLERY_TITLE,
            path = LOCAL_GALLERY_MARKER,
            isFolder = true,
            sizeBytes = null,
            lastModifiedMillis = null
        )
        return listOf(gallery) + items
    }

    private fun updateUiState(items: List<FileManagerItem>) {
        val isEmpty = items.isEmpty()
        val isLoading = viewModel.isLoading.value == true
        val hasError = !viewModel.error.value.isNullOrEmpty()
        val isVpnConnected = viewModel.isVpnConnected.value == true

        when {
            !localMode && !isVpnConnected -> {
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

    // ============================================================
    // КЛИКИ
    // ============================================================

    private fun onFolderClick(item: FileManagerItem) {
        if (item.path == LOCAL_GALLERY_MARKER) {
            Logger.log(TAG, "onFolderClick: открываем галерею телефона")
            openInPlace(LocalGalleryRepository.ROOT_DIR, local = true)
            return
        }

        Logger.log(TAG, "openSubfolder: ${item.name} → ${item.path}")
        openInPlace(item.path, localMode)
    }

    private fun openFile(item: FileManagerItem) {
        Logger.log(TAG, "openFile: ${item.name} (${item.path})")

        if (!localMode && viewModel.isVpnConnected.value != true) {
            Toast.makeText(this, "Нет подключения к ПК", Toast.LENGTH_SHORT).show()
            return
        }

        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.US)

        if (ext in STREAMABLE_VIDEO_EXTENSIONS) {
            openVideo(item)
            return
        }

        if (ext in IMAGE_EXTENSIONS) {
            openImages(item)
            return
        }

        if (localMode) {
            openLocalWithSystemApp(File(item.path))
        } else {
            openRemoteWithSystemApp(item)
        }
    }

    // ============================================================
    // ПРОСМОТР ВИДЕО И ФОТО
    // ============================================================

    private fun openVideo(item: FileManagerItem) {
        val siblings = (viewModel.items.value ?: emptyList()).filter { candidate ->
            !candidate.isFolder &&
                candidate.name.substringAfterLast('.', "").lowercase(Locale.US) in STREAMABLE_VIDEO_EXTENSIONS
        }

        val urls = ArrayList<String>()
        val titles = ArrayList<String>()
        val paths = ArrayList<String>()
        var startIndex = 0

        for (video in siblings) {
            val url = if (localMode) Uri.fromFile(File(video.path)).toString() else viewModel.getStreamUrl(video)
            if (url.isNullOrEmpty()) continue
            if (video.path == item.path) startIndex = urls.size
            urls.add(url)
            titles.add(video.name)
            paths.add(video.path)
        }

        if (urls.isEmpty()) {
            Toast.makeText(this, "Не удалось открыть видео", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, VideoPlayerActivity::class.java).apply {
            putStringArrayListExtra(VideoPlayerActivity.EXTRA_PLAYLIST, urls)
            putStringArrayListExtra(VideoPlayerActivity.EXTRA_TITLES, titles)
            putStringArrayListExtra(VideoPlayerActivity.EXTRA_SOURCE_PATHS, paths)
            putExtra(VideoPlayerActivity.EXTRA_IS_LOCAL, localMode)
            putExtra(VideoPlayerActivity.EXTRA_START_INDEX, startIndex)
            putExtra(VideoPlayerActivity.EXTRA_URL, urls[startIndex])
            putExtra(VideoPlayerActivity.EXTRA_TITLE, item.name)
            putExtra(VideoPlayerActivity.EXTRA_MIME, getMimeType(item.name))
            if (!localMode) {
                putExtra(VideoPlayerActivity.EXTRA_AUTH_HEADER, viewModel.getAuthHeader())
            }
        }
        viewerLauncher.launch(intent)
    }

    private fun openImages(item: FileManagerItem) {
        val siblings = (viewModel.items.value ?: emptyList()).filter { candidate ->
            !candidate.isFolder &&
                candidate.name.substringAfterLast('.', "").lowercase(Locale.US) in IMAGE_EXTENSIONS
        }

        val urls = ArrayList<String>()
        val titles = ArrayList<String>()
        val paths = ArrayList<String>()
        var startIndex = 0

        for (image in siblings) {
            val url = if (localMode) Uri.fromFile(File(image.path)).toString() else viewModel.getStreamUrl(image)
            if (url.isNullOrEmpty()) continue
            if (image.path == item.path) startIndex = urls.size
            urls.add(url)
            titles.add(image.name)
            paths.add(image.path)
        }

        if (urls.isEmpty()) {
            Toast.makeText(this, "Не удалось открыть фото", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, FullscreenImageActivity::class.java).apply {
            putStringArrayListExtra(FullscreenImageActivity.EXTRA_URLS, urls)
            putStringArrayListExtra(FullscreenImageActivity.EXTRA_TITLES, titles)
            putStringArrayListExtra(FullscreenImageActivity.EXTRA_SOURCE_PATHS, paths)
            putExtra(FullscreenImageActivity.EXTRA_IS_LOCAL, localMode)
            putExtra(FullscreenImageActivity.EXTRA_START_INDEX, startIndex)
            putExtra(FullscreenImageActivity.EXTRA_TITLE, item.name)
            if (!localMode) {
                putExtra(FullscreenImageActivity.EXTRA_AUTH_HEADER, viewModel.getAuthHeader())
            }
        }
        viewerLauncher.launch(intent)
    }

    // ============================================================
    // 🆕 v24.2.9-actions: ОБРАБОТКА КОМАНД ИЗ ПРОСМОТРЩИКА
    // ============================================================

    private fun handleViewerAction(action: String, path: String, isLocal: Boolean) {
        when (action) {
            FullscreenImageActivity.ACTION_DELETE -> confirmDeleteByPath(path, isLocal)
            FullscreenImageActivity.ACTION_DOWNLOAD -> downloadRemoteToDownloads(path)
            FullscreenImageActivity.ACTION_COPY -> startCopyToOtherSide(path, isLocal, move = false)
            FullscreenImageActivity.ACTION_MOVE -> startCopyToOtherSide(path, isLocal, move = true)
            else -> Logger.log(TAG, "handleViewerAction: неизвестное действие $action")
        }
    }

    private fun itemFromPath(path: String): FileManagerItem {
        return FileManagerItem(
            name = path.substringAfterLast('/'),
            path = path,
            isFolder = false,
            sizeBytes = null,
            lastModifiedMillis = null
        )
    }

    /** Удалить файл, выбранный в просмотрщике, с подтверждением. */
    private fun confirmDeleteByPath(path: String, isLocal: Boolean) {
        val name = path.substringAfterLast('/')
        AlertDialog.Builder(this)
            .setTitle("Удалить «$name»?")
            .setMessage("Это действие нельзя отменить.")
            .setPositiveButton("Удалить") { _, _ ->
                lifecycleScope.launch {
                    val ok = if (isLocal) {
                        localRepository.delete(path)
                    } else {
                        withContext(Dispatchers.IO) { pcRepository.deleteFile(path) }
                    }
                    Toast.makeText(
                        this@FileManagerActivity,
                        if (ok) "Удалено" else "Не удалось удалить",
                        Toast.LENGTH_SHORT
                    ).show()
                    viewModel.refresh()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Скачать файл с ПК в Downloads/BAZA (кнопка из просмотрщика). */
    private fun downloadRemoteToDownloads(path: String) {
        downloadFile(itemFromPath(path))
    }

    /**
     * Копирование или перемещение файла (из просмотрщика) на другую сторону:
     * телефон → ПК или ПК → телефон. Выбор папки — как обычно.
     */
    private fun startCopyToOtherSide(path: String, fromLocal: Boolean, move: Boolean) {
        val item = itemFromPath(path)
        if (fromLocal) {
            startCopyLocalToPc(item, move)
        } else {
            startCopyPcToLocal(item, move)
        }
    }

    // ============================================================
    // ПРОЧИЕ ФАЙЛЫ (не фото/видео)
    // ============================================================

    private fun openRemoteWithSystemApp(item: FileManagerItem) {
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
                    if (dialog.isShowing) dialog.setMessage(formatProgress(downloaded, total))
                }
            },
            onResult = { file ->
                if (dialog.isShowing) dialog.dismiss()
                if (file == null) {
                    Toast.makeText(this, "Не удалось скачать файл", Toast.LENGTH_SHORT).show()
                    return@prepareFileForOpen
                }
                openWithSystemApp(file, getMimeType(item.name))
            }
        )
    }

    private fun openLocalWithSystemApp(file: File) {
        if (!file.exists()) {
            Toast.makeText(this, "Файл не найден", Toast.LENGTH_SHORT).show()
            return
        }
        openWithSystemApp(file, getMimeType(file.name))
    }

    private fun openWithSystemApp(file: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
                Logger.log(TAG, "openWithSystemApp: launched for '${file.name}' (mime=$mime)")
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Нет приложения для открытия файла", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Logger.log(TAG, "openWithSystemApp error: ${e.message}", e)
            Toast.makeText(this, "Ошибка открытия файла", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================================================
    // МЕНЮ ДЕЙСТВИЙ (долгое нажатие в списке)
    // ============================================================

    private fun showFolderActions(item: FileManagerItem) {
        if (item.path == LOCAL_GALLERY_MARKER) {
            Toast.makeText(this, "Это системный пункт, его нельзя изменить", Toast.LENGTH_SHORT).show()
            return
        }

        val actions = if (localMode) {
            arrayOf("📤 Отправить на ПК…", "📁 Переместить на ПК…", "✏️ Переименовать", "🗑 Удалить")
        } else {
            arrayOf("📥 Скачать в галерею…", "📁 Переместить в галерею…", "✏️ Переименовать", "🗑 Удалить")
        }

        AlertDialog.Builder(this)
            .setTitle("📁 ${item.name}")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> if (localMode) startCopyLocalToPc(item, move = false) else startCopyPcToLocal(item, move = false)
                    1 -> if (localMode) startCopyLocalToPc(item, move = true) else startCopyPcToLocal(item, move = true)
                    2 -> showRenameDialog(item)
                    3 -> confirmDelete(item)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showFileActions(item: FileManagerItem) {
        val actions = if (localMode) {
            arrayOf("📤 Отправить на ПК…", "📁 Переместить на ПК…", "✏️ Переименовать", "🗑 Удалить")
        } else {
            arrayOf(
                "📥 Скачать в галерею…",
                "📁 Переместить в галерею…",
                "💾 Скачать в Загрузки",
                "✏️ Переименовать",
                "🗑 Удалить"
            )
        }

        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(actions) { _, which ->
                if (localMode) {
                    when (which) {
                        0 -> startCopyLocalToPc(item, move = false)
                        1 -> startCopyLocalToPc(item, move = true)
                        2 -> showRenameDialog(item)
                        3 -> confirmDelete(item)
                    }
                } else {
                    when (which) {
                        0 -> startCopyPcToLocal(item, move = false)
                        1 -> startCopyPcToLocal(item, move = true)
                        2 -> downloadFile(item)
                        3 -> showRenameDialog(item)
                        4 -> confirmDelete(item)
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ============================================================
    // КОПИРОВАНИЕ И ПЕРЕМЕЩЕНИЕ
    // ============================================================

    private fun startCopyLocalToPc(item: FileManagerItem, move: Boolean) {
        FolderPickerDialog(
            context = this,
            scope = lifecycleScope,
            rootPath = FileManagerRepository.ROOT_PATH,
            title = if (move) "Куда переместить на ПК" else "Куда отправить на ПК",
            listFolders = { path ->
                pcRepository.listAll(path, currentUserName()).getOrNull() ?: emptyList()
            },
            onPicked = { dest ->
                Logger.log(TAG, "copy/move local→pc: '${item.name}' → $dest (move=$move)")
                if (move) {
                    viewModel.buildLocalToPcPlan(listOf(item), dest) { plan ->
                        handlePlan(plan, moveSourcePath = item.path)
                    }
                } else {
                    viewModel.buildLocalToPcPlan(listOf(item), dest) { plan ->
                        handlePlan(plan, moveSourcePath = null)
                    }
                }
            }
        ).show()
    }

    private fun startCopyPcToLocal(item: FileManagerItem, move: Boolean) {
        FolderPickerDialog(
            context = this,
            scope = lifecycleScope,
            rootPath = LocalGalleryRepository.ROOT_DIR,
            title = if (move) "Куда переместить в галерею" else "Куда скачать в галерею",
            listFolders = { path ->
                localRepository.list(path).getOrNull() ?: emptyList()
            },
            onPicked = { dest ->
                Logger.log(TAG, "copy/move pc→local: '${item.name}' → $dest (move=$move)")
                if (move) {
                    viewModel.buildPcToLocalPlan(listOf(item), dest) { plan ->
                        handlePlan(plan, moveSourcePath = item.path)
                    }
                } else {
                    viewModel.buildPcToLocalPlan(listOf(item), dest) { plan ->
                        handlePlan(plan, moveSourcePath = null)
                    }
                }
            }
        ).show()
    }

    private fun handlePlan(plan: FileManagerViewModel.CopyPlan, moveSourcePath: String?) {
        if (plan.entries.isEmpty()) {
            Toast.makeText(this, "Нечего копировать (пустая папка)", Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val conflicts = viewModel.countConflicts(plan)
            runOnUiThread {
                if (conflicts == 0) {
                    executeCopy(plan, overwrite = true, moveSourcePath = moveSourcePath)
                } else {
                    askOverwrite(conflicts) { overwrite ->
                        executeCopy(plan, overwrite = overwrite, moveSourcePath = moveSourcePath)
                    }
                }
            }
        }
    }

    private fun askOverwrite(conflicts: Int, onDecision: (Boolean) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Файлы уже есть")
            .setMessage("В месте назначения уже есть файлов: $conflicts.\n\nЧто сделать?")
            .setPositiveButton("Перезаписать") { _, _ -> onDecision(true) }
            .setNeutralButton("Пропустить") { _, _ -> onDecision(false) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun executeCopy(
        plan: FileManagerViewModel.CopyPlan,
        overwrite: Boolean,
        moveSourcePath: String?
    ) {
        val total = plan.entries.size

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (moveSourcePath != null) "Перемещение" else "Копирование")
            .setMessage("0 из $total")
            .setCancelable(false)
            .setNegativeButton("Скрыть", null)
            .create()
        dialog.show()

        viewModel.executeCopyPlan(
            plan = plan,
            overwrite = overwrite,
            onProgress = { done, all, name ->
                runOnUiThread {
                    if (dialog.isShowing) {
                        dialog.setMessage("$done из $all\n$name")
                    }
                }
            },
            onResult = { success, message ->
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()

                    if (success && moveSourcePath != null) {
                        deleteSourceAfterCopy(plan, moveSourcePath)
                    } else {
                        Toast.makeText(
                            this,
                            message ?: if (success) "Готово" else "Ошибка копирования",
                            Toast.LENGTH_LONG
                        ).show()
                        viewModel.refresh()
                    }
                }
            }
        )
    }

    /**
     * 🆕 v24.2.9-actions: после успешного копирования удаляем исходник
     * (перемещение). Удаляем только если копирование прошло без ошибок.
     */
    private fun deleteSourceAfterCopy(
        plan: FileManagerViewModel.CopyPlan,
        sourcePath: String
    ) {
        lifecycleScope.launch {
            val deleted = if (plan.direction == FileManagerViewModel.CopyDirection.LOCAL_TO_PC) {
                localRepository.delete(sourcePath)
            } else {
                withContext(Dispatchers.IO) { pcRepository.deleteFile(sourcePath) }
            }

            Logger.log(TAG, "deleteSourceAfterCopy: '$sourcePath' deleted=$deleted")
            Toast.makeText(
                this@FileManagerActivity,
                if (deleted) "Перемещено" else "Скопировано, но исходник не удалён",
                Toast.LENGTH_LONG
            ).show()

            viewModel.refresh()
        }
    }

    private fun currentUserName(): String? = TokenStorage(this).getCurrentUser()

    // ============================================================
    // СОЗДАНИЕ ПАПКИ, СКАЧИВАНИЕ, ПЕРЕИМЕНОВАНИЕ, УДАЛЕНИЕ
    // ============================================================

    private fun showCreateFolderDialog() {
        if (!localMode && viewModel.isVpnConnected.value != true) {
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
                            Toast.makeText(this, "Папка «$name» создана", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, error ?: "Не удалось создать папку", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun downloadFile(item: FileManagerItem) {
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
                    if (dialog.isShowing) dialog.setMessage(formatProgress(downloaded, total))
                }
            },
            onResult = { success, error ->
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (success) {
                        Toast.makeText(this, "Файл сохранён в Downloads/BAZA", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, error ?: "Не удалось скачать", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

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

    private fun getMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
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

    private fun openZeroTier() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(ZEROTIER_PACKAGE)
            if (intent != null) {
                startActivity(intent)
            } else {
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
