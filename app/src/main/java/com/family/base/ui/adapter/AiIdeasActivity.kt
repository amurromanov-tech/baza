package com.family.base.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.base.R
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.OutboxLogger
import com.family.base.data.local.entity.FolderEntity
import com.family.base.data.local.entity.ItemEntity
import com.family.base.data.local.entity.OutboxEntity
import com.family.base.data.local.entity.RecipeEntity
import com.family.base.data.repository.AiDishIdea
import com.family.base.ui.viewmodel.RecipeViewModel
import com.family.base.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 🆕 v24.3.20 (28.12.2026): «🤖 Рецепты ИИ → идеи блюд».
 *
 * Открывается из «Рецепты ИИ» по «＋»: пользователь выбирает тип блюда
 * (Завтрак/Обед/Ужин/Салат/Перекус/Напиток/Вкусное/Другое) — экран сам
 * собирает продукты из папки «Продукты» (со всеми подпапками) с учётом
 * сроков годности и просит у ИИ 10 идей.
 *
 *  - тап по карточке → генерируется полный рецепт → открывается
 *    RecipeEditActivity (source = ai) с предзаполненным текстом,
 *    названием и страной кухни. Сохраняет рецепт пользователь сам;
 *  - кнопка «🛒» на карточке → «докупить» добавляется в «Список покупок».
 */
class AiIdeasActivity : AppCompatActivity() {

    private val db by lazy { AppDatabase.getInstance(this) }
    private val tokenStorage by lazy { TokenStorage(this) }
    private lateinit var viewModel: RecipeViewModel

    private lateinit var tvMealTitle: TextView
    private lateinit var progressIdeas: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var rvIdeas: RecyclerView
    private lateinit var btnRetry: Button

    private lateinit var adapter: AiIdeasAdapter

    private var meal: String = "Обед"
    private var wish: String? = null
    private var productsLines: List<String> = emptyList()
    private var ideas: List<AiDishIdea> = emptyList()
    private var isRecipeLoading: Boolean = false

    private val currentUserName: String
        get() = tokenStorage.getCurrentUser()
            ?: tokenStorage.getUserDisplayName()
            ?: "Пользователь"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_ideas)

        meal = intent.getStringExtra(EXTRA_MEAL)?.trim().orEmpty().ifEmpty { "Обед" }
        wish = intent.getStringExtra(EXTRA_WISH)?.trim()?.takeIf { it.isNotEmpty() }

        tvMealTitle = findViewById(R.id.tvMealTitle)
        progressIdeas = findViewById(R.id.progressIdeas)
        tvStatus = findViewById(R.id.tvStatus)
        rvIdeas = findViewById(R.id.rvIdeas)
        btnRetry = findViewById(R.id.btnRetry)
        val btnBack: View = findViewById(R.id.btnBack)

        tvMealTitle.text = "🤖 Идеи: $meal"

        viewModel = ViewModelProvider(this)[RecipeViewModel::class.java]

        adapter = AiIdeasAdapter()
        rvIdeas.layoutManager = LinearLayoutManager(this)
        rvIdeas.adapter = adapter

        btnBack.setOnClickListener { finish() }
        btnRetry.setOnClickListener { startGeneration() }

        viewModel.isAiGenerating.observe(this) { generating ->
            if (generating && !isRecipeLoading) {
                progressIdeas.visibility = View.VISIBLE
            } else if (!generating && !isRecipeLoading) {
                progressIdeas.visibility = View.GONE
            }
        }

        Logger.log(TAG, "onCreate: meal='$meal', wish='${wish ?: ""}'")
        startGeneration()
    }

    // ============================================================
    // ГЕНЕРАЦИЯ ИДЕЙ
    // ============================================================

    private fun startGeneration() {
        if (isRecipeLoading) return
        ideas = emptyList()
        adapter.submit(emptyList())
        progressIdeas.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = "🤖 Подбираю блюда…"
        btnRetry.visibility = View.GONE

        lifecycleScope.launch {
            productsLines = loadProductsForAi()
            Logger.log(TAG, "startGeneration: продуктов=${productsLines.size}, meal='$meal'")

            viewModel.generateAiIdeas(meal, productsLines, wish) { result, error ->
                progressIdeas.visibility = View.GONE
                when {
                    error != null -> {
                        tvStatus.visibility = View.VISIBLE
                        tvStatus.text = "⚠️ $error"
                        btnRetry.text = "🔄 Повторить"
                        btnRetry.visibility = View.VISIBLE
                    }
                    result == null || result.isEmpty() -> {
                        tvStatus.visibility = View.VISIBLE
                        tvStatus.text = "ИИ не предложил блюд. Попробуйте ещё раз."
                        btnRetry.text = "🔄 Повторить"
                        btnRetry.visibility = View.VISIBLE
                    }
                    else -> {
                        ideas = result
                        adapter.submit(result)
                        tvStatus.visibility = View.GONE
                        btnRetry.text = "🔄 Другие идеи"
                        btnRetry.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /**
     * Собирает продукты из папки «Продукты» (папка + все подпапки, на любую глубину).
     * Строка: «Название, 2 шт, срок: 05.01.2027 (осталось 8 дн.)».
     */
    private suspend fun loadProductsForAi(): List<String> = withContext(Dispatchers.IO) {
        try {
            val candidates = db.folderDao().findLiveFoldersByNameLike("Продукт")
            val folder = candidates.firstOrNull { normalizeName(it.name) == "продукты" }
                ?: candidates.firstOrNull()
            if (folder == null) {
                Logger.log(TAG, "loadProductsForAi: папка «Продукты» не найдена")
                return@withContext emptyList()
            }
            val items = db.itemDao().getActiveItemsInFolderTree(folder.id)
            Logger.log(TAG, "loadProductsForAi: папка '${folder.name}' (id=${folder.id}), продуктов=${items.size}")
            items.map { formatProductForAi(it) }
        } catch (e: Exception) {
            Logger.log(TAG, "loadProductsForAi ERROR: ${e.message}", e)
            emptyList()
        }
    }

    private fun normalizeName(name: String): String =
        name.filter { it.isLetter() }.lowercase(Locale.ROOT)

    private fun formatProductForAi(item: ItemEntity): String {
        val parts = ArrayList<String>()
        parts.add(item.name)
        if (item.quantity > 1) parts.add("${item.quantity} шт")
        val expiry = item.expiryDate
        if (expiry != null && expiry > 0L) {
            val now = System.currentTimeMillis()
            val dayMs = 24L * 60L * 60L * 1000L
            val dateStr = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(expiry))
            val daysLeft = ((expiry - now) / dayMs).toInt()
            parts.add(
                when {
                    daysLeft < 0 -> "срок истёк $dateStr"
                    daysLeft == 0 -> "срок сегодня $dateStr"
                    else -> "срок $dateStr (осталось $daysLeft дн.)"
                }
            )
        }
        return parts.joinToString(", ")
    }

    // ============================================================
    // ТАП ПО ИДЕЕ → ПОЛНЫЙ РЕЦЕПТ
    // ============================================================

    private fun openRecipeFor(dish: AiDishIdea) {
        if (isRecipeLoading) return
        isRecipeLoading = true
        progressIdeas.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = "🤖 Готовлю рецепт: ${dish.title}…"

        viewModel.generateAiRecipeForDish(dish, productsLines) { error ->
            isRecipeLoading = false
            progressIdeas.visibility = View.GONE
            if (error != null) {
                tvStatus.text = if (ideas.isEmpty()) "⚠️ $error" else ""
                tvStatus.visibility = if (ideas.isEmpty()) View.VISIBLE else View.GONE
                Toast.makeText(this, "⚠️ $error", Toast.LENGTH_SHORT).show()
            } else {
                tvStatus.visibility = View.GONE
                val recipeText = viewModel.generatedAiRecipe.value
                Logger.log(TAG, "openRecipeFor: '{${dish.title}}' готов, открываю редактор")
                val intent = Intent(this, RecipeEditActivity::class.java).apply {
                    putExtra(RecipeEditActivity.EXTRA_SOURCE, RecipeEntity.SOURCE_AI)
                    putExtra(RecipeEditActivity.EXTRA_AI_RECIPE_TEXT, recipeText)
                    putExtra(RecipeEditActivity.EXTRA_AI_TITLE, dish.title)
                    putExtra(RecipeEditActivity.EXTRA_AI_COUNTRY, dish.country)
                }
                startActivity(intent)
            }
        }
    }

    // ============================================================
    // «ДОКУПИТЬ» → СПИСОК ПОКУПОК
    // ============================================================

    private fun addMissingToShoppingList(dish: AiDishIdea) {
        if (dish.missing.isEmpty()) return
        val user = currentUserName
        lifecycleScope.launch {
            try {
                val added = withContext(Dispatchers.IO) {
                    val existingNames = db.itemDao()
                        .getItemsByParent(FolderEntity.SYSTEM_ID_SHOPPING_LIST)
                        .map { it.name.trim().lowercase(Locale.ROOT) }
                        .toMutableSet()
                    var count = 0
                    for (rawName in dish.missing) {
                        val name = rawName.trim()
                        if (name.isEmpty()) continue
                        val key = name.lowercase(Locale.ROOT)
                        if (existingNames.contains(key)) continue
                        val now = System.currentTimeMillis()
                        val newItem = ItemEntity(
                            name = name,
                            parentId = FolderEntity.SYSTEM_ID_SHOPPING_LIST,
                            parentItemId = null,
                            quantity = 1,
                            addedDate = now,
                            addedBy = user,
                            updatedDate = now,
                            updatedBy = user,
                            itemType = "other",
                            itemSubtype = "other_other"
                        )
                        db.itemDao().insertItem(newItem)
                        OutboxLogger.itemChanged(
                            db = db,
                            item = newItem,
                            action = OutboxEntity.ACTION_CREATE,
                            changedBy = user
                        )
                        existingNames.add(key)
                        count++
                    }
                    count
                }
                val msg = if (added > 0) {
                    "🛒 Добавлено в Список покупок: $added"
                } else {
                    "Эти продукты уже есть в Списке покупок"
                }
                Logger.log(TAG, "addMissingToShoppingList: '${dish.title}', добавлено=$added")
                Toast.makeText(this@AiIdeasActivity, msg, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Logger.log(TAG, "addMissingToShoppingList ERROR: ${e.message}", e)
                Toast.makeText(this@AiIdeasActivity, "Ошибка: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ============================================================
    // АДАПТЕР КАРТОЧЕК
    // ============================================================

    private inner class AiIdeasAdapter : RecyclerView.Adapter<AiIdeasAdapter.VH>() {

        private var items: List<AiDishIdea> = emptyList()

        fun submit(newItems: List<AiDishIdea>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_ai_idea, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val dish = items[position]

            holder.tvTitle.text = dish.title

            if (dish.country.isNotBlank()) {
                holder.tvCountry.text = "🌍 ${dish.country}"
                holder.tvCountry.visibility = View.VISIBLE
            } else {
                holder.tvCountry.visibility = View.GONE
            }

            if (dish.description.isNotBlank()) {
                holder.tvDescription.text = dish.description
                holder.tvDescription.visibility = View.VISIBLE
            } else {
                holder.tvDescription.visibility = View.GONE
            }

            if (dish.missing.isNotEmpty()) {
                holder.tvMissing.text = "🛒 Докупить: " + dish.missing.joinToString(", ")
                holder.tvMissing.visibility = View.VISIBLE
                holder.btnBuy.visibility = View.VISIBLE
            } else {
                holder.tvMissing.visibility = View.GONE
                holder.btnBuy.visibility = View.GONE
            }

            holder.btnBuy.setOnClickListener { addMissingToShoppingList(dish) }
            holder.itemView.setOnClickListener { openRecipeFor(dish) }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvTitle: TextView = view.findViewById(R.id.tvIdeaTitle)
            val tvCountry: TextView = view.findViewById(R.id.tvIdeaCountry)
            val tvDescription: TextView = view.findViewById(R.id.tvIdeaDescription)
            val tvMissing: TextView = view.findViewById(R.id.tvIdeaMissing)
            val btnBuy: Button = view.findViewById(R.id.btnIdeaBuy)
        }
    }

    companion object {
        private const val TAG = "AiIdeasActivity"
        const val EXTRA_MEAL = "ai_ideas_meal"
        const val EXTRA_WISH = "ai_ideas_wish"

        fun newIntent(context: Context, meal: String, wish: String? = null): Intent =
            Intent(context, AiIdeasActivity::class.java).apply {
                putExtra(EXTRA_MEAL, meal)
                if (!wish.isNullOrBlank()) putExtra(EXTRA_WISH, wish)
            }
    }
}
