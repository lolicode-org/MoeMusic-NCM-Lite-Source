package org.lolicode.moemusic.ncmlite

import kotlinx.coroutines.runBlocking
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceFormatException
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.model.SearchQuery
import org.lolicode.moemusic.api.model.TrackInfo
import org.lolicode.moemusic.api.model.toArtistInfos
import org.lolicode.ncmapilitekt.NeteaseClient
import org.lolicode.ncmapilitekt.api.NeteaseUrlResult
import org.lolicode.ncmapilitekt.model.Album
import org.lolicode.ncmapilitekt.model.ApiResult
import org.lolicode.ncmapilitekt.model.Artist
import org.lolicode.ncmapilitekt.model.DjChannel
import org.lolicode.ncmapilitekt.model.DjProgram
import org.lolicode.ncmapilitekt.model.Playlist
import org.lolicode.ncmapilitekt.model.SearchResult as ApiSearchResult
import org.lolicode.ncmapilitekt.model.Song
import org.lolicode.ncmapilitekt.model.SongLevel
import org.lolicode.ncmapilitekt.model.SongLyric
import org.lolicode.ncmapilitekt.model.SongUrl
import org.lolicode.ncmapilitekt.model.UserInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NCMSourceTest {

    private val source = NCMSource(NeteaseClient())

    @Test
    fun `unsupported non-netease urls pass identifier resolution`() = runBlocking {
        val result = source.resolveIdentifier("https://example.com/song?id=1", null)

        assertEquals(IdentifierResolutionResult.Pass, result)
    }

    @Test
    fun `extracts netease urls from dirty share text`() {
        val url = extractNeteaseUrl("分享歌曲：广告文案 https://y.music.163.com/m/song?id=123456&userid=789 来自***音乐")

        assertEquals("https://y.music.163.com/m/song?id=123456&userid=789", url)
    }

    @Test
    fun `trims punctuation around extracted netease url`() {
        val url = extractNeteaseUrl("check this (https://music.163.com/song?id=42).")

        assertEquals("https://music.163.com/song?id=42", url)
    }

    @Test
    fun `ignores dirty text without supported netease url`() {
        assertNull(extractNeteaseUrl("share text https://example.com/song?id=1"))
    }

    @Test
    fun `recognizes netease share hosts`() {
        assertTrue(isSupportedNeteaseUrl("https://music.163.com/song?id=1"))
        assertTrue(isSupportedNeteaseUrl("https://y.music.163.com/m/song?id=1"))
        assertTrue(isSupportedNeteaseUrl("https://163cn.tv/abc"))
        assertTrue(isSupportedNeteaseUrl("https://www.163.fm/abc"))
    }

    @Test
    fun `detects direct media urls`() {
        assertTrue(isNeteaseDirectMediaUrl("https://music.163.com/song/media/outer/url?id=123456.mp3"))
        assertEquals(false, isNeteaseDirectMediaUrl("https://music.163.com/song?id=123456"))
    }

    @Test
    fun `invalid track id returns localized getTrackInfo error`() = runBlocking {
        val result = source.getTrackInfo("abc")

        val error = assertIs<UserResult.Error>(result)
        assertEquals(LocalizedText.key("error.moemusic.ncmlite.identifier.invalid_song_id"), error.message)
    }

    @Test
    fun `malformed typed track ids return localized getTrackInfo error`() = runBlocking {
        val songResult = source.getTrackInfo("song:abc")
        val programResult = source.getTrackInfo("dj-program:abc")
        val compositeProgramResult = source.getTrackInfo("dj-program:9988:song:abc")

        assertEquals(
            LocalizedText.key("error.moemusic.ncmlite.identifier.invalid_song_id"),
            assertIs<UserResult.Error>(songResult).message,
        )
        assertEquals(
            LocalizedText.key("error.moemusic.ncmlite.identifier.invalid_song_id"),
            assertIs<UserResult.Error>(programResult).message,
        )
        assertEquals(
            LocalizedText.key("error.moemusic.ncmlite.identifier.invalid_song_id"),
            assertIs<UserResult.Error>(compositeProgramResult).message,
        )
    }

    @Test
    fun `resolve rejects malformed ids before upstream call`() {
        val track = TrackInfo(
            id = "abc",
            title = "Test",
            artists = listOf("Artist").toArtistInfos(),
            durationMs = 1000) {
                sourceId = NCMSource.SOURCE_ID
            }

        val error = kotlin.runCatching {
            runBlocking { source.resolve(track) }
        }.exceptionOrNull()

        val formatError = assertIs<SourceFormatException>(error)
        assertEquals(LocalizedText.key("error.moemusic.source.bad_format"), formatError.userMessage)
    }

    @Test
    fun `ncm track key parser accepts canonical typed ids and legacy song ids`() {
        assertEquals(NCMTrackKey.Song("123"), parseNcmTrackKey("123"))
        assertEquals(NCMTrackKey.Song("123"), parseNcmTrackKey("song:123"))
        assertEquals(NCMTrackKey.DjProgram(programId = "9988", mainSongId = null), parseNcmTrackKey("dj-program:9988"))
        assertEquals(NCMTrackKey.DjProgram(programId = "9988", mainSongId = "123"), parseNcmTrackKey("dj-program:9988:song:123"))
        assertEquals(null, parseNcmTrackKey("song:abc"))
        assertEquals(null, parseNcmTrackKey("dj-program:"))
        assertEquals(null, parseNcmTrackKey("dj-program:9988:song:abc"))
        assertEquals(null, parseNcmTrackKey("dj-program:9988:track:123"))
    }

    @Test
    fun `song conversion uses canonical source local id`() {
        val track = Song(
            id = "123",
            name = "Song",
            duration = 180_000,
            artists = listOf(Artist(id = "456", name = "Artist")),
            album = Album(name = "Album", picUrl = "https://example.com/cover.jpg"),
        ).toNcmTrackInfo()

        assertEquals("song:123", track.id)
        assertEquals("Song", track.title)
        assertEquals(NCMSource.SOURCE_ID, track.sourceId)
        assertEquals("Album", track.album)
    }

    @Test
    fun `dj program conversion uses program id and program metadata`() {
        val track = DjProgram(
            id = "9988",
            name = "Program Title",
            coverUrl = "https://example.com/program.jpg",
            dj = UserInfo(userId = "42", nickname = "Uploader"),
            channel = DjChannel(id = "7", name = "Channel"),
            mainSong = DjProgram.MainSong(
                id = "123",
                name = "Main Song Title",
                duration = 60_000,
                album = Album(name = "Song Album", picUrl = "https://example.com/song.jpg"),
                artists = emptyList(),
            ),
        ).toNcmTrackInfo()

        val resolved = assertIs<TrackInfo>(track)
        assertEquals("dj-program:9988:song:123", resolved.id)
        assertEquals("Program Title", resolved.title)
        assertEquals("Channel", resolved.album)
        assertEquals("https://example.com/program.jpg", resolved.coverUrl)
        assertEquals("Uploader", resolved.artists.single().name)
        assertTrue(resolved.lyricsFetched)
    }

    @Test
    fun `dj program conversion requires main song id`() {
        val missingSong = DjProgram(
            id = "9988",
            name = "Program Title",
            mainSong = null,
        ).toNcmTrackInfo()
        val missingSongId = DjProgram(
            id = "9988",
            name = "Program Title",
            mainSong = DjProgram.MainSong(
                id = null,
                name = "Main Song Title",
                duration = 60_000,
            ),
        ).toNcmTrackInfo()

        assertNull(missingSong)
        assertNull(missingSongId)
    }

    @Test
    fun `classifies NCM rate limit business codes`() {
        with(source) {
            assertTrue(ApiResult.Error.Business(429, "too many").isRateLimit())
            assertTrue(ApiResult.Error.Business(405, "frequent action").isRateLimit())
            assertTrue(ApiResult.Error.Business(-460, "cheating").isRateLimit())
            assertTrue(ApiResult.Error.Business(460, "cheating").isRateLimit())
            assertTrue(ApiResult.Error.Business(-462, "risk").isRateLimit())
            assertTrue(ApiResult.Error.Business(462, "risk").isRateLimit())
            assertFalse(ApiResult.Error.Business(500, "server").isRateLimit())
            assertFalse(ApiResult.Error.Business(403, "auth").isRateLimit())
        }
    }

    @Test
    fun `retries risk control codes plus or minus 460 and 462 once while never retrying 429 or 405`() = runBlocking {
        val track = TrackInfo("song:123", "Test", listOf("A").toArtistInfos(), 60_000L)

        for (code in listOf(-460, 460, -462, 462)) {
            val gateway = FakeGateway()
            val testSource = NCMSource(gateway).apply { riskControlRetryDelayMs = 0L }
            var calls = 0
            gateway.songUrlHandler = { _, _ ->
                calls += 1
                if (calls == 1) {
                    ApiResult.Error.Business(code, "risk-$code")
                } else {
                    ApiResult.Success(listOf(SongUrl(id = "123", url = "https://cdn.example/123.mp3")))
                }
            }
            val recovered = testSource.resolve(track, null)
            assertEquals("https://cdn.example/123.mp3", recovered.playback.url)
            assertEquals(2, calls, "code $code should retry once and recover")

            var persistentCalls = 0
            gateway.songUrlHandler = { _, _ ->
                persistentCalls += 1
                ApiResult.Error.Business(code, "risk-$code")
            }
            val err = assertFailsWith<SourceRateLimitException> {
                testSource.resolve(track, null)
            }
            assertEquals(2, persistentCalls, "persistent code $code must retry at most once (2 total attempts)")
            assertTrue(err.cause?.message.orEmpty().contains("code=$code"), "got: ${err.cause?.message}")
        }

        for (code in listOf(429, 405)) {
            val gateway = FakeGateway()
            val testSource = NCMSource(gateway).apply { riskControlRetryDelayMs = 0L }
            var calls = 0
            gateway.songUrlHandler = { _, _ ->
                calls += 1
                ApiResult.Error.Business(code, "throttle-$code")
            }
            assertFailsWith<SourceRateLimitException> {
                testSource.resolve(track, null)
            }
            assertEquals(1, calls, "frequency throttle code $code must not be retried")
        }
    }

    @Test
    fun `reports supportsAutoplay from configured playlist or addTrackIds`() {
        assertFalse(NCMSource(NeteaseClient(), NCMConfig()).supportsAutoplay)
        assertFalse(NCMSource(NeteaseClient(), NCMConfig(addTrackIds = listOf("", "   ", "abc"))).supportsAutoplay)
        assertTrue(NCMSource(NeteaseClient(), NCMConfig(playlistId = "12345")).supportsAutoplay)
        assertTrue(NCMSource(NeteaseClient(), NCMConfig(addTrackIds = listOf(" 100 "))).supportsAutoplay)
    }

    @Test
    fun `resolve computes playback expiry from expi seconds and ignores invalid values`() = runBlocking {
        val nowMs = 1_700_000_000_000L
        val gateway = FakeGateway()
        val testSource = NCMSource(gateway, clockMs = { nowMs })
        val track = TrackInfo("song:123", "Song", emptyList(), 180_000L) { sourceId = NCMSource.SOURCE_ID }

        gateway.songUrlHandler = { _, _ ->
            ApiResult.Success(listOf(SongUrl(id = "123", url = "https://cdn.example/123.mp3", expi = 1200L)))
        }
        assertEquals(nowMs + 1_200_000L, testSource.resolve(track).playback.expiresAtEpochMs)

        gateway.songUrlHandler = { _, _ ->
            ApiResult.Success(listOf(SongUrl(id = "123", url = "https://cdn.example/123.mp3", expi = 0L)))
        }
        assertNull(testSource.resolve(track).playback.expiresAtEpochMs)

        gateway.songUrlHandler = { _, _ ->
            ApiResult.Success(listOf(SongUrl(id = "123", url = "https://cdn.example/123.mp3", expi = Long.MAX_VALUE)))
        }
        assertNull(testSource.resolve(track).playback.expiresAtEpochMs)
    }

    @Test
    fun `getTrackInfo degrades gracefully without retrying on lyric failures including rate limits`() = runBlocking {
        val gateway = FakeGateway()
        gateway.songDetailHandler = { ids -> ApiResult.Success(ids.map { Song(id = it, name = "Song $it", duration = 120_000L) }) }
        val testSource = NCMSource(gateway)

        var lyricCalls = 0
        gateway.songLyricHandler = {
            lyricCalls += 1
            ApiResult.Error.Business(-460, "cheating")
        }
        val rateLimited = assertIs<UserResult.Success<TrackInfo?>>(testSource.getTrackInfo("song:123"))
        assertEquals("song:123", rateLimited.value?.id)
        assertNull(rateLimited.value?.lyricLrc)
        assertTrue(rateLimited.value?.lyricsFetched == true)
        assertEquals(1, lyricCalls, "optional lyric fetch must not retry on -460 risk control")

        lyricCalls = 0
        gateway.songLyricHandler = {
            lyricCalls += 1
            ApiResult.Error.Business(503, "service unavailable")
        }
        val transient = assertIs<UserResult.Success<TrackInfo?>>(testSource.getTrackInfo("song:123"))
        assertEquals("song:123", transient.value?.id)
        assertNull(transient.value?.lyricLrc)
        assertTrue(transient.value?.lyricsFetched == true)
        assertEquals(1, lyricCalls, "optional lyric fetch must not retry on transient 5xx")

        gateway.songLyricHandler = { ApiResult.Error.Business(404, "not found") }
        val fallback = assertIs<UserResult.Success<TrackInfo?>>(testSource.getTrackInfo("song:123"))
        assertEquals("song:123", fallback.value?.id)
        assertNull(fallback.value?.lyricLrc)
        assertTrue(fallback.value?.lyricsFetched == true)
    }

    @Test
    fun `applyOverrides filters blank addTrackIds before calling song detail`() = runBlocking {
        val seenIds = mutableListOf<List<String>>()
        val gateway = FakeGateway()
        gateway.songDetailHandler = { ids ->
            seenIds += ids
            ApiResult.Success(ids.map { Song(id = it, name = "Song $it", duration = 120_000L) })
        }
        val blankOnly = NCMSource(gateway, NCMConfig(addTrackIds = listOf("", "  ", "bad")))
        assertTrue(blankOnly.getAutoplayTracks().isEmpty())
        assertTrue(seenIds.isEmpty())

        val mixed = NCMSource(gateway, NCMConfig(addTrackIds = listOf("", " 456 ", "invalid")))
        val tracks = mixed.getAutoplayTracks()
        assertEquals(listOf(listOf("456")), seenIds)
        assertEquals(listOf("song:456"), tracks.map { it.id })
    }

    @Test
    fun `resolveIdentifier returns Blocked rate_limit for PlaylistResult and DjChannelResult`() = runBlocking {
        val gateway = FakeGateway()
        val testSource = NCMSource(gateway).apply { riskControlRetryDelayMs = 0L }

        gateway.resolveUrlHandler = {
            ApiResult.Success(
                NeteaseUrlResult.PlaylistResult(
                    Playlist(id = "99", trackIds = listOf(Playlist.TrackIdItem(id = "101")))
                )
            )
        }
        gateway.songDetailHandler = { ApiResult.Error.Business(429, "too many") }
        val playlistRes = assertIs<IdentifierResolutionResult.Blocked>(
            testSource.resolveIdentifier("https://music.163.com/playlist?id=99", null)
        )
        assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), playlistRes.message)

        gateway.resolveUrlHandler = {
            ApiResult.Success(
                NeteaseUrlResult.DjChannelResult(DjChannel(id = "88", name = "Radio", programCount = 1))
            )
        }
        gateway.djChannelProgramsHandler = { _, _, _ -> ApiResult.Error.Business(-462, "risk") }
        val channelRes = assertIs<IdentifierResolutionResult.Blocked>(
            testSource.resolveIdentifier("https://music.163.com/djradio?id=88", null)
        )
        assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), channelRes.message)

        gateway.searchSongsHandler = { _, _, _ -> ApiResult.Error.Business(405, "frequent action") }
        val searchRes = assertIs<UserResult.Error>(testSource.search(SearchQuery("test"), null))
        assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), searchRes.message)

        gateway.songUrlHandler = { _, _ -> ApiResult.Error.Business(-460, "cheating") }
        val resolveErr = assertFailsWith<SourceRateLimitException> {
            testSource.resolve(TrackInfo("song:123", "Test", listOf("A").toArtistInfos(), 60_000L), null)
        }
        val causeMsg = resolveErr.cause?.message.orEmpty()
        assertTrue(causeMsg.contains("-460") && causeMsg.contains("cheating"), "expected diagnostic cause, got: $causeMsg")
    }

    private class FakeGateway : NCMGateway {
        var resolveUrlHandler: suspend (String) -> ApiResult<NeteaseUrlResult> = { url ->
            ApiResult.Success(NeteaseUrlResult.Unknown(url))
        }
        var searchSongsHandler: suspend (String, Int, Int) -> ApiResult<ApiSearchResult<Song>> = { _, _, _ ->
            ApiResult.Success(ApiSearchResult(emptyList(), 0))
        }
        var songUrlHandler: suspend (List<String>, SongLevel) -> ApiResult<List<SongUrl>> = { _, _ ->
            ApiResult.Success(emptyList())
        }
        var songDetailHandler: suspend (List<String>) -> ApiResult<List<Song>> = {
            ApiResult.Success(emptyList())
        }
        var djProgramDetailHandler: suspend (String) -> ApiResult<DjProgram?> = {
            ApiResult.Success(null)
        }
        var songLyricHandler: suspend (String) -> ApiResult<SongLyric> = {
            ApiResult.Success(SongLyric())
        }
        var playlistTracksHandler: suspend (String) -> ApiResult<Playlist> = {
            ApiResult.Success(Playlist())
        }
        var djChannelProgramsHandler: suspend (String, Int, Int) -> ApiResult<List<DjProgram>> = { _, _, _ ->
            ApiResult.Success(emptyList())
        }

        override suspend fun resolveNeteaseUrl(url: String) = resolveUrlHandler(url)
        override suspend fun searchSongs(query: String, limit: Int, offset: Int) = searchSongsHandler(query, limit, offset)
        override suspend fun getSongUrl(ids: List<String>, level: SongLevel) = songUrlHandler(ids, level)
        override suspend fun getSongDetail(ids: List<String>) = songDetailHandler(ids)
        override suspend fun getDjProgramDetail(programId: String) = djProgramDetailHandler(programId)
        override suspend fun getSongLyric(songId: String) = songLyricHandler(songId)
        override suspend fun getPlaylistTracks(playlistId: String) = playlistTracksHandler(playlistId)
        override suspend fun getDjChannelPrograms(channelId: String, limit: Int, offset: Int) =
            djChannelProgramsHandler(channelId, limit, offset)
    }
}

class NCMPluginConfigTest {

    @Test
    fun `playlist validator allows blank value to disable autoplay`() {
        val entry = NCMPlugin.configSpec.entries.single { it.key == "playlist_id" }

        val message = entry.validate(NCMConfig(), "")

        assertEquals(null, message)
    }

    @Test
    fun `playlist validator returns localized key for non numeric values`() {
        val entry = NCMPlugin.configSpec.entries.single { it.key == "playlist_id" }

        val message = entry.validate(NCMConfig(), "abc")

        assertEquals(LocalizedText.key("config.moemusic.ncmlite.source.validation.playlist_numeric"), message)
    }

    @Test
    fun `track id validator names the offending config field`() {
        val entry = NCMPlugin.configSpec.entries.single { it.key == "add_track_ids" }

        val message = entry.validate(NCMConfig(), listOf("12a"))

        assertEquals(
            LocalizedText.key(
                "config.moemusic.ncmlite.source.validation.track_ids_numeric",
                LocalizedText.key("config.moemusic.ncmlite.source.add_track_ids"),
            ),
            message,
        )
    }
}
