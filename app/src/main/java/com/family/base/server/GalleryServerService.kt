package com.family.base.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.family.base.R
import com.family.base.ui.MainActivity
import com.family.base.util.Logger

/**
 * 🆕 v24.2.9: foreground-сервис, который держит WebDAV-сервер галереи живым.
 *
 * Зачем сервис, а не запуск в Activity: сервер должен работать и когда
 * приложение свёрнуто, иначе на ПК папка то есть, то нет.
 *
 * Что делает:
 *  - поднимает [GalleryWebDavServer] на порту 8090;
 *  - показывает постоянное уведомление «Галерея доступна на ПК»
 *    с кнопкой «Остановить»;
 *  - при остановке корректно закрывает сервер (порт освобождается).
 *
 * Управление:
 *  - [start] — запустить (используется тумблером в настройках и загрузкой телефона);
 *  - [stop]  — остановить;
 *  - [isRunning] — состояние для UI.
 *
 * Примечания:
 *  - Android 14 (targetSdk 34) требует тип сервиса dataSync и разрешение
 *    FOREGROUND_SERVICE_DATA_SYNC — объявляются в манифесте.
 *  - Если порт занят или папки Pictures нет — сервис пишет ошибку в лог
 *    и останавливается, чтобы не висело «мёртвое» уведомление.
 */
class GalleryServerService : Service() {

    companion object {
        private const val TAG = "GalleryServerService"

        const val ACTION_START = "com.family.base.action.GALLERY_SERVER_START"
        const val ACTION_STOP = "com.family.base.action.GALLERY_SERVER_STOP"

        private const val CHANNEL_ID = "baza_gallery_server"
        private const val CHANNEL_NAME = "Галерея на ПК"
        private const val NOTIFICATION_ID = 9201

        /** 🆕 Состояние сервера — читается из настроек, чтобы не дёргать сервис. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Запустить сервис (безопасно вызывать повторно). */
        fun start(context: Context) {
            try {
                val intent = Intent(context, GalleryServerService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(context, intent)
                Logger.log(TAG, "start(): команда отправлена")
            } catch (e: Exception) {
                Logger.log(TAG, "start() error: ${e.message}", e)
            }
        }

        /** Остановить сервис. */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, GalleryServerService::class.java))
                Logger.log(TAG, "stop(): команда отправлена")
            } catch (e: Exception) {
                Logger.log(TAG, "stop() error: ${e.message}", e)
            }
        }
    }

    private var server: GalleryWebDavServer? = null

    override fun onCreate() {
        super.onCreate()
        Logger.log(TAG, "onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Logger.log(TAG, "onStartCommand: action=$action")

        if (action == ACTION_STOP) {
            Logger.log(TAG, "onStartCommand: получена команда STOP")
            stopServer()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        // Сразу уходим в foreground — иначе Android убьёт сервис.
        startForeground(NOTIFICATION_ID, buildNotification("Запуск…"))

        if (server == null) {
            startServer()
        } else {
            Logger.log(TAG, "onStartCommand: сервер уже запущен")
            updateNotification(buildNotification(buildStatusText()))
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Logger.log(TAG, "onDestroy")
        stopServer()
        super.onDestroy()
    }

    // ============================================================
    // СЕРВЕР
    // ============================================================

    private fun startServer() {
        try {
            if (!GalleryWebDavServer.rootExists()) {
                Logger.log(TAG, "startServer: папка ${GalleryWebDavServer.ROOT_DIR} не найдена")
                updateNotification(buildNotification("Папка Pictures не найдена"))
                stopForegroundCompat()
                stopSelf()
                return
            }

            val instance = GalleryWebDavServer()
            instance.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = instance
            isRunning = true

            Logger.log(
                TAG,
                "startServer: сервер запущен на порту ${GalleryWebDavServer.PORT}, " +
                    "корень ${GalleryWebDavServer.ROOT_DIR}"
            )
            updateNotification(buildNotification(buildStatusText()))
        } catch (e: Exception) {
            isRunning = false
            server = null
            Logger.log(TAG, "startServer: ОШИБКА запуска: ${e.message}", e)
            updateNotification(buildNotification("Не удалось запустить: ${e.message}"))
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopServer() {
        try {
            server?.stop()
            Logger.log(TAG, "stopServer: сервер остановлен")
        } catch (e: Exception) {
            Logger.log(TAG, "stopServer error: ${e.message}", e)
        } finally {
            server = null
            isRunning = false
        }
    }

    private fun buildStatusText(): String {
        return "Порт ${GalleryWebDavServer.PORT} · папка Pictures"
    }

    // ============================================================
    // УВЕДОМЛЕНИЕ
    // ============================================================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return

            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Сервер отдаёт папку Pictures на компьютер"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
            Logger.log(TAG, "createNotificationChannel: создан")
        } catch (e: Exception) {
            Logger.log(TAG, "createNotificationChannel error: ${e.message}", e)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, GalleryServerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle("Галерея доступна на ПК")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Остановить", stopPendingIntent)
            .build()
    }

    private fun updateNotification(notification: Notification) {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Logger.log(TAG, "updateNotification error: ${e.message}", e)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            Logger.log(TAG, "stopForegroundCompat error: ${e.message}", e)
        }
    }
}
