package com.musicdownloader.app.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The song library, produced on the Mac by tools/musiclib.py.
 *
 * library.json: songs + moods. vectors.bin: N x 3 x dim little-endian float32
 * (per song: mean, intro, outro), all L2-normalised MuQ-MuLan embeddings.
 *
 * Loaded from files/library/ (pushed by `musiclib push`) when that is newer than
 * the copy bundled in the APK's assets.
 */
class Song(
    val index: Int,
    val id: String,          // sha1 of the audio file
    val title: String,
    val artist: String,
    val file: File,
    val durationSec: Double,
    val loudness: Double?,   // integrated LUFS
    val playlists: List<String>, // playlists to put a newly-seen song into
    val mood: FloatArray,    // z-scored similarity to each mood, same order as Library.moods
    val dupeOf: String?,
)

class Mood(val index: Int, val name: String, val emoji: String, val color: Long, val angle: Float, val isDefault: Boolean)

class Library(
    val version: Long,
    val dim: Int,
    val songs: List<Song>,
    val moods: List<Mood>,
    private val vectors: FloatArray, // indexed by song.index
    val missing: Int,                // songs listed in the library but whose file isn't on the phone
) {
    val byId: Map<String, Song> = songs.associateBy { it.id }

    /** Same-song-different-file pairs share a canonical index, so recency treats them as one. */
    val canonical: IntArray = IntArray(songs.size) { i -> songs[i].dupeOf?.let { byId[it]?.index } ?: i }

    fun mean(i: Int) = i * 3 * dim
    fun intro(i: Int) = (i * 3 + 1) * dim
    fun outro(i: Int) = (i * 3 + 2) * dim

    fun dot(a: Int, b: Int): Float {
        var s = 0f
        for (k in 0 until dim) s += vectors[a + k] * vectors[b + k]
        return s
    }

    private val n = songs.size

    /** songSim[a*n+b]: whole song a vs whole song b (mean of 6 clips each). */
    val songSim = FloatArray(n * n)

    /**
     * transSim[a*n+b]: end of a vs start of b, rescaled to songSim's mean/spread so the Transition
     * slider trades them off fairly (raw outro->intro sims run ~0.18 lower and are noisier).
     */
    val transSim = FloatArray(n * n)

    init {
        var sm = 0.0; var ss = 0.0; var tm = 0.0; var ts = 0.0
        for (a in 0 until n) for (b in 0 until n) {
            val s = dot(mean(a), mean(b)); val t = dot(outro(a), intro(b))
            songSim[a * n + b] = s; transSim[a * n + b] = t
            if (a != b) { sm += s; ss += s * s; tm += t; ts += t * t }
        }
        val pairs = (n.toDouble() * (n - 1)).coerceAtLeast(1.0)
        val muS = sm / pairs; val sdS = kotlin.math.sqrt((ss / pairs - muS * muS).coerceAtLeast(1e-9))
        val muT = tm / pairs; val sdT = kotlin.math.sqrt((ts / pairs - muT * muT).coerceAtLeast(1e-9))
        for (i in transSim.indices) transSim[i] = ((transSim[i] - muT) / sdT * sdS + muS).toFloat()
    }

    /** Song most strongly associated with a mood (for the settings list). */
    fun bestFor(mood: Int): Song? = songs.maxByOrNull { it.mood[mood] }

    companion object {
        fun load(context: Context): Library {
            val dir = File(context.filesDir, "library")
            val local = File(dir, "library.json")
            val assetVersion = context.assets.open("library.json").use { versionOf(it) }
            val useLocal = local.exists() && File(dir, "vectors.bin").exists() &&
                local.inputStream().use { versionOf(it) } > assetVersion
            val json = if (useLocal) local.readText() else context.assets.open("library.json").bufferedReader().readText()
            val vec = if (useLocal) File(dir, "vectors.bin").readBytes() else context.assets.open("vectors.bin").readBytes()
            return parse(JSONObject(json), vec, File(context.filesDir, "music"))
        }

        private fun versionOf(s: InputStream): Long {
            // version is the first key; avoid parsing the whole file just to compare
            val head = ByteArray(64).let { b -> String(b, 0, s.read(b).coerceAtLeast(0)) }
            return Regex("\"version\":(\\d+)").find(head)?.groupValues?.get(1)?.toLong() ?: 0
        }

        fun parse(root: JSONObject, vec: ByteArray, musicDir: File): Library {
            val dim = root.getInt("dim")
            val all = ByteBuffer.wrap(vec).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val ms = root.getJSONArray("moods")
            val moods = (0 until ms.length()).map { i ->
                val m = ms.getJSONObject(i)
                Mood(i, m.getString("name"), m.getString("emoji"),
                    0xFF000000 or m.getString("color").removePrefix("#").toLong(16),
                    m.getDouble("angle").toFloat(), m.optBoolean("default"))
            }
            val ss = root.getJSONArray("songs")
            val songs = ArrayList<Song>()
            val kept = ArrayList<Int>()
            var missing = 0
            for (i in 0 until ss.length()) {
                val s = ss.getJSONObject(i)
                val file = File(musicDir, s.getString("path"))
                if (!file.exists()) { missing++; continue }
                val pl = s.optJSONArray("playlists")
                val md = s.getJSONArray("mood")
                songs += Song(
                    index = songs.size,
                    id = s.getString("id"),
                    title = s.getString("title"),
                    artist = s.optString("artist"),
                    file = file,
                    durationSec = s.optDouble("duration", 0.0),
                    loudness = if (s.isNull("loudness")) null else s.getDouble("loudness"),
                    playlists = pl?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                    mood = FloatArray(md.length()) { md.getDouble(it).toFloat() },
                    dupeOf = s.optString("dupeOf").ifEmpty { null },
                )
                kept += i
            }
            // keep only vectors for songs whose files exist, re-indexed to match
            val v = FloatArray(songs.size * 3 * dim)
            kept.forEachIndexed { newI, oldI ->
                all.position(oldI * 3 * dim)
                all.get(v, newI * 3 * dim, 3 * dim)
            }
            return Library(root.getLong("version"), dim, songs, moods, v, missing)
        }
    }
}
