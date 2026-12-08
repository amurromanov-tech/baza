package com.family.base.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.entity.RecipeMediaEntity
import com.family.base.databinding.ActivityRecipeMediaViewerBinding
import com.family.base.ui.adapter.RecipeMediaViewerAdapter
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 🆕 v23.4.9 (08.12.2026): полноэкранный просмотр ВСЕХ медиа рецепта.
 *
 * Листаем свайпом влево/вправо фото и видео вперемешку, в порядке из БД.
 * Для видео — автовоспроизведение + автопереход к следующему элементу
 * по окончании (через колбэк адаптера → goToNextPage()).
 * Для фото — только свайп + зум двумя пальцами (PhotoView).
 *
 * Принимает через extras:
 *   - EXTRA_RECIPE_ID: String — ID рецепта
 *   - EXTRA_MEDIA_IDS: ArrayList<String> — ID медиа в порядке из БД
 *   - EXTRA_START_INDEX: Int — индекс стартового элемента
 *
 * Все файлы локальные (на телефоне), никакой сети/авторизации.
 *
 * 🆕 v24.1.16 (08.12.2026): FIX бага «звук видео в фоне после закрытия Activity».
 * В onDestroy() вызываем adapter.releaseAllPlayers() — это гарантирует
 * освобождение ВСЕХ ExoPlayer при любом сценарии закрытия (свайп назад,
 * кнопка «Назад», система убила Activity).
 *
 * 🆕 v24.1.16 (08.12.2026): FIX бага «звук видео слышен на фото».
 * Видео играет ТОЛЬКО на активной странице ViewPager.
 * При смене страницы (onPageSelected) вызываем adapter.setActivePage(position) —
 * это запускает плеер на новой позиции и ставит на паузу все остальные.
 */
class RecipeMediaViewerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "RecipeMediaViewer"
        const val EXTRA_RECIPE_ID = "recipe_id"
        const val EXTRA_MEDIA_IDS = "media_ids"
        const val EXTRA_START_INDEX = "start_index"
    }

    private lateinit var binding: ActivityRecipeMediaViewerBinding
    private lateinit var recipeId: String
    private var mediaList: List<RecipeMediaEntity> = emptyList()
    private var startIndex: Int = 0
    private var adapter: RecipeMediaViewerAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== RecipeMediaViewerActivity onCreate START ===")

        try {
            binding = ActivityRecipeMediaViewerBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to inflate layout", e)
            finish()
            return
        }

        // ===== Парсим extras =====
        val rid = intent.getStringExtra(EXTRA_RECIPE_ID)
        if (rid.isNullOrBlank()) {
            Logger.log(TAG, "onCreate: no recipeId, finish")
            Toast.makeText(this, "Рецепт не найден", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        recipeId = rid

        val ids = intent.getStringArrayListExtra(EXTRA_MEDIA_IDS)
        if (ids.isNullOrEmpty()) {
            Logger.log(TAG, "onCreate: no media ids, finish")
            Toast.makeText(this, "Медиа не найдены", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        startIndex = intent.getIntExtra(EXTRA_START_INDEX, 0)
            .coerceIn(0, ids.size - 1)

        Logger.log(TAG, "onCreate: recipeId=$recipeId, mediaCount=${ids.size}, startIndex=$startIndex")

        // ===== Toolbar =====
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        supportActionBar?.title = "Загрузка…"
        binding.toolbar.setNavigationOnClickListener {
            Logger.log(TAG, "toolbar up clicked")
            finish()
        }

        // ===== Загружаем медиа из БД =====
        loadMedia(ids)
    }

    /**
     * Загружает сущности RecipeMediaEntity по списку ID.
     * Порядок сохраняется тем же, что в переданном списке (порядок из БД).
     */
    private fun loadMedia(ids: ArrayList<String>) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val db = AppDatabase.getInstance(this@RecipeMediaViewerActivity)
                    val all = db.recipeMediaDao().getByRecipe(recipeId)
                    // Сохраняем порядок из ids
                    val byId = all.associateBy { it.id }
                    ids.mapNotNull { byId[it] }
                } catch (e: Exception) {
                    Logger.log(TAG, "loadMedia error: ${e.message}", e)
                    emptyList()
                }
            }

            if (loaded.isEmpty()) {
                Logger.log(TAG, "loadMedia: empty, finish")
                Toast.makeText(this@RecipeMediaViewerActivity, "Медиа не найдены", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            mediaList = loaded
            // Если startIndex вышел за пределы после фильтрации — корректируем
            startIndex = startIndex.coerceIn(0, loaded.size - 1)

            Logger.log(TAG, "loadMedia: loaded ${loaded.size} items, startIndex=$startIndex")

            setupViewPager()
        }
    }

    private fun setupViewPager() {
        val a = RecipeMediaViewerAdapter(
            recipeId = recipeId,
            mediaList = mediaList,
            onVideoEnded = { goToNextPage() }
        )
        adapter = a
        binding.viewPager.adapter = a
        binding.viewPager.offscreenPageLimit = 1

        // Устанавливаем стартовую страницу
        if (startIndex > 0) {
            binding.viewPager.setCurrentItem(startIndex, false)
        }

        // 🆕 v24.1.16: запускаем видео на стартовой странице (если это видео)
        a.setActivePage(startIndex)

        // Обновляем заголовок при смене страницы
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                updateTitle(position)
                // 🆕 v24.1.16: запускаем видео на новой странице, ставим на паузу остальные
                adapter?.setActivePage(position)
            }
        })

        // Первый заголовок
        updateTitle(startIndex)
    }

    /**
     * Обновляет заголовок toolbar: «📷 N из M» или «🎬 N из M».
     */
    private fun updateTitle(position: Int) {
        if (position !in mediaList.indices) return
        val media = mediaList[position]
        val emoji = if (media.mediaType == RecipeMediaEntity.TYPE_VIDEO) "🎬" else "📷"
        supportActionBar?.title = "$emoji ${position + 1} из ${mediaList.size}"
    }

    /**
     * Переход к следующему элементу (вызывается адаптером по окончании видео).
     * Если это последний элемент — остаёмся на месте (ничего не делаем).
     */
    private fun goToNextPage() {
        val current = binding.viewPager.currentItem
        val last = mediaList.size - 1
        if (current < last) {
            Logger.log(TAG, "goToNextPage: $current → ${current + 1}")
            binding.viewPager.setCurrentItem(current + 1, true)
        } else {
            Logger.log(TAG, "goToNextPage: already at last page, do nothing")
        }
    }

    // ============================================================
    // 🆕 v24.1.16: ГАРАНТИРОВАННОЕ ОСВОБОЖДЕНИЕ ПЛЕЕРОВ
    // ============================================================
    override fun onDestroy() {
        super.onDestroy()
        Logger.log(TAG, "onDestroy: releasing all players")
        // 🆕 v24.1.16: освобождаем ВСЕ активные ExoPlayer.
        // Это единственный надёжный способ остановить звук при закрытии Activity,
        // т.к. onViewRecycled не вызывается для видимых ViewHolder'ов.
        try {
            adapter?.releaseAllPlayers()
        } catch (e: Exception) {
            Logger.log(TAG, "onDestroy: error releasing players: ${e.message}", e)
        }
        adapter = null
    }
}
