package com.family.base.data.model

/**
 * 🆕 v23.4.9: Модель элемента файлового менеджера (ПК через ZeroTier/WebDAV).
 * Представляет файл или папку по заданному пути на локальном WebDAV-сервере.
 * 
 * В отличие от GalleryItem, здесь нет полей previewUrl/isVideo, так как
 * файловый менеджер работает с любыми типами файлов (документы, архивы и т.д.).
 */
data class FileManagerItem(
    /**
     * Имя файла или папки (например, "document.pdf" или "Отчёты").
     */
    val name: String,
    
    /**
     * Абсолютный путь на WebDAV-сервере.
     * Пример: "/FileManager/Отчёты/2023.pdf" или "/FileManager/Фото".
     * Корень файлового менеджера: "/FileManager".
     */
    val path: String,
    
    /**
     * true — это папка; false — это файл.
     */
    val isFolder: Boolean,
    
    /**
     * Размер файла в байтах. Для папок обычно 0 или null.
     */
    val sizeBytes: Long? = null,
    
    /**
     * Дата последнего изменения (timestamp, millis).
     * WebDAV (PROPFIND) обычно отдаёт last-modified, а не created.
     */
    val lastModifiedMillis: Long? = null
) {
    /**
     * Расширение файла в нижнем регистре (без точки).
     * Для папок возвращает пустую строку.
     * Пример: "pdf", "jpg", "mp4".
     */
    val extension: String
        get() = if (isFolder) "" else name.substringAfterLast('.', "").lowercase()

    companion object {
        /**
         * Создаёт элемент из имени и родительского пути.
         * Используется при парсинге ответа WebDAV (PROPFIND), 
         * когда имя и путь известны, а метаданные подставляются отдельно.
         */
        fun fromPath(parentPath: String, name: String, isFolder: Boolean): FileManagerItem {
            val cleanParent = parentPath.trimEnd('/')
            val fullPath = if (cleanParent.isEmpty()) "/$name" else "$cleanParent/$name"
            return FileManagerItem(
                name = name,
                path = fullPath,
                isFolder = isFolder
            )
        }
    }
}
