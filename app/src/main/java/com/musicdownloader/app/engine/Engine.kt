package com.musicdownloader.app.engine

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.musicdownloader.app.data.ALL_ID
import com.musicdownloader.app.data.Library
import com.musicdownloader.app.data.Playlist
import com.musicdownloader.app.data.Song
import com.musicdownloader.app.data.Store
import com.musicdownloader.app.data.Weights
import java.io.File
import java.util.UUID
import kotlin.math.pow

/**
 * App-wide player state. Lives as long as the process; the MediaSessionService wraps [player]
 * for the notification / lock screen / headphone buttons. All calls on the main thread.
 */
class Engine(private val context: Context) {
    private val store = Store(File(context.filesDir, "state.json"))

    var library by mutableStateOf(Library.load(context)); private set
    private var picker = Picker(library)

    // ---- observable state (Compose snapshot state) ----
    var current by mutableStateOf<Song?>(null); private set
    var isPlaying by mutableStateOf(false); private set
    var moodTarget by mutableStateOf<Int?>(null); private set
    val softTargets = mutableStateListOf<Song>()      // soft queue: walk towards these, in order
    val queue = mutableStateListOf<Song>()            // immediate queue: play these next, in order
    val playlists = mutableStateListOf<Playlist>()
    val enabled = mutableStateListOf<String>()        // enabled playlist ids (this session only)
    val favourites = mutableStateListOf<String>()
    val dashboardMoods = mutableStateListOf<String>()
    var weights by mutableStateOf(store.weights); private set
    var revision by mutableIntStateOf(0); private set  // bumped when playlist contents change
    private var stepsToward = 0

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()
    private val enhancer = runCatching { LoudnessEnhancer(player.audioSessionId) }.getOrNull()

    init {
        syncPlaylistsFromLibrary()
        playlists += store.playlists
        favourites += store.favourites
        if (!store.moodsInitialised) store.dashboardMoods += library.moods.filter { it.isDefault }.map { it.name }
        dashboardMoods += store.dashboardMoods
        enabled += playlists.filter { it.isDefault }.map { it.id }.ifEmpty { listOf(ALL_ID) }
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) next() }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.e("Engine", "playback error on ${current?.title}", error); next()
            }
        })
        // open paused on a random song from the enabled playlists
        picker.next(null, pool(), historyIdx(), favIdx(), weights)?.let { load(library.songs[it], play = false) }
    }

    // ---------------------------------------------------------------- library / playlists

    /** Put songs the app hasn't seen before into "All" and the playlists the Mac tool assigned. */
    private fun syncPlaylistsFromLibrary() {
        var changed = false
        for (s in library.songs) {
            if (!store.seen.add(s.id)) continue
            changed = true
            for (name in s.playlists) {
                val p = store.playlists.find { it.name == name }
                    ?: Playlist(UUID.randomUUID().toString(), name, mutableListOf(), false).also { store.playlists += it }
                if (s.id !in p.songs) p.songs += s.id
            }
        }
        if (changed) store.save()
    }

    /** Called when the activity comes to the front: pick up a library pushed by `musiclib push`. */
    fun reloadIfChanged() {
        val fresh = runCatching { Library.load(context) }.getOrNull() ?: return
        if (fresh.version == library.version && fresh.songs.size == library.songs.size) return
        library = fresh
        picker = Picker(fresh)
        syncPlaylistsFromLibrary()
        playlists.clear(); playlists += store.playlists
        current = current?.let { fresh.byId[it.id] }
        queue.replaceAll { s -> fresh.byId[s.id] ?: s }
        softTargets.replaceAll { s -> fresh.byId[s.id] ?: s }
        revision++
    }

    fun songsOf(p: Playlist): List<Song> =
        if (p.id == ALL_ID) library.songs.sortedBy { it.title.lowercase() } else p.songs.mapNotNull { library.byId[it] }

    private fun pool(): Set<Int> {
        val ids = HashSet<Int>()
        for (p in playlists) if (p.id in enabled) songsOf(p).forEach { ids += it.index }
        return ids
    }

    private fun historyIdx() = store.history.mapNotNull { library.byId[it]?.index }
    private fun favIdx() = favourites.mapNotNull { library.byId[it]?.index }.toSet()

    fun toggleEnabled(p: Playlist) { if (p.id in enabled) enabled.remove(p.id) else enabled.add(p.id) }

    fun toggleDefault(p: Playlist) { p.isDefault = !p.isDefault; commitPlaylists() }

    fun createPlaylist(name: String): Playlist =
        Playlist(UUID.randomUUID().toString(), name, mutableListOf(), false).also { playlists += it; store.playlists += it; commitPlaylists() }

    fun renamePlaylist(p: Playlist, name: String) { p.name = name; commitPlaylists() }

    fun deletePlaylist(p: Playlist) {
        if (p.id == ALL_ID) return
        playlists.remove(p); store.playlists.remove(p); enabled.remove(p.id); commitPlaylists()
    }

    fun addTo(p: Playlist, songs: List<Song>) {
        if (p.id == ALL_ID) return
        songs.forEach { if (it.id !in p.songs) p.songs += it.id }
        commitPlaylists()
    }

    fun removeFrom(p: Playlist, songs: List<Song>) {
        if (p.id == ALL_ID) return
        p.songs.removeAll(songs.map { it.id }.toSet()); commitPlaylists()
    }

    private fun commitPlaylists() {
        // replace items so Compose sees changes to mutable fields inside Playlist
        val copy = playlists.toList(); playlists.clear(); playlists += copy
        revision++
        store.save()
    }

    fun toggleFavourite(songs: List<Song>) {
        val makeFav = songs.any { it.id !in favourites }
        for (s in songs) if (makeFav) { if (s.id !in favourites) favourites += s.id } else favourites.remove(s.id)
        store.favourites.clear(); store.favourites += favourites; store.save()
    }

    // ---------------------------------------------------------------- moods / weights

    fun toggleDashboardMood(name: String) {
        if (name in dashboardMoods) dashboardMoods.remove(name) else dashboardMoods += name
        if (moodTarget?.let { library.moods[it].name } == name && name !in dashboardMoods) moodTarget = null
        store.dashboardMoods = dashboardMoods.toMutableSet(); store.moodsInitialised = true; store.save()
    }

    fun updateWeights(w: Weights) { weights = w; store.weights = w; store.save() }

    /** Tap on a mood: bias the walk towards it. */
    fun setMood(mood: Int) { moodTarget = mood }

    /** Double tap: also jump straight to a song that is more this mood than any other enabled mood. */
    fun jumpTo(mood: Int) {
        moodTarget = mood
        val enabledMoods = library.moods.filter { it.name in dashboardMoods }.map { it.index }
        picker.jump(mood, enabledMoods, pool(), historyIdx(), favIdx(), weights, current?.index)
            ?.let { load(library.songs[it], play = true) }
    }

    /** Tap in the middle: no bias at all (mood or soft queue). */
    fun clearBias() { moodTarget = null; softTargets.clear(); stepsToward = 0 }

    // ---------------------------------------------------------------- queueing

    fun enqueue(songs: List<Song>) { queue += songs }
    fun softQueue(songs: List<Song>) { if (softTargets.isEmpty()) stepsToward = 0; softTargets += songs }
    fun unqueue(s: Song) { queue.remove(s) }
    fun unsoftQueue(s: Song) { if (softTargets.indexOf(s) == 0) stepsToward = 0; softTargets.remove(s) }

    // ---------------------------------------------------------------- transport

    fun playNow(s: Song) = load(s, play = true)

    fun togglePlay() { if (player.isPlaying) player.pause() else { if (player.playbackState == Player.STATE_ENDED) next() else player.play() } }

    fun next() {
        val s = queue.removeFirstOrNull() ?: run {
            val cur = current?.index
            val target = softTargets.firstOrNull()?.index
            val idx = picker.next(cur, pool(), historyIdx(), favIdx(), weights, mood = moodTarget,
                targetSong = target, stepsToward = stepsToward)
            stepsToward++
            idx?.let { library.songs[it] }
        } ?: return
        load(s, play = true)
    }

    fun previous() {
        if (player.currentPosition > 3000) { player.seekTo(0); return }
        // history's last entry is the current song
        val prevId = store.history.dropLast(1).lastOrNull() ?: return
        val s = library.byId[prevId] ?: return
        store.history.removeAt(store.history.lastIndex) // drop current so going back again keeps going back
        store.history.removeAt(store.history.lastIndex)
        load(s, play = true)
    }

    private fun load(s: Song, play: Boolean) {
        current = s
        store.history += s.id
        if (store.history.size > 120) store.history.subList(0, store.history.size - 100).clear()
        store.save()
        if (softTargets.firstOrNull()?.id == s.id) { softTargets.removeAt(0); stepsToward = 0 }
        else softTargets.removeAll { it.id == s.id }
        player.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(s.file)).setMediaId(s.id)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(s.title).setArtist(s.artist).build()).build())
        applyGain(s)
        player.prepare()
        player.playWhenReady = play
    }

    /** Even out loudness between songs (target -14 LUFS): attenuate loud ones, boost quiet ones up to +6 dB. */
    private fun applyGain(s: Song) {
        val gainDb = ((-14.0 - (s.loudness ?: -14.0))).coerceIn(-9.0, 6.0)
        if (gainDb >= 0) {
            player.volume = 1f
            enhancer?.apply { setTargetGain((gainDb * 100).toInt()); enabled = gainDb > 0.1 }
        } else {
            enhancer?.enabled = false
            player.volume = 10.0.pow(gainDb / 20).toFloat()
        }
    }
}
