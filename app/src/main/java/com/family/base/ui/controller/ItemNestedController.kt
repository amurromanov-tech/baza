package com.family.base.ui.controller

import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import coil.load
import com.family.base.R
import com.family.base.data.local.dao.NestedItemsStats
import com.family.base.data.local.entity.FolderEntity
import com.family.base.data.local.entity.ItemEntity
import com.family.base.databinding.ActivityItemDetailBinding
import com.family.base.ui.FullscreenImageActivity
import com.family.base.ui.ItemDetailActivity
import com.family.base.ui.viewmodel.MainViewModel
import com.family.base.util.ImageUtils
import com.family.base.util.Logger
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Контроллер секции «📦 Вложенные» в карточке предмета.
 * Отвечает за:
 *  - загрузку списка вложенных папок и предметов;
 *  - отрисовку строк (bindNestedFolder, bindNestedItem);
 *  - отображение строки со статистикой вложений в priceRow (tvNestedStatsInline);
 *  - переходы внутрь вложенной папки или предмета.
 *
 * 🆕 v24.2.8 (14.12.2026):
 *  - Сортировка вложенных предметов теперь соответствует глобальной
 *    (применяется в MainViewModel.sortNestedItems).
 *  - Строка «📦 Вложения: X шт. | 💰 Стоимость: Y ₽» перенесена
 *    из секции "Вложенные" в priceRow (tvNestedStatsInline) —
 *    сразу после цены предмета.
 *
 * НЕ управляет режимом view/edit — этим занимается ItemViewController.
 */
class ItemNestedController(
    private val activity: AppCompatActivity,
    private val binding: ActivityItemDetailBinding,
    private val viewModel: MainViewModel,
    private val itemIdProvider: () -> String?,
    private val onNavigateToFolder: (String) -> Unit,
    private val onOpenNestedItem: (String) -> Unit
) {
    private val TAG = "ItemNestedController"

    /**
     * 🆕 v24.2.8: форматтер для стоимости вложений.
     * Разделитель тысяч — пробел, дробная часть — только если не целое.
     */
    private val moneyFormat: DecimalFormat by lazy {
        val symbols = DecimalFormatSymbols(Locale.getDefault())
        symbols.groupingSeparator = ' '
        DecimalFormat("#,##0.##", symbols)
    }

    // ============================================================
    // ЗАГРУЗКА
    // ============================================================
    fun loadNestedContent() {
        val id = itemIdProvider() ?: return

        // 🆕 v24.2.8: callback теперь принимает 3 параметра
        // (folders, items, stats). Сортировка items уже применена
        // в MainViewModel.getNestedContent через sortNestedItems().
        viewModel.getNestedContent(id) { folders, items, stats ->
            binding.nestedContainer.removeAllViews()

            val totalChildren = folders.size + items.size

            if (totalChildren == 0) {
                binding.tvNestedEmpty.visibility = View.VISIBLE
                // 🆕 v24.2.8: если вложений нет — скрываем строку статистики в priceRow
                binding.tvNestedStatsInline.visibility = View.GONE
            } else {
                binding.tvNestedEmpty.visibility = View.GONE

                // 🆕 v24.2.8: отображаем строку со статистикой в priceRow
                updateInlineStats(stats)

                folders.forEach { folder ->
                    val view = bindNestedFolder(folder)
                    binding.nestedContainer.addView(view)
                }
                items.forEach { item ->
                    val view = bindNestedItem(item)
                    binding.nestedContainer.addView(view)
                }
            }

            Logger.log(
                TAG,
                "loadNestedContent: folders=${folders.size}, items=${items.size}, " +
                    "stats=${stats?.let { "count=${it.totalCount}, price=${it.totalPrice}" } ?: "null"}"
            )
        }
    }

    // ============================================================
    // 🆕 v24.2.8 (14.12.2026): СТРОКА СО СТАТИСТИКОЙ ВЛОЖЕНИЙ В priceRow
    // ============================================================
    /**
     * Обновляет TextView tvNestedStatsInline в строке цены.
     * Формат: "📦 Вложения: X шт. | 💰 Стоимость: Y ₽"
     *
     * Если stats == null или totalCount == 0 — скрываем строку.
     * Если totalPrice == 0 — показываем только количество.
     */
    private fun updateInlineStats(stats: NestedItemsStats?) {
        if (stats == null || stats.totalCount <= 0) {
            binding.tvNestedStatsInline.visibility = View.GONE
            return
        }

        val countText = "${stats.totalCount} ${pluralItems(stats.totalCount)}"

        val text = if (stats.totalPrice > 0.0) {
            val priceText = formatMoney(stats.totalPrice)
            "📦 Вложения: $countText | 💰 $priceText ₽"
        } else {
            "📦 Вложения: $countText"
        }

        binding.tvNestedStatsInline.text = text
        binding.tvNestedStatsInline.visibility = View.VISIBLE
    }

    private fun pluralItems(n: Int): String {
        val mod10 = n % 10
        val mod100 = n % 100
        return when {
            mod10 == 1 && mod100 != 11 -> "шт."
            mod10 in 2..4 && mod100 !in 12..14 -> "шт."
            else -> "шт."
        }
    }

    private fun formatMoney(value: Double): String {
        return try {
            if (value == value.toLong().toDouble()) {
                moneyFormat.format(value.toLong())
            } else {
                moneyFormat.format(value)
            }
        } catch (e: Exception) {
            value.toString()
        }
    }

    // ============================================================
    // ОТРИСОВКА СТРОК
    // ============================================================
    private fun bindNestedFolder(folder: FolderEntity): View {
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.item_catalog_entry, binding.nestedContainer, false)

        val icon = view.findViewById<ImageView>(R.id.icon)
        val name = view.findViewById<TextView>(R.id.name)
        val info = view.findViewById<TextView>(R.id.info)
        val expiryInfo = view.findViewById<TextView>(R.id.expiryInfo)
        val lentInfo = view.findViewById<TextView>(R.id.lentInfo)
        val colorBar = view.findViewById<View>(R.id.colorBar)

        val iconFile = ImageUtils.getLocalImageFile(activity, "folder_${folder.id}")
        if (iconFile != null && iconFile.exists()) {
            icon.load(iconFile) {
                crossfade(true)
                placeholder(R.drawable.ic_folder_default)
                error(R.drawable.ic_folder_default)
            }
        } else {
            icon.load(R.drawable.ic_folder_default)
        }
        icon.setOnClickListener(null)

        name.text = "📁 ${folder.name}"
        info.text = ""
        expiryInfo.visibility = View.GONE
        lentInfo.visibility = View.GONE

        colorBar.setBackgroundColor(
            ContextCompat.getColor(activity, R.color.colorNormal)
        )

        view.setOnClickListener { openNestedFolder(folder) }

        return view
    }

    private fun bindNestedItem(item: ItemEntity): View {
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.item_catalog_entry, binding.nestedContainer, false)

        val icon = view.findViewById<ImageView>(R.id.icon)
        val name = view.findViewById<TextView>(R.id.name)
        val info = view.findViewById<TextView>(R.id.info)
        val expiryInfo = view.findViewById<TextView>(R.id.expiryInfo)
        val lentInfo = view.findViewById<TextView>(R.id.lentInfo)
        val colorBar = view.findViewById<View>(R.id.colorBar)

        val localFile = ImageUtils.getLocalImageFile(activity, item.id)
        if (localFile != null && localFile.exists()) {
            icon.load(localFile) {
                crossfade(true)
                placeholder(R.drawable.ic_item_default)
                error(R.drawable.ic_item_default)
            }
            icon.setOnClickListener {
                val intent = Intent(activity, FullscreenImageActivity::class.java).apply {
                    putExtra(FullscreenImageActivity.EXTRA_IMAGE_PATH, localFile.absolutePath)
                    putExtra(FullscreenImageActivity.EXTRA_TITLE, item.name)
                }
                activity.startActivity(intent)
            }
        } else {
            icon.load(R.drawable.ic_item_default)
            icon.setOnClickListener(null)
        }

        val typeEmoji = when (item.itemType) {
            "food" -> "🍎"
            "medicine" -> "💊"
            "thing" -> "📦"
            else -> "🗂"
        }
        name.text = "$typeEmoji ${item.name}"

        val infoParts = mutableListOf<String>()
        if (item.quantity > 1) {
            infoParts.add("×${item.quantity}")
        }
        if (item.price != null && item.price != 0.0) {
            val priceStr = if (item.price % 1.0 == 0.0) {
                item.price.toInt().toString()
            } else {
                String.format("%.2f", item.price)
            }
            infoParts.add("${priceStr} ₽")
        }
        info.text = infoParts.joinToString("  •  ")

        if (item.isExpired) {
            expiryInfo.visibility = View.VISIBLE
            expiryInfo.text = "⚠️ Просрочен"
            expiryInfo.setTextColor(ContextCompat.getColor(activity, android.R.color.holo_red_dark))
        } else if (item.daysUntilExpiry != Int.MAX_VALUE && item.daysUntilExpiry <= 7) {
            expiryInfo.visibility = View.VISIBLE
            expiryInfo.text = "⏰ Осталось ${item.daysUntilExpiry} дн."
            expiryInfo.setTextColor(ContextCompat.getColor(activity, android.R.color.holo_orange_dark))
        } else {
            expiryInfo.visibility = View.GONE
        }

        if (item.isLent && !item.lentTo.isNullOrEmpty()) {
            lentInfo.visibility = View.VISIBLE
            var text = "🤝 У ${item.lentTo}"
            if (!item.lentNote.isNullOrEmpty()) {
                text += " (${item.lentNote})"
            }
            lentInfo.text = text
        } else {
            lentInfo.visibility = View.GONE
        }

        val colorRes = when {
            item.isLent -> android.R.color.holo_orange_light
            item.isExpired -> R.color.colorExpired
            item.daysUntilExpiry in 0..3 -> R.color.colorWarning
            else -> R.color.colorNormal
        }
        colorBar.setBackgroundColor(ContextCompat.getColor(activity, colorRes))

        view.setOnClickListener { openNestedItem(item) }

        return view
    }

    // ============================================================
    // ПЕРЕХОДЫ
    // ============================================================
    private fun openNestedFolder(folder: FolderEntity) {
        Logger.log(TAG, "openNestedFolder: ${folder.name} (id=${folder.id})")
        onNavigateToFolder(folder.id)
    }

    private fun openNestedItem(item: ItemEntity) {
        Logger.log(TAG, "openNestedItem: ${item.name} (id=${item.id})")
        onOpenNestedItem(item.id)
    }
}
