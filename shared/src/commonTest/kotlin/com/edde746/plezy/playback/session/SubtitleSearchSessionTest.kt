package com.edde746.plezy.playback.session

import com.edde746.plezy.backend.PlaybackSubtitleSidecar
import com.edde746.plezy.backend.SubtitlePreference
import com.edde746.plezy.backend.SubtitleSidecar
import com.edde746.plezy.backend.TranscodeQualityPreset
import com.edde746.plezy.model.MediaAudioTrack
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.model.MediaPart
import com.edde746.plezy.model.MediaPartTimeline
import com.edde746.plezy.model.MediaSubtitleTrack
import com.edde746.plezy.playback.TrackKind
import com.edde746.plezy.playback.tracks.FoundSubtitle
import com.edde746.plezy.playback.tracks.SourceSwitchOutcome
import com.edde746.plezy.playback.tracks.SubtitleSearchBackend
import com.edde746.plezy.playback.tracks.SubtitleSearchVideo
import com.edde746.plezy.playback.tracks.subtitleDownloadOutcomeFor
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val english = MediaSubtitleTrack(id = 11, codec = "subrip", languageCode = "en", selected = false, forced = false)
private val french = MediaSubtitleTrack(id = 12, codec = "srt", languageCode = "fr", selected = false, forced = false, external = true)

/** An external subtitle row [id] in [language], served as a sidecar at `/sub/[id]`. */
private fun sidecarRow(id: Int, language: String) =
    MediaSubtitleTrack(id = id, codec = "srt", languageCode = language, title = language, selected = false, forced = false, key = "/sub/$id", external = true)

/**
 * A server whose providers search movies: each call lands in [searches]; a download, once [answer] completes, makes
 * the file list [rows] (true) and switches to [foundId]. [keepsIds] false: its rescan renumbers every stream. [timeline]:
 * a stacked item's. A row with a key is served as a sidecar there.
 */
private class SearchingBackend(
    private val keepsIds: Boolean = true,
    private val answer: CompletableDeferred<Unit>? = null,
    var timeline: MediaPartTimeline? = null,
    private val foundId: Int = 12,
    private val rows: (downloaded: Boolean) -> List<MediaSubtitleTrack> = { listOfNotNull(english, french.takeIf { _ -> it }) },
) : SessionBackend(), SubtitleSearchBackend {
    val searches = mutableListOf<String>()
    private var downloaded = false
    private val audio = listOf(MediaAudioTrack(id = 1, codec = "aac", languageCode = "en", selected = false), MediaAudioTrack(id = 2, codec = "aac", languageCode = "ja", selected = true))

    init {
        initialize = { options ->
            val stream = streamOf(options)
            val subtitles = rows(downloaded)
            stream.copy(
                mediaInfo = stream.mediaInfo?.copy(audioTracks = audio, subtitleTracks = subtitles, partTimeline = timeline),
                subtitleSidecars = subtitles.mapNotNull { row -> row.key?.let { PlaybackSubtitleSidecar(row.id, SubtitleSidecar("https://srv$it", row.title, row.languageCode, "srt"), preload = true) } },
            )
        }
    }

    override val subtitleDownloadKeepsStreamIds: Boolean get() = keepsIds

    override fun searchesSubtitlesFor(video: SubtitleSearchVideo): Boolean = video.item.kind == MediaKind.MOVIE

    override suspend fun findSubtitles(video: SubtitleSearchVideo, language: String, title: String?): List<FoundSubtitle> {
        searches += "find ${video.item.id} ${video.mediaSourceId} part ${video.part} ${video.existingSourceIds} $language $title"
        return listOf(object : FoundSubtitle { override val hit = SubtitleSearchHit("k1", "Movie.fr.srt", "Providers") })
    }

    override suspend fun downloadFoundSubtitle(
        video: SubtitleSearchVideo,
        found: FoundSubtitle,
        isCurrent: () -> Boolean,
        switchToSource: suspend (sourceStreamId: Int) -> SourceSwitchOutcome,
    ): SubtitleDownloadOutcome {
        answer?.await()
        searches += "download ${found.hit.key} ${isCurrent()}"
        if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
        downloaded = true
        return subtitleDownloadOutcomeFor(switchToSource(foundId))
    }
}

/** The engine lists the last [count] sidecars it was given, as it does once the file is loaded (ids from 100). */
private fun TestScope.listSidecars(rig: SessionRig, count: Int) {
    val tracks = rig.engine.addedSubtitles.takeLast(count).mapIndexed { i, (local, title, language) ->
        track(100L + i, TrackKind.SUBTITLE, language, title, external = true, codec = "subrip").copy(externalFilename = local)
    }
    rig.engine.report { s -> s.copy(tracks = s.tracks.filter { it.kind != TrackKind.SUBTITLE } + tracks) }
    runCurrent()
}

/** The subtitle search goes through the server's [SubtitleSearchBackend], for the file playing. */
class SubtitleSearchSessionTest {
    @Test
    fun theSearchIsOfferedWhereTheServerSearchesThatKindOfItem() = runTest {
        with(SessionRig(this, SearchingBackend())) {
            play(movie())
            open(600.0)
            assertTrue(session.info.value.subtitleSearch)
        }
        with(SessionRig(this, SearchingBackend())) {
            play(movie().copy(kind = MediaKind.CLIP))
            open(600.0)
            assertFalse(session.info.value.subtitleSearch, "a kind its providers don't search")
        }
        with(SessionRig(this, SearchingBackend().apply { capabilities = capabilities.copy(externalSubtitleSearch = false) })) {
            play(movie())
            open(600.0)
            assertFalse(session.info.value.subtitleSearch, "a server whose search is off for this user")
        }
        with(SessionRig(this)) {
            play(movie())
            open(600.0)
            assertFalse(session.info.value.subtitleSearch, "a server that can't search, whatever its capabilities say")
        }
    }

    @Test
    fun aSearchAndItsDownloadAskTheServerForThePlayingVersionThenReloadWithTheRowItFound() = runTest {
        val backend = SearchingBackend()
        with(SessionRig(this, backend)) {
            play(movie())
            open(600.0)
            assertEquals(listOf(SubtitleSearchHit("k1", "Movie.fr.srt", "Providers")), session.searchSubtitles("fr", null))
            assertEquals(listOf("find m1 v1080 part 0 [11] fr null"), backend.searches)

            val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
            idle()
            open(600.0)
            idle()
            assertEquals(SubtitleDownloadOutcome.APPLIED, outcome.await())
            assertEquals("download k1 true", backend.searches.last())
            assertEquals(2, backend.initializations.size)
            assertEquals(12, (backend.initializations.last().preferredSubtitleTrack as? SubtitlePreference.Track)?.sourceStreamId, "the row the server found")
        }
    }

    @Test
    fun aStackedItemIsSearchedForThePartPlaying() = runTest {
        val parts = MediaPartTimeline.fromParts(listOf(MediaPart("part-1", durationMs = 300_000), MediaPart("part-2", durationMs = 300_000)), currentIndex = 1)
        val backend = SearchingBackend(timeline = parts)
        with(SessionRig(this, backend)) {
            play(movie())
            open(300.0)
            session.searchSubtitles("fr", null)
            assertEquals(listOf("find m1 v1080 part 1 [11] fr null"), backend.searches)
        }
    }

    @Test
    fun afterADownloadThatRenumberedEveryStreamTheAudioPlayingIsAskedForByWhatItIsNotItsOldNumber() = runTest {
        for (keepsIds in listOf(true, false)) {
            for (quality in listOf(TranscodeQualityPreset.P720_2MBPS, TranscodeQualityPreset.ORIGINAL)) {
                val backend = SearchingBackend(keepsIds)
                with(SessionRig(this, backend)) {
                    play(movie()) { it.copy(audioStreamId = 2, qualityPreset = quality) }
                    open(600.0)
                    session.searchSubtitles("fr", null)
                    val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
                    idle()
                    open(600.0)
                    idle()
                    assertEquals(SubtitleDownloadOutcome.APPLIED, outcome.await())
                    val reload = backend.initializations.last()
                    val case = "ids kept: $keepsIds, $quality"
                    assertEquals(if (keepsIds && quality != TranscodeQualityPreset.ORIGINAL) 2 else null, reload.selectedAudioStreamId, case)
                    assertEquals(if (keepsIds) null else "ja", reload.preferredAudioTrack?.language, case)
                }
            }
        }
    }

    @Test
    fun aVersionSwitchDuringTheWaitLeavesADownloadWhoseNumbersDontSurviveItUnapplied() = runTest {
        val answer = CompletableDeferred<Unit>()
        val backend = SearchingBackend(keepsIds = false, answer = answer)
        with(SessionRig(this, backend)) {
            play(movie())
            open(600.0)
            session.searchSubtitles("fr", null)
            val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
            idle()
            session.selectVersion(1)
            idle()
            open(600.0)
            answer.complete(Unit)
            idle()
            assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, outcome.await())
            assertEquals(2, backend.initializations.size, "the first open and the version switch, no subtitle reload")
        }
    }

    @Test
    fun aVersionSwitchStillOpeningWhenTheFileIsFoundIsNotGivenItsNumber() = runTest {
        val answer = CompletableDeferred<Unit>()
        val backend = SearchingBackend(keepsIds = false, answer = answer)
        with(SessionRig(this, backend)) {
            play(movie())
            open(600.0)
            session.searchSubtitles("fr", null)
            val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
            idle()
            backend.initializationGate = CompletableDeferred()
            session.selectVersion(1)
            idle()
            answer.complete(Unit)
            idle()
            backend.initializationGate?.complete(Unit)
            idle()
            open(600.0)
            idle()
            assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, outcome.await())
            assertEquals(listOf("v1080", "v4k"), backend.initializations.map { it.selectedMediaSourceId ?: SessionBackend.VERSIONS[it.selectedMediaIndex].id })
            assertEquals(null, (backend.initializations.last().preferredSubtitleTrack as? SubtitlePreference.Track)?.sourceStreamId, "not v1080's new number")
        }
    }

    @Test
    fun aPartChangeDuringTheWaitLeavesADownloadWhoseNumbersDontSurviveItUnapplied() = runTest {
        val parts = listOf(MediaPart("part-1", durationMs = 300_000), MediaPart("part-2", durationMs = 300_000))
        val answer = CompletableDeferred<Unit>()
        val backend = SearchingBackend(keepsIds = false, answer = answer, timeline = MediaPartTimeline.fromParts(parts, currentIndex = 0))
        with(SessionRig(this, backend)) {
            play(movie())
            open(600.0)
            session.searchSubtitles("fr", null)
            val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
            idle()
            backend.timeline = MediaPartTimeline.fromParts(parts, currentIndex = 1)
            session.selectQuality(TranscodeQualityPreset.P720_2MBPS)
            idle()
            open(300.0)
            answer.complete(Unit)
            idle()
            assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, outcome.await())
            assertEquals(2, backend.initializations.size, "the first open and the part's, no subtitle reload")
        }
    }

    @Test
    fun aSecondSubtitleIsAskedForByWhatItIsAfterTheRenumberingNotByItsOldNumber() = runTest {
        for (keepsIds in listOf(false, true)) {
            val renumbered = { downloaded: Boolean ->
                if (downloaded) listOf(sidecarRow(11, "de"), sidecarRow(12, "en"), sidecarRow(13, "fr")) else listOf(sidecarRow(11, "en"), sidecarRow(12, "fr"))
            }
            val backend = SearchingBackend(keepsIds = keepsIds, foundId = 11, rows = renumbered)
            with(SessionRig(this, backend)) {
                subtitleServer = { respond("1\n00:00:01,000 --> 00:00:02,000\nHi\n") }
                play(movie())
                open(600.0)
                listSidecars(this, 2)
                session.onSecondSubtitleSelected(engine.state.tracks.single { it.title == "fr" }.id)
                session.searchSubtitles("de", null)
                val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
                idle()
                // The reload's sidecars, as the engine lists them before the file reports loaded.
                val second = engine.secondSelections.lastOrNull()?.let { id -> engine.state.tracks.singleOrNull { it.id == id }?.title }
                open(600.0)
                idle()
                assertEquals(SubtitleDownloadOutcome.APPLIED, outcome.await())
                assertEquals(if (keepsIds) "en" else "fr", second, "ids kept: $keepsIds (a server that keeps them never moves French)")
            }
        }
    }

    @Test
    fun aReloadOfTheSameFileDuringTheWaitStillTakesTheDownload() = runTest {
        val answer = CompletableDeferred<Unit>()
        val backend = SearchingBackend(keepsIds = false, answer = answer)
        with(SessionRig(this, backend)) {
            play(movie())
            open(600.0)
            session.searchSubtitles("fr", null)
            val outcome = backgroundScope.async { session.downloadSubtitle("k1") }
            idle()
            session.selectQuality(TranscodeQualityPreset.P720_2MBPS)
            idle()
            open(600.0)
            answer.complete(Unit)
            idle()
            open(600.0)
            idle()
            assertEquals(SubtitleDownloadOutcome.APPLIED, outcome.await())
            val reloads = backend.initializations
            assertEquals(3, reloads.size, "the first open, the quality's and the subtitle's")
            assertEquals(TranscodeQualityPreset.P720_2MBPS, reloads.last().qualityPreset)
            assertEquals(12, (reloads.last().preferredSubtitleTrack as? SubtitlePreference.Track)?.sourceStreamId)
        }
    }
}
