package com.edde746.plezy.jellyfin

import com.edde746.plezy.backend.MediaServerTimeouts
import com.edde746.plezy.lang.LanguageTags
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.MediaBrowserDialect
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.playback.session.SubtitleDownloadOutcome
import com.edde746.plezy.playback.session.SubtitleSearchHit
import com.edde746.plezy.playback.tracks.FoundSubtitle
import com.edde746.plezy.playback.tracks.SourceSwitchOutcome
import com.edde746.plezy.playback.tracks.SubtitleSearchVideo
import com.edde746.plezy.playback.tracks.subtitleDownloadOutcomeFor
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Subtitle search through the server's subtitle fetchers (`/Items/{id}/RemoteSearch/Subtitles`), on Jellyfin only: Emby
 * keeps those routes for Premiere. A merged alternate version is an item of its own whose subtitles go beside its own
 * file, so every call names the playing version's item ([itemIdOf]).
 */
internal class JellyfinSubtitleSearch(
    private val core: JellyfinCore,
    /** [id]'s detail row straight from the server, written where playback reads it; any failure throws. */
    private val fetchItemRow: suspend (id: String) -> JsonObject,
) {
    /** Whether this user may search ([probe]). */
    @Volatile
    var available = false
        private set

    /**
     * Follows the user's [policy], which each health check reads: subtitle management (always an admin's) and a
     * subtitle fetcher loaded, from `/Libraries/AvailableOptions`, which any signed-in user may read. Off the health
     * check's path, capped as the user probe is; a failed probe keeps the last answer.
     */
    suspend fun probe(policy: JsonObject) {
        if (core.dialect != MediaBrowserDialect.JELLYFIN) return
        if (policy.bool("IsAdministrator") != true && policy.bool("EnableSubtitleManagement") != true) {
            available = false
            return
        }
        try {
            val timeout = MediaServerTimeouts.JELLYFIN_PROBE
            val options = withTimeoutOrNull(timeout) { core.get("/Libraries/AvailableOptions", timeoutMillis = timeout.inWholeMilliseconds, allowEndpointFailover = false) } ?: return
            available = options.throwIfError().obj?.objects("SubtitleFetchers").orEmpty().isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "subtitle fetcher probe failed" }
        }
    }

    /** Jellyfin searches films and episodes only; a stacked film's later parts are plain videos to it. */
    fun searchesFor(video: SubtitleSearchVideo): Boolean = video.part == 0 && (video.item.kind == MediaKind.MOVIE || video.item.kind == MediaKind.EPISODE)

    /** The search takes no title ([JellyfinClient.subtitleTitleFiltersByReleaseName]). */
    suspend fun find(video: SubtitleSearchVideo, language: String): List<FoundSubtitle> {
        val id = itemIdOf(video)
        val response = core.get("/Items/${JellyfinCore.segment(id)}/RemoteSearch/Subtitles/${JellyfinCore.segment(language)}").throwIfError()
        return (response.data as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
            val subtitleId = row.str("Id") ?: return@mapNotNull null
            val format = row.str("Format") ?: "srt"
            val detail = listOfNotNull(row.str("ProviderName"), format.uppercase(), "SDH".takeIf { row.bool("HearingImpaired") == true })
            JellyfinFoundSubtitle(SubtitleSearchHit(subtitleId, row.str("Name") ?: subtitleId, detail.joinToString(" · ")), subtitleId, language, format, row.bool("Forced") == true)
        }
    }

    /**
     * The server saves the provider's file, answers (204 even when the provider failed), then rescans the item, which
     * lists external files first and renumbers every stream, and same-language files share every label. So the download
     * is the one new file, by path against the listing read before it, in its language, format and forced flag. Files
     * only add up, so two such files decline it at once; none after 15 polls 2 s apart (the rescan can queue behind
     * library scans) times out.
     */
    suspend fun download(
        video: SubtitleSearchVideo,
        found: FoundSubtitle,
        isCurrent: () -> Boolean,
        switchToSource: suspend (Int) -> SourceSwitchOutcome,
    ): SubtitleDownloadOutcome {
        val result = found as? JellyfinFoundSubtitle ?: error("not a Jellyfin search result")
        val id = itemIdOf(video)
        val before = externalSubtitles(fetchItemRow(id), id).keys
        core.onRequests { core.post("/Items/${JellyfinCore.segment(id)}/RemoteSearch/Subtitles/${JellyfinCore.segment(result.id)}").throwIfError() }
        repeat(POLLS) {
            delay(POLL_INTERVAL)
            if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
            val added = try {
                externalSubtitles(fetchItemRow(id), id).filter { (path, stream) -> path !in before && result.matches(path, stream) }.values
                    // Playback reads the playing item's row, which lists a merged version's streams too: a failed refresh retries.
                    .also { if (it.size == 1 && video.item.id != id) fetchItemRow(video.item.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, e) { "subtitle download poll failed" }
                emptyList()
            }
            if (!isCurrent() || added.size > 1) return SubtitleDownloadOutcome.NOT_APPLIED
            added.singleOrNull()?.int("Index")?.let { return subtitleDownloadOutcomeFor(switchToSource(it)) }
        }
        return SubtitleDownloadOutcome.TIMED_OUT
    }

    /** The external subtitle streams of [row]'s source [sourceId] (else its first), by file path. */
    private fun externalSubtitles(row: JsonObject, sourceId: String): Map<String, JsonObject> {
        val sources = row.objects("MediaSources")
        val source = sources.firstOrNull { it.str("Id") == sourceId } ?: sources.firstOrNull() ?: error("no media source")
        return source.objects("MediaStreams").filter { it.str("Type") == "Subtitle" && it.bool("IsExternal") == true }
            .mapNotNull { stream -> stream.str("Path")?.let { it to stream } }.toMap()
    }

    private companion object {
        const val TAG = "JellyfinSubtitleSearch"
        const val POLLS = 15
        val POLL_INTERVAL = 2.seconds

        /** A merged alternate version's source is an item of its own: its id is that item's. */
        fun itemIdOf(video: SubtitleSearchVideo): String = video.mediaSourceId ?: video.item.id
    }
}

/** A row of a Jellyfin subtitle search: the fetcher's subtitle [id], searched in [language]. */
internal class JellyfinFoundSubtitle(override val hit: SubtitleSearchHit, val id: String, val language: String, val format: String, val forced: Boolean) : FoundSubtitle {
    /**
     * Whether the external file at [path] is this subtitle. From 10.11 Jellyfin keeps a language whose name has a dash
     * ("Greek, Modern (1453-)") as that name; the file name still carries the searched code.
     */
    fun matches(path: String, stream: JsonObject): Boolean {
        val have = LanguageTags.canonical(stream.str("Language"))
        val wanted = LanguageTags.canonical(language)
        val inLanguage = if (have != null) wanted != null && LanguageTags.primary(have) == LanguageTags.primary(wanted)
        else ".${language.lowercase()}." in path.substringAfterLast('/').lowercase()
        return inLanguage && (stream.bool("IsForced") == true) == forced && path.lowercase().endsWith(".${format.lowercase()}")
    }
}
