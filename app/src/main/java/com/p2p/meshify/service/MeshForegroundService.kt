package com.p2p.meshify.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.p2p.meshify.core.util.Logger

/**
 * Foreground Service that keeps the process alive and holds the Wi-Fi
 * multicast lock while the mesh runs. It does not start or stop
 * transports: MeshifyApp owns the transport lifecycle, and incoming
 * payloads are ingested solely by its global event collector. Stopping
 * this service therefore cannot stop Application-owned transports.
 */
class MeshForegroundService : Service() {

    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        Logger.i("Service -> onCreate")

        acquireMulticastLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Logger.i("Service -> onStartCommand")
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(com.p2p.meshify.core.common.R.string.service_mesh_active))
            .setContentText(getString(com.p2p.meshify.core.common.R.string.service_searching_peers))
            .setSmallIcon(com.p2p.meshify.core.common.R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        return START_STICKY
    }

    private fun acquireMulticastLock() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("MeshifyLock").apply {
            setReferenceCounted(true)
            acquire()
        }
        Logger.d("Service -> Multicast Lock Acquired")
    }

    override fun onDestroy() {
        super.onDestroy()
        Logger.i("Service -> onDestroy")
        // Transports belong to MeshifyApp and keep running while the
        // process lives; only the multicast lock is released here.
        multicastLock?.let { if (it.isHeld) it.release() }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Deliberate: a swipe-away must not kill the mesh. The foreground service
        // (START_STICKY) keeps the process alive; transports are stopped only
        // when MeshifyApp terminates.
        Logger.i("Service -> onTaskRemoved - App removed from recents, keeping mesh alive")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(com.p2p.meshify.core.common.R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "mesh_service_channel"
        private const val NOTIFICATION_ID = 101

        fun start(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
