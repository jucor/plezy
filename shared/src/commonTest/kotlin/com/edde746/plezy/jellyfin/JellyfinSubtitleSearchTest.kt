package com.edde746.plezy.jellyfin

import com.edde746.plezy.backend.HealthStatus
import com.edde746.plezy.data.testData
import com.edde746.plezy.model.BackendKind
import com.edde746.plezy.model.MediaBrowserDialect
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.playback.session.SubtitleDownloadOutcome
import com.edde746.plezy.playback.session.SubtitleSearchHit
import com.edde746.plezy.playback.tracks.SourceSwitchOutcome
import com.edde746.plezy.playback.tracks.SubtitleSearchVideo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

class JellyfinSubtitleSearchTest {
    private val data = testData()

    @AfterTest
    fun closeData() = data.close()

    private fun TestScope.client(server: JellyfinTestServer, connection: JellyfinConnection = server.connection()) = JellyfinClient(
        connection = connection,
        http = server.http,
        identity = JellyfinDeviceIdentity("Plezy Linux", "Test Box", "1.2.3", connection.deviceId),
        cache = JellyfinApiCache(server.store, JellyfinCacheResolver(server.store, { listOf(connection) }, { emptyList() })),
        scope = CoroutineScope(coroutineContext),
        favorites = data.liveTvFavorites,
    )

    // Who gets the search.

    private fun probeServer(policy: String, fetchers: String = """[{"Name":"Open Subtitles"}]""") = JellyfinTestServer { request ->
        when (request.path) {
            "/Users/Me", "/Users/user-1" -> FakeResponse(body = """{"Policy":$policy}""")
            "/Libraries/AvailableOptions" -> FakeResponse(body = """{"SubtitleFetchers":$fetchers}""")
            else -> FakeResponse(404)
        }
    }

    private suspend fun TestScope.searchAfterHealthCheck(client: JellyfinClient): Boolean {
        client.checkHealth()
        runCurrent()
        return client.capabilities.externalSubtitleSearch
    }

    @Test
    fun adminsAndSubtitleManagersGetTheSearchOnceASubtitleFetcherIsLoaded() = runTest {
        assertFalse(client(probeServer("""{"IsAdministrator":true}""")).capabilities.externalSubtitleSearch, "not before the health check")
        assertTrue(searchAfterHealthCheck(client(probeServer("""{"IsAdministrator":true}"""))), "an admin, whatever the flag says")
        assertTrue(searchAfterHealthCheck(client(probeServer("""{"IsAdministrator":false,"EnableSubtitleManagement":true}"""))))
        assertTrue(
            searchAfterHealthCheck(client(probeServer("""{"EnableSubtitleManagement":true}""", fetchers = """[{"Name":"Podnapisi"}]"""))),
            "any subtitle fetcher, not only Open Subtitles",
        )
        assertFalse(searchAfterHealthCheck(client(probeServer("""{"EnableSubtitleManagement":true}""", fetchers = "[]"))), "no fetcher, no search")

        val user = probeServer("""{"IsAdministrator":false,"EnableSubtitleManagement":false}""")
        assertFalse(searchAfterHealthCheck(client(user)))
        assertFalse(user.requests.any { it.path == "/Libraries/AvailableOptions" }, "a user who can't manage subtitles isn't probed further")
    }

    @Test
    fun embyNeverGetsTheSearch() = runTest {
        val server = probeServer("""{"IsAdministrator":true}""")
        assertFalse(searchAfterHealthCheck(client(server, server.connection(MediaBrowserDialect.EMBY))))
        assertFalse(server.requests.any { it.path == "/Libraries/AvailableOptions" })
    }

    @Test
    fun aFailedFetcherProbeKeepsTheLastAnswer() = runTest {
        var fetchersUp = true
        val server = JellyfinTestServer { request ->
            when {
                request.path == "/Users/Me" -> FakeResponse(body = """{"Policy":{"IsAdministrator":true}}""")
                fetchersUp -> FakeResponse(body = """{"SubtitleFetchers":[{"Name":"Open Subtitles"}]}""")
                else -> FakeResponse(500)
            }
        }
        val c = client(server)
        assertTrue(searchAfterHealthCheck(c))
        fetchersUp = false
        assertTrue(searchAfterHealthCheck(c))
    }

    @Test
    fun aLaterHealthCheckTurnsTheSearchOffOnceThePermissionGoes() = runTest {
        var policy = """{"EnableSubtitleManagement":true}"""
        val server = JellyfinTestServer { request ->
            if (request.path == "/Users/Me") FakeResponse(body = """{"Policy":$policy}""") else FakeResponse(body = """{"SubtitleFetchers":[{"Name":"Open Subtitles"}]}""")
        }
        val c = client(server)
        assertTrue(searchAfterHealthCheck(c))
        policy = """{"EnableSubtitleManagement":false}"""
        assertFalse(searchAfterHealthCheck(c))
    }

    @Test
    fun theHealthCheckDoesNotWaitForTheFetcherProbeWhichGivesUpInTime() = runTest {
        var probeCut = false
        val server = JellyfinTestServer { request ->
            if (request.path == "/Users/Me") FakeResponse(body = """{"Policy":{"IsAdministrator":true}}""") else try { awaitCancellation() } finally { probeCut = true }
        }
        val c = client(server)
        assertEquals(HealthStatus.ONLINE, withTimeoutOrNull(1.seconds) { c.checkHealth() })
        advanceTimeBy(9.seconds)
        runCurrent()
        assertTrue(probeCut, "the probe's request is given up within its 8 s")
        assertFalse(c.capabilities.externalSubtitleSearch)
    }

    @Test
    fun moviesAndEpisodesAreSearchedAndNothingElse() = runTest {
        val c = client(JellyfinTestServer())
        assertTrue(c.searchesSubtitlesFor(video()))
        assertTrue(c.searchesSubtitlesFor(video(film.copy(kind = MediaKind.EPISODE))))
        assertFalse(c.searchesSubtitlesFor(video(film.copy(kind = MediaKind.CLIP))))
        assertFalse(c.searchesSubtitlesFor(video(film.copy(kind = MediaKind.TRACK))))
        assertFalse(c.searchesSubtitlesFor(video(part = 1)), "a stacked film's later part is a plain video to the server")
    }

    // Searching.

    private val film = MediaItem(id = "film-1", backend = BackendKind.JELLYFIN, kind = MediaKind.MOVIE, title = "Le Film", serverId = "machine-1")

    private fun video(item: MediaItem = film, mediaSourceId: String? = "film-1", part: Int = 0) = SubtitleSearchVideo(item, mediaSourceId, emptySet(), { null }, part)

    private val searchRows = """[
        {"Id":"os-1","Name":"Film.2024.1080p.GalaxyRG","ProviderName":"Open Subtitles","Format":"srt","HearingImpaired":true,"Forced":false},
        {"Id":"os-2","Name":"Film.2024.720p.YIFY","ProviderName":"Open Subtitles","Format":"ass"},
        {"Name":"no id, not downloadable"}
    ]"""

    private fun searchServer() = JellyfinTestServer { request ->
        if ("/RemoteSearch/Subtitles/" in request.path) FakeResponse(body = searchRows) else FakeResponse(404)
    }

    @Test
    fun aSearchAsksForThePlayingVersionAndListsNameProviderFormatAndSDH() = runTest {
        val server = searchServer()
        val found = client(server).findSubtitles(video(), "fr", null)
        assertEquals(listOf("/Items/film-1/RemoteSearch/Subtitles/fr"), server.requests.map { it.path })
        assertEquals(
            listOf(
                SubtitleSearchHit("os-1", "Film.2024.1080p.GalaxyRG", "Open Subtitles · SRT · SDH"),
                SubtitleSearchHit("os-2", "Film.2024.720p.YIFY", "Open Subtitles · ASS"),
            ),
            found.map { it.hit },
        )
    }

    @Test
    fun aMergedAlternateVersionIsSearchedAsItsOwnItem() = runTest {
        val server = searchServer()
        client(server).findSubtitles(video(mediaSourceId = "alt-2"), "fr", null)
        assertEquals(listOf("/Items/alt-2/RemoteSearch/Subtitles/fr"), server.requests.map { it.path })
    }

    // Downloading.

    private fun stream(index: Int, path: String, language: String?, codec: String = "srt", forced: Boolean = false) =
        """{"Index":$index,"Type":"Subtitle","IsExternal":true,"Path":"$path","Codec":"$codec","IsForced":$forced""" +
            (language?.let { ""","Language":"$it"""" } ?: "") + "}"

    /** [id]'s detail row: its one source lists the video, one audio row and [subtitles] after them. */
    private fun item(id: String, subtitles: List<String>) = FakeResponse(
        body = """{"Id":"$id","Type":"Movie","Name":"Film","MediaSources":[{"Id":"$id","Path":"/m/Film.mkv","MediaStreams":[
            {"Index":${subtitles.size},"Type":"Video","Codec":"h264"},
            {"Index":${subtitles.size + 1},"Type":"Audio","Codec":"aac","Language":"eng"}
            ${subtitles.joinToString("") { ",$it" }}]}]}""",
    )

    private val english = stream(0, "/m/Film.en.srt", "eng")

    /**
     * A server whose item [id] lists [before] until the download's POST, then each listing of [after] in turn (the last
     * one from then on; null fails it). Every other request answers 404.
     */
    private fun downloadServer(before: List<String>, vararg after: List<String>?, id: String = "film-1"): JellyfinTestServer {
        var posted = false
        var polls = 0
        return JellyfinTestServer { request ->
            when {
                request.method == "POST" && request.path == "/Items/$id/RemoteSearch/Subtitles/os-1" -> FakeResponse(204, body = "").also { posted = true }
                request.path == "/Users/user-1/Items/$id" && !posted -> item(id, before)
                request.path == "/Users/user-1/Items/$id" -> after[minOf(polls++, after.size - 1)]?.let { item(id, it) } ?: FakeResponse(500)
                else -> FakeResponse(404)
            }
        }
    }

    private fun found(language: String = "fr", format: String = "srt", forced: Boolean = false) =
        JellyfinFoundSubtitle(SubtitleSearchHit("os-1", "Film.$language.$format", "Open Subtitles"), "os-1", language, format, forced)

    private suspend fun JellyfinClient.download(
        found: JellyfinFoundSubtitle = found(),
        video: SubtitleSearchVideo = video(),
        isCurrent: () -> Boolean = { true },
        switched: MutableList<Int> = mutableListOf(),
    ): SubtitleDownloadOutcome = downloadFoundSubtitle(video, found, isCurrent) { id -> switched += id; SourceSwitchOutcome.APPLIED }

    private fun JellyfinTestServer.calls() = requests.map { "${it.method} ${it.path}" }

    @Test
    fun aDownloadFindsItsNewFileByPathAndSwitchesToItsIndexAfterTheRescanRenumberedEveryStream() = runTest {
        val french = stream(0, "/m/Film.fr.sdh.srt", "fre")
        val server = downloadServer(listOf(english), listOf(english), null, listOf(french, stream(1, "/m/Film.en.srt", "eng")))
        val switched = mutableListOf<Int>()
        assertEquals(SubtitleDownloadOutcome.APPLIED, client(server).download(switched = switched))
        assertEquals(listOf(0), switched, "the new file's index, not the old English row's")
        assertEquals(6_000L, testScheduler.currentTime, "polled every 2 s, past a failed read")
        val read = "GET /Users/user-1/Items/film-1"
        assertEquals(listOf(read, "POST /Items/film-1/RemoteSearch/Subtitles/os-1", read, read, read), server.calls())
        val cached = server.store.get("machine-1/user-1", "/Users/user-1/Items/film-1").toString()
        assertTrue("Film.fr.sdh.srt" in cached, "the row playback reloads from lists the new file")
    }

    @Test
    fun anotherLanguageFormatOrForcedFlagIsNotTheDownloadAndTwoCandidatesAreDeclinedAtOnce() = runTest {
        val unrelated = listOf(english, stream(1, "/m/Film.de.srt", "ger"), stream(2, "/m/Film.fr.ass", "fre", codec = "ass"), stream(3, "/m/Film.fr.forced.srt", "fre", forced = true))
        val switched = mutableListOf<Int>()
        assertEquals(SubtitleDownloadOutcome.TIMED_OUT, client(downloadServer(listOf(english), unrelated)).download(switched = switched))
        assertEquals(30_000L, testScheduler.currentTime, "Jellyfin's rescan gets 30 s")

        val twice = listOf(english, stream(1, "/m/Film.fr.srt", "fre"), stream(2, "/m/Film.fr.0.srt", "fre"))
        val server = downloadServer(listOf(english), twice)
        assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, client(server).download(switched = switched))
        assertEquals(3, server.requests.size, "declined at the first poll listing both: files only add up")
        assertEquals(emptyList(), switched)
    }

    @Test
    fun aFileAlreadyThereBeforeTheDownloadIsNotTheDownload() = runTest {
        val french = stream(1, "/m/Film.fr.srt", "fre")
        val server = downloadServer(listOf(english, french), listOf(english, french))
        val switched = mutableListOf<Int>()
        assertEquals(SubtitleDownloadOutcome.TIMED_OUT, client(server).download(switched = switched))
        assertTrue("POST /Items/film-1/RemoteSearch/Subtitles/os-1" in server.calls())
        assertEquals(emptyList(), switched)
    }

    @Test
    fun aLanguageJellyfinKeepsAsItsNameIsMatchedByTheCodeInTheFileName() = runTest {
        val greek = stream(0, "/m/Film.el.srt", "Greek, Modern (1453-)")
        val switched = mutableListOf<Int>()
        val server = downloadServer(listOf(english), listOf(greek, stream(1, "/m/Film.en.srt", "eng")))
        assertEquals(SubtitleDownloadOutcome.APPLIED, client(server).download(found = found(language = "el"), switched = switched))
        assertEquals(listOf(0), switched)
    }

    @Test
    fun aListingUnreadableBeforeTheDownloadFailsItWithoutAskingTheServerToDownload() = runTest {
        val server = JellyfinTestServer { request -> if (request.method == "GET") FakeResponse(500) else FakeResponse(204, body = "") }
        val failure = runCatching { client(server).download() }
        assertEquals(listOf("GET /Users/user-1/Items/film-1"), server.calls(), "no download asked")
        assertTrue(failure.isFailure)
    }

    @Test
    fun aRefusedDownloadThrowsWithoutPolling() = runTest {
        val server = JellyfinTestServer { request ->
            if (request.method == "POST") FakeResponse(500) else item("film-1", listOf(english))
        }
        val failure = runCatching { client(server).download() }
        assertEquals(listOf("GET /Users/user-1/Items/film-1", "POST /Items/film-1/RemoteSearch/Subtitles/os-1"), server.calls())
        assertTrue(failure.isFailure)
    }

    @Test
    fun aMergedAlternateVersionGetsTheFileAndThePlayingItemRowIsReadAgainBeforeTheSwitch() = runTest {
        val french = stream(0, "/m/Film.alt.fr.srt", "fre")
        val server = downloadServer(listOf(english), listOf(french, stream(1, "/m/Film.en.srt", "eng")), id = "alt-2")
        val alt = server.handler
        var playingReads = 0
        // The playing item lists the alternate's source too, as the server lists merged versions.
        val playingRow = """{"Id":"film-1","Type":"Movie","MediaSources":[{"Id":"film-1","MediaStreams":[]},{"Id":"alt-2","MediaStreams":[$french]}]}"""
        server.handler = { request -> if (request.path == "/Users/user-1/Items/film-1") (if (playingReads++ == 0) FakeResponse(500) else FakeResponse(body = playingRow)) else alt(request) }
        val atSwitch = mutableListOf<List<String>>()
        val outcome = client(server).downloadFoundSubtitle(video(mediaSourceId = "alt-2"), found(), { true }) { atSwitch += server.calls(); SourceSwitchOutcome.APPLIED }
        assertEquals(SubtitleDownloadOutcome.APPLIED, outcome)
        val alt2 = "GET /Users/user-1/Items/alt-2"
        val playing = "GET /Users/user-1/Items/film-1"
        assertEquals(
            listOf(listOf(alt2, "POST /Items/alt-2/RemoteSearch/Subtitles/os-1", alt2, playing, alt2, playing)),
            atSwitch,
            "the row playback reloads from is read again before the switch, a failed read retried",
        )
        assertTrue("Film.alt.fr.srt" in server.store.get("machine-1/user-1", "/Users/user-1/Items/film-1").toString(), "and cached with the new file")
    }

    @Test
    fun playbackMovingOnEndsTheWaitUnapplied() = runTest {
        val server = downloadServer(listOf(english), listOf(stream(0, "/m/Film.fr.srt", "fre"), stream(1, "/m/Film.en.srt", "eng")))
        val switched = mutableListOf<Int>()
        assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, client(server).download(isCurrent = { testScheduler.currentTime == 0L }, switched = switched))
        assertEquals(emptyList(), switched)
        assertTrue("POST /Items/film-1/RemoteSearch/Subtitles/os-1" in server.calls())
    }
}
