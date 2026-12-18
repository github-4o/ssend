package com.example.screenshotwebhook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.FileObserver
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class ScreenshotService : Service() {

    companion object {
        const val CHANNEL_ID = "screenshot_svc"
        const val NOTIF_ID = 1001
        const val ACTION_SEND = "com.example.screenshotwebhook.ACTION_SEND"
        const val ACTION_TOGGLE_AUTO = "com.example.screenshotwebhook.ACTION_TOGGLE_AUTO"

        fun start(context: Context) {
            val intent = Intent(context, ScreenshotService::class.java)
            context.startForegroundService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sendJob: Job? = null
    private var fileObserver: FileObserver? = null
    private var lastSentFileName: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification(autoSend = false))
        startObserving()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SEND -> triggerSend()
            ACTION_TOGGLE_AUTO -> toggleAutoSend()
        }
        return START_STICKY
    }

    private fun toggleAutoSend() {
        scope.launch {
            val currentConfig = ServerPrefs.configFlow(this@ScreenshotService).first()
            val newAutoSend = !currentConfig.autoSend
            ServerPrefs.setAutoSend(this@ScreenshotService, newAutoSend)
            
            val msg = if (newAutoSend) "Auto-send enabled" else "Auto-send disabled"
            Toast.makeText(this@ScreenshotService, msg, Toast.LENGTH_SHORT).show()
            
            startForeground(NOTIF_ID, buildNotification(autoSend = newAutoSend))
        }
    }

    private fun triggerSend() {
        if (sendJob?.isActive == true) {
            Toast.makeText(this, "Already sending…", Toast.LENGTH_SHORT).show()
            return
        }
        sendJob = scope.launch {
            val result = ScreenshotSender.send(this@ScreenshotService)
            val msg = result.getOrElse { "Failed: ${it.message}" }
            Toast.makeText(this@ScreenshotService, msg, Toast.LENGTH_LONG).show()
            
            if (result.isFailure) {
                // On failure, turn off auto send persistently
                ServerPrefs.setAutoSend(this@ScreenshotService, false)
                startForeground(NOTIF_ID, buildNotification(autoSend = false))
                Toast.makeText(this@ScreenshotService, "Auto-send disabled due to failure", Toast.LENGTH_LONG).show()
            } else {
                // Update last sent file name to avoid duplicate sends
                val file = ScreenshotSender.findLatestScreenshot()
                lastSentFileName = file?.name
            }
        }
    }

    private fun startObserving() {
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        
        // Pick the first valid directory to avoid List constructor compatibility issues
        val targetDir = listOf(
            File(pictures, "Screenshots"),
            File(dcim, "Screenshots")
        ).firstOrNull { it.exists() && it.isDirectory }

        if (targetDir == null) return

        fileObserver = object : FileObserver(targetDir, FileObserver.CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path != null && (path.endsWith(".png", ignoreCase = true) || 
                                      path.endsWith(".jpg", ignoreCase = true) || 
                                      path.endsWith(".jpeg", ignoreCase = true) || 
                                      path.endsWith(".webp", ignoreCase = true))) {
                    onNewScreenshot()
                }
            }
        }
        fileObserver?.startWatching()
    }

    private fun onNewScreenshot() {
        scope.launch {
            val config = ServerPrefs.configFlow(this@ScreenshotService).first()
            if (config.autoSend) {
                val file = ScreenshotSender.findLatestScreenshot()
                // Debounce: only trigger if it's a new file we haven't just processed
                if (file != null && file.name != lastSentFileName) {
                    lastSentFileName = file.name
                    triggerSend()
                }
            }
        }
    }

    private fun buildNotification(autoSend: Boolean): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sendIntent = Intent(this, ScreenshotService::class.java).apply { action = ACTION_SEND }
        val sendPending = PendingIntent.getService(
            this, 1, sendIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleAutoIntent = Intent(this, ScreenshotService::class.java).apply { action = ACTION_TOGGLE_AUTO }
        val toggleAutoPending = PendingIntent.getService(
            this, 2, toggleAutoIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val autoSendText = if (autoSend) "Disable Auto-Send" else "Enable Auto-Send"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screenshot Webhook")
            .setContentText(if (autoSend) "Auto-send is ON" else "Tap Send to post the latest screenshot")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(
                android.R.drawable.ic_menu_send,
                "Send Screenshot",
                sendPending
            )
            .addAction(
                if (autoSend) android.R.drawable.ic_menu_close_clear_cancel else android.R.drawable.ic_menu_add,
                autoSendText,
                toggleAutoPending
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH) // Moves notification to the top of the list
            .build()
    }

    private fun createChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID, "Screenshot Service",
            NotificationManager.IMPORTANCE_HIGH // Moves notification to the top of the list
        ).apply { description = "Keeps the app alive for quick screenshot sending" }
        mgr.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        fileObserver?.stopWatching()
        scope.cancel()
        super.onDestroy()
    }
}

