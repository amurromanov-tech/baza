package com.family.base.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.family.base.data.TokenStorage
import com.family.base.data.local.AppDatabase
import com.family.base.data.local.dao.CountryCountRow
import com.family.base.data.local.entity.RecipeEntity
import com.family.base.data.local.entity.RecipeFolderEntity
import com.family.base.data.repository.AiDishIdea
import com.family.base.data.repository.RecipesRepository
import com.family.base.ui.adapter.RecipeAdapter
import com.family.base.util.ImageUtils
import com.family.base.util.Logger
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * 🆕 v23.4.9: Типы сортировки рецептов.
 */
enum class RecipeSortType(val key: String, val displayName: String) {
    NEWEST("newest", "По новизне"),
    ALPHABETICAL("alphabetical", "По алфавиту"),
    POPULARITY("popularity", "По популярности"),
    LIKES("likes", "По лайкам"),
    DISLIKES("dislikes", "По дизлайкам");

    companion object {
        fun fromKey(key: String): RecipeSortType =
            values().firstOrNull { it.key == key } ?: NEWEST
    }
}

class RecipeViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "RecipeViewModel"

    private val db by lazy { AppDatabase.getInstance(application) }
    private val recipesRepository by lazy { RecipesRepository(db, application) }
    private val tokenStorage by lazy { TokenStorage(application) }

    private var source: String = RecipeEntity.SOURCE_USER
    private var searchQuery: String = ""

    // 🆕 v23.4.9: расширенная сортировка (5 типов вместо 2)
    private var sortType: RecipeSortType = RecipeSortType.NEWEST

    // 🆕 v23.4.9 (27.11.2026): флаг — пользователь уже явно выбрал сортировку.
    private var isSortExplicitlySelected: Boolean = false

    // 🆕 v23.4.9: фильтр по стране кухни (null = не выбран, показываем все)
    private var currentCountryFilter: String? = null

    private var currentFolderId: String? = null
    private var loadJob: Job? = null

    private val _folders = MutableLiveData<List<RecipeFolderEntity>>(emptyList())
    val folders: LiveData<List<RecipeFolderEntity>> = _folders

    private val _folderRecipeCounts = MutableLiveData<Map<String, Int>>(emptyMap())
    val folderRecipeCounts: LiveData<Map<String, Int>> = _folderRecipeCounts

    /**
     * 🆕 v23.4.9 (02.12.2026): счётчики рецептов выбранной кухни по папкам.
     * null — фильтр по стране не активен.
     */
    private val _folderCuisineCounts = MutableLiveData<Map<String, Int>?>(null)
    val folderCuisineCounts: LiveData<Map<String, Int>?> = _folderCuisineCounts

    private val _recipes = MutableLiveData<List<RecipeAdapter.RecipeListItem>>(emptyList())
    val recipes: LiveData<List<RecipeAdapter.RecipeListItem>> = _recipes

    private val _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    private val _isEmpty = MutableLiveData(true)
    val isEmpty: LiveData<Boolean> = _isEmpty

    private val _currentFolderId = MutableLiveData<String?>(null)
    val currentFolderIdLive: LiveData<String?> = _currentFolderId

    private val _currentFolderName = MutableLiveData<String?>(null)
    val currentFolderName: LiveData<String?> = _currentFolderName

    // 🆕 v23.4.9: список стран с количеством рецептов (для BottomSheet)
    private val _countries = MutableLiveData<List<CountryCountRow>>(emptyList())
    val countries: LiveData<List<CountryCountRow>> = _countries

    // 🆕 v23.4.9: текущий тип сортировки (для UI — подсветка активного пункта)
    private val _currentSortType = MutableLiveData(RecipeSortType.NEWEST)
    val currentSortType: LiveData<RecipeSortType> = _currentSortType

    // 🆕 v23.4.9 (27.11.2026): публичный LiveData для UI (кнопка сортировки)
    private val _userSelectedSort = MutableLiveData(false)
    val userSelectedSort: LiveData<Boolean> = _userSelectedSort

    // 🆕 v23.4.9: выбранная страна (для UI — плашка «🇮🇹 Итальянская ✕»)
    private val _selectedCountry = MutableLiveData<String?>(null)
    val selectedCountry: LiveData<String?> = _selectedCountry

    // ============================================================
    // 🆕 AI-ГЕНЕРАЦИЯ РЕЦЕПТОВ (Шаг 2)
    // ============================================================
    private val _isAiGenerating = MutableLiveData(false)
    val isAiGenerating: LiveData<Boolean> = _isAiGenerating

    private val _aiError = MutableLiveData<String?>(null)
    val aiError: LiveData<String?> = _aiError

    private val _generatedAiRecipe = MutableLiveData<String?>(null)
    val generatedAiRecipe: LiveData<String?> = _generatedAiRecipe

    // 🆕 v24.3.20 (28.12.2026): идеи блюд (mode=ideas воркера)
    private val _aiIdeas = MutableLiveData<List<AiDishIdea>?>(null)
    val aiIdeas: LiveData<List<AiDishIdea>?> = _aiIdeas

    private val folderStack = ArrayDeque<String>()

    val currentUserName: String
        get() = tokenStorage.getCurrentUser()
            ?: tokenStorage.getUserDisplayName()
            ?: "Пользователь"

    fun init(source: String) {
        if (this.source == source) return
        this.source = source
        this.currentFolderId = null
        this.searchQuery = ""
        this.sortType = RecipeSortType.NEWEST
        this.isSortExplicitlySelected = false
        this._userSelectedSort.value = false
        this.currentCountryFilter = null
        this.folderStack.clear()
        Logger.log(TAG, "init: source=$source")
    }

    fun getSource(): String = source

    fun isFolderModeAvailable(): Boolean = source == RecipeEntity.SOURCE_USER

    fun loadContent() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _isLoading.value = true
            try {
                val isAi = (source == RecipeEntity.SOURCE_AI)
                val folderMode = isFolderModeAvailable()
                val folderId = currentFolderId
                val hasQuery = searchQuery.isNotBlank()
                val country = currentCountryFilter
                val sort = sortType

                // 1. Папки уровня.
                val rawFolders: List<RecipeFolderEntity> =
                    if (folderMode && !hasQuery) {
                        recipesRepository.getFolders(folderId, false)
                    } else {
                        emptyList()
                    }

                // 2. Счётчики (общие + по кухне).
                val counts: Map<String, Int>
                val cuisineCounts: Map<String, Int>?
                val foldersList: List<RecipeFolderEntity>
                if (rawFolders.isNotEmpty()) {
                    val ids = rawFolders.map { it.id }
                    counts = try {
                        db.recipeDao().getRecipeFolderStatsDeep(ids)
                            .associate { it.folderId to it.itemCount }
                    } catch (e: Exception) {
                        Logger.log(TAG, "loadContent: folder counts error: ${e.message}", e)
                        emptyMap()
                    }
                    if (country != null) {
                        val byCuisine = try {
                            recipesRepository.getRecipeFolderStatsDeepByCountry(ids, country)
                                .associate { it.folderId to it.itemCount }
                        } catch (e: Exception) {
                            Logger.log(TAG, "loadContent: cuisine counts error: ${e.message}", e)
                            emptyMap()
                        }
                        cuisineCounts = byCuisine
                        foldersList = rawFolders.filter { (byCuisine[it.id] ?: 0) > 0 }
                    } else {
                        cuisineCounts = null
                        foldersList = rawFolders
                    }
                } else {
                    counts = emptyMap()
                    cuisineCounts = null
                    foldersList = emptyList()
                }

                // 3. Рецепты уровня — глобальный поиск для source == user.
                val recipesList: List<RecipeEntity> = when {
                    isAi -> {
                        when {
                            hasQuery && country != null ->
                                recipesRepository.searchRecipesByCountry(source, country, searchQuery)
                            hasQuery ->
                                recipesRepository.searchRecipes(source, searchQuery)
                            country != null ->
                                recipesRepository.getRecipesByCountry(source, country, sort.key)
                            else ->
                                recipesRepository.getRecipesBySourceSorted(source, sort.key)
                        }
                    }
                    hasQuery -> {
                        when {
                            country != null ->
                                recipesRepository.searchAllUserRecipesByCountry(searchQuery, country)
                            else ->
                                recipesRepository.searchAllUserRecipes(searchQuery)
                        }
                    }
                    folderId != null -> {
                        when {
                            country != null ->
                                recipesRepository.getRecipesInFolderByCountry(folderId, country, sort.key)
                            else ->
                                recipesRepository.getRecipesInFolderSorted(folderId, sort.key)
                        }
                    }
                    else -> {
                        when {
                            country != null ->
                                recipesRepository.getRootRecipesByCountry(source, country, sort.key)
                            else ->
                                recipesRepository.getRootRecipesSorted(source, sort.key)
                        }
                    }
                }

                val sortedRecipes: List<RecipeEntity> =
                    if (hasQuery && sort != RecipeSortType.ALPHABETICAL) {
                        recipesList.sortedBy { it.title.lowercase() }
                    } else {
                        recipesList
                    }

                // 🆕 v23.4.9 (28.11.2026): ПУТИ К ПАПКАМ ДЛЯ РЕЗУЛЬТАТОВ ПОИСКА.
                val folderPathById: Map<String, String> = if (hasQuery && !isAi) {
                    buildFolderPathMap()
                } else {
                    emptyMap()
                }

                // 4. Подстановка локального файла превью (фото → видео).
                val appContext = getApplication<Application>()
                val listItems: List<RecipeAdapter.RecipeListItem> = sortedRecipes.map { recipe ->
                    val photoFile: File? = loadPreviewFile(appContext, recipe.id)
                    val recipeFolderPath: String? = if (hasQuery && !isAi) {
                        if (recipe.folderId == null) {
                            if (folderId != null) "Корень" else null
                        } else {
                            if (recipe.folderId == folderId) {
                                null
                            } else {
                                folderPathById[recipe.folderId]
                            }
                        }
                    } else {
                        null
                    }

                    RecipeAdapter.RecipeListItem(
                        recipe = recipe,
                        photoFile = photoFile,
                        folderPath = recipeFolderPath
                    )
                }

                // 5. Имя текущей папки
                val currentName: String? = if (folderId != null) {
                    try {
                        db.recipeFolderDao().getLiveFolderById(folderId)?.name ?: folderId
                    } catch (e: Exception) {
                        Logger.log(TAG, "loadContent: error getting folder name for $folderId: ${e.message}", e)
                        folderId
                    }
                } else {
                    null
                }

                Logger.log(
                    TAG,
                    "loadContent: source=$source, folderId=$folderId, query='$searchQuery', " +
                        "sortType=${sort.key}, country=$country, " +
                        "rawFolders=${rawFolders.size}, shownFolders=${foldersList.size}, " +
                        "recipes=${listItems.size}, withPhoto=${listItems.count { it.photoFile != null }}, " +
                        "withPath=${listItems.count { it.folderPath != null }}, " +
                        "cuisineFilterActive=${cuisineCounts != null}"
                )

                _folders.value = foldersList
                _folderRecipeCounts.value = counts
                _folderCuisineCounts.value = cuisineCounts
                _recipes.value = listItems
                _isEmpty.value = foldersList.isEmpty() && listItems.isEmpty()
                _currentFolderId.value = folderId
                _currentFolderName.value = currentName
            } catch (e: Exception) {
                Logger.log(TAG, "loadContent ERROR: ${e.message}", e)
                _folders.value = emptyList()
                _folderRecipeCounts.value = emptyMap()
                _folderCuisineCounts.value = null
                _recipes.value = emptyList()
                _isEmpty.value = true
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * 🆕 v23.4.9 (30.11.2026): файл-превью для карточки рецепта.
     * Приоритет: 1) первое фото; 2) превью первого видео; 3) null.
     */
    private suspend fun loadPreviewFile(appContext: Application, recipeId: String): File? {
        return try {
            val photos = recipesRepository.getPhotos(recipeId)
            val firstPhotoName = photos.firstOrNull()?.imageUrl
            if (!firstPhotoName.isNullOrBlank()) {
                val f = ImageUtils.getRecipeMediaFile(appContext, recipeId, firstPhotoName)
                if (f.exists()) {
                    return f
                }
            }
            val videos = recipesRepository.getVideos(recipeId)
            val firstVideoThumb = videos.firstOrNull()?.thumbnailUrl
            if (!firstVideoThumb.isNullOrBlank()) {
                val f = ImageUtils.getRecipeThumbFile(appContext, recipeId, firstVideoThumb)
                if (f.exists()) {
                    return f
                }
            }
            null
        } catch (e: Exception) {
            Logger.log(TAG, "loadPreviewFile error for $recipeId: ${e.message}", e)
            null
        }
    }

    /**
     * 🆕 v23.4.9 (28.11.2026): карта "id папки → путь без 'Корень'".
     */
    private suspend fun buildFolderPathMap(): Map<String, String> {
        return try {
            val allFolders = recipesRepository.getAllFolders()
            if (allFolders.isEmpty()) return emptyMap()
            val byId: Map<String, RecipeFolderEntity> = allFolders.associateBy { it.id }
            val result = HashMap<String, String>(allFolders.size)
            for (folder in allFolders) {
                val parts = ArrayList<String>()
                var current: RecipeFolderEntity? = folder
                var safety = 0
                while (current != null && safety < 100) {
                    parts.add(0, current.name)
                    val parentId: String? = current.parentId
                    current = if (parentId != null) byId[parentId] else null
                    safety++
                }
                result[folder.id] = parts.joinToString(" / ")
            }
            result
        } catch (e: Exception) {
            Logger.log(TAG, "buildFolderPathMap ERROR: ${e.message}", e)
            emptyMap()
        }
    }

    fun loadRecipes() {
        loadContent()
    }

    fun openFolder(folderId: String) {
        if (!isFolderModeAvailable()) {
            Logger.log(TAG, "openFolder: folder mode unavailable for source=$source")
            return
        }
        if (currentFolderId == folderId) return
        currentFolderId?.let { folderStack.addLast(it) }
        currentFolderId = folderId
        searchQuery = ""
        Logger.log(
            TAG,
            "openFolder: $folderId (stack size=${folderStack.size}, country=$currentCountryFilter)"
        )
        loadContent()
    }

    fun goToRoot() {
        if (currentFolderId == null) return
        currentFolderId = null
        folderStack.clear()
        searchQuery = ""
        Logger.log(TAG, "goToRoot (country=$currentCountryFilter)")
        loadContent()
    }

    fun goBack(): Boolean {
        return if (currentFolderId != null) {
            if (folderStack.isNotEmpty()) {
                currentFolderId = folderStack.removeLast()
                Logger.log(TAG, "goBack: restored to parent $currentFolderId (stack size=${folderStack.size})")
            } else {
                currentFolderId = null
                Logger.log(TAG, "goBack: to root")
            }
            searchQuery = ""
            loadContent()
            true
        } else {
            false
        }
    }

    fun setSearchQuery(query: String) {
        val normalized = query.trim()
        if (searchQuery == normalized) return
        searchQuery = normalized
        Logger.log(TAG, "setSearchQuery: '$searchQuery' (folderId=$currentFolderId)")
        loadContent()
    }

    fun getSearchQuery(): String = searchQuery

    fun clearSearch() {
        if (searchQuery.isEmpty()) return
        searchQuery = ""
        Logger.log(TAG, "clearSearch")
        loadContent()
    }

    // ============================================================
    // 🆕 v23.4.9: СОРТИРОВКА (5 типов)
    // ============================================================

    fun setSortType(type: RecipeSortType) {
        if (sortType == type) return
        sortType = type
        isSortExplicitlySelected = true
        _userSelectedSort.value = true
        _currentSortType.value = type
        Logger.log(TAG, "setSortType: ${type.key} (${type.displayName})")
        loadContent()
    }

    fun getSortType(): RecipeSortType = sortType

    fun isUserSelectedSort(): Boolean = isSortExplicitlySelected

    @Deprecated(
        "Use setSortType(RecipeSortType) instead",
        ReplaceWith("setSortType(if (newest) RecipeSortType.NEWEST else RecipeSortType.ALPHABETICAL)")
    )
    fun setSort(newest: Boolean) {
        setSortType(if (newest) RecipeSortType.NEWEST else RecipeSortType.ALPHABETICAL)
    }

    @Deprecated(
        "Use getSortType() instead",
        ReplaceWith("getSortType() == RecipeSortType.NEWEST")
    )
    fun isSortNewest(): Boolean = sortType == RecipeSortType.NEWEST

    // ============================================================
    // 🆕 v23.4.9: ФИЛЬТР ПО СТРАНЕ КУХНИ
    // ============================================================

    fun loadCountries() {
        viewModelScope.launch {
            try {
                val rows: List<CountryCountRow> = when {
                    source == RecipeEntity.SOURCE_AI ->
                        recipesRepository.getDistinctCountriesWithCount(source)
                    else ->
                        recipesRepository.getAllUserDistinctCountriesWithCount()
                }
                Logger.log(TAG, "loadCountries: source=$source, count=${rows.size}")
                _countries.value = rows
            } catch (e: Exception) {
                Logger.log(TAG, "loadCountries ERROR: ${e.message}", e)
                _countries.value = emptyList()
            }
        }
    }

    fun selectCountry(country: String) {
        if (currentCountryFilter == country) return
        currentCountryFilter = country
        _selectedCountry.value = country
        Logger.log(TAG, "selectCountry: '$country'")
        loadContent()
    }

    fun clearCountryFilter() {
        if (currentCountryFilter == null) return
        currentCountryFilter = null
        _selectedCountry.value = null
        Logger.log(TAG, "clearCountryFilter")
        loadContent()
    }

    fun getSelectedCountry(): String? = currentCountryFilter

    // ============================================================
    // 🆕 v23.4.9: ЛАЙК / ДИЗЛАЙК / ПРИГОТОВЛЕНО (инкремент)
    // ============================================================

    fun likeRecipe(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.incrementLikes(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "likeRecipe: OK id=$recipeId, likes=${updated.likes}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "likeRecipe ERROR: ${e.message}", e)
            }
        }
    }

    fun dislikeRecipe(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.incrementDislikes(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "dislikeRecipe: OK id=$recipeId, dislikes=${updated.dislikes}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "dislikeRecipe ERROR: ${e.message}", e)
            }
        }
    }

    fun markCooked(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.incrementCookedCount(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "markCooked: OK id=$recipeId, cookedCount=${updated.cookedCount}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "markCooked ERROR: ${e.message}", e)
            }
        }
    }

    fun decrementLikes(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.decrementLikes(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "decrementLikes: OK id=$recipeId, likes=${updated.likes}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "decrementLikes ERROR: ${e.message}", e)
            }
        }
    }

    fun decrementDislikes(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.decrementDislikes(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "decrementDislikes: OK id=$recipeId, dislikes=${updated.dislikes}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "decrementDislikes ERROR: ${e.message}", e)
            }
        }
    }

    fun decrementCookedCount(recipeId: String) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val updated = recipesRepository.decrementCookedCount(recipeId, user)
                if (updated != null) {
                    Logger.log(TAG, "decrementCookedCount: OK id=$recipeId, cookedCount=${updated.cookedCount}")
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "decrementCookedCount ERROR: ${e.message}", e)
            }
        }
    }

    fun updateCuisineCountry(recipeId: String, country: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                val user = currentUserName
                val ok = recipesRepository.updateCuisineCountry(recipeId, country, user)
                if (!ok) {
                    onResult("Не удалось обновить страну кухни")
                } else {
                    Logger.log(TAG, "updateCuisineCountry: OK id=$recipeId, country='$country'")
                    onResult(null)
                    loadContent()
                    if (currentCountryFilter != null) loadCountries()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "updateCuisineCountry ERROR: ${e.message}", e)
                onResult("Ошибка: ${e.message}")
            }
        }
    }

    // ============================================================
    // ПАПКИ (CRUD)
    // ============================================================
    fun createFolder(
        name: String,
        currentUser: String,
        onResult: (String?) -> Unit
    ) {
        if (!isFolderModeAvailable()) {
            onResult("Папки доступны только в «Моих рецептах»")
            return
        }
        val parentId = currentFolderId
        viewModelScope.launch {
            try {
                val created = recipesRepository.createFolder(name, parentId, currentUser)
                if (created == null) {
                    onResult("Не удалось создать папку (пустое имя или ошибка)")
                } else {
                    Logger.log(TAG, "createFolder: OK id=${created.id}, name='${created.name}'")
                    onResult(null)
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "createFolder ERROR: ${e.message}", e)
                onResult("Ошибка создания папки: ${e.message}")
            }
        }
    }

    fun renameFolder(
        folderId: String,
        newName: String,
        currentUser: String,
        onResult: (String?) -> Unit
    ) {
        if (!isFolderModeAvailable()) {
            onResult("Папки доступны только в «Моих рецептах»")
            return
        }
        viewModelScope.launch {
            try {
                val ok = recipesRepository.renameFolder(folderId, newName, currentUser)
                if (!ok) {
                    onResult("Не удалось переименовать папку")
                } else {
                    Logger.log(TAG, "renameFolder: OK id=$folderId")
                    onResult(null)
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "renameFolder ERROR: ${e.message}", e)
                onResult("Ошибка переименования: ${e.message}")
            }
        }
    }

    fun deleteFolder(
        folderId: String,
        currentUser: String,
        onResult: (String?) -> Unit
    ) {
        if (!isFolderModeAvailable()) {
            onResult("Папки доступны только в «Моих рецептах»")
            return
        }
        viewModelScope.launch {
            try {
                val ok = recipesRepository.deleteFolder(folderId, currentUser)
                if (!ok) {
                    onResult("Папка не пуста: сначала удалите или перенесите рецепты и подпапки")
                } else {
                    Logger.log(TAG, "deleteFolder: OK id=$folderId")
                    onResult(null)
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "deleteFolder ERROR: ${e.message}", e)
                onResult("Ошибка удаления папки: ${e.message}")
            }
        }
    }

    fun moveRecipeToFolder(
        recipeId: String,
        folderId: String?,
        currentUser: String,
        onResult: (String?) -> Unit
    ) {
        viewModelScope.launch {
            try {
                val ok = recipesRepository.moveRecipeToFolder(recipeId, folderId, currentUser)
                if (!ok) {
                    onResult("Не удалось переместить рецепт")
                } else {
                    Logger.log(TAG, "moveRecipeToFolder: OK id=$recipeId → $folderId")
                    onResult(null)
                    loadContent()
                }
            } catch (e: Exception) {
                Logger.log(TAG, "moveRecipeToFolder ERROR: ${e.message}", e)
                onResult("Ошибка перемещения: ${e.message}")
            }
        }
    }

    fun deleteRecipe(recipeId: String, currentUser: String) {
        viewModelScope.launch {
            try {
                val ok = recipesRepository.deleteRecipe(recipeId, currentUser)
                Logger.log(TAG, "deleteRecipe: id=$recipeId, ok=$ok")
                if (ok) loadContent()
            } catch (e: Exception) {
                Logger.log(TAG, "deleteRecipe ERROR: ${e.message}", e)
            }
        }
    }

    // ============================================================
    // 🆕 AI-ГЕНЕРАЦИЯ РЕЦЕПТОВ (Шаг 2)
    // ============================================================
    fun generateAiRecipe(prompt: String, onResult: (String?) -> Unit) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            onResult("Введите запрос для генерации рецепта")
            return
        }
        _aiError.value = null
        _generatedAiRecipe.value = null
        _isAiGenerating.value = true
        viewModelScope.launch {
            try {
                Logger.log(TAG, "generateAiRecipe: start, prompt='$cleanPrompt'")
                val recipeText = recipesRepository.generateAiRecipe(cleanPrompt)
                if (recipeText.isNullOrBlank()) {
                    val errorMsg = "Не удалось сгенерировать рецепт. Проверьте интернет и попробуйте снова."
                    Logger.log(TAG, "generateAiRecipe: empty response")
                    _aiError.value = errorMsg
                    onResult(errorMsg)
                } else {
                    Logger.log(TAG, "generateAiRecipe: OK, length=${recipeText.length}")
                    _generatedAiRecipe.value = recipeText
                    onResult(null)
                }
            } catch (e: Exception) {
                val errorMsg = "Ошибка генерации: ${e.message ?: "неизвестная ошибка"}"
                Logger.log(TAG, "generateAiRecipe ERROR: ${e.message}", e)
                _aiError.value = errorMsg
                onResult(errorMsg)
            } finally {
                _isAiGenerating.value = false
            }
        }
    }

    // ============================================================
    // 🆕 v24.3.20 (28.12.2026): ИДЕИ БЛЮД (режим ideas воркера)
    // ============================================================

    /**
     * Просит у ИИ 10 идей блюд заданного типа из имеющихся продуктов.
     *
     * @param meal «Завтрак» / «Обед» / «Ужин» / «Салат» / «Перекус» / «Напиток» / «Что-то вкусное»
     * @param products строки продуктов (название, количество, срок) из папки «Продукты»
     * @param wish необязательное пожелание пользователя
     * @param onResult (список идей или null, текст ошибки или null)
     */
    fun generateAiIdeas(
        meal: String,
        products: List<String>,
        wish: String?,
        onResult: (List<AiDishIdea>?, String?) -> Unit
    ) {
        _aiError.value = null
        _aiIdeas.value = null
        _isAiGenerating.value = true
        viewModelScope.launch {
            try {
                Logger.log(
                    TAG,
                    "generateAiIdeas: start, meal='$meal', продуктов=${products.size}, wish='${wish ?: ""}'"
                )
                val ideas = recipesRepository.generateAiIdeas(meal, products, wish)
                if (ideas == null) {
                    val errorMsg = "Не удалось получить идеи блюд. Проверьте интернет и попробуйте снова."
                    Logger.log(TAG, "generateAiIdeas: null response")
                    _aiError.value = errorMsg
                    onResult(null, errorMsg)
                } else {
                    Logger.log(TAG, "generateAiIdeas: OK, идей=${ideas.size}")
                    _aiIdeas.value = ideas
                    onResult(ideas, null)
                }
            } catch (e: Exception) {
                val errorMsg = "Ошибка генерации идей: ${e.message ?: "неизвестная ошибка"}"
                Logger.log(TAG, "generateAiIdeas ERROR: ${e.message}", e)
                _aiError.value = errorMsg
                onResult(null, errorMsg)
            } finally {
                _isAiGenerating.value = false
            }
        }
    }

    /**
     * 🆕 v24.3.20: сгенерировать полный рецепт для выбранного блюда из списка идей.
     * В промпт подставляются: название блюда, страна кухни, продукты дома
     * и список «докупить».
     */
    fun generateAiRecipeForDish(
        dish: AiDishIdea,
        products: List<String>,
        onResult: (String?) -> Unit
    ) {
        val prompt = buildString {
            append("Приготовь блюдо: «").append(dish.title).append("». ")
            if (dish.country.isNotBlank()) {
                append("Кухня: ").append(dish.country).append(". ")
            }
            if (products.isNotEmpty()) {
                append("Продукты, которые есть дома: ")
                append(products.joinToString(", "))
                append(". ")
            }
            if (dish.missing.isNotEmpty()) {
                append("Дополнительно нужно докупить: ")
                append(dish.missing.joinToString(", "))
                append(". ")
            }
            if (dish.description.isNotBlank()) {
                append("Описание блюда: ").append(dish.description).append(". ")
            }
            append("Дай полный рецепт этого блюда.")
        }
        Logger.log(TAG, "generateAiRecipeForDish: '${dish.title}' (${dish.country})")
        generateAiRecipe(prompt, onResult)
    }

    fun clearAiState() {
        _generatedAiRecipe.value = null
        _aiError.value = null
        _aiIdeas.value = null
    }
}
