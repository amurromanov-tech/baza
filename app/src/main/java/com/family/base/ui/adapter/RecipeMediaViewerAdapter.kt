package com.family.base.ui.adapter

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.family.base.R
import com.family.base.data.local.entity.RecipeMediaEntity
import com.family.base.util.ImageUtils
import com.family.base.util.Logger
import com.github.chrisbanes.photoview.PhotoView
import java.io.File

/**
 * 🆕 v23.4.9 (08.12.2026): адаптер для ViewPager2 в RecipeMediaViewerActivity.
 * Поддерживает два типа элементов:
 * - TYPE_PHOTO (0): PhotoView с зумом двумя пальцами, загрузка через Coil
 * - TYPE_VIDEO (1): ExoPlayer PlayerView, автовоспроизведение, автопереход по окончании
 * 
 * Все файлы локальные (file:// URI), никакой сети/авторизации.
 * 
 * 🆕 v24.1.16 (08.12.2026): FIX бага «звук видео на фото».
 * Видео играет ТОЛЬКО на активной странице ViewPager.
 * На всех остальных страницах (включая offscreenPageLimit=1) плеер
 * готовится, но стоит на паузе (playWhenReady=false).
 * setActivePage(position) вызывается Activity при смене страницы —
 * запускает плеер на новой позиции, ставит на паузу все остальные.
 */
class RecipeMediaViewerAdapter(
    private val recipeId: String,
    private val mediaList: List<RecipeMediaEntity>,
    private val onVideoEnded: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TAG = "RecipeMediaViewerAdapter"
        private const val TYPE_PHOTO = 0
        private const val TYPE_VIDEO = 1
    }

    /** 🆕 v24.1.16: мапа позиция→плеер. Нужно, чтобы знать, какой плеер на какой странице. */
    private val activePlayersByPosition = mutableMapOf<Int, ExoPlayer>()
    
    /** 🆕 v24.1.16: текущая активная позиция (-1 = ни одна). */
    private var activePosition: Int = -1

    override fun getItemViewType(position: Int): Int {
        return when (mediaList[position].mediaType) {
            RecipeMediaEntity.TYPE_VIDEO -> TYPE_VIDEO
            else -> TYPE_PHOTO
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_recipe_media_page, parent, false)
        return when (viewType) {
            TYPE_VIDEO -> VideoViewHolder(view)
            else -> PhotoViewHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val media = mediaList[position]

        when (holder) {
            is PhotoViewHolder -> bindPhoto(holder, media)
            is VideoViewHolder -> bindVideo(holder, media, position)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        // Освобождаем ExoPlayer при переиспользовании ViewHolder
        if (holder is VideoViewHolder) {
            holder.releasePlayer()
        }
    }

    override fun getItemCount(): Int = mediaList.size

    // ============================================================
    // 🆕 v24.1.16: УПРАВЛЕНИЕ АКТИВНОЙ СТРАНИЦЕЙ
    // ============================================================
    /**
     * Вызывается из Activity при смене страницы ViewPager.
     * Запускает видео на активной позиции, ставит на паузу все остальные.
     * Фото игнорируются (у них нет плееров).
     */
    fun setActivePage(position: Int) {
        Logger.log(TAG, "setActivePage: $position (was $activePosition)")
        activePosition = position
        activePlayersByPosition.forEach { (pos, player) ->
            player.playWhenReady = (pos == position)
        }
    }

    /**
     * Освобождает ВСЕ активные ExoPlayer.
     * Вызывается из RecipeMediaViewerActivity.onDestroy().
     */
    fun releaseAllPlayers() {
        Logger.log(TAG, "releaseAllPlayers: active=${activePlayersByPosition.size}")
        val snapshot = activePlayersByPosition.values.toList()
        activePlayersByPosition.clear()
        snapshot.forEach { player ->
            try {
                player.stop()
                player.release()
            } catch (e: Exception) {
                Logger.log(TAG, "releaseAllPlayers: error: ${e.message}", e)
            }
        }
    }

    // ============================================================
    // ФОТО
    // ============================================================
    private fun bindPhoto(holder: PhotoViewHolder, media: RecipeMediaEntity) {
        val context = holder.itemView.context
        val fileName = media.imageUrl
        if (fileName.isNullOrBlank()) {
            holder.photoView.setImageResource(R.drawable.ic_item_default)
            holder.progressBar.visibility = View.GONE
            return
        }

        val file = ImageUtils.getRecipeMediaFile(context, recipeId, fileName)
        if (!file.exists()) {
            Logger.log(TAG, "bindPhoto: file not found: ${file.absolutePath}")
            holder.photoView.setImageResource(R.drawable.ic_item_default)
            holder.progressBar.visibility = View.GONE
            return
        }

        holder.progressBar.visibility = View.VISIBLE
        holder.photoView.load(file) {
            crossfade(true)
            placeholder(R.drawable.ic_item_default)
            error(R.drawable.ic_item_default)
            listener(
                onStart = {
                    holder.progressBar.visibility = View.VISIBLE
                },
                onSuccess = { _, _ ->
                    holder.progressBar.visibility = View.GONE
                },
                onError = { _, _ ->
                    holder.progressBar.visibility = View.GONE
                }
            )
        }
    }

    // ============================================================
    // ВИДЕО
    // ============================================================
    /**
     * 🆕 v24.1.16: bindVideo принимает позицию.
     * Создаёт ExoPlayer, но НЕ запускает (playWhenReady=false).
     * Запуск произойдёт в setActivePage(), когда страница станет активной.
     */
    private fun bindVideo(holder: VideoViewHolder, media: RecipeMediaEntity, position: Int) {
        val context = holder.itemView.context
        val fileName = media.imageUrl
        if (fileName.isNullOrBlank()) {
            Logger.log(TAG, "bindVideo: imageUrl is blank")
            return
        }

        val file = ImageUtils.getRecipeMediaFile(context, recipeId, fileName)
        if (!file.exists()) {
            Logger.log(TAG, "bindVideo: file not found: ${file.absolutePath}")
            return
        }

        holder.progressBar.visibility = View.VISIBLE

        // 🆕 v24.1.16: сначала освобождаем старый плеер (если был)
        holder.releasePlayer()

        // Сохраняем позицию в ViewHolder
        holder.currentPosition = position

        // Создаём ExoPlayer для локального файла
        val player = ExoPlayer.Builder(context).build()
        // 🆕 v24.1.16: регистрируем в мапе
        activePlayersByPosition[position] = player
        holder.playerView.player = player
        holder.player = player

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .build()

        player.setMediaItem(mediaItem)
        player.prepare()
        
        // 🆕 v24.1.16: играем только если это активная страница
        player.playWhenReady = (position == activePosition)

        // Listener для автоперехода по окончании
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        holder.progressBar.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        holder.progressBar.visibility = View.GONE
                    }
                    Player.STATE_ENDED -> {
                        holder.progressBar.visibility = View.GONE
                        Logger.log(TAG, "Video ended, triggering next page")
                        onVideoEnded()
                    }
                    Player.STATE_IDLE -> {
                        holder.progressBar.visibility = View.GONE
                    }
                }
            }
        })
    }

    // ============================================================
    // VIEW HOLDERS
    // ============================================================
    inner class PhotoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val photoView: PhotoView = view.findViewById(R.id.photoView)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)

        init {
            photoView.visibility = View.VISIBLE
            view.findViewById<PlayerView>(R.id.playerView).visibility = View.GONE
        }
    }

    inner class VideoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.playerView)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)
        var player: ExoPlayer? = null
        /** 🆕 v24.1.16: текущая позиция этого ViewHolder. */
        var currentPosition: Int = -1

        init {
            view.findViewById<PhotoView>(R.id.photoView).visibility = View.GONE
            playerView.visibility = View.VISIBLE
        }

        fun releasePlayer() {
            val p = player
            if (p != null) {
                try {
                    playerView.player = null
                    p.stop()
                    p.release()
                    // 🆕 v24.1.16: удаляем из мапы по позиции
                    if (currentPosition >= 0) {
                        activePlayersByPosition.remove(currentPosition)
                    }
                    Logger.log(TAG, "releasePlayer: done (pos=$currentPosition)")
                } catch (e: Exception) {
                    Logger.log(TAG, "releasePlayer error: ${e.message}", e)
                }
                player = null
            }
        }
    }
}
