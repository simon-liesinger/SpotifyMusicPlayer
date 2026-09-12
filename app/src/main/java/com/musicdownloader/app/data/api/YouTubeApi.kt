package com.musicdownloader.app.data.api

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class YouTubeTrack(
    val pageUrl: String,
    val title: String,
    val audioUrl: String,
    val durationMs: Long,
    /** File extension matching the container the chosen stream is in. */
    val extension: String = "m4a"
)

private const val TAG = "YouTubeApi"

/**
 * YouTube search and audio extraction, delegated to NewPipeExtractor.
 *
 * Hand-rolled InnerTube calls are not maintainable against YouTube: the
 * ANDROID_MUSIC client this used to call started answering every request with
 * HTTP 400, and the IOS client that replaced it serves only the first 1,000,000
 * bytes of a stream, so downloads silently truncated. NewPipeExtractor is
 * maintained specifically to keep up with those changes — client selection,
 * signature deciphering and throttling — and its URLs download in full.
 */
class YouTubeApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {

    /**
     * Search YouTube and return the requested recording with a direct audio stream
     * URL, or null if it isn't among the results.
     *
     * YouTube search is dominated by covers, live takes, lyric videos, 8D edits and
     * sped-up versions, so results are filtered through [TrackMatch]. Returning
     * nothing is better than silently handing back someone else's performance.
     */
    suspend fun searchAndGetTrack(query: TrackQuery): YouTubeTrack? =
        withContext(Dispatchers.IO) {
            ensureInitialised()

            val results = try {
                SearchInfo.getInfo(
                    ServiceList.YouTube,
                    ServiceList.YouTube.searchQHFactory.fromQuery(
                        query.rawQuery,
                        listOf(YoutubeSearchQueryHandlerFactory.VIDEOS),
                        ""
                    )
                ).relatedItems.filterIsInstance<StreamInfoItem>()
            } catch (e: Exception) {
                Log.w(TAG, "search failed for ${query.rawQuery}", e)
                return@withContext null
            }

            Log.d(TAG, "search ${query.rawQuery} -> ${results.size} results")

            for (item in results.take(5)) {
                val durationMs = item.duration * 1000
                // A result with no duration can't be checked against the one the
                // user asked for, and an unverifiable match is how covers get in.
                if (query.durationMs != null && item.duration <= 0) {
                    Log.d(TAG, "  ${item.name}: no duration, skipping")
                    continue
                }
                if (!TrackMatch.matches(item.name, null, durationMs, query)) {
                    Log.d(TAG, "  ${item.name} (${durationMs}ms) -> reject")
                    continue
                }
                val track = resolveAudio(item)
                if (track == null) {
                    Log.d(TAG, "  ${item.name}: no downloadable audio stream")
                    continue
                }
                Log.d(TAG, "  ${item.name} (${durationMs}ms) -> MATCH")
                return@withContext track
            }
            null
        }

    /** The title of the video at [url], for turning a pasted link into a search. */
    suspend fun titleFor(url: String): String = withContext(Dispatchers.IO) {
        ensureInitialised()
        StreamInfo.getInfo(ServiceList.YouTube, url).name
    }

    private fun resolveAudio(item: StreamInfoItem): YouTubeTrack? {
        val info = try {
            StreamInfo.getInfo(ServiceList.YouTube, item.url)
        } catch (e: Exception) {
            Log.w(TAG, "could not extract ${item.url}", e)
            return null
        }

        // A progressive stream is a single plain URL. DASH/HLS would need to be
        // reassembled from segments, which nothing downstream is set up to do.
        val stream = info.audioStreams
            .filter {
                it.isUrl &&
                    it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                    !it.content.isNullOrEmpty()
            }
            .maxByOrNull { it.averageBitrate } ?: return null

        return YouTubeTrack(
            pageUrl = item.url,
            title = info.name,
            audioUrl = stream.content,
            durationMs = info.duration * 1000,
            extension = stream.format?.suffix ?: "m4a"
        )
    }

    /** Download the track's audio to [outputFile]. */
    suspend fun downloadToFile(track: YouTubeTrack, outputFile: File) =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(track.audioUrl)
                .header("User-Agent", NewPipeDownloader.USER_AGENT)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("YouTube download failed: ${response.code}")
                }
                val body = response.body
                val declared = body.contentLength()
                val written = body.byteStream().use { input ->
                    outputFile.outputStream().use { input.copyTo(it) }
                }

                // A truncated file must never reach the playlist: it would look like
                // a successful download and play as a song that cuts off partway.
                if (written == 0L) throw IOException("YouTube returned no audio data")
                if (declared > 0 && written < declared) {
                    throw IOException("YouTube served only $written of $declared bytes")
                }
                Log.d(TAG, "downloaded ${track.title}: $written bytes")
            }
        }

    private companion object {
        private var initialised = false

        /**
         * NewPipe.init sets process-wide statics and must run before any extraction.
         * Doing it lazily here keeps it off the app's startup path.
         */
        @Synchronized
        fun ensureInitialised() {
            if (initialised) return
            NewPipe.init(NewPipeDownloader(), Localization("en", "US"))
            initialised = true
        }
    }
}
