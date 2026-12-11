package com.codeclou.xampp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/** Keeps the process alive (foreground + partial wake lock) while the daemons run. */
class StackService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Stack.event("system broadcast ${intent.action?.substringAfterLast('.')}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        })
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Stack.stopAll {
                    releaseWakeLock()
                    stopForeground(true)
                    stopSelf()
                }
            }
            ACTION_ENSURE -> {
                // Keep the process alive for a single-service start from the dashboard.
                startForeground(NOTIFICATION_ID, notification("Running"))
                acquireWakeLock()
            }
            else -> {
                startForeground(NOTIFICATION_ID, notification("Starting…"))
                acquireWakeLock()
                Stack.startAll(applicationContext)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xampp:stack").apply { acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Web stack", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StackService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_x)
            .setContentTitle("XAMPP is running")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setColor(0xFFFB7A24.toInt())
            .build()
    }

    companion object {
        const val ACTION_START = "com.codeclou.xampp.START"
        const val ACTION_STOP = "com.codeclou.xampp.STOP"
        const val ACTION_ENSURE = "com.codeclou.xampp.ENSURE"
        private const val CHANNEL = "stack"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            val i = Intent(context, StackService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        /** Foreground + wake lock without starting any daemon. */
        fun ensure(context: Context) {
            val i = Intent(context, StackService::class.java).setAction(ACTION_ENSURE)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, StackService::class.java).setAction(ACTION_STOP))
        }
    }
}
