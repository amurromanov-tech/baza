package com.family.base.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.family.base.BaseApplication
import com.family.base.R
import com.family.base.data.local.AppDatabase
import com.family.base.data.repository.GalleryRepository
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
 * 🆕 v24.1.12: ПЛЕЙЛИСТ. Плеер принимает список видео текущей папки:
 *  - свайп влево / вправо — следующее / предыдущее видео;
 *  - автопереход к следующему по окончании (штатное поведение ExoPlayer);
 *  - в подзаголовке тулбара — «3 из 14»;
 *  - одиночный режим (EXTRA_URL без списка) сохранён — галерея работает как раньше.
 *
 * Жизненный цикл:
 *  - onStart: инициализируем ExoPlayer.
 *  - onStop: release() — обязательно, иначе утечка и звук в фоне.
 */
class VideoPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "video_url"
        const val EXTRA_TITLE = "video_title"
        const val EXTRA_MIME = "video_mime"

        // 🆕 v20.5.15: путь на Диске — для «Сохранить видео».
        const val EXTRA_GALLERY_PATH = "video_gallery_path"

        /**
         * 🆕 v24.1.11: заголовок авторизации для источника (WebDAV).
         * Пример: "Basic base64(baza:пароль)". Необязательный.
         */
        const val EXTRA_AUTH_HEADER = "video_auth_header"

        // 🆕 v24.1.12: плейлист (видео текущей папки файлового менеджера).
        const val EXTRA_PLAYLIST = "video_playlist"      // ArrayList<String> URL
        const val EXTRA_TITLES = "video_titles"          // ArrayList<String> имена
        const val EXTRA_START_INDEX = "video_start_index" // Int

        private const val TAG = "VideoPlayerActivity"

        private const val REQ_WRITE_STORAGE = 1002

        /**
         * 🆕 v24.1.11: таймауты для HTTP-источника.
         * Файлы по ZeroTier идут медленно — на стандартных значениях
         * плеер отваливается на буферизации.
         */
        private const val HTTP_CONNECT_TIMEOUT_MS = 15_000
        private const val HTTP_READ_TIMEOUT_MS = 60_000

        /** 🆕 v24.1.12: минимальная длина свайпа для переключения (dp). */
        private const val SWIPE_MIN_DISTANCE_DP = 90f

        /** 🆕 v24.1.12: минимальная скорость свайпа (px/сек). */
        private const val SWIPE_MIN_VELOCITY = 250f
    }

    private lateinit var binding: ActivityVideoPlayerBinding
    private var player: ExoPlayer? = null

    private var videoUrl: String? = null
    private var videoTitle: String? = null
    private var videoMime: String? = null

    /** 🆕 v20.5.15: путь на Диске — для сохранения оригинала. */
    private var galleryPath: String? = null

    /** 🆕 v24.1.11: заголовок Basic Auth для WebDAV (null — не нужен). */
    private var authHeader: String? = null

    /** 🆕 v24.1.12: плейлист — URL и имена файлов. */
    private var playUrls: List<String> = emptyList()
    private var playTitles: List<String> = emptyList()
    private var startIndex: Int = 0

    /** 🆕 v24.1.12: распознавание свайпов. */
    private var gestureDetector: GestureDetector? = null

    /** 🆕 v20.5.15: репозиторий и панель сохранения. */
    private lateinit var repository: GalleryRepository
    private var bottomPanel: LinearLayout? = null
    private var btnSave: ImageButton? = null
    private var saveProgress: ProgressBar? = null

    /** 🆕 v20.5.15: защита от двойного нажатия «Сохранить». */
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

        videoUrl = intent.getStringExtra(EXTRA_URL)
        videoTitle = intent.getStringExtra(EXTRA_TITLE)
        videoMime = intent.getStringExtra(EXTRA_MIME)
        galleryPath = intent.getStringExtra(EXTRA_GALLERY_PATH)
        authHeader = intent.getStringExtra(EXTRA_AUTH_HEADER)

        // 🆕 v24.1.12: плейлист папки (если передан — играем его).
        val listFromIntent = intent.getStringArrayListExtra(EXTRA_PLAYLIST)
        val titlesFromIntent = intent.getStringArrayListExtra(EXTRA_TITLES)
        if (!listFromIntent.isNullOrEmpty()) {
            playUrls = listFromIntent
            playTitles = titlesFromIntent ?: emptyList()
            startIndex = intent.getIntExtra(EXTRA_START_INDEX, 0)
                .coerceIn(0, playUrls.size - 1)
            videoUrl = playUrls.getOrNull(startIndex) ?: videoUrl
        }

        Logger.log(
            TAG,
            "onCreate: url=$videoUrl, title=$videoTitle, mime=$videoMime, " +
                "path=$galleryPath, auth=${if (authHeader.isNullOrEmpty()) "нет" else "есть"}, " +
                "playlist=${playUrls.size}, startIndex=$startIndex"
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

    /**
     * 🆕 v24.1.12: горизонтальный свайп — следующее / предыдущее видео.
     * Вертикальные и обычные касания не перехватываем (контролы работают).
     */
    private fun setupGestures() {
        val minDistance = dp(SWIPE_MIN_DISTANCE_DP.toInt()).toFloat()

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = false

            /**
             * ⚠️ В GestureDetector второй аргумент e2 помечен @NonNull,
             * поэтому в Kotlin он НЕ nullable: MotionEvent, а не MotionEvent?.
             */
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false

                val deltaX = e2.x - e1.x
                val deltaY = e2.y - e1.y

                // Только явно горизонтальный и достаточно быстрый жест.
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

    /**
     * 🆕 v24.1.12: передаём касания детектору, но не перехватываем их —
     * PlayerView и его контролы продолжают работать.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        gestureDetector?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    /**
     * 🆕 v20.5.14-fix: настройки PlayerView, которых нет в XML.
     */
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

    /**
     * 🆕 v24.1.12: заголовок = имя файла, подзаголовок = «N из M».
     */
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
    }

    private fun setupErrorButtons() {
        binding.btnOpenExternalError.setOnClickListener {
            Logger.log(TAG, "btnOpenExternalError clicked")
            openInExternalPlayer()
        }
    }

    // ============================================================
    // 🆕 v20.5.15: ПАНЕЛЬ «СОХРАНИТЬ» (только для галереи)
    // ============================================================

    private fun setupSavePanel() {
        // Если нет пути на Диске — сохранить нечего, панель не создаём.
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

        Logger.log(TAG, "setupSavePanel: panel added to playerContainer")
    }

    // ============================================================
    // 🆕 v20.5.15: СОХРАНЕНИЕ ВИДЕО
    // ============================================================

    private fun onSaveClicked() {
        val path = galleryPath ?: return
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

        doSaveVideo(path)
    }

    private fun doSaveVideo(path: String) {
        isSaving = true
        saveProgress?.visibility = View.VISIBLE

        val fileName = videoTitle?.takeIf { it.isNotEmpty() }
            ?: path.substringAfterLast('/')

        Logger.log(TAG, "doSaveVideo: start for '$path' (fileName=$fileName)")

        BaseApplication.applicationScope.launch {
            val bytes = repository.downloadOriginal(path)
            if (bytes == null) {
                Logger.log(TAG, "doSaveVideo: downloadOriginal returned null")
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
                    Logger.log(TAG, "doSaveVideo: OK → $uri")
                    Toast.makeText(
                        this@VideoPlayerActivity,
                        getString(R.string.video_save_ok, GalleryRepository.MEDIA_VIDEO_SUBDIR),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Logger.log(TAG, "doSaveVideo: saveVideoToMediaStore returned null")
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
                Logger.log(TAG, "onPlaybackStateChanged: $playbackState")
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

            /**
             * 🆕 v24.1.12: переключение на другое видео (свайп или автопереход
             * по окончании) — обновляем заголовок и «N из M».
             */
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
                // 🆕 v24.1.12: играем плейлист папки, автопереход включён по умолчанию.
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

    /**
     * 🆕 v24.1.11 (04.12.2026): сборка ExoPlayer с поддержкой авторизации.
     * Без заголовка (галерея) — обычный ExoPlayer.
     * С заголовком (WebDAV) — HTTP-источник с Basic Auth, увеличенными
     * таймаутами и разрешёнными редиректами.
     */
    private fun buildExoPlayer(): ExoPlayer {
        val header = authHeader
        if (header.isNullOrEmpty()) {
            Logger.log(TAG, "buildExoPlayer: без авторизации (обычный источник)")
            return ExoPlayer.Builder(this).build()
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(mapOf("Authorization" to header))

        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)

        Logger.log(TAG, "buildExoPlayer: с авторизацией (DefaultHttpDataSource + Authorization)")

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
    // FALLBACK — ВНЕШНИЙ ПЛЕЕР
    // ============================================================

    private fun openInExternalPlayer() {
        val url = videoUrl
        if (url.isNullOrEmpty()) {
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_SHORT).show()
            return
        }

        // 🆕 v24.1.11: внешнее приложение не сможет авторизоваться на WebDAV.
        if (!authHeader.isNullOrEmpty()) {
            Logger.log(TAG, "openInExternalPlayer: пропускаем — источник требует авторизации")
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
            Logger.log(TAG, "openInExternalPlayer: launched for $url (mime=$mime)")
        } catch (e: ActivityNotFoundException) {
            Logger.log(TAG, "openInExternalPlayer: no app for $mime", e)
            Toast.makeText(this, R.string.video_no_player, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Logger.log(TAG, "openInExternalPlayer error: ${e.message}", e)
            Toast.makeText(this, R.string.video_error, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 🆕 v24.1.12: MIME по имени файла — для элементов плейлиста.
     */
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
