package com.family.base.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.family.base.R
import com.family.base.data.model.FileManagerItem
import com.family.base.util.Logger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 🆕 v23.4.9: адаптер списка файлового менеджера.
 * Показывает файлы и папки с ПК через ZeroTier/WebDAV.
 * 
 * В отличие от GalleryAdapter (сетка с превью):
 * - Простой список (LinearLayoutManager)
 * - Иконки по типу файла (без загрузки превью через WebDAV)
 * - Размер файла и дата изменения
 * - Долгий клик → меню действий (скачать/переименовать/удалить)
 */
class FileManagerAdapter(
    private val onFolderClick: (FileManagerItem) -> Unit,
    private val onFileClick: (FileManagerItem) -> Unit,
    private val onFolderLongClick: (FileManagerItem) -> Unit,
    private val onFileLongClick: (FileManagerItem) -> Unit
) : RecyclerView.Adapter<FileManagerAdapter.ViewHolder>() {
    
    companion object {
        private const val TAG = "FileManagerAdapter"
    }
    
    private var items: List<FileManagerItem> = emptyList()
    
    fun submitList(newItems: List<FileManagerItem>) {
        items = newItems
        notifyDataSetChanged()
    }
    
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_file_manager, parent, false)
        return ViewHolder(view)
    }
    
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        bind(holder, item)
    }
    
    private fun bind(holder: ViewHolder, item: FileManagerItem) {
        holder.tvName.text = item.name
        
        // Иконка по типу
        if (item.isFolder) {
            holder.ivIcon.load(R.drawable.ic_folder_default) {
                placeholder(R.drawable.ic_folder_default)
                error(R.drawable.ic_folder_default)
            }
            holder.tvInfo.text = "📁 Папка"
        } else {
            holder.ivIcon.load(getIconForExtension(item.extension)) {
                placeholder(R.drawable.ic_item_default)
                error(R.drawable.ic_item_default)
            }
            holder.tvInfo.text = buildFileInfo(item)
        }
        
        // Клик
        holder.itemView.setOnClickListener {
            if (item.isFolder) {
                onFolderClick(item)
            } else {
                onFileClick(item)
            }
        }
        
        // Долгий клик (Правило №34: возвращает true)
        holder.itemView.setOnLongClickListener {
            if (item.isFolder) {
                onFolderLongClick(item)
            } else {
                onFileLongClick(item)
            }
            true
        }
    }
    
    /**
     * Возвращает иконку по расширению файла.
     * Пока используем ic_item_default для всех типов — потом можно добавить специфичные.
     */
    private fun getIconForExtension(ext: String): Int {
        return when (ext.lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp" -> R.drawable.ic_item_default
            "mp4", "mkv", "avi", "mov", "webm" -> R.drawable.ic_item_default
            "pdf" -> R.drawable.ic_item_default
            "doc", "docx" -> R.drawable.ic_item_default
            "xls", "xlsx" -> R.drawable.ic_item_default
            else -> R.drawable.ic_item_default
        }
    }
    
    /**
     * Строит информационную строку для файла: размер + дата.
     * Пример: "1.2 MB · 01.12.2026 14:30"
     */
    private fun buildFileInfo(item: FileManagerItem): String {
        val parts = mutableListOf<String>()
        
        // Размер
        item.sizeBytes?.let { size ->
            parts.add(formatFileSize(size))
        }
        
        // Дата
        item.lastModifiedMillis?.let { millis ->
            parts.add(formatDate(millis))
        }
        
        return if (parts.isEmpty()) {
            item.extension.uppercase()
        } else {
            parts.joinToString(" · ")
        }
    }
    
    /**
     * Форматирует размер файла в человекочитаемый вид.
     * Примеры: "123 B", "1.2 KB", "3.4 MB", "5.6 GB"
     */
    private fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.getDefault(), "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
    
    /**
     * Форматирует timestamp в "dd.MM.yyyy HH:mm".
     */
    private fun formatDate(millis: Long): String {
        return try {
            val sdf = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
            sdf.format(Date(millis))
        } catch (e: Exception) {
            Logger.log(TAG, "formatDate error for $millis: ${e.message}")
            ""
        }
    }
    
    override fun getItemCount(): Int = items.size
    
    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val ivIcon: ImageView = view.findViewById(R.id.ivIcon)
        val tvName: TextView = view.findViewById(R.id.tvName)
        val tvInfo: TextView = view.findViewById(R.id.tvInfo)
    }
}
