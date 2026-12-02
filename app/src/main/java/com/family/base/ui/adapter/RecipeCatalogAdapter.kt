package com.family.base.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.family.base.R
import com.family.base.data.local.entity.RecipeEntity
import com.family.base.data.local.entity.RecipeFolderEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecipeCatalogAdapter(
    private val onFolderClick: (RecipeFolderEntity) -> Unit,
    private val onRecipeClick: (RecipeEntity) -> Unit,
    private val onFolderLongClick: (RecipeFolderEntity) -> Unit,
    private val onRecipeLongClick: (RecipeEntity) -> Unit,
    // 🆕 v23.4.9: колбэки для лайк/дизлайк/приготовлено (инкремент — короткий клик)
    private val onLikeClick: (RecipeEntity) -> Unit = {},
    private val onDislikeClick: (RecipeEntity) -> Unit = {},
    private val onCookedClick: (RecipeEntity) -> Unit = {},
    // 🆕 v23.4.9 (27.11.2026): колбэки для отмены долгим нажатием (декремент)
    private val onLongLikeClick: (RecipeEntity) -> Unit = {},
    private val onLongDislikeClick: (RecipeEntity) -> Unit = {},
    private val onLongCookedClick: (RecipeEntity) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_FOLDER = 0
        private const val TYPE_RECIPE = 1
    }

    sealed class RecipeCatalogItem {
        data class Folder(
            val folder: RecipeFolderEntity,
            val recipesCount: Int,
            // 🆕 v23.4.9 (02.12.2026): счётчик рецептов выбранной кухни
            // (папка + вложенные). null — фильтр по стране не активен.
            val cuisineFilteredCount: Int? = null,
            // 🆕 v23.4.9 (02.12.2026): название выбранной страны для «· 🌍 X».
            // null — фильтр не активен.
            val countryLabel: String? = null
        ) : RecipeCatalogItem()

        data class Recipe(
            val recipe: RecipeEntity,
            val photoFile: java.io.File?,
            // 🆕 v23.4.9 (28.11.2026): путь к папке (только в результатах поиска)
            val folderPath: String? = null
        ) : RecipeCatalogItem()
    }

    private var items: List<RecipeCatalogItem> = emptyList()

    private val dateFormat: SimpleDateFormat by lazy {
        SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())
    }

    fun submitList(newItems: List<RecipeCatalogItem>) {
        val oldItems = items
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val old = oldItems[oldPos]
                val new = newItems[newPos]
                return when {
                    old is RecipeCatalogItem.Folder && new is RecipeCatalogItem.Folder ->
                        old.folder.id == new.folder.id
                    old is RecipeCatalogItem.Recipe && new is RecipeCatalogItem.Recipe ->
                        old.recipe.id == new.recipe.id
                    else -> false
                }
            }
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val old = oldItems[oldPos]
                val new = newItems[newPos]
                return when {
                    old is RecipeCatalogItem.Folder && new is RecipeCatalogItem.Folder ->
                        old.folder.name == new.folder.name &&
                            old.folder.parentId == new.folder.parentId &&
                            old.recipesCount == new.recipesCount &&
                            old.folder.updatedAt == new.folder.updatedAt &&
                            // 🆕 v23.4.9 (02.12.2026): при смене фильтра по стране
                            // счётчик и подпись на папке должны обновиться.
                            old.cuisineFilteredCount == new.cuisineFilteredCount &&
                            old.countryLabel == new.countryLabel
                    old is RecipeCatalogItem.Recipe && new is RecipeCatalogItem.Recipe ->
                        old.recipe.title == new.recipe.title &&
                            old.recipe.description == new.recipe.description &&
                            old.recipe.cuisineCountry == new.recipe.cuisineCountry &&
                            old.recipe.likes == new.recipe.likes &&
                            old.recipe.dislikes == new.recipe.dislikes &&
                            old.recipe.cookedCount == new.recipe.cookedCount &&
                            old.recipe.updatedAt == new.recipe.updatedAt &&
                            old.photoFile?.absolutePath == new.photoFile?.absolutePath &&
                            old.folderPath == new.folderPath
                    else -> false
                }
            }
        })
        items = newItems
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is RecipeCatalogItem.Folder -> TYPE_FOLDER
        is RecipeCatalogItem.Recipe -> TYPE_RECIPE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_FOLDER -> FolderViewHolder(
                inflater.inflate(R.layout.item_recipe_folder, parent, false)
            )
            else -> RecipeViewHolder(
                inflater.inflate(R.layout.item_recipe, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is RecipeCatalogItem.Folder -> (holder as FolderViewHolder).bind(item)
            is RecipeCatalogItem.Recipe -> (holder as RecipeViewHolder).bind(item)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class FolderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val colorBar: View = view.findViewById(R.id.colorBar)
        private val ivFolderIcon: ImageView = view.findViewById(R.id.ivFolderIcon)
        private val tvFolderName: TextView = view.findViewById(R.id.tvFolderName)
        private val tvFolderMeta: TextView = view.findViewById(R.id.tvFolderMeta)

        fun bind(item: RecipeCatalogItem.Folder) {
            val folder = item.folder
            val context = itemView.context
            colorBar.setBackgroundColor(
                context.resources.getColor(R.color.colorPrimary, context.theme)
            )
            ivFolderIcon.load(R.drawable.ic_folder_default) {
                placeholder(R.drawable.ic_folder_default)
                error(R.drawable.ic_folder_default)
            }
            tvFolderName.text = folder.name

            // 🆕 v23.4.9 (02.12.2026): при активном фильтре по стране показываем
            // «📁 N рецептов · 🌍 <страна>», где N — количество рецептов этой кухни
            // в папке + вложенных. Иначе — как раньше.
            val filtered = item.cuisineFilteredCount
            tvFolderMeta.text = when {
                filtered != null -> {
                    val country = item.countryLabel ?: ""
                    val countText = if (filtered <= 0) {
                        "📁 Нет"
                    } else {
                        "📁 ${filtered} ${pluralRecipes(filtered)}"
                    }
                    if (country.isNotEmpty()) "$countText · 🌍 $country" else countText
                }
                item.recipesCount <= 0 -> "📁 Пусто"
                else -> "📁 ${item.recipesCount} ${pluralRecipes(item.recipesCount)}"
            }

            itemView.setOnClickListener { onFolderClick(folder) }
            itemView.setOnLongClickListener { onFolderLongClick(folder); true }
        }
    }

    inner class RecipeViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val colorBar: View = view.findViewById(R.id.colorBar)
        private val ivRecipePhoto: ImageView = view.findViewById(R.id.ivRecipePhoto)
        private val tvRecipeTitle: TextView = view.findViewById(R.id.tvRecipeTitle)
        private val tvRecipeCountry: TextView = view.findViewById(R.id.tvRecipeCountry)
        private val tvRecipeFolderPath: TextView = view.findViewById(R.id.tvRecipeFolderPath)
        private val tvRecipeDescription: TextView = view.findViewById(R.id.tvRecipeDescription)
        private val tvRecipeMeta: TextView = view.findViewById(R.id.tvRecipeMeta)
        private val btnLike: TextView = view.findViewById(R.id.btnLike)
        private val btnDislike: TextView = view.findViewById(R.id.btnDislike)
        private val btnCooked: TextView = view.findViewById(R.id.btnCooked)

        fun bind(item: RecipeCatalogItem.Recipe) {
            val recipe = item.recipe
            val context = itemView.context
            val colorRes = if (recipe.source == RecipeEntity.SOURCE_AI) {
                R.color.colorWarning
            } else {
                R.color.colorNormal
            }
            colorBar.setBackgroundColor(context.resources.getColor(colorRes, context.theme))
            if (item.photoFile != null && item.photoFile.exists()) {
                ivRecipePhoto.load(item.photoFile) {
                    crossfade(true)
                    placeholder(R.drawable.ic_item_default)
                    error(R.drawable.ic_item_default)
                }
            } else {
                ivRecipePhoto.load(R.drawable.ic_item_default)
            }
            tvRecipeTitle.text = recipe.title

            val country = recipe.cuisineCountry.trim()
            if (country.isEmpty()) {
                tvRecipeCountry.visibility = View.GONE
            } else {
                tvRecipeCountry.visibility = View.VISIBLE
                tvRecipeCountry.text = "🌍 $country"
            }

            val folderPath = item.folderPath
            if (folderPath.isNullOrBlank()) {
                tvRecipeFolderPath.visibility = View.GONE
            } else {
                tvRecipeFolderPath.visibility = View.VISIBLE
                tvRecipeFolderPath.text = "📁 $folderPath"
            }

            val desc = recipe.description
            if (desc.isNullOrBlank()) {
                tvRecipeDescription.visibility = View.GONE
            } else {
                tvRecipeDescription.visibility = View.VISIBLE
                tvRecipeDescription.text = desc
            }
            val sourceLabel = if (recipe.source == RecipeEntity.SOURCE_AI) "🤖 ИИ" else "📝 Мои"
            val dateStr = try {
                dateFormat.format(Date(recipe.createdAt))
            } catch (e: Exception) {
                ""
            }
            tvRecipeMeta.text = if (dateStr.isEmpty()) sourceLabel else "$sourceLabel · $dateStr"

            btnLike.text = "👍 ${recipe.likes}"
            btnDislike.text = "👎 ${recipe.dislikes}"
            btnCooked.text = "🍳 ${recipe.cookedCount}"

            btnLike.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onLikeClick(recipe)
            }
            btnDislike.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onDislikeClick(recipe)
            }
            btnCooked.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onCookedClick(recipe)
            }

            btnLike.setOnLongClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onLongLikeClick(recipe)
                true
            }
            btnDislike.setOnLongClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onLongDislikeClick(recipe)
                true
            }
            btnCooked.setOnLongClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onLongCookedClick(recipe)
                true
            }

            itemView.setOnClickListener { onRecipeClick(recipe) }
            itemView.setOnLongClickListener { onRecipeLongClick(recipe); true }
        }
    }

    private fun pluralRecipes(n: Int): String {
        val mod10 = n % 10
        val mod100 = n % 100
        return when {
            mod10 == 1 && mod100 != 11 -> "рецепт"
            mod10 in 2..4 && mod100 !in 12..14 -> "рецепта"
            else -> "рецептов"
        }
    }
}

// ============================================================
// 🆕 v23.4.9 (02.12.2026) — навигация по папкам с фильтром по стране
// Изменения:
//   - RecipeCatalogItem.Folder: добавлены cuisineFilteredCount: Int? и countryLabel: String?
//   - FolderViewHolder.bind(): при активном фильтре — «📁 N рецептов · 🌍 <страна>»
//   - DiffUtil.areContentsTheSame: учтены cuisineFilteredCount и countryLabel
// ============================================================
