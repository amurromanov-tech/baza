package com.family.base.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.family.base.R
import com.family.base.data.model.FileManagerItem

/**
 * 🆕 v24.1.17 (08.12.2026): адаптер списка папок в диалоге перемещения
 * папки на ПК (WebDAV). Аналог MoveFolderAdapter, но для WebDAV-папок.
 */
class MoveFolderWebDavAdapter(
    private val onFolderClick: (FileManagerItem) -> Unit
) : RecyclerView.Adapter<MoveFolderWebDavAdapter.ViewHolder>() {

    private var folders: List<FileManagerItem> = emptyList()

    fun submitList(newFolders: List<FileManagerItem>) {
        folders = newFolders
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_move_folder_webdav, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val folder = folders[position]
        holder.tvFolderName.text = "📁 ${folder.name}"
        holder.itemView.setOnClickListener { onFolderClick(folder) }
    }

    override fun getItemCount(): Int = folders.size

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvFolderName: TextView = view.findViewById(R.id.tvFolderName)
        val ivArrow: ImageView = view.findViewById(R.id.ivArrow)
    }
}
