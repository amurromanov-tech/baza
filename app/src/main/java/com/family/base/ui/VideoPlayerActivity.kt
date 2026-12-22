package com.family.base.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.family.base.BaseApplication
import com.family.base.R
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.repository.FileManagerRepository
import com.family.base.data.repository.GalleryRepository
import com.family.base.data.repository.LocalGalleryRepository
import com.family.base.databinding.ActivityVideoPlayerBinding
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 🆕 v20.5.14: экран видеоплеера (ExoPlayer / Media3).
 *
 * 🆕 v20.5.15: кнопка «💾 Сохранить видео» (только для галереи).
 * 🆕 v24.1.11: стриминг с WebDAV — EXTRA_AUTH_HEADER (Basic Auth).
 * 🆕 v24.1.12: ПЛЕЙЛИСТ папки — свайп влево/вправо, автопереход, «N из M».
 * 🆕 v24.2.9: ДЕЙСТВИЯ ИЗ ПРОСМОТРА (долгое нажатие по экрану).
 *
 * 🆕 v24.2.9-fix: УДАЛЕНИЕ НЕ ЗАКРЫВАЕТ ПЛЕЕР.
 *   После удаления ролик убирается из плейлиста, и плеер сразу запускает
 *   следующий (или предыдущий, если удалили последний). Если роликов
 *   не осталось — плеер закрывается. Менеджеру отправляется ACTION_REFRESH.
 *
 *   Копирование/перемещение по-прежнему возвращаются в менеджер (там выбор папки).
 */
class VideoPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "video_url"
        const val EXTRA_TITLE = "video_title"
        const val EXTRA_MIME = "video_mime"

        const val EXTRA_GALLERY_PATH = "video_gallery_path"
        const val EXTRA_AUTH_HEADER = "video_auth_header"

        const val EXTRA_PLAYLIST = "video_playlist"
        const val EXTRA_TITLES = "video_titles"
        const val EXTRA_START_INDEX = "video_start_index"

        const val EXTRA_IS_LOCAL = "video_is_local"
        const val EXTRA_SOURCE_PATHS = "video_source_paths"

        const val EXTRA_RESULT_ACTION = "result_action"
        const val EXTRA_RESULT_PATH = "result_path"
        const val EXTRA_RESULT_IS_LOCAL = "result_is_local"

        const val ACTION_COPY = "copy"
        const val ACTION_MOVE = "move"
        const val ACTION_DELETE = "delete"
        const val ACTION_DOWNLOAD = "download"
        /** 🆕 v24.2.9-fix: список изменился (что-то удалено) — обнови. */
        const val ACTION_REFRESH = "refresh"

        private const val TAG = "VideoPlayerActivity"

        private const val REQ_WRITE_STORAGE = 1002

        private const val HTTP_CONNECT_TIMEOUT_MS = 15_000
        private const val HTTP_READ_TIMEOUT_MS = 60_000

        private const val SWIPE_MIN_DISTANCE_DP = 90f
        private const val SWIPE_MIN_VELOCITY = 250f
    }

    private lateinit var binding: ActivityVideoPlayerBinding
    private var player: ExoPlayer? = null

    private var videoUrl: String? = null
    private var videoTitle: String? = null
    private var videoMime: String? = null
    private var galleryPath: String? = null
    private var authHeader: String? = null

    private var playUrls: List<String> = emptyList()
    private var playTitles: List<String> = emptyList()
    private var startIndex: Int = 0

    private var isLocalSource: Boolean = false
    private var sourcePaths: List<String> = emptyList()
    private var currentSourcePath: String? = null

    /** 🆕 v24.2.9-fix: что-то удалили — менеджеру нужно обновить список. */
    private var contentChanged: Boolean = false

    private var gestureDetector: GestureDetector? = null

    private lateinit var repository: GalleryRepository
    private val localGalleryRepository = LocalGalleryRepository()
    private lateinit var pcRepository: FileManagerRepository

    private var bottomPanel: LinearLayout? = null
    private var btnSave: ImageButton? = null
    private var saveProgress: ProgressBar? = null

    private var isSaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== VideoPlayerActivity onCreate START ===")

        try {
            binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to inflate layout", e)
            finish()
            return
        }

        repository = GalleryRepository(AppDatabase.getInstance(this))
        pcRepository = FileManagerRepository(AppDatabase.getInstance(this), TokenStorage(this))

        videoUrl = intent.getStringExtra(EXTRA_URL)
        videoTitle = intent.getStringExtra(EXTRA_TITLE)
        videoMime = intent.getStringExtra(EXTRA_MIME)
        galleryPath = intent.getStringExtra(EXTRA_GALLERY_PATH)
        authHeader = intent.getStringExtra(EXTRA_AUTH_HEADER)

        isLocalSource = intent.getBooleanExtra(EXTRA_IS_LOCAL, false)

        val listFromIntent = intent.getStringArrayListExtra(EXTRA_PLAYLIST)
        val titlesFromIntent = intent.getStringArrayListExtra(EXTRA_TITLES)
        val pathsFromIntent = intent.getStringArrayListExtra(EXTRA_SOURCE_PATHS)
        if (!listFromIntent.isNullOrEmpty()) {
            playUrls = listFromIntent
            playTitles = titlesFromIntent ?: emptyList()
            sourcePaths = pathsFromIntent ?: emptyList()
            startIndex = intent.getIntExtra(EXTRA_START_INDEX, 0)
                .coerceIn(0, playUrls.size - 1)
            videoUrl = playUrls.getOrNull(startIndex) ?: videoUrl
        }

        currentSourcePath = sourcePaths.getOrNull(startIndex)

        Logger.log(
            TAG,
            "onCreate: url=$videoUrl, title=$videoTitle, mime=$videoMime, " +
                "path=$galleryPath, auth=${if (authHeader.isNullOrEmpty()) "нет" else "есть"}, " +
                "playlist=${playUrls.size}, startIndex=$startIndex, local=$isLocalSource"
        )

        if (videoUrl.isNullOrEmpty()) {
            Logger.log(TAG, "onCreate: url is empty, finish")
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupToolbar()
        setupErrorButtons()
        setupPlayerView()
        setupSavePanel()
        setupGestures()

        Logger.log(TAG, "=== VideoPlayerActivity onCreate FINISHED ===")
    }

    // ============================================================
    // ЖЕСТЫ: СВАЙП (ЛИСТАНИЕ) + ДОЛГОЕ НАЖАТИЕ (МЕНЮ)
    // ============================================================

    private fun setupGestures() {
        val minDistance = dp(SWIPE_MIN_DISTANCE_DP.toInt()).toFloat()

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onLongPress(e: MotionEvent) {
                Logger.log(TAG, "long press на видео")
                showViewerActions()
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false

                val deltaX = e2.x - e1.x
                val deltaY = e2.y - e1.y

                if (abs(deltaX) < minDistance) return false
                if (abs(deltaX) <= abs(deltaY) * 1.5f) return false
                if (abs(velocityX) < SWIPE_MIN_VELOCITY) return false
                if (playUrls.size < 2) return false

                val exoPlayer = player ?: return false
                if (deltaX < 0) {
                    Logger.log(TAG, "swipe left → next")
                    exoPlayer.seekToNextMediaItem()
                } else {
                    Logger.log(TAG, "swipe right → previous")
                    exoPlayer.seekToPreviousMediaItem()
                }
                return true
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        gestureDetector?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    // ============================================================
    // МЕНЮ ДЕЙСТВИЙ (долгое нажатие)
    // ============================================================

    private fun showViewerActions() {
        val path = currentSourcePath
        if (path.isNullOrBlank()) {
            Logger.log(TAG, "showViewerActions: нет пути файла — меню недоступно")
            return
        }

        val index = player?.currentMediaItemIndex ?: startIndex
        val name = playTitles.getOrNull(index) ?: path.substringAfterLast('/')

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

                // 🆕 v24.2.9-fix: удаление делаем ЗДЕСЬ и остаёмся в плеере.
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
     * 🆕 v24.2.9-fix: подтверждение и удаление текущего ролика
     * с переходом к следующему (без выхода из плеера).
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
        val exoPlayer = player
        val removedIndex = exoPlayer?.currentMediaItemIndex ?: startIndex

        lifecycleScope.launch {
            val deleted = if (isLocalSource) {
                localGalleryRepository.delete(path)
            } else {
                withContext(Dispatchers.IO) { pcRepository.deleteFile(path) }
            }

            if (!deleted) {
                Logger.log(TAG, "performDeleteCurrent: не удалось удалить '$path'")
                Toast.makeText(this@VideoPlayerActivity, "Не удалось удалить", Toast.LENGTH_SHORT).show()
                return@launch
            }

            Logger.log(TAG, "performDeleteCurrent: удалено '$path' (index=$removedIndex)")
            contentChanged = true
            Toast.makeText(this@VideoPlayerActivity, "Удалено", Toast.LENGTH_SHORT).show()

            val newUrls = playUrls.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }
            val newTitles = playTitles.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }
            val newPaths = sourcePaths.toMutableList().also { if (removedIndex in it.indices) it.removeAt(removedIndex) }

            playUrls = newUrls
            playTitles = newTitles
            sourcePaths = newPaths

            if (newUrls.isEmpty()) {
                Logger.log(TAG, "performDeleteCurrent: роликов не осталось — закрываем плеер")
                finish()
                return@launch
            }

            val nextIndex = removedIndex.coerceAtMost(newUrls.size - 1)
            startIndex = nextIndex
            Logger.log(TAG, "performDeleteCurrent: запускаем следующий index=$nextIndex из ${newUrls.size}")

            rebuildPlaylist(nextIndex)
        }
    }

    /**
     * 🆕 v24.2.9-fix: перезапуск текущего ExoPlayer с обновлённым плейлистом
     * (после удаления ролика).
     */
    private fun rebuildPlaylist(nextIndex: Int) {
        val exoPlayer = player ?: return

        try {
            if (playUrls.size == 1) {
                // Остался один ролик — список из одного элемента
                val builder = MediaItem.Builder().setUri(Uri.parse(playUrls[0]))
                val mime = playTitles.getOrNull(0)?.let { getMimeType(it) } ?: videoMime
                if (!mime.isNullOrEmpty()) builder.setMimeType(mime)
                exoPlayer.setMediaItem(builder.build())
            } else {
                val items = playUrls.mapIndexed { index, url ->
                    val builder = MediaItem.Builder().setUri(Uri.parse(url))
                    val name = playTitles.getOrNull(index)
                    val mime = name?.let { getMimeType(it) } ?: videoMime
                    if (!mime.isNullOrEmpty()) builder.setMimeType(mime)
                    builder.build()
                }
                exoPlayer.setMediaItems(items, nextIndex, 0L)
            }

            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            updateTitle()
        } catch (e: Exception) {
            Logger.log(TAG, "rebuildPlaylist error: ${e.message}", e)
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
    // ТУЛБАР
    // ============================================================

    private fun setupPlayerView() {
        binding.playerView.useController = true
        binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        binding.playerView.setShowBuffering(androidx.media3.ui.PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)

        updateTitle()

        binding.toolbar.setNavigationOnClickListener {
            Logger.log(TAG, "toolbar up clicked")
            finish()
        }

        binding.btnOpenExternal.setOnClickListener {
            Logger.log(TAG, "btnOpenExternal clicked")
            openInExternalPlayer()
        }
    }

    private fun updateTitle() {
        val index = player?.currentMediaItemIndex ?: startIndex

        val name = when {
            playTitles.getOrNull(index) != null -> playTitles[index]
            playUrls.getOrNull(index) != null -> playUrls[index].substringAfterLast('/')
            else -> videoTitle
        }

        binding.toolbar.title = name ?: getString(R.string.video_title)

        supportActionBar?.subtitle = if (playUrls.size > 1) {
            "${index + 1} из ${playUrls.size}"
        } else {
            null
        }

        currentSourcePath = sourcePaths.getOrNull(index) ?: currentSourcePath
    }

    private fun setupErrorButtons() {
        binding.btnOpenExternalError.setOnClickListener {
            Logger.log(TAG, "btnOpenExternalError clicked")
            openInExternalPlayer()
        }
    }

    // ============================================================
    // ПАНЕЛЬ «СОХРАНИТЬ» (только галерея)
    // ============================================================

    private fun setupSavePanel() {
        if (galleryPath.isNullOrEmpty()) {
            Logger.log(TAG, "setupSavePanel: no galleryPath, skip")
            return
        }

        val container = binding.playerContainer

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
            background = ContextCompat.getDrawable(
                this@VideoPlayerActivity,
                R.drawable.bg_bottom_panel
            ) ?: run {
                val d = android.graphics.drawable.GradientDrawable()
                d.setColor(0x66000000)
                d.cornerRadius = dp(24).toFloat()
                d
            }
            visibility = View.VISIBLE
        }

        val saveBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_save)
            contentDescription = getString(R.string.video_save)
            background = ContextCompat.getDrawable(
                this@VideoPlayerActivity,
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
            setOnClickListener { onSaveClicked() }
        }

        panel.addView(saveBtn)

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(80)
        }
        container.addView(panel, lp)

        val progress = ProgressBar(this).apply {
            visibility = View.GONE
            isIndeterminate = true
        }
        val progressLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER }
        container.addView(progress, progressLp)

        bottomPanel = panel
        btnSave = saveBtn
        saveProgress = progress
    }

    private fun onSaveClicked() {
        val path = galleryPath ?: return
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

        doSaveVideo(path)
    }

    private fun doSaveVideo(path: String) {
        isSaving = true
        saveProgress?.visibility = View.VISIBLE

        val fileName = videoTitle?.takeIf { it.isNotEmpty() }
            ?: path.substringAfterLast('/')

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                withContext(Dispatchers.Main) {
                    saveProgress?.visibility = View.GONE
                    isSaving = false
                    Toast.makeText(
                        this@VideoPlayerActivity,
                        R.string.video_save_error,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            val uri = repository.saveVideoToMediaStore(bytes, fileName)
            withContext(Dispatchers.Main) {
                saveProgress?.visibility = View.GONE
                isSaving = false
                if (uri != null) {
                    Toast.makeText(
                        this@VideoPlayerActivity,
                        getString(R.string.video_save_ok, GalleryRepository.MEDIA_VIDEO_SUBDIR),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@VideoPlayerActivity,
                        R.string.video_save_error,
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
                galleryPath?.let { doSaveVideo(it) }
            } else {
                Toast.makeText(
                    this,
                    R.string.video_save_permission_denied,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // ============================================================
    // EXOPLAYER
    // ============================================================

    override fun onStart() {
        super.onStart()
        Logger.log(TAG, "onStart: initializing player")
        initializePlayer()
    }

    override fun onStop() {
        super.onStop()
        Logger.log(TAG, "onStop: releasing player")
        releasePlayer()
    }

    private fun initializePlayer() {
        val exoPlayer = buildExoPlayer()
        player = exoPlayer
        binding.playerView.player = exoPlayer

        binding.progressBar.visibility = View.VISIBLE
        binding.errorContainer.visibility = View.GONE

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        binding.progressBar.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        binding.progressBar.visibility = View.GONE
                        binding.errorContainer.visibility = View.GONE
                    }
                    Player.STATE_ENDED -> {
                        binding.progressBar.visibility = View.GONE
                    }
                    Player.STATE_IDLE -> {
                        // Ошибки обрабатываются в onPlayerError.
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                Logger.log(TAG, "onMediaItemTransition: reason=$reason")
                updateTitle()
            }

            override fun onPlayerError(error: PlaybackException) {
                Logger.log(TAG, "onPlayerError: ${error.errorCodeName} — ${error.message}", error)
                binding.progressBar.visibility = View.GONE
                binding.errorContainer.visibility = View.VISIBLE
                binding.tvError.text = getString(R.string.video_error_open_external)
            }
        })

        try {
            if (playUrls.size > 1) {
                val items = playUrls.mapIndexed { index, url ->
                    val builder = MediaItem.Builder().setUri(Uri.parse(url))
                    val name = playTitles.getOrNull(index)
                    val mime = name?.let { getMimeType(it) } ?: videoMime
                    if (!mime.isNullOrEmpty()) {
                        builder.setMimeType(mime)
                    }
                    builder.build()
                }
                exoPlayer.setMediaItems(items, startIndex, 0L)
                Logger.log(TAG, "initializePlayer: playlist ${items.size}, start=$startIndex")
            } else {
                val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(videoUrl!!))
                if (!videoMime.isNullOrEmpty()) {
                    mediaItemBuilder.setMimeType(videoMime)
                }
                exoPlayer.setMediaItem(mediaItemBuilder.build())
                Logger.log(TAG, "initializePlayer: single item")
            }

            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            Logger.log(TAG, "initializePlayer: prepared, playing")
        } catch (e: Exception) {
            Logger.log(TAG, "initializePlayer error: ${e.message}", e)
            binding.progressBar.visibility = View.GONE
            binding.errorContainer.visibility = View.VISIBLE
        }
    }

    private fun buildExoPlayer(): ExoPlayer {
        val header = authHeader
        if (header.isNullOrEmpty()) {
            return ExoPlayer.Builder(this).build()
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(mapOf("Authorization" to header))

        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)

        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    private fun releasePlayer() {
        try {
            binding.playerView.player = null
            player?.release()
            player = null
            Logger.log(TAG, "releasePlayer: done")
        } catch (e: Exception) {
            Logger.log(TAG, "releasePlayer error: ${e.message}", e)
        }
    }

    // ============================================================
    // ВНЕШНИЙ ПЛЕЕР
    // ============================================================

    private fun openInExternalPlayer() {
        val url = videoUrl
        if (url.isNullOrEmpty()) {
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_SHORT).show()
            return
        }

        if (!authHeader.isNullOrEmpty()) {
            Toast.makeText(
                this,
                "Внешний плеер не умеет авторизоваться на ПК. " +
                    "Скачайте файл и откройте его локально.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val mime = videoMime?.takeIf { it.isNotEmpty() } ?: "video/*"

        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(url), mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.video_no_player, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Logger.log(TAG, "openInExternalPlayer error: ${e.message}", e)
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun getMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "ts" -> "video/mp2t"
            else -> "video/*"
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
