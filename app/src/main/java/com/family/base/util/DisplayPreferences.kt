package com.family.base.util

import android.content.Context
import com.family.base.BaseApplication

/**
 * 🆕 v24.2.9: Настройки отображения цен и количества в каталоге.
 * Глобальные переключатели, влияющие на список предметов, папок и вложений.
 *
 * Хранится в SharedPreferences (BaseApplication.PREFS_NAME).
 * По умолчанию оба значения false — каталог открывается «чистым»,
 * без цен и количества. Пользователь сам включает нужное в настройках.
 */
object DisplayPreferences {

    private const val KEY_SHOW_PRICE = "display_show_price"
    private const val KEY_SHOW_COUNT = "display_show_count"

    /**
     * Показывать ли цены в каталоге.
     * Влияет на цену предмета, цену папки, цену вложений и системной папки «Покупки».
     */
    fun isShowPrice(context: Context): Boolean {
        return context.getSharedPreferences(BaseApplication.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_PRICE, false) // 🆕 по умолчанию выключено
    }

    fun setShowPrice(context: Context, value: Boolean) {
        context.getSharedPreferences(BaseApplication.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_PRICE, value)
            .apply()
    }

    /**
     * Показывать ли количество в каталоге.
     * Влияет на ×N у предмета, «📦 N предметов» у папки, «📦 N шт.» у вложений.
     */
    fun isShowCount(context: Context): Boolean {
        return context.getSharedPreferences(BaseApplication.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_COUNT, false) // 🆕 по умолчанию выключено
    }

    fun setShowCount(context: Context, value: Boolean) {
        context.getSharedPreferences(BaseApplication.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_COUNT, value)
            .apply()
    }
}
