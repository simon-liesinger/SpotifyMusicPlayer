package com.musicdownloader.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

const val ALL_ID = "all"

class Playlist(val id: String, var name: String, val songs: MutableList<String>, var isDefault: Boolean)

/** Slider values, each 0..1 (0.5 = the tuned default). */
data class Weights(
    val mood: Float = 0.5f,       // how fast the walk heads to a target mood / song
    val favourites: Float = 0.5f, // how much favourites are preferred
    val repeats: Float = 0.5f,    // higher = songs may come back sooner (last 6 are always excluded)
    val similarity: Float = 0.5f, // how much "sounds like the current song" counts at all
    val transition: Float = 0.2f, // 0 = compare whole songs, 1 = compare how this ends with how that starts
    val randomness: Float = 0.5f, // 0 = always the top score, 0.5 = in proportion to score, 1 = uniform
)

/**
 * Everything the user changes in the app, persisted as one JSON file.
 * Playlists hold song ids (sha1s); "all" is virtual (its song list is ignored).
 */
class Store(private val file: File) {
    val playlists = mutableListOf<Playlist>()
    val favourites = mutableSetOf<String>()
    var dashboardMoods = mutableSetOf<String>()
    val seen = mutableSetOf<String>()       // song ids already placed into their initial playlists
    val history = mutableListOf<String>()   // most recent last
    var weights = Weights()
    var moodsInitialised = false

    init {
        if (file.exists()) runCatching { read(JSONObject(file.readText())) }
        if (playlists.none { it.id == ALL_ID }) playlists.add(0, Playlist(ALL_ID, "All", mutableListOf(), true))
    }

    private fun read(o: JSONObject) {
        o.optJSONArray("playlists")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.getJSONObject(i)
                playlists += Playlist(p.getString("id"), p.getString("name"), p.getJSONArray("songs").strings().toMutableList(), p.optBoolean("default"))
            }
        }
        o.optJSONArray("favourites")?.let { favourites += it.strings() }
        o.optJSONArray("dashboardMoods")?.let { dashboardMoods += it.strings(); moodsInitialised = true }
        o.optJSONArray("seen")?.let { seen += it.strings() }
        o.optJSONArray("history")?.let { history += it.strings() }
        o.optJSONObject("weights")?.let {
            val d = Weights()
            fun f(k: String, def: Float) = it.optDouble(k, def.toDouble()).toFloat()
            weights = Weights(f("mood", d.mood), f("favourites", d.favourites), f("repeats", d.repeats),
                f("similarity", d.similarity), f("transition", d.transition), f("randomness", d.randomness))
        }
    }

    fun save() {
        val o = JSONObject()
        o.put("playlists", JSONArray().apply {
            playlists.forEach { p ->
                put(JSONObject().put("id", p.id).put("name", p.name).put("default", p.isDefault)
                    .put("songs", JSONArray(if (p.id == ALL_ID) emptyList() else p.songs)))
            }
        })
        o.put("favourites", JSONArray(favourites.toList()))
        o.put("dashboardMoods", JSONArray(dashboardMoods.toList()))
        o.put("seen", JSONArray(seen.toList()))
        o.put("history", JSONArray(history.takeLast(100)))
        o.put("weights", JSONObject().put("mood", weights.mood.toDouble()).put("favourites", weights.favourites.toDouble())
            .put("repeats", weights.repeats.toDouble()).put("similarity", weights.similarity.toDouble())
            .put("transition", weights.transition.toDouble()).put("randomness", weights.randomness.toDouble()))
        val tmp = File(file.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(file)
    }

    private fun JSONArray.strings() = (0 until length()).map { getString(it) }
}
