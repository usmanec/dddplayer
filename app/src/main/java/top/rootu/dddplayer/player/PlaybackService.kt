package top.rootu.dddplayer.player

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Медиа-уведомление (полоса перемотки, play/pause, экран блокировки) и foreground-режим, который держит воспроизведение
 * в фоне. Сам плеер остается у экрана плеера, сервис только показывает его MediaSession.
 */
// shortcut: плеер умирает вместе с экраном ("Не сохранять действия"), перенести его сюда, если это станет проблемой
@UnstableApi
class PlaybackService : MediaSessionService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        current?.let(::addSession)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = current

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // После гибели процесса возвращать нечего: плеера уже нет
        return START_NOT_STICKY
    }

    // Сюда приходит любая закрытая задача приложения (старое окно PiP, стартовый экран), а Media3 ставил бы на паузу
    // плеер, который еще буферизуется. Плеер освобождает его собственная задача, см. detach()
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        sessions.forEach(::removeSession)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private var instance: PlaybackService? = null

        // Последний открытый плеер: уведомление одно, даже если старый плеер еще в фоне
        private var current: MediaSession? = null

        /** Главный поток. Повтор безопасен: система останавливает сервис плеера на паузе через некоторое время после ухода с экрана. */
        fun attach(context: Context, session: MediaSession) {
            current = session
            val service = instance
            if (service == null) {
                try {
                    context.startService(Intent(context, PlaybackService::class.java))
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Not allowed to start from the background", e)
                }
                return
            }
            service.sessions.filter { it !== session }.forEach(service::removeSession)
            service.addSession(session)
        }

        /** Главный поток, до освобождения сессии. [stop] - новой сессии не будет. */
        fun detach(context: Context, session: MediaSession, stop: Boolean) {
            if (current !== session) return
            current = null
            instance?.let { if (it.isSessionAdded(session)) it.removeSession(session) }
            if (stop) {
                instance = null
                context.stopService(Intent(context, PlaybackService::class.java))
            }
        }
    }
}
