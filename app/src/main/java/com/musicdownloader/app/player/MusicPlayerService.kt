package com.musicdownloader.app.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.musicdownloader.app.MainActivity
import com.musicdownloader.app.MusicApp

/**
 * Exposes the Engine's player to the system (notification, lock screen, Bluetooth buttons).
 * The player only ever holds one song, so next/previous are routed to the Engine, which picks.
 */
class MusicPlayerService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val engine = MusicApp.instance.engine
        val wrapped = object : ForwardingPlayer(engine.player) {
            override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
                .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
            override fun isCommandAvailable(command: Int) = command in listOf(
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            ) || super.isCommandAvailable(command)
            override fun seekToNext() = engine.next()
            override fun seekToNextMediaItem() = engine.next()
            override fun seekToPrevious() = engine.previous()
            override fun seekToPreviousMediaItem() = engine.previous()
            override fun hasNextMediaItem() = true
            override fun hasPreviousMediaItem() = true
        }
        session = MediaSession.Builder(this, wrapped)
            .setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady) stopSelf()
    }

    override fun onDestroy() {
        // the player belongs to the Engine (process lifetime), so only release the session
        session?.release()
        session = null
        super.onDestroy()
    }
}
