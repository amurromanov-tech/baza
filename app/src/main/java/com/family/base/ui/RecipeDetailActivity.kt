package com.family.base.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.base.AppUser
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.entity.RecipeEntity
import com.family.base.data.local.entity.RecipeFolderEntity
import com.family.base.data.local.entity.RecipeMediaEntity
import com.family.base.data.repository.RecipesRepository
import com.family.base.databinding.ActivityRecipeDetailBinding
import com.family.base.ui.adapter.RecipeMediaGridAdapter
import com.family.base.util.ImageUtils
import com.family.base.util.Logger
import com.family.base.util.RecipeMediaController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecipeDetailActivity : AppCompatActivity() {

    companion object {
        const val TAG = "RecipeDetailActivity"
        const val EXTRA_RECIPE_ID = "recipe_id"
        const val EXTRA_RESULT_CHANGED = "result_changed"
    }

    private lateinit var binding: ActivityRecipeDetailBinding
    private lateinit var repository: RecipesRepository
    private lateinit var tokenStorage: TokenStorage

    private var recipeId: String? = null
    private var recipe: RecipeEntity? = null
    private var changed = false

    /** 🆕 Адаптер сетки медиа. Создаётся лениво в loadMedia, когда известен recipeId. */
    private var mediaAdapter: RecipeMediaGridAdapter? = null

    /** 🆕 v23.4.9 (08.12.2026): полный список медиа рецепта — для RecipeMediaViewerActivity. */
    private var allMedia: List<RecipeMediaEntity> = emptyList()

    private val currentUser: String
        get() = tokenStorage.getCurrentUser()
            ?: tokenStorage.getUserDisplayName()
            ?: "Пользователь"

    private val dateFormat: SimpleDateFormat by lazy {
        SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
    }

    private val editLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Logger.log(TAG, "editLauncher result: ${result.resultCode}")
        if (result.resultCode == RESULT_OK) {
            changed = true
            loadRecipe()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== RecipeDetailActivity onCreate START ===")

        try {
            binding = ActivityRecipeDetailBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to inflate layout", e)
            finish()
            return
        }

        val db = AppDatabase.getInstance(this)
        repository = RecipesRepository(db, applicationContext)
        tokenStorage = TokenStorage(this)

        recipeId = intent.getStringExtra(EXTRA_RECIPE_ID)
        if (recipeId.isNullOrBlank()) {
            Logger.log(TAG, "onCreate: no recipeId, finish")
            Toast.makeText(this, "Рецепт не найден", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        Logger.log(TAG, "onCreate: recipeId=$recipeId, currentUser=$currentUser")

        // 🆕 Настраиваем RecyclerView сразу (до загрузки данных).
        setupMediaGrid()

        // 🆕 v23.4.9 (28.11.2026): свайп вниз — обновить рецепт.
        binding.swipeRefresh.setOnRefreshListener {
            Logger.log(TAG, "swipeRefresh: user pulled to refresh")
            loadRecipe()
        }

        setupToolbar()
        setupButtons()
        loadRecipe()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        supportActionBar?.title = "🍳 Рецепт"
        binding.toolbar.setNavigationOnClickListener {
            Logger.log(TAG, "toolbar up clicked")
            finishWithResultIfChanged()
        }
    }

    private fun setupButtons() {
        binding.btnActionEdit.setOnClickListener {
            val r = recipe
            if (r == null) {
                Toast.makeText(this, "Рецепт не загружен", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openEdit(r.id)
        }

        binding.btnActionMove.setOnClickListener {
            val r = recipe
            if (r == null) {
                Toast.makeText(this, "Рецепт не загружен", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showMoveToFolderDialog(r)
        }

        binding.btnActionDelete.setOnClickListener {
            val r = recipe
            if (r == null) {
                Toast.makeText(this, "Рецепт не загружен", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!canDeleteRecipe(r, currentUser)) {
                Toast.makeText(this, "Удалять может только автор или Алексей", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            confirmDelete(r)
        }
    }

    // ============================================================
    // 🆕 СЕТКА МЕДИА (RecyclerView + GridLayoutManager 3)
    // ============================================================
    private fun setupMediaGrid() {
        binding.mediaGrid.layoutManager = GridLayoutManager(this, 3)
        binding.mediaGrid.isNestedScrollingEnabled = false
        // adapter установим в loadMedia, когда узнаем recipeId (после загрузки recipe).
    }

    private fun loadMedia() {
        val rid = recipe?.id ?: return
        Logger.log(TAG, "loadMedia: recipeId=$rid")
        lifecycleScope.launch {
            val media = withContext(Dispatchers.IO) {
                try {
                    repository.getAllMedia(rid)
                } catch (e: Exception) {
                    Logger.log(TAG, "loadMedia error: ${e.message}", e)
                    emptyList()
                }
            }
            Logger.log(TAG, "loadMedia: total=${media.size}")
            populateMediaGrid(rid, media)
        }
    }

    private fun populateMediaGrid(rid: String, mediaList: List<RecipeMediaEntity>) {
        // 🆕 v23.4.9 (08.12.2026): сохраняем полный список для RecipeMediaViewerActivity
        allMedia = mediaList

        binding.mediaGrid.visibility = if (mediaList.isEmpty()) View.GONE else View.VISIBLE

        val adapter = mediaAdapter ?: RecipeMediaGridAdapter(
            recipeId = rid,
            onItemClick = { media ->
                // 🆕 v23.4.9 (08.12.2026): открываем единый просмотрщик медиа
                openMediaViewer(media)
            },
            onItemLongClick = { media -> onMediaLongClick(media) }
        ).also {
            mediaAdapter = it
            binding.mediaGrid.adapter = it
        }

        Logger.log(TAG, "populateMediaGrid: submitting ${mediaList.size} items")
        adapter.submitList(mediaList)
    }

    // ============================================================
    // 🆕 v23.4.9 (08.12.2026): ПОЛНОЭКРАННЫЙ ПРОСМОТР ВСЕХ МЕДИА
    // ============================================================
    /**
     * Открывает RecipeMediaViewerActivity со всеми медиа рецепта (фото + видео
     * вперемешку, в порядке из БД). Стартовая страница — та, на которую кликнули.
     * Свайп влево/вright — переключение между элементами.
     * Для видео — автопереход к следующему элементу по окончании.
     */
    private fun openMediaViewer(clickedMedia: RecipeMediaEntity) {
        val rid = recipe?.id ?: return
        if (allMedia.isEmpty()) {
            Logger.log(TAG, "openMediaViewer: allMedia is empty, skip")
            return
        }

        val mediaIds = ArrayList(allMedia.map { it.id })
        val startIndex = allMedia.indexOf(clickedMedia).coerceAtLeast(0)

        Logger.log(TAG, "openMediaViewer: recipeId=$rid, mediaCount=${mediaIds.size}, startIndex=$startIndex")

        val intent = Intent(this, RecipeMediaViewerActivity::class.java).apply {
            putExtra(RecipeMediaViewerActivity.EXTRA_RECIPE_ID, rid)
            putStringArrayListExtra(RecipeMediaViewerActivity.EXTRA_MEDIA_IDS, mediaIds)
            putExtra(RecipeMediaViewerActivity.EXTRA_START_INDEX, startIndex)
        }
        startActivity(intent)
    }

    private fun onMediaLongClick(media: RecipeMediaEntity) {
        val canDelete = canDeleteMedia(media, currentUser)
        if (!canDelete) {
            Toast.makeText(this, "Удалять можно только свои файлы", Toast.LENGTH_SHORT).show()
            return
        }

        val what = if (media.mediaType == RecipeMediaEntity.TYPE_VIDEO) "видео" else "фото"
        AlertDialog.Builder(this)
            .setTitle("Удалить $what?")
            .setMessage("Файл будет удалён из рецепта. Действие нельзя отменить.")
            .setPositiveButton("Удалить") { _, _ -> doRemoveMedia(media) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun doRemoveMedia(media: RecipeMediaEntity) {
        val rid = recipe?.id ?: return
        lifecycleScope.launch {
            val okDb = withContext(Dispatchers.IO) {
                try { repository.deleteMedia(media.id, currentUser) } catch (e: Exception) { false }
            }
            if (!okDb) return@launch

            withContext(Dispatchers.IO) {
                RecipeMediaController.deleteMediaFiles(
                    this@RecipeDetailActivity,
                    rid,
                    media.imageUrl,
                    media.thumbnailUrl
                )
            }

            changed = true
            loadMedia()
        }
    }

    // ============================================================
    // ЗАГРУЗКА РЕЦЕПТА
    // ============================================================
    private fun loadRecipe() {
        val id = recipeId ?: return
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try { repository.getRecipeById(id) } catch (e: Exception) { null }
            }

            if (loaded == null) {
                Toast.makeText(this@RecipeDetailActivity, "Рецепт не найден", Toast.LENGTH_SHORT).show()
                // 🆕 v23.4.9 (28.11.2026): скрываем индикатор свайпа и в этой ветке
                binding.swipeRefresh.isRefreshing = false
                finishWithResultIfChanged()
                return@launch
            }

            recipe = loaded
            bindRecipe(loaded)
            loadMedia()

            // 🆕 v23.4.9 (28.11.2026): скрываем индикатор свайпа после обновления
            binding.swipeRefresh.isRefreshing = false
        }
    }

    private fun bindRecipe(r: RecipeEntity) {
        binding.tvTitle.text = r.title

        // 🆕 v23.4.9 (28.11.2026): страна кухни — обновляем при каждом bindRecipe().
        // Пустая → скрываем. Иначе — «🌍 <страна>».
        val country = r.cuisineCountry.trim()
        if (country.isEmpty()) {
            binding.tvCountry.visibility = View.GONE
        } else {
            binding.tvCountry.visibility = View.VISIBLE
            binding.tvCountry.text = "🌍 $country"
        }

        val desc = r.description?.trim()
        if (desc.isNullOrEmpty()) {
            binding.tvDescription.visibility = View.GONE
        } else {
            binding.tvDescription.visibility = View.VISIBLE
            binding.tvDescription.text = desc
        }

        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) {
                try {
                    var current = r.folderId
                    if (current == null) return@withContext "📂 Корень / Мои рецепты"

                    val parts = mutableListOf<String>()
                    while (current != null) {
                        val folder = AppDatabase.getInstance(this@RecipeDetailActivity)
                            .recipeFolderDao().getLiveFolderById(current)
                        if (folder != null) {
                            parts.add(0, folder.name)
                            current = folder.parentId
                        } else {
                            break
                        }
                    }
                    "📂 Корень / Мои рецепты / ${parts.joinToString(" / ")}"
                } catch (e: Exception) {
                    "📂 Корень / Мои рецепты"
                }
            }
            binding.tvPath.text = path
        }

        val sourceLabel = when (r.source) {
            RecipeEntity.SOURCE_AI -> "🤖 Рецепт ИИ"
            RecipeEntity.SOURCE_USER -> "📝 Мой рецепт"
            else -> "🍳 Рецепт"
        }
        val created = try { dateFormat.format(Date(r.createdAt)) } catch (e: Exception) { "" }
        val author = r.createdBy.ifBlank { "—" }
        binding.tvMeta.text = buildString {
            append(sourceLabel)
            append(" · автор: ").append(author)
            if (created.isNotEmpty()) append(" · ").append(created)
        }

        val canDelete = canDeleteRecipe(r, currentUser)
        binding.btnActionDelete.alpha = if (canDelete) 1f else 0.4f
        binding.btnActionMove.visibility = if (r.source == RecipeEntity.SOURCE_USER) View.VISIBLE else View.GONE
    }

    private fun canDeleteRecipe(r: RecipeEntity, user: String): Boolean {
        return AppUser.canDelete(user) || r.createdBy == user
    }

    private fun canDeleteMedia(media: RecipeMediaEntity, user: String): Boolean {
        return AppUser.canDelete(user) || media.createdBy == user
    }

    private fun showMoveToFolderDialog(recipe: RecipeEntity) {
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                try { AppDatabase.getInstance(applicationContext).recipeFolderDao().getAllLive() }
                catch (e: Exception) { emptyList() }
            }

            if (folders.isEmpty()) {
                Toast.makeText(this@RecipeDetailActivity, "Нет папок", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val ordered = buildFolderHierarchy(folders)
            val labels = ArrayList<String>()
            val ids = ArrayList<String?>()

            labels.add("📁 Без папки (корень)")
            ids.add(null)

            ordered.forEach { (folder, depth) ->
                val indent = if (depth > 0) "— ".repeat(depth) else ""
                labels.add("$indent${folder.name}")
                ids.add(folder.id)
            }

            AlertDialog.Builder(this@RecipeDetailActivity)
                .setTitle("📁 Переместить в папку")
                .setItems(labels.toTypedArray()) { _, which ->
                    val targetId = ids[which]
                    if (targetId == recipe.folderId) {
                        Toast.makeText(this@RecipeDetailActivity, "Уже в этой папке", Toast.LENGTH_SHORT).show()
                        return@setItems
                    }
                    viewModelMove(recipe.id, targetId)
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun viewModelMove(recipeId: String, targetFolderId: String?) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { repository.moveRecipeToFolder(recipeId, targetFolderId, currentUser) }
                catch (e: Exception) { false }
            }
            if (ok) {
                Toast.makeText(this@RecipeDetailActivity, "Перемещено", Toast.LENGTH_SHORT).show()
                changed = true
                loadRecipe()
            } else {
                Toast.makeText(this@RecipeDetailActivity, "Ошибка перемещения", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildFolderHierarchy(all: List<RecipeFolderEntity>): List<Pair<RecipeFolderEntity, Int>> {
        val byParent = all.groupBy { it.parentId }
        val result = ArrayList<Pair<RecipeFolderEntity, Int>>(all.size)

        fun walk(parentId: String?, depth: Int) {
            val children = byParent[parentId] ?: return
            children.forEach { folder ->
                result.add(folder to depth)
                walk(folder.id, depth + 1)
            }
        }

        walk(null, 0)
        return result
    }

    private fun openEdit(id: String) {
        val intent = Intent(this, RecipeEditActivity::class.java).apply {
            putExtra(RecipeEditActivity.EXTRA_RECIPE_ID, id)
        }
        editLauncher.launch(intent)
    }

    private fun confirmDelete(r: RecipeEntity) {
        AlertDialog.Builder(this)
            .setTitle("Удалить рецепт?")
            .setMessage("«${r.title}» будет удалён. Действие нельзя отменить.")
            .setPositiveButton("Удалить") { _, _ -> doDelete(r) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun doDelete(r: RecipeEntity) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { repository.deleteRecipe(r.id, currentUser) } catch (e: Exception) { false }
            }
            if (ok) {
                Toast.makeText(this@RecipeDetailActivity, "Рецепт удалён", Toast.LENGTH_SHORT).show()
                changed = true
                finishWithResultIfChanged()
            } else {
                Toast.makeText(this@RecipeDetailActivity, "Не удалось удалить", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun finishWithResultIfChanged() {
        if (changed) {
            setResult(RESULT_OK, Intent().apply { putExtra(EXTRA_RESULT_CHANGED, true) })
        } else {
            setResult(RESULT_CANCELED)
        }
        finish()
    }
}
