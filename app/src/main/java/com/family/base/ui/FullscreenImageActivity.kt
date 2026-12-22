package com.family.base.ui

import android.Manifest
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import coil.load
import com.family.base.BaseApplication
import com.family.base.R
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.repository.FileManagerRepository
import com.family.base.data.repository.GalleryRepository
import com.family.base.data.repository.LocalGalleryRepository
import com.family.base.util.Logger
import com.github.chrisbanes.photoview.PhotoView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Полноэкранный просмотр изображения.
 *
 * 🆕 v20.4.9: режимы: локальный файл, URL, путь на Диске (галерея).
 * 🆕 v20.5.12: кнопки «Сохранить/Поделиться/Информация» (только галерея).
 * 🆕 v24.1.12: РЕЖИМ СПИСКА — просмотр фото папки свайпом (файловый менеджер).
 * 🆕 v24.2.9: ДЕЙСТВИЯ ИЗ ПРОСМОТРА (долгое нажатие): отправить на ПК /
 *   скачать в галерею, переместить, удалить.
 *
 * 🆕 v24.2.9-fix: УДАЛЕНИЕ НЕ ЗАКРЫВАЕТ ПРОСМОТР.
 *   Раньше удаление возвращало команду в файловый менеджер и просмотр
 *   закрывался (выкидывало в список). Теперь:
 *    - после подтверждения файл удаляется ЗДЕСЬ;
 *    - из списка убирается текущий кадр, и сразу открывается следующий
 *      (или предыдущий, если удалили последний);
 *    - если кадров не осталось — просмотр закрывается;
 *    - менеджеру отправляется RESULT с ACTION_REFRESH, чтобы он обновил список.
 *
 *   Копирование/перемещение по-прежнему возвращаются в менеджер (там выбор папки).
 */
class FullscreenImageActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_IMAGE_URL = "image_url"
        const val EXTRA_GALLERY_PATH = "gallery_path"
        const val EXTRA_TITLE = "title"

        const val EXTRA_FILE_URL = "file_url"
        const val EXTRA_SIZE_BYTES = "size_bytes"
        const val EXTRA_CREATED_MILLIS = "created_millis"

        // режим списка (файловый менеджер)
        const val EXTRA_URLS = "image_urls"
        const val EXTRA_TITLES = "image_titles"
        const val EXTRA_START_INDEX = "image_start_index"
        const val EXTRA_AUTH_HEADER = "image_auth_header"

        // контекст для действий
        const val EXTRA_IS_LOCAL = "image_is_local"
        const val EXTRA_SOURCE_PATHS = "image_source_paths"

        // результат для FileManagerActivity
        const val EXTRA_RESULT_ACTION = "result_action"
        const val EXTRA_RESULT_PATH = "result_path"
        const val EXTRA_RESULT_IS_LOCAL = "result_is_local"

        const val ACTION_COPY = "copy"
        const val ACTION_MOVE = "move"
        const val ACTION_DELETE = "delete"
        const val ACTION_DOWNLOAD = "download"
        /** 🆕 v24.2.9-fix: список изменился (что-то удалено) — обнови. */
        const val ACTION_REFRESH = "refresh"

        private const val TAG = "FullscreenImage"

        private const val DISMISS_THRESHOLD_RATIO = 0.25f
        private const val ZOOM_THRESHOLD = 1.05f
        private const val SWIPE_START_DP = 24f
        private const val SWIPE_HORIZONTAL_DP = 70f

        private const val REQ_WRITE_STORAGE = 1001
        private const val SHARE_DIR = "shared"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var photoContainer: FrameLayout
    private lateinit var photoView: PhotoView
    private lateinit var tvHint: TextView
    private lateinit var tvTitle: TextView
    private lateinit var btnClose: ImageView

    private lateinit var bottomPanel: LinearLayout
    private lateinit var btnSave: ImageButton
    private lateinit var btnShare: ImageButton
    private lateinit var btnInfo: ImageButton
    private lateinit var progressOverlay: ProgressBar

    private var isDragging = false
    private var dragStartY = 0f
    private var currentTranslationY = 0f
    private var dismissThreshold = 0f
    private var swipeStartThreshold = 0f

    private var isSwipingHorizontal = false
    private var dragStartX = 0f
    private var currentTranslationX = 0f
    private var horizontalThreshold = 0f

    private var currentGalleryPath: String? = null
    private var currentFileUrl: String? = null
    private var currentTitle: String? = null
    private var currentSizeBytes: Long? = null
    private var currentCreatedMillis: Long? = null

    private var imageUrls: List<String> = emptyList()
    private var imageTitles: List<String> = emptyList()
    private var currentIndex: Int = 0
    private var authHeader: String? = null

    private var isLocalSource: Boolean = false
    private var sourcePaths: List<String> = emptyList()
    private var currentSourcePath: String? = null

    /** 🆕 v24.2.9-fix: что-то изменили (удалили) — менеджеру нужно обновить список. */
    private var contentChanged: Boolean = false

    private var gestureDetector: GestureDetector? = null

    private lateinit var repository: GalleryRepository
    private val localGalleryRepository = LocalGalleryRepository()
    private lateinit var pcRepository: FileManagerRepository

    private var isSaving = false
    private var isSharing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== FullscreenImageActivity onCreate START ===")

        setContentView(R.layout.activity_fullscreen_image)

        rootContainer = findViewById(R.id.rootContainer)
        photoContainer = findViewById(R.id.photoContainer)
        photoView = findViewById(R.id.photoView)
        tvHint = findViewById(R.id.tvHint)
        tvTitle = findViewById(R.id.tvTitle)
        btnClose = findViewById(R.id.btnClose)

        repository = GalleryRepository(AppDatabase.getInstance(this))
        pcRepository = FileManagerRepository(AppDatabase.getInstance(this), TokenStorage(this))

        currentGalleryPath = intent.getStringExtra(EXTRA_GALLERY_PATH)
        val imageUrl = intent.getStringExtra(EXTRA_IMAGE_URL)
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
        currentTitle = intent.getStringExtra(EXTRA_TITLE)
        currentFileUrl = intent.getStringExtra(EXTRA_FILE_URL)
        currentSizeBytes = intent.getLongExtra(EXTRA_SIZE_BYTES, -1L).takeIf { it >= 0 }
        currentCreatedMillis = intent.getLongExtra(EXTRA_CREATED_MILLIS, -1L).takeIf { it >= 0 }

        val urlsFromIntent = intent.getStringArrayListExtra(EXTRA_URLS)
        val titlesFromIntent = intent.getStringArrayListExtra(EXTRA_TITLES)
        val pathsFromIntent = intent.getStringArrayListExtra(EXTRA_SOURCE_PATHS)
        isLocalSource = intent.getBooleanExtra(EXTRA_IS_LOCAL, false)
        authHeader = intent.getStringExtra(EXTRA_AUTH_HEADER)

        if (!urlsFromIntent.isNullOrEmpty()) {
            imageUrls = urlsFromIntent
            imageTitles = titlesFromIntent ?: emptyList()
            sourcePaths = pathsFromIntent ?: emptyList()
            currentIndex = intent.getIntExtra(EXTRA_START_INDEX, 0)
                .coerceIn(0, imageUrls.size - 1)
        }

        val density = resources.displayMetrics.density
        dismissThreshold = resources.displayMetrics.heightPixels * DISMISS_THRESHOLD_RATIO
        swipeStartThreshold = SWIPE_START_DP * density
        horizontalThreshold = SWIPE_HORIZONTAL_DP * density

        tvTitle.text = currentTitle ?: ""
        btnClose.setOnClickListener { finish() }

        setupBottomPanel()
        setupProgressOverlay()
        setupLongPress()

        when {
            imageUrls.isNotEmpty() -> {
                Logger.log(
                    TAG,
                    "Режим списка: ${imageUrls.size} фото, старт=$currentIndex, local=$isLocalSource, " +
                        "auth=${if (authHeader.isNullOrEmpty()) "нет" else "есть"}"
                )
                showImage(currentIndex)
            }
            !currentGalleryPath.isNullOrEmpty() -> {
                loadFromWebDav(currentGalleryPath!!)
            }
            !imageUrl.isNullOrEmpty() -> {
                photoView.load(imageUrl) {
                    crossfade(true)
                    placeholder(R.drawable.ic_item_default)
                    error(R.drawable.ic_item_default)
                }
            }
            !imagePath.isNullOrEmpty() -> {
                val loaded = loadFromFile(imagePath)
                if (!loaded) {
                    finish()
                    return
                }
            }
            else -> {
                Logger.log(TAG, "No image path, URL or gallery path provided")
                finish()
                return
            }
        }

        hideSystemBars()
        Logger.log(TAG, "=== FullscreenImageActivity onCreate FINISHED ===")
    }

    // ============================================================
    // ДОЛГОЕ НАЖАТИЕ → МЕНЮ ДЕЙСТВИЙ
    // ============================================================

    private fun setupLongPress() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onLongPress(e: MotionEvent) {
                Logger.log(TAG, "long press на фото")
                showViewerActions()
            }
        })
    }

    private fun showViewerActions() {
        val path = currentSourcePath
        if (path.isNullOrBlank()) {
            Logger.log(TAG, "showViewerActions: нет пути файла — меню недоступно")
            return
        }

        val name = imageTitles.getOrNull(currentIndex)
            ?: path.substringAfterLast('/')

        val actions = if (isLocalSource) {
            arrayOf(
                "📤 Отправить на ПК…",
                "📁 Переместить в папку…",
                "🗑 Удалить"
            )
        } else {
            arrayOf(
                "📥 Скачать в галерею…",
                "📁 Переместить в папку ПК…",
                "💾 Скачать в Загрузки",
                "🗑 Удалить на ПК"
            )
        }

        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(actions) { _, which ->
                val action = if (isLocalSource) {
                    when (which) {
                        0 -> ACTION_COPY
                        1 -> ACTION_MOVE
                        else -> ACTION_DELETE
                    }
                } else {
                    when (which) {
                        0 -> ACTION_COPY
                        1 -> ACTION_MOVE
                        2 -> ACTION_DOWNLOAD
                        else -> ACTION_DELETE
                    }
                }

                Logger.log(TAG, "showViewerActions: action=$action, path=$path, local=$isLocalSource")

                // 🆕 v24.2.9-fix: удаление делаем ЗДЕСЬ и остаёмся в просмотре.
                if (action == ACTION_DELETE) {
                    confirmDeleteCurrent(name, path)
                } else {
                    returnResult(action, path)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * 🆕 v24.2.9-fix: подтверждение и удаление текущего кадра
     * с переходом к следующему (без выхода в список).
     */
    private fun confirmDeleteCurrent(name: String, path: String) {
        AlertDialog.Builder(this)
            .setTitle("Удалить «$name»?")
            .setMessage("Файл будет удалён навсегда.")
            .setPositiveButton("Удалить") { _, _ -> performDeleteCurrent(path) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun performDeleteCurrent(path: String) {
        val removedIndex = currentIndex

        lifecycleScope.launch {
            val deleted = if (isLocalSource) {
                localGalleryRepository.delete(path)
            } else {
                withContext(Dispatchers.IO) { pcRepository.deleteFile(path) }
            }

            if (!deleted) {
                Logger.log(TAG, "performDeleteCurrent: не удалось удалить '$path'")
                Toast.makeText(this@FullscreenImageActivity, "Не удалось удалить", Toast.LENGTH_SHORT).show()
                return@launch
            }

            Logger.log(TAG, "performDeleteCurrent: удалено '$path' (index=$removedIndex)")
            contentChanged = true
            Toast.makeText(this@FullscreenImageActivity, "Удалено", Toast.LENGTH_SHORT).show()

            // убираем кадр из списка
            val newUrls = imageUrls.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }
            val newTitles = imageTitles.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }
            val newPaths = sourcePaths.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }

            if (newUrls.isEmpty()) {
                Logger.log(TAG, "performDeleteCurrent: кадров не осталось — закрываем просмотр")
                finish()
                return@launch
            }

            imageUrls = newUrls
            imageTitles = newTitles
            sourcePaths = newPaths

            val nextIndex = removedIndex.coerceAtMost(newUrls.size - 1)
            Logger.log(TAG, "performDeleteCurrent: показываем следующий index=$nextIndex из ${newUrls.size}")
            showImage(nextIndex)
        }
    }

    private fun returnResult(action: String, path: String) {
        val data = Intent().apply {
            putExtra(EXTRA_RESULT_ACTION, action)
            putExtra(EXTRA_RESULT_PATH, path)
            putExtra(EXTRA_RESULT_IS_LOCAL, isLocalSource)
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    /**
     * 🆕 v24.2.9-fix: если что-то удаляли — при закрытии сообщаем менеджеру,
     * что список нужно обновить.
     */
    override fun finish() {
        if (contentChanged) {
            val data = Intent().apply {
                putExtra(EXTRA_RESULT_ACTION, ACTION_REFRESH)
            }
            setResult(Activity.RESULT_OK, data)
        }
        super.finish()
    }

    // ============================================================
    // ЗАГРУЗКА ФОТО
    // ============================================================

    private fun showImage(index: Int) {
        if (index !in imageUrls.indices) return

        currentIndex = index
        currentFileUrl = imageUrls[index]
        currentSourcePath = sourcePaths.getOrNull(index)

        val name = imageTitles.getOrNull(index)
            ?: imageUrls[index].substringAfterLast('/')

        tvTitle.text = if (imageUrls.size > 1) {
            "$name (${index + 1} из ${imageUrls.size})"
        } else {
            name
        }

        try {
            photoView.setScale(1f, false)
            photoView.translationX = 0f
            photoView.translationY = 0f
        } catch (e: Exception) {
            Logger.log(TAG, "showImage: reset transform error: ${e.message}")
        }
        photoContainer.translationX = 0f
        photoContainer.translationY = 0f

        Logger.log(TAG, "showImage: ${index + 1}/${imageUrls.size} → $name")

        val header = authHeader

        if (header.isNullOrEmpty()) {
            photoView.load(imageUrls[index]) {
                crossfade(true)
                placeholder(R.drawable.ic_item_default)
                error(R.drawable.ic_item_default)
            }
        } else {
            photoView.load(imageUrls[index]) {
                crossfade(true)
                placeholder(R.drawable.ic_item_default)
                error(R.drawable.ic_item_default)
                headers(
                    okhttp3.Headers.Builder()
                        .add("Authorization", header)
                        .build()
                )
            }
        }
    }

    private fun showNextImage() {
        if (currentIndex < imageUrls.lastIndex) {
            showImage(currentIndex + 1)
        } else {
            animateBackToOrigin()
        }
    }

    private fun showPreviousImage() {
        if (currentIndex > 0) {
            showImage(currentIndex - 1)
        } else {
            animateBackToOrigin()
        }
    }

    // ============================================================
    // НИЖНЯЯ ПАНЕЛЬ (только галерея)
    // ============================================================

    private fun setupBottomPanel() {
        bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
            background = ContextCompat.getDrawable(this@FullscreenImageActivity, R.drawable.bg_bottom_panel)
                ?: run {
                    val d = android.graphics.drawable.GradientDrawable()
                    d.setColor(0x66000000)
                    d.cornerRadius = dp(24).toFloat()
                    d
                }
            visibility = View.VISIBLE
        }

        btnSave = makePanelButton(
            iconRes = android.R.drawable.ic_menu_save,
            contentDesc = getString(R.string.gallery_save)
        ) { onSaveClicked() }

        btnShare = makePanelButton(
            iconRes = android.R.drawable.ic_menu_share,
            contentDesc = getString(R.string.gallery_share)
        ) { onShareClicked() }

        btnInfo = makePanelButton(
            iconRes = android.R.drawable.ic_menu_info_details,
            contentDesc = getString(R.string.gallery_info_title)
        ) { onInfoClicked() }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f }
        }

        if (currentGalleryPath.isNullOrEmpty()) {
            btnSave.visibility = View.GONE
            btnShare.visibility = View.GONE
            btnInfo.visibility = View.GONE
        }

        bottomPanel.addView(btnSave)
        bottomPanel.addView(btnShare)
        bottomPanel.addView(btnInfo)
        bottomPanel.addView(spacer)

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(64)
            leftMargin = dp(16)
            rightMargin = dp(16)
        }

        rootContainer.addView(bottomPanel, lp)
    }

    private fun makePanelButton(
        iconRes: Int,
        contentDesc: String,
        onClick: () -> Unit
    ): ImageButton {
        return ImageButton(this).apply {
            setImageResource(iconRes)
            contentDescription = contentDesc
            background = ContextCompat.getDrawable(
                this@FullscreenImageActivity,
                android.R.drawable.btn_default
            )?.apply { alpha = 0x40 } ?: run {
                val d = android.graphics.drawable.GradientDrawable()
                d.setColor(0x33FFFFFF)
                d.cornerRadius = dp(24).toFloat()
                d
            }
            setColorFilter(android.graphics.Color.WHITE)
            val size = dp(48)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun setupProgressOverlay() {
        progressOverlay = ProgressBar(this).apply {
            visibility = View.GONE
            isIndeterminate = true
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER }
        rootContainer.addView(progressOverlay, lp)
    }

    // ============================================================
    // СОХРАНИТЬ / ПОДЕЛИТЬСЯ / ИНФО (галерея)
    // ============================================================

    private fun onSaveClicked() {
        val path = currentGalleryPath ?: return
        if (isSaving) return

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQ_WRITE_STORAGE
                )
                return
            }
        }

        doSave(path)
    }

    private fun doSave(path: String) {
        isSaving = true
        progressOverlay.visibility = View.VISIBLE

        val fileName = currentTitle?.takeIf { it.isNotEmpty() }
            ?: path.substringAfterLast('/')

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                withContext(Dispatchers.Main) {
                    progressOverlay.visibility = View.GONE
                    isSaving = false
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_save_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            val uri = repository.saveToMediaStore(bytes, fileName)
            withContext(Dispatchers.Main) {
                progressOverlay.visibility = View.GONE
                isSaving = false
                if (uri != null) {
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        getString(R.string.gallery_save_ok, GalleryRepository.MEDIA_SUBDIR),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_save_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WRITE_STORAGE) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                currentGalleryPath?.let { doSave(it) }
            } else {
                Toast.makeText(
                    this,
                    R.string.gallery_save_permission_denied,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun onShareClicked() {
        val path = currentGalleryPath
        if (path.isNullOrEmpty()) {
            Toast.makeText(this, R.string.gallery_link_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        if (isSharing) return

        isSharing = true
        progressOverlay.visibility = View.VISIBLE

        val fileName = currentTitle?.takeIf { it.isNotEmpty() }
            ?: path.substringAfterLast('/')

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                withContext(Dispatchers.Main) {
                    progressOverlay.visibility = View.GONE
                    isSharing = false
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_share_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            val cacheFile = try {
                val shareDir = File(cacheDir, SHARE_DIR)
                if (!shareDir.exists() && !shareDir.mkdirs()) {
                    null
                } else {
                    val f = File(shareDir, sanitizeShareName(fileName))
                    f.outputStream().use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    f
                }
            } catch (e: Exception) {
                Logger.log(TAG, "onShareClicked: write cache error: ${e.message}", e)
                null
            }

            if (cacheFile == null) {
                withContext(Dispatchers.Main) {
                    progressOverlay.visibility = View.GONE
                    isSharing = false
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_share_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            val contentUri: Uri? = try {
                FileProvider.getUriForFile(
                    this@FullscreenImageActivity,
                    "${packageName}.fileprovider",
                    cacheFile
                )
            } catch (e: Exception) {
                Logger.log(TAG, "onShareClicked: FileProvider error: ${e.message}", e)
                null
            }

            if (contentUri == null) {
                withContext(Dispatchers.Main) {
                    progressOverlay.visibility = View.GONE
                    isSharing = false
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_share_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                progressOverlay.visibility = View.GONE
                isSharing = false
                try {
                    val mime = mimeForShareName(fileName)
                    val sendIntent = Intent().apply {
                        action = Intent.ACTION_SEND
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        type = mime
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(
                        Intent.createChooser(sendIntent, getString(R.string.gallery_share))
                    )
                } catch (e: Exception) {
                    Logger.log(TAG, "onShareClicked: chooser error: ${e.message}", e)
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        R.string.gallery_share_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun sanitizeShareName(raw: String): String {
        val trimmed = raw.trim().ifEmpty { "baza_photo.jpg" }
        val cleaned = trimmed.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
        return if (cleaned.isEmpty()) "baza_photo.jpg" else cleaned
    }

    private fun mimeForShareName(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".heic") || lower.endsWith(".heif") -> "image/heic"
            lower.endsWith(".bmp") -> "image/bmp"
            else -> "image/*"
        }
    }

    private fun onInfoClicked() {
        val path = currentGalleryPath ?: return
        val title = currentTitle ?: path.substringAfterLast('/')

        val sb = StringBuilder()
        sb.append(getString(R.string.gallery_info_name)).append(": ").append(title).append("\n\n")
        sb.append(getString(R.string.gallery_info_path)).append(":\n").append(path).append("\n\n")

        val size = currentSizeBytes
        if (size != null && size > 0) {
            sb.append(getString(R.string.gallery_info_size)).append(": ")
                .append(formatSize(size)).append("\n\n")
        }

        val created = currentCreatedMillis
        if (created != null && created > 0) {
            val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
            sb.append(getString(R.string.gallery_info_date)).append(": ")
                .append(fmt.format(Date(created))).append("\n")
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.gallery_info_title)
            .setMessage(sb.toString().trim())
            .setPositiveButton(R.string.gallery_close, null)
            .show()
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    // ============================================================
    // ЗАГРУЗКА (галерея / локальный файл)
    // ============================================================

    private fun loadFromWebDav(path: String) {
        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadPreview(path)
            if (bytes == null) {
                Logger.log(TAG, "WebDAV preview null for $path")
                return@launch
            }
            withContext(Dispatchers.Main) {
                photoView.load(bytes) {
                    crossfade(true)
                    placeholder(R.drawable.ic_item_default)
                    error(R.drawable.ic_item_default)
                }
            }
        }
    }

    private fun loadFromFile(path: String): Boolean {
        val file = File(path)
        if (!file.exists()) {
            Logger.log(TAG, "Image file not found: $path")
            return false
        }
        return try {
            photoView.setImageURI(Uri.fromFile(file))
            true
        } catch (e: Exception) {
            Logger.log(TAG, "Error loading image: ${e.message}")
            false
        }
    }

    // ============================================================
    // СВАЙПЫ И ДОЛГОЕ НАЖАТИЕ
    // ============================================================
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        gestureDetector?.onTouchEvent(ev)

        if (photoView.scale > ZOOM_THRESHOLD) {
            if (isDragging) {
                animateBackToOrigin()
                isDragging = false
            }
            isSwipingHorizontal = false
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = ev.rawY
                dragStartX = ev.rawX
                currentTranslationY = 0f
                currentTranslationX = 0f
                isDragging = false
                isSwipingHorizontal = false
                return super.dispatchTouchEvent(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                val deltaY = ev.rawY - dragStartY
                val deltaX = ev.rawX - dragStartX

                if (!isDragging && !isSwipingHorizontal) {
                    val horizontal = abs(deltaX) > horizontalThreshold &&
                        abs(deltaX) > abs(deltaY) * 1.5f
                    if (horizontal && imageUrls.size > 1) {
                        isSwipingHorizontal = true
                    } else if (deltaY > swipeStartThreshold) {
                        isDragging = true
                    }
                }

                if (isSwipingHorizontal) {
                    currentTranslationX = deltaX * 0.25f
                    photoContainer.translationX = currentTranslationX
                    return true
                }

                if (isDragging) {
                    val effectiveDelta = deltaY.coerceAtLeast(0f)
                    currentTranslationY = effectiveDelta
                    applySwipeTransform(effectiveDelta)
                    return true
                }

                return super.dispatchTouchEvent(ev)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isSwipingHorizontal) {
                    val deltaX = ev.rawX - dragStartX
                    isSwipingHorizontal = false
                    currentTranslationX = 0f
                    photoContainer.animate().translationX(0f).setDuration(120).start()

                    if (abs(deltaX) > horizontalThreshold * 1.5f) {
                        if (deltaX < 0) {
                            showNextImage()
                        } else {
                            showPreviousImage()
                        }
                    }
                    return true
                }

                if (isDragging) {
                    if (currentTranslationY > dismissThreshold) {
                        animateDismissAndFinish()
                    } else {
                        animateBackToOrigin()
                    }
                    isDragging = false
                    return true
                }

                return super.dispatchTouchEvent(ev)
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    private fun applySwipeTransform(deltaY: Float) {
        photoContainer.translationY = deltaY
        val progress = (deltaY / dismissThreshold).coerceIn(0f, 1f)
        rootContainer.alpha = 1f - progress * 0.7f
        tvHint.alpha = 1f - progress
        tvTitle.alpha = 1f - progress
        if (::bottomPanel.isInitialized) bottomPanel.alpha = 1f - progress
    }

    private fun animateBackToOrigin() {
        ValueAnimator.ofFloat(currentTranslationY, 0f).apply {
            duration = 250L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val value = anim.animatedValue as Float
                photoContainer.translationY = value
                val progress = (value / dismissThreshold).coerceIn(0f, 1f)
                rootContainer.alpha = 1f - progress * 0.7f
                tvHint.alpha = 1f - progress
                tvTitle.alpha = 1f - progress
                if (::bottomPanel.isInitialized) bottomPanel.alpha = 1f - progress
            }
            start()
        }
        currentTranslationY = 0f
    }

    private fun animateDismissAndFinish() {
        val screenHeight = resources.displayMetrics.heightPixels.toFloat()
        ValueAnimator.ofFloat(currentTranslationY, screenHeight).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val value = anim.animatedValue as Float
                photoContainer.translationY = value
                val progress = (value / dismissThreshold).coerceIn(0f, 1f)
                rootContainer.alpha = 1f - progress * 0.7f
                tvHint.alpha = 1f - progress
                tvTitle.alpha = 1f - progress
                if (::bottomPanel.isInitialized) bottomPanel.alpha = 1f - progress
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    finish()
                    overridePendingTransition(0, android.R.anim.fade_out)
                }
            })
            start()
        }
    }

    private fun hideSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                val controller = window.insetsController
                controller?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller?.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            }
        } catch (e: Exception) {
            Logger.log(TAG, "Error hiding system bars: ${e.message}")
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {
        super.onDestroy()
        Logger.log(TAG, "onDestroy called")
    }
}
