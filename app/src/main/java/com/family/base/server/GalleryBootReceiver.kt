package com.family.base.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.family.base.BaseApplication
import com.family.base.ui.AppSettingsActivity
import com.family.base.util.Logger

/**
 * 🆕 v24.2.9: поднимает сервер галереи после загрузки телефона
 * и после обновления приложения.
 *
 * Логика:
 *  - читает тумблер «Расшарить галерею на ПК» (по умолчанию включён);
 *  - если выключен — ничего не делает;
 *  - если включён — стартует [GalleryServerService].
 *
 * Отдельный приёмник (а не правка BootReceiver) — чтобы не трогать
 * существующий код напоминаний о задачах.
 *
 * ⚠️ Android 14 (targetSdk 34) ограничивает запуск foreground-сервисов
 * из фона. Для BOOT_COMPLETED запуск обычно разрешён, но если система
 * откажет — исключение ловим и пишем в лог; сервис поднимется,
 * как только пользователь откроет настройки приложения.
 */
class GalleryBootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GalleryBootReceiver"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return

        val action = intent.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"

        if (!supported) {
            Logger.log(TAG, "onReceive: посторонний action=$action, пропускаем")
            return
        }

        Logger.log(TAG, "onReceive: action=$action")

        val enabled = try {
            val prefs = context.getSharedPreferences(
                BaseApplication.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            prefs.getBoolean(AppSettingsActivity.PREF_GALLERY_ENABLED, true)
        } catch (e: Exception) {
            Logger.log(TAG, "onReceive: не удалось прочитать настройку: ${e.message}", e)
            true
        }

        if (!enabled) {
            Logger.log(TAG, "onReceive: тумблер выключен — сервер не запускаем")
            return
        }

        try {
            GalleryServerService.start(context)
            Logger.log(TAG, "onReceive: команда запуска сервиса отправлена")
        } catch (e: Exception) {
            Logger.log(TAG, "onReceive: не удалось запустить сервис: ${e.message}", e)
        }
    }
}
