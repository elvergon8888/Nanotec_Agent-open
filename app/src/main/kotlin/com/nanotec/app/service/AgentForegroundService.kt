package com.nanotec.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.nanotec.app.MainActivity
import com.nanotec.app.NanotecApplication
import com.nanotec.app.R

/**
 * Mantiene vivo el proceso mientras el agente trabaja. Sin esto Android lo mataba al salir de la
 * app. Se inicia al enviar un mensaje y se detiene cuando el turno termina o se pulsa "Detener".
 */
class AgentForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_STOP_AGENT -> {
                runCatching { (application as NanotecApplication).container.chatViewModel.stopSession() }
                shutdown()
                return START_NOT_STICKY
            }
        }
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        acquireWakeLock()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun shutdown() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        // Tope de 2 h por seguridad: si algo falla, no se queda la CPU despierta indefinidamente.
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nanotec:agent").apply {
            setReferenceCounted(false)
            acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Agente en ejecución", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP_AGENT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nanotec)
            .setContentTitle("Nanotec Agent trabajando")
            .setContentText("Toca para volver. Si pide aprobación, ábrela aquí.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Detener", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "nanotec_agent_run"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_STOP_SERVICE = "com.nanotec.app.STOP_SERVICE"
        const val ACTION_STOP_AGENT = "com.nanotec.app.STOP_AGENT"

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, AgentForegroundService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, AgentForegroundService::class.java).setAction(ACTION_STOP_SERVICE))
            }
        }
    }
}
