package com.family.base.ui

import android.content.Context
import com.family.base.data.model.FileManagerItem
import com.family.base.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.appcompat.app.AlertDialog

/**
 * 🆕 v24.2.9: диалог выбора папки (дерево с навигацией).
 *
 * Нужен для копирования в обе стороны:
 *  - «Отправить на ПК…»      → дерево папок ПК (начиная с /FileManager);
 *  - «Скачать в галерею…»    → дерево папок телефона (начиная с /Pictures).
 *
 * Как работает:
 *  - показывает текущую папку как заголовок, полный путь — в подзаголовке;
 *  - список: «⬆️ Наверх» (если мы не в корне) + вложенные папки;
 *  - тап по папке — заходим внутрь (диалог перерисовывается);
 *  - кнопка «Выбрать эту папку» — отдаёт текущий путь в колбэк;
 *  - кнопка «Отмена» — закрывает без выбора.
 *
 * Источник данных передаётся снаружи (лямбда), поэтому один класс
 * обслуживает и WebDAV на ПК, и локальную галерею телефона.
 */
class FolderPickerDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Корень, выше которого уходить нельзя. */
    private val rootPath: String,
    /** Заголовок диалога, например «Куда отправить на ПК». */
    private val title: String,
    /** Список подпапок указанного пути. Файлы игнорируются. */
    private val listFolders: suspend (path: String) -> List<FileManagerItem>,
    /** Что делать с выбранным путём. */
    private val onPicked: (path: String) -> Unit
) {

    companion object {
        private const val TAG = "FolderPickerDialog"
        private const val ITEM_UP = "⬆️ Наверх"
    }

    private var currentDialog: AlertDialog? = null

    fun show() {
        Logger.log(TAG, "show(): root=$rootPath")
        showPath(rootPath)
    }

    // ============================================================
    // НАВИГАЦИЯ
    // ============================================================

    private fun showPath(path: String) {
        currentDialog?.dismiss()

        scope.launch {
            val allFolders = try {
                listFolders(path).filter { it.isFolder && !it.name.startsWith(".") }
            } catch (e: Exception) {
                Logger.log(TAG, "showPath: ошибка загрузки '$path': ${e.message}", e)
                emptyList()
            }

            val canGoUp = path.trimEnd('/') != rootPath.trimEnd('/')

            val names = ArrayList<String>()
            if (canGoUp) names.add(ITEM_UP)
            allFolders.forEach { names.add("📁 ${it.name}") }

            if (names.isEmpty()) {
                names.add("(папок внутри нет)")
            }

            withContext(Dispatchers.Main) {
                val builder = AlertDialog.Builder(context)
                    .setTitle(title)
                    .setMessage("Текущая папка:\n$path")
                    .setPositiveButton("Выбрать эту папку") { _, _ ->
                        Logger.log(TAG, "выбрана папка: $path")
                        onPicked(path)
                    }
                    .setNegativeButton("Отмена", null)

                builder.setItems(names.toTypedArray()) { _, which ->
                    val upOffset = if (canGoUp) 1 else 0

                    if (canGoUp && which == 0) {
                        val parent = parentOf(path)
                        Logger.log(TAG, "вверх: $path → $parent")
                        showPath(parent)
                        return@setItems
                    }

                    val folderIndex = which - upOffset
                    val folder = allFolders.getOrNull(folderIndex)
                    if (folder == null) {
                        Logger.log(TAG, "нажато на пустую строку, игнорируем")
                        return@setItems
                    }

                    Logger.log(TAG, "вход в папку: ${folder.path}")
                    showPath(folder.path)
                }

                val dialog = builder.create()
                currentDialog = dialog
                dialog.show()
            }
        }
    }

    /** Родительская папка, но не выше корня. */
    private fun parentOf(path: String): String {
        val normalized = path.trimEnd('/')
        if (normalized == rootPath.trimEnd('/')) return rootPath

        val parent = normalized.substringBeforeLast('/', missingDelimiterValue = rootPath)
        return if (parent.length < rootPath.trimEnd('/').length) rootPath else parent
    }
}
