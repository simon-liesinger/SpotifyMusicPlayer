package com.musicdownloader.app.engine

import com.musicdownloader.app.data.Library
import com.musicdownloader.app.data.Weights
import kotlin.math.exp
import kotlin.random.Random

/**
 * Chooses the next song. Tuned in Python against the real library (music-embed/scripts/sim.py):
 * with the default weights consecutive songs average ~0.77 cosine similarity (random pair: 0.50),
 * a mood target is reached in ~6-8 songs and a soft-queued song in 3-6.
 *
 * score(x) = similarity(current, x)          — half whole-song, half outro(current)->intro(x)
 *          + mood bias  (z-score of x for the target mood)    } at most one of these
 *          + song bias  (similarity of x to the target song)   }
 *          + favourite bonus
 *          - recency penalty (last 6 excluded outright; softer penalty for the last ~80)
 * then sampled with softmax(score / temperature).
 */
class Picker(private val lib: Library, private val random: Random = Random.Default) {

    class Params(
        val moodBeta: Float, val songBeta: Float, val fav: Float,
        val midPenalty: Float, val memPenalty: Float, val temperature: Float,
    )

    fun params(w: Weights) = Params(
        moodBeta = 0.16f * w.mood,
        songBeta = 1.0f * w.mood,
        fav = 0.08f * w.favourites,
        midPenalty = 0.3f * (1 - w.repeats),
        memPenalty = 0.12f * (1 - w.repeats),
        temperature = 0.05f * (1 - w.similarity) + 0.005f,
    )

    companion object {
        const val HARD_EXCLUDE = 6     // never replay within this many songs (if at all possible)
        const val FORCE_TARGET_AFTER = 6
    }

    /** Recency penalty per song index, by canonical song (duplicates count as the same song). */
    private fun recency(history: List<Int>, p: Params): Pair<FloatArray, BooleanArray> {
        val pen = FloatArray(lib.songs.size)
        val banned = BooleanArray(lib.songs.size)
        val byCanon = HashMap<Int, Int>() // canonical -> most recent distance
        for ((dist, i) in history.asReversed().withIndex()) byCanon.putIfAbsent(lib.canonical[i], dist)
        for (i in lib.songs.indices) {
            val d = byCanon[lib.canonical[i]] ?: continue
            if (d < HARD_EXCLUDE) banned[i] = true
            if (d < 20) pen[i] += p.midPenalty * (20 - d) / 14f
            if (d < 80) pen[i] += p.memPenalty * (80 - d) / 80f
        }
        return pen to banned
    }

    /**
     * @param current song now ending (null at start-up: pick at random from the pool)
     * @param pool candidate song indices (songs in enabled playlists)
     * @param targetSong soft-queued song to head towards (overrides [mood]); always a candidate
     * @param stepsToward songs played since [targetSong] became the target
     */
    fun next(
        current: Int?, pool: Collection<Int>, history: List<Int>, favourites: Set<Int>, w: Weights,
        mood: Int? = null, targetSong: Int? = null, stepsToward: Int = 0,
    ): Int? {
        if (targetSong != null && stepsToward >= FORCE_TARGET_AFTER) return targetSong
        val p = params(w)
        val (pen, banned) = recency(history, p)
        var cands = pool.filter { it != current && !banned[it] }
        if (cands.isEmpty()) cands = pool.filter { it != current } // tiny pool: allow repeats
        if (targetSong != null && targetSong != current && targetSong !in cands) cands = cands + targetSong
        if (cands.isEmpty()) return pool.firstOrNull()
        if (current == null) return cands[random.nextInt(cands.size)]

        val scores = FloatArray(cands.size) { k ->
            val x = cands[k]
            var s = 0.5f * lib.dot(lib.mean(current), lib.mean(x)) + 0.5f * lib.dot(lib.outro(current), lib.intro(x))
            if (targetSong != null) s += p.songBeta * (1 + 0.5f * stepsToward) * lib.dot(lib.mean(x), lib.mean(targetSong))
            else if (mood != null) s += p.moodBeta * lib.songs[x].mood[mood]
            if (x in favourites) s += p.fav
            if (x != targetSong) s -= pen[x]
            s
        }
        return cands[sample(scores, p.temperature)]
    }

    /**
     * Jump to a mood, ignoring similarity: choose among songs whose strongest *enabled* mood is [mood],
     * weighted towards the most [mood]-like (and favourites).
     */
    fun jump(mood: Int, enabledMoods: Collection<Int>, pool: Collection<Int>, history: List<Int>,
             favourites: Set<Int>, w: Weights, current: Int?): Int? {
        val p = params(w)
        val (pen, banned) = recency(history, p)
        val ms = (enabledMoods + mood).distinct()
        val fresh = pool.filter { it != current && !banned[it] }.ifEmpty { pool.filter { it != current } }
        var cands = fresh.filter { x -> ms.maxBy { lib.songs[x].mood[it] } == mood }
        if (cands.isEmpty()) cands = fresh.sortedByDescending { lib.songs[it].mood[mood] }.take(5)
        if (cands.isEmpty()) return null
        // mood z-scores spread ~1 unit; favourites get the same nudge (relative to that) as in next()
        val scores = FloatArray(cands.size) { k ->
            val x = cands[k]
            lib.songs[x].mood[mood] + (if (x in favourites) p.fav * 12 else 0f) - pen[x] * 6
        }
        return cands[sample(scores, 0.4f)]
    }

    private fun sample(scores: FloatArray, t: Float): Int {
        val mx = scores.max()
        val e = DoubleArray(scores.size) { exp(((scores[it] - mx) / t).toDouble()) }
        var r = random.nextDouble() * e.sum()
        for (i in e.indices) { r -= e[i]; if (r <= 0) return i }
        return e.size - 1
    }
}
