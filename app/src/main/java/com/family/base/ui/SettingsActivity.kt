package com.family.base.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.family.base.BaseApplication
import com.family.base.data.TokenStorage
import com.family.base.databinding.ActivitySettingsBinding
import com.family.base.server.GalleryWebDavServer
import com.family.base.ui.viewmodel.MainViewModel
import com.family.base.util.Logger
import fi.iki.elonen.NanoHTTPD

/**
 * 🆕 v21.0.1 (UI fix): блок «⚠️ Внимание» с кнопками полного бэкапа
 *  убран с этого экрана и живёт только в BackupActivity
 *  (activity_backup.xml).
 *
 *  Причина: кнопки дублировались и в «Настройках», и в «Резервном
 *  копировании». Оставили один экран — «Резервное копирование».
 *
 *  Здесь остались только базовые разделы: синхронизация, ссылка,
 *  статистика, резервное копирование (переход), диагностика,
 *  настройки приложения, о программе.
 *
 * 🆕 v24.2.9 (09.12.2026): ВРЕМЕННЫЙ ЗАПУСК WebDAV-сервера галереи.
 *  Пока нет ни сервиса, ни тумблера — сервер поднимается при открытии
 *  этого экрана и останавливается при закрытии. Нужно только для проверки
 *  с ПК (rclone). На следующем шаге переедет в foreground-сервис.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var tokenStorage: TokenStorage
    private lateinit var viewModel: MainViewModel
    private val TAG = "SettingsActivity"

    /** 🆕 v24.2.9: временный экземпляр сервера галереи (шаг проверки). */
    private var galleryServer: GalleryWebDavServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.log(TAG, "=== SettingsActivity onCreate START ===")

        try {
            binding = ActivitySettingsBinding.inflate(layoutInflater)
            setContentView(binding.root)
            Logger.log(TAG, "Binding inflated successfully")
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to inflate layout", e)
            return
        }

        try {
            tokenStorage = TokenStorage(this)
            viewModel = BaseApplication.mainViewModel
            Logger.log(TAG, "TokenStorage and ViewModel initialized")
        } catch (e: Exception) {
            Logger.log(TAG, "CRITICAL: Failed to initialize", e)
            return
        }

        observeSyncResult()
        setupListeners()

        // 🆕 v24.2.9: ВРЕМЕННО (до появления сервиса и тумблера).
        startGalleryServerForTest()

        Logger.log(TAG, "=== SettingsActivity onCreate FINISHED ===")
    }

    // ============================================================
    // 🆕 v24.2.9: ВРЕМЕННЫЙ ЗАПУСК СЕРВЕРА ГАЛЕРЕИ
    // ============================================================

    private fun startGalleryServerForTest() {
        try {
            if (galleryServer != null) {
                Logger.log(TAG, "gallery server: уже запущен, пропускаем")
                return
            }

            if (!GalleryWebDavServer.rootExists()) {
                Logger.log(TAG, "gallery server: папка ${GalleryWebDavServer.ROOT_DIR} не найдена")
                Toast.makeText(
                    this,
                    "Папка Pictures не найдена — сервер не запущен",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val server = GalleryWebDavServer()
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            galleryServer = server

            Logger.log(
                TAG,
                "gallery server: запущен на порту ${GalleryWebDavServer.PORT}, " +
                    "корень ${GalleryWebDavServer.ROOT_DIR}"
            )
            Toast.makeText(
                this,
                "Сервер галереи запущен: порт ${GalleryWebDavServer.PORT}",
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Logger.log(TAG, "gallery server: ошибка запуска: ${e.message}", e)
            Toast.makeText(this, "Не удалось запустить сервер галереи", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopGalleryServer() {
        try {
            galleryServer?.stop()
            Logger.log(TAG, "gallery server: остановлен")
        } catch (e: Exception) {
            Logger.log(TAG, "gallery server: ошибка остановки: ${e.message}", e)
        } finally {
            galleryServer = null
        }
    }

    private fun observeSyncResult() {
        viewModel.syncResultMessage.observe(this) { message ->
            if (!message.isNullOrEmpty()) {
                Logger.log(TAG, "Sync result: $message")
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setupListeners() {
        Logger.log(TAG, "Setting up listeners")

        binding.btnBack.setOnClickListener { finish() }

        binding.btnSyncNow.setOnClickListener {
            Logger.log(TAG, "Sync now clicked")
            viewModel.forceSync()
        }

        binding.btnShareLink.setOnClickListener {
            Logger.log(TAG, "Share link clicked")
            shareFolderLink()
        }

        binding.btnStatsAndAccounting.setOnClickListener {
            Logger.log(TAG, "Stats and accounting clicked")
            startActivity(Intent(this, StatsAndAccountingActivity::class.java))
        }

        binding.btnBackup.setOnClickListener {
            Logger.log(TAG, "Backup clicked")
            startActivity(Intent(this, BackupActivity::class.java))
        }

        binding.btnDiagnostics.setOnClickListener {
            Logger.log(TAG, "Diagnostics clicked")
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        binding.btnAppSettings.setOnClickListener {
            Logger.log(TAG, "App settings clicked")
            startActivity(Intent(this, AppSettingsActivity::class.java))
        }

        binding.btnAbout.setOnClickListener {
            Logger.log(TAG, "About clicked")
            startActivity(Intent(this, AboutActivity::class.java))
        }
    }

    private fun shareFolderLink() {
        val link = tokenStorage.getSharedFolderLink()
        if (link != null) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Присоединяйтесь к общей папке БАЗА: $link")
            }
            startActivity(Intent.createChooser(intent, "Поделиться ссылкой"))
        } else {
            Toast.makeText(this, "Ссылка не найдена", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 🆕 v24.2.9: временно — сервер живёт, пока открыт этот экран.
        stopGalleryServer()
        Logger.log(TAG, "onDestroy called")
    }
}
