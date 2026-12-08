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
 * @param recipeId ID рецепта (для построения путей к файлам)
 * @param mediaList Список всех медиа рецепта (фото + видео вперемешку)
 * @param onVideoEnded Колбэк для автоперехода к следующему элементу после окончания видео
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
        val context = holder.itemView.context

        when (holder) {
            is PhotoViewHolder -> bindPhoto(holder, media)
            is VideoViewHolder -> bindVideo(holder, media)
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
    private fun bindVideo(holder: VideoViewHolder, media: RecipeMediaEntity) {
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

        // Создаём ExoPlayer для локального файла
        val player = ExoPlayer.Builder(context).build()
        holder.playerView.player = player

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .build()

        player.setMediaItem(mediaItem)
        player.prepare()
        player.playWhenReady = true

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

        holder.player = player
    }

    // ============================================================
    // VIEW HOLDERS
    // ============================================================
    inner class PhotoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val photoView: PhotoView = view.findViewById(R.id.photoView)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)

        init {
            // Фото — видим, видео — скрыто
            photoView.visibility = View.VISIBLE
            view.findViewById<PlayerView>(R.id.playerView).visibility = View.GONE
        }
    }

    inner class VideoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.playerView)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)
        var player: ExoPlayer? = null

        init {
            // Видео — видимо, фото — скрыто
            view.findViewById<PhotoView>(R.id.photoView).visibility = View.GONE
            playerView.visibility = View.VISIBLE
        }

        fun releasePlayer() {
            try {
                playerView.player = null
                player?.release()
                player = null
                Logger.log(TAG, "releasePlayer: done")
            } catch (e: Exception) {
                Logger.log(TAG, "releasePlayer error: ${e.message}", e)
            }
        }
    }
}
