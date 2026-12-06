package com.family.base.ui

import android.Manifest
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import coil.load
import com.family.base.BaseApplication
import com.family.base.R
import com.family.base.data.local.AppDatabase
import com.family.base.data.repository.GalleryRepository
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
 * 🆕 v20.4.9: два режима:
 *  1. Локальный файл (EXTRA_IMAGE_PATH) — как раньше.
 *  2. URL с Диска (EXTRA_IMAGE_URL) — legacy, сохранён для совместимости.
 *
 * 🆕 v20.6.1: третий режим — EXTRA_GALLERY_PATH (путь на Диске).
 * Превью скачивается через WebDAV API с Basic-аутентификацией.
 *
 * 🆕 v20.5.12: кнопки «💾 Сохранить», «🔗 Поделиться», «ℹ️ Информация»
 * (только для галереи, добавляются программно).
 *
 * 🆕 v24.1.12 (04.12.2026): РЕЖИМ СПИСКА — просмотр фото файлового менеджера.
 *  - EXTRA_URLS (ArrayList<String>) + EXTRA_START_INDEX + EXTRA_AUTH_HEADER;
 *  - свайп влево/вправо — следующее/предыдущее фото текущей папки;
 *  - зум двумя пальцами (PhotoView) сохранён; при листании масштаб сбрасывается;
 *  - в заголовке — имя файла и «N из M»;
 *  - картинки грузятся по URL WebDAV с заголовком Authorization.
 *  Прежние режимы (галерея, локальный файл) работают как раньше: новые
 *  extras необязательные.
 *
 * Свайп вниз — закрыть (как было). Горизонтальный свайп работает только
 * при масштабе 1x, чтобы не мешать зуму и панорамированию.
 *
 * Приоритет режимов: URLS > GALLERY_PATH > IMAGE_URL > IMAGE_PATH.
 */
class FullscreenImageActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_IMAGE_URL = "image_url"
        const val EXTRA_GALLERY_PATH = "gallery_path"
        const val EXTRA_TITLE = "title"

        // 🆕 v20.5.12: extras для «Информации» и «Сохранить»
        const val EXTRA_FILE_URL = "file_url"
        const val EXTRA_SIZE_BYTES = "size_bytes"
        const val EXTRA_CREATED_MILLIS = "created_millis"

        // 🆕 v24.1.12: режим списка (файловый менеджер)
        const val EXTRA_URLS = "image_urls"            // ArrayList<String> URL
        const val EXTRA_TITLES = "image_titles"        // ArrayList<String> имена
        const val EXTRA_START_INDEX = "image_start_index"
        const val EXTRA_AUTH_HEADER = "image_auth_header"

        private const val TAG = "FullscreenImage"

        private const val DISMISS_THRESHOLD_RATIO = 0.25f
        private const val ZOOM_THRESHOLD = 1.05f
        private const val SWIPE_START_DP = 24f

        /** 🆕 v24.1.12: порог горизонтального свайпа (dp). */
        private const val SWIPE_HORIZONTAL_DP = 70f

        private const val REQ_WRITE_STORAGE = 1001

        /** 🆕 v20.5.16: папка для шаринга внутри cacheDir. */
        private const val SHARE_DIR = "shared"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var photoContainer: FrameLayout
    private lateinit var photoView: PhotoView
    private lateinit var tvHint: TextView
    private lateinit var tvTitle: TextView
    private lateinit var btnClose: ImageView

    /** 🆕 v20.5.12: панель кнопок внизу. */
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

    // 🆕 v24.1.12: горизонтальный свайп
    private var isSwipingHorizontal = false
    private var dragStartX = 0f
    private var currentTranslationX = 0f
    private var horizontalThreshold = 0f

    // 🆕 v20.5.12: данные текущего элемента для «Сохранить/Поделиться/Инфо».
    private var currentGalleryPath: String? = null
    private var currentFileUrl: String? = null
    private var currentTitle: String? = null
    private var currentSizeBytes: Long? = null
    private var currentCreatedMillis: Long? = null

    /** 🆕 v24.1.12: список фото файлового менеджера. */
    private var imageUrls: List<String> = emptyList()
    private var imageTitles: List<String> = emptyList()
    private var currentIndex: Int = 0
    private var authHeader: String? = null

    /** 🆕 v20.5.12: репозиторий для downloadOriginal/saveToMediaStore. */
    private lateinit var repository: GalleryRepository

    /** 🆕 v20.5.12: защита от двойного нажатия «Сохранить». */
    private var isSaving = false

    /** 🆕 v20.5.16: защита от двойного нажатия «Поделиться». */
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

        currentGalleryPath = intent.getStringExtra(EXTRA_GALLERY_PATH)
        val imageUrl = intent.getStringExtra(EXTRA_IMAGE_URL)
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
        currentTitle = intent.getStringExtra(EXTRA_TITLE)
        currentFileUrl = intent.getStringExtra(EXTRA_FILE_URL)
        currentSizeBytes = intent.getLongExtra(EXTRA_SIZE_BYTES, -1L).takeIf { it >= 0 }
        currentCreatedMillis = intent.getLongExtra(EXTRA_CREATED_MILLIS, -1L).takeIf { it >= 0 }

        // 🆕 v24.1.12: режим списка (файловый менеджер)
        val urlsFromIntent = intent.getStringArrayListExtra(EXTRA_URLS)
        val titlesFromIntent = intent.getStringArrayListExtra(EXTRA_TITLES)
        authHeader = intent.getStringExtra(EXTRA_AUTH_HEADER)
        if (!urlsFromIntent.isNullOrEmpty()) {
            imageUrls = urlsFromIntent
            imageTitles = titlesFromIntent ?: emptyList()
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

        when {
            // 🆕 v24.1.12: список фото из файлового менеджера
            imageUrls.isNotEmpty() -> {
                Logger.log(
                    TAG,
                    "Режим списка: ${imageUrls.size} фото, старт=$currentIndex, " +
                        "auth=${if (authHeader.isNullOrEmpty()) "нет" else "есть"}"
                )
                showImage(currentIndex)
            }
            !currentGalleryPath.isNullOrEmpty() -> {
                Logger.log(TAG, "Loading image via WebDAV (gallery): $currentGalleryPath")
                loadFromWebDav(currentGalleryPath!!)
            }
            !imageUrl.isNullOrEmpty() -> {
                Logger.log(TAG, "Loading image by URL (legacy): $imageUrl")
                photoView.load(imageUrl) {
                    crossfade(true)
                    placeholder(R.drawable.ic_item_default)
                    error(R.drawable.ic_item_default)
                }
            }
            !imagePath.isNullOrEmpty() -> {
                Logger.log(TAG, "Loading image from local file: $imagePath")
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
    // 🆕 v24.1.12: ЛИСТАНИЕ ФОТО (режим списка)
    // ============================================================

    /**
     * Показать фото по индексу: имя в заголовке, «N из M», сброс зума.
     */
    private fun showImage(index: Int) {
        if (index !in imageUrls.indices) return

        currentIndex = index
        currentFileUrl = imageUrls[index]

        val name = imageTitles.getOrNull(index)
            ?: imageUrls[index].substringAfterLast('/')

        tvTitle.text = if (imageUrls.size > 1) {
            "$name (${index + 1} из ${imageUrls.size})"
        } else {
            name
        }

        // Сбрасываем масштаб и сдвиг — иначе следующее фото откроется приближенным.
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
            // 🆕 v24.1.12: WebDAV требует Basic Auth даже для картинок.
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
    // 🆕 v20.5.12: НИЖНЯЯ ПАНЕЛЬ КНОПОК (программно)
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

        // Кнопки «Сохранить/Поделиться/Инфо» — только для галереи
        // (для файлового менеджера путей на Диске нет).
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
    // 🆕 v20.5.12: «💾 СОХРАНИТЬ»
    // ============================================================

    private fun onSaveClicked() {
        val path = currentGalleryPath ?: return
        if (isSaving) {
            Logger.log(TAG, "onSaveClicked: already saving, skip")
            return
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                Logger.log(TAG, "onSaveClicked: requesting WRITE_EXTERNAL_STORAGE")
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

        Logger.log(TAG, "doSave: start for '$path' (fileName=$fileName)")

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                Logger.log(TAG, "doSave: downloadOriginal returned null")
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
                    Logger.log(TAG, "doSave: OK → $uri")
                    Toast.makeText(
                        this@FullscreenImageActivity,
                        getString(R.string.gallery_save_ok, GalleryRepository.MEDIA_SUBDIR),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Logger.log(TAG, "doSave: saveToMediaStore returned null")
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

    // ============================================================
    // 🆕 v20.5.16: «🔗 ПОДЕЛИТЬСЯ» — ОТПРАВЛЯЕМ САМ ФАЙЛ
    // ============================================================

    private fun onShareClicked() {
        val path = currentGalleryPath
        if (path.isNullOrEmpty()) {
            Logger.log(TAG, "onShareClicked: galleryPath is empty")
            Toast.makeText(this, R.string.gallery_link_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        if (isSharing) {
            Logger.log(TAG, "onShareClicked: already sharing, skip")
            return
        }

        isSharing = true
        progressOverlay.visibility = View.VISIBLE

        val fileName = currentTitle?.takeIf { it.isNotEmpty() }
            ?: path.substringAfterLast('/')

        Logger.log(TAG, "onShareClicked: start for '$path' (fileName=$fileName)")

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                Logger.log(TAG, "onShareClicked: downloadOriginal returned null")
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
                    Logger.log(TAG, "onShareClicked: cannot create $shareDir")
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
                    val shareIntent = Intent.createChooser(
                        sendIntent,
                        getString(R.string.gallery_share)
                    )
                    startActivity(shareIntent)
                    Logger.log(TAG, "onShareClicked: chooser launched, uri=$contentUri, mime=$mime")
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

    /** 🆕 v20.5.16: безопасное имя для временного файла шаринга. */
    private fun sanitizeShareName(raw: String): String {
        val trimmed = raw.trim().ifEmpty { "baza_photo.jpg" }
        val cleaned = trimmed.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
        return if (cleaned.isEmpty()) "baza_photo.jpg" else cleaned
    }

    /** 🆕 v20.5.16: MIME по расширению для шаринга. */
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

    // ============================================================
    // 🆕 v20.5.12: «ℹ️ ИНФОРМАЦИЯ»
    // ============================================================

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
    // ЗАГРУЗКА
    // ============================================================

    /**
     * 🆕 v20.6.1: загрузка через WebDAV галереи (Basic-аутентификация).
     */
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

    /**
     * Старый режим: локальный файл.
     */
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
    // СВАЙПЫ: ВНИЗ — ЗАКРЫТЬ, ВЛЕВО/ВПРАВО — ЛИСТАТЬ (🆕 v24.1.12)
    // ============================================================
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // При увеличении жесты отдаём PhotoView (зум и панорамирование).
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

                // 🆕 v24.1.12: определяем направление жеста один раз за касание.
                if (!isDragging && !isSwipingHorizontal) {
                    val horizontal = abs(deltaX) > horizontalThreshold &&
                        abs(deltaX) > abs(deltaY) * 1.5f
                    if (horizontal && imageUrls.size > 1) {
                        isSwipingHorizontal = true
                        Logger.log(TAG, "horizontal swipe started, dx=$deltaX")
                    } else if (deltaY > swipeStartThreshold) {
                        isDragging = true
                    }
                }

                if (isSwipingHorizontal) {
                    // Легкое «следование» за пальцем, чтобы жест был ощутим.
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
                            Logger.log(TAG, "swipe left → next image")
                            showNextImage()
                        } else {
                            Logger.log(TAG, "swipe right → previous image")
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
