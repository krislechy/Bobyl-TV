package com.bobyl.tv

import android.app.*
import android.content.Intent
import android.os.*
import android.util.Log
import com.bobyl.tv.data.EpisodeRelay
import com.bobyl.tv.data.LocalSubtitleServer

/** Internal component, alive only during an external playback session. */
class EpisodeRelayService : Service() {
    companion object {
        private const val StopAction = "stop"
        private const val SessionTimeoutMillis = 6 * 60 * 60 * 1000L
        var relay: EpisodeRelay? = null
        var subtitleServer: LocalSubtitleServer? = null

        fun closeSession() = closeOwnedSession(relay, subtitleServer)

        private fun closeOwnedSession(expectedRelay: EpisodeRelay?, expectedSubtitles: LocalSubtitleServer?) {
            val ownedRelay = relay?.takeIf { it === expectedRelay }
            val ownedSubtitles = subtitleServer?.takeIf { it === expectedSubtitles }
            if (ownedRelay != null) relay = null
            if (ownedSubtitles != null) subtitleServer = null
            closeResource(ownedRelay)
            closeResource(ownedSubtitles)
        }

        private fun closeResource(resource: AutoCloseable?) {
            try { resource?.close() }
            catch (failure: Exception) {
                Log.w("EpisodeRelayService", "Could not close playback resource (${failure.javaClass.simpleName})")
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var activeRelay: EpisodeRelay? = null
    private var activeSubtitles: LocalSubtitleServer? = null
    private var activeStartId = 0
    private val expire = Runnable { stopSelf(activeStartId) }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == StopAction || (relay == null && subtitleServer == null)) {
            handler.removeCallbacks(expire)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        activeRelay = relay
        activeSubtitles = subtitleServer
        activeStartId = startId
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel("episode-relay", "Плейлист MX", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, EpisodeRelayService::class.java).setAction(StopAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "episode-relay") else Notification.Builder(this)
        startForeground(82, builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Бобыль • локальный HTTP")
            .setContentText(if (subtitleServer != null) "Дополнительные субтитры доступны плееру" else "Следующая серия загружается по запросу плеера")
            .setOngoing(true).addAction(android.R.drawable.ic_media_pause, "Остановить", stop).build())
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, SessionTimeoutMillis)
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        handler.removeCallbacks(expire)
        // A new player launch may have already installed its resources while this instance was stopping.
        closeOwnedSession(activeRelay, activeSubtitles)
        activeRelay = null
        activeSubtitles = null
        super.onDestroy()
    }
    override fun onTaskRemoved(rootIntent: Intent?) { stopSelf() }
}
