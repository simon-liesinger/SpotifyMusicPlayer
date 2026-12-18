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
 * score(x) = similarity(current, x)          — whole-song vs outro(current)->intro(x), mixed by Transition
 *          + mood bias  (z-score of x for the target mood)    } at most one of these
 *          + song bias  (similarity of x to the target song)   }
 *          + favourite bonus
 *          - recency penalty (last 6 excluded outright; softer penalty for the last ~80)
 * then sampled with weight exp(score / BASE_TEMP)^k, k set by the Randomness slider.
 */
class Picker(private val lib: Library, private val random: Random = Random.Default) {

    class Params(
        val moodBeta: Float, val songBeta: Float, val fav: Float,
        val midPenalty: Float, val memPenalty: Float,
        val simWeight: Float, val transition: Float, val sharpness: Float,
    )

    fun params(w: Weights) = Params(
        moodBeta = 0.16f * w.mood,
        songBeta = 1.0f * w.mood,
        fav = 0.08f * w.favourites,
        midPenalty = 0.3f * (1 - w.repeats),
        memPenalty = 0.12f * (1 - w.repeats),
        simWeight = 2f * w.similarity,
        transition = w.transition,
        // randomness r -> exponent k = (1-r)/r: r=0 -> inf (argmax), r=.5 -> 1, r=1 -> 0 (uniform)
        sharpness = if (w.randomness <= 0.001f) Float.POSITIVE_INFINITY else (1 - w.randomness) / w.randomness,
    )

    companion object {
        const val HARD_EXCLUDE = 6     // never replay within this many songs (if at all possible)
        const val FORCE_TARGET_AFTER = 6
        const val BASE_TEMP = 0.0275f  // tuned in Python: randomness 0.5 gives ~0.77 mean step similarity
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

        val n = lib.songs.size
        val scores = FloatArray(cands.size) { k ->
            val x = cands[k]
            var s = p.simWeight * ((1 - p.transition) * lib.songSim[current * n + x] + p.transition * lib.transSim[current * n + x])
            if (targetSong != null) s += p.songBeta * (1 + 0.5f * stepsToward) * lib.songSim[x * n + targetSong]
            else if (mood != null) s += p.moodBeta * lib.songs[x].mood[mood]
            if (x in favourites) s += p.fav
            if (x != targetSong) s -= pen[x]
            s
        }
        return cands[sample(scores, BASE_TEMP, p.sharpness)]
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
        return cands[sample(scores, 0.4f, p.sharpness)]
    }

    /**
     * Each candidate's weight is exp(score / t) (always positive, "the score"), raised to [k]:
     * k=inf picks the best, k=1 is proportional to the weight, k=0 ignores scores entirely.
     */
    private fun sample(scores: FloatArray, t: Float, k: Float): Int {
        val mx = scores.max()
        if (k.isInfinite()) return scores.indices.first { scores[it] == mx }
        val e = DoubleArray(scores.size) { exp((k * (scores[it] - mx) / t).toDouble()) }
        var r = random.nextDouble() * e.sum()
        for (i in e.indices) { r -= e[i]; if (r <= 0) return i }
        return e.size - 1
    }
}
