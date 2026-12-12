package org.lolicode.moemusic.ncmlite

import kotlinx.coroutines.delay
import org.lolicode.moemusic.api.*
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.api.model.SearchResult
import org.lolicode.ncmapilitekt.NeteaseClient
import org.lolicode.ncmapilitekt.api.*
import org.lolicode.ncmapilitekt.model.*
import org.lolicode.ncmapilitekt.model.SearchResult as ApiSearchResult
import org.slf4j.LoggerFactory
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import javax.net.ssl.SSLException
import kotlin.time.Duration.Companion.milliseconds

internal sealed interface NCMTrackKey {
    data class Song(val songId: String) : NCMTrackKey
    data class DjProgram(val programId: String, val mainSongId: String?) : NCMTrackKey
}

private const val SONG_TRACK_PREFIX = "song:"
private const val SONG_TRACK_KIND = "song"
private const val DJ_PROGRAM_TRACK_PREFIX = "dj-program:"
private val HTTP_URL_PATTERN = Regex(
    """https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""",
    RegexOption.IGNORE_CASE,
)
private val NETEASE_HOSTS = setOf("music.163.com", "y.music.163.com", "163cn.tv", "163.fm")

internal fun parseNcmNumericId(identifier: String): String? =
    identifier.takeIf { it.isNotBlank() && it.all(Char::isDigit) }

internal fun ncmSongTrackId(songId: String): String = "$SONG_TRACK_PREFIX$songId"

internal fun ncmDjProgramTrackId(programId: String, mainSongId: String): String =
    "$DJ_PROGRAM_TRACK_PREFIX$programId:$SONG_TRACK_PREFIX$mainSongId"

internal fun parseNcmTrackKey(identifier: String): NCMTrackKey? {
    val input = identifier.trim()
    parseNcmNumericId(input)?.let { return NCMTrackKey.Song(it) }

    if (input.startsWith(SONG_TRACK_PREFIX)) {
        return parseNcmNumericId(input.removePrefix(SONG_TRACK_PREFIX))?.let(NCMTrackKey::Song)
    }

    if (input.startsWith(DJ_PROGRAM_TRACK_PREFIX)) {
        val suffix = input.removePrefix(DJ_PROGRAM_TRACK_PREFIX)
        val parts = suffix.split(":")
        return when (parts.size) {
            1 -> parseNcmNumericId(parts[0])
                ?.let { NCMTrackKey.DjProgram(programId = it, mainSongId = null) }
            3 if parts[1] == SONG_TRACK_KIND -> {
                val programId = parseNcmNumericId(parts[0]) ?: return null
                val mainSongId = parseNcmNumericId(parts[2]) ?: return null
                NCMTrackKey.DjProgram(programId = programId, mainSongId = mainSongId)
            }
            else -> null
        }
    }

    return null
}

internal fun extractNeteaseUrl(identifier: String): String? =
    HTTP_URL_PATTERN.findAll(identifier)
        .map { it.value.trimEnd(*URL_TRAILING_PUNCTUATION) }
        .firstOrNull(::isSupportedNeteaseUrl)

internal fun isSupportedNeteaseUrl(identifier: String): Boolean {
    val uri = runCatching { URI(identifier) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.lowercase()?.removePrefix("www.") ?: return false
    return host in NETEASE_HOSTS
}

internal fun isNeteaseDirectMediaUrl(identifier: String): Boolean {
    val uri = runCatching { URI(identifier) }.getOrNull() ?: return false
    return isSupportedNeteaseUrl(identifier) && uri.path.orEmpty().endsWith("/song/media/outer/url")
}

private val URL_TRAILING_PUNCTUATION = charArrayOf(
    '.', ',', ';', ':', '!', '?',
    ')', ']', '}',
    '\'', '"',
)

private fun unavailableReason(removed: Boolean, regionBlocked: Boolean, vipRequired: Boolean): LocalizedText? = when {
    removed -> LocalizedText.key("error.moemusic.ncmlite.track.removed")
    regionBlocked -> LocalizedText.key("error.moemusic.ncmlite.track.region_blocked")
    vipRequired -> LocalizedText.key("error.moemusic.ncmlite.track.vip_only")
    else -> null
}

private fun Artist.toNcmArtistInfo(): ArtistInfo? {
    val displayName = name?.takeIf(String::isNotBlank)
    val effectiveId = id?.takeIf(String::isNotBlank) ?: displayName ?: return null
    return ArtistInfo(
        id = effectiveId,
        name = displayName ?: effectiveId,
    )
}

private fun List<Artist>?.toNcmArtistInfos(): List<ArtistInfo> =
    this?.mapNotNull { artist -> artist.toNcmArtistInfo() } ?: emptyList()

private fun UserInfo.toNcmArtistInfo(): ArtistInfo? {
    val displayName = nickname?.takeIf(String::isNotBlank)
    val effectiveId = userId?.takeIf(String::isNotBlank) ?: displayName ?: return null
    return ArtistInfo(
        id = effectiveId,
        name = displayName ?: effectiveId,
    )
}

internal fun Song.toNcmTrackInfo(): TrackInfo {
    val songId = parseNcmNumericId(id.orEmpty()).orEmpty()
    return TrackInfo(
        id = songId.takeIf(String::isNotBlank)?.let(::ncmSongTrackId).orEmpty(),
        title = name.orEmpty(),
        artists = artists.toNcmArtistInfos(),
        durationMs = duration) {
            coverUrl = this@toNcmTrackInfo.album?.picUrl?.takeIf(String::isNotBlank)
            sourceId = NCMSource.SOURCE_ID
            album = this@toNcmTrackInfo.album?.name?.takeIf(String::isNotBlank)
            unavailableReason = unavailableReason(
                removed = (privilege?.st ?: 0) < 0,
                regionBlocked = privilege?.toast == true,
                vipRequired = (privilege?.fee ?: 0) !in setOf(0, 8) && (privilege?.payed ?: 0) == 0,
            )
        }
}

internal fun DjProgram.toNcmTrackInfo(): TrackInfo? {
    val programId = parseNcmNumericId(id.orEmpty()) ?: return null
    val song = mainSong ?: return null
    val mainSongId = parseNcmNumericId(song.id.orEmpty()) ?: return null
    return TrackInfo(
        id = ncmDjProgramTrackId(programId, mainSongId),
        title = name?.takeIf(String::isNotBlank) ?: song.name.orEmpty(),
        artists = song.artists.toNcmArtistInfos().ifEmpty {
            dj?.toNcmArtistInfo()?.let(::listOf) ?: emptyList()
        },
        durationMs = song.duration.takeIf { it > 0 } ?: duration) {
            coverUrl = this@toNcmTrackInfo.coverUrl?.takeIf(String::isNotBlank)
                ?: this@toNcmTrackInfo.picUrl?.takeIf(String::isNotBlank)
                        ?: song.album?.picUrl?.takeIf(String::isNotBlank)
                        ?: channel?.coverUrl?.takeIf(String::isNotBlank)
            sourceId = NCMSource.SOURCE_ID
            album = this@toNcmTrackInfo.channel?.name?.takeIf(String::isNotBlank) ?: song.album?.name?.takeIf(String::isNotBlank)
            lyricsFetched = true
        }
}

internal fun TrackInfo.toNcmSelectionEntry(): SelectionEntry = SelectionEntry(
    selectionId = id,
    title = title,
    artists = artists,
    durationMs = durationMs) {
        sourceId = this@toNcmSelectionEntry.sourceId
        album = this@toNcmSelectionEntry.album
        unavailableReason = this@toNcmSelectionEntry.unavailableReason
        kind = SelectionEntryKind.TRACK
    }

private fun TrackInfo.ncmSongIdOrNull(): String? =
    (parseNcmTrackKey(id) as? NCMTrackKey.Song)?.songId

private fun TrackInfo.hasUsableNcmMetadata(): Boolean =
    id.isNotBlank() && title.isNotBlank()

internal interface NCMGateway {
    suspend fun resolveNeteaseUrl(url: String): ApiResult<NeteaseUrlResult>
    suspend fun searchSongs(query: String, limit: Int, offset: Int): ApiResult<ApiSearchResult<Song>>
    suspend fun getSongUrl(ids: List<String>, level: SongLevel): ApiResult<List<SongUrl>>
    suspend fun getSongDetail(ids: List<String>): ApiResult<List<Song>>
    suspend fun getDjProgramDetail(programId: String): ApiResult<DjProgram?>
    suspend fun getSongLyric(songId: String): ApiResult<SongLyric>
    suspend fun getPlaylistTracks(playlistId: String): ApiResult<Playlist>
    suspend fun getDjChannelPrograms(channelId: String, limit: Int, offset: Int): ApiResult<List<DjProgram>>
}

private class ClientNCMGateway(private val client: NeteaseClient) : NCMGateway {
    override suspend fun resolveNeteaseUrl(url: String): ApiResult<NeteaseUrlResult> =
        client.resolveNeteaseUrl(url)

    override suspend fun searchSongs(query: String, limit: Int, offset: Int): ApiResult<ApiSearchResult<Song>> =
        client.searchSongs(query, limit = limit, offset = offset)

    override suspend fun getSongUrl(ids: List<String>, level: SongLevel): ApiResult<List<SongUrl>> =
        client.getSongUrl(ids, level)

    override suspend fun getSongDetail(ids: List<String>): ApiResult<List<Song>> =
        client.getSongDetail(ids)

    override suspend fun getDjProgramDetail(programId: String): ApiResult<DjProgram?> =
        client.getDjProgramDetail(programId)

    override suspend fun getSongLyric(songId: String): ApiResult<SongLyric> =
        client.getSongLyric(songId)

    override suspend fun getPlaylistTracks(playlistId: String): ApiResult<Playlist> =
        client.getPlaylistTracks(playlistId)

    override suspend fun getDjChannelPrograms(channelId: String, limit: Int, offset: Int): ApiResult<List<DjProgram>> =
        client.getDjChannelPrograms(channelId, limit = limit, offset = offset)
}

/**
 * MoeMusic [org.lolicode.moemusic.api.MusicSource] implementation for NCM.
 */
class NCMSource internal constructor(
    gateway: NCMGateway,
    config: NCMConfig = NCMConfig(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) : IdentifierResolvableMusicSource, SearchableMusicSource {

    constructor(client: NeteaseClient, config: NCMConfig = NCMConfig()) : this(ClientNCMGateway(client), config)

    private data class RuntimeState(
        val gateway: NCMGateway,
        val config: NCMConfig,
    )

    @Volatile
    private var state: RuntimeState = RuntimeState(gateway, config)

    @Volatile
    internal var riskControlRetryDelayMs: Long = RISK_CONTROL_RETRY_DELAY_MS

    companion object {
        const val SOURCE_ID = "ncmlite"
        private const val SEARCH_LIMIT = 20
        private const val SONG_DETAIL_BATCH_SIZE = 500
        private const val UPSTREAM_RETRY_ATTEMPTS = 3
        private const val UPSTREAM_RETRY_DELAY_MS = 250L
        private const val RISK_CONTROL_RETRY_DELAY_MS = 500L
        // ±460/±462: sporadic Netease anti-bot / risk control; retried once inside the plugin before surfacing.
        private val RISK_CONTROL_CODES = setOf(-460, 460, -462, 462)
        // 429: HTTP Too Many Requests; 405: Netease frequent-action throttle; ±460/±462: anti-bot / risk control
        private val RATE_LIMIT_CODES = setOf(429, 405) + RISK_CONTROL_CODES
        private val AUTH_ERROR_CODES = setOf(301, 302, 401, 403)
        private val logger = LoggerFactory.getLogger(NCMSource::class.java)

        private fun invalidSongIdMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.invalid_song_id")

        private fun programMissingSongMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.program_missing_song")

        private fun playlistEmptyMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.playlist_empty")

        private fun albumEmptyMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.album_empty")

        private fun channelEmptyMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.channel_empty")

        private fun unsupportedLinkMessage(): LocalizedText =
            LocalizedText.key("error.moemusic.ncmlite.identifier.unsupported_link")
    }

    override val id: String = SOURCE_ID
    override val displayName: LocalizedText = LocalizedText.key("source.moemusic.ncmlite")
    override val supportsAutoplay: Boolean
        get() {
            val cfg = state.config
            return cfg.playlistId.isNotBlank() || cfg.addTrackIds.any { parseNcmNumericId(it.trim()) != null }
        }

    fun update(client: NeteaseClient, config: NCMConfig) {
        state = RuntimeState(ClientNCMGateway(client), config)
    }

    override suspend fun resolveIdentifier(identifier: String, submitter: MoeMusicUser?): IdentifierResolutionResult {
        val input = identifier.trim()
        val currentState = state
        val gateway = currentState.gateway

        parseNcmNumericId(input)?.let { songId ->
            return when (val result = fetchTrackInfoBySongId(gateway, songId)) {
                is UserResult.Success -> result.value
                    ?.takeIf(TrackInfo::hasUsableNcmMetadata)
                    ?.let(IdentifierResolutionResult::Resolved)
                    ?: IdentifierResolutionResult.Pass
                is UserResult.Error -> IdentifierResolutionResult.Pass
            }
        }

        parseNcmTrackKey(input)?.let { key ->
            return when (val result = fetchTrackInfoByKey(gateway, key)) {
                is UserResult.Success -> result.value?.let(IdentifierResolutionResult::Resolved)
                    ?: IdentifierResolutionResult.Blocked(
                        LocalizedText.key(
                            "error.moemusic.ncmlite.identifier.track_not_found",
                            when (key) {
                                is NCMTrackKey.Song -> key.songId
                                is NCMTrackKey.DjProgram -> key.programId
                            },
                        )
                    )
                is UserResult.Error -> IdentifierResolutionResult.Blocked(result.message)
            }
        }

        val url = extractNeteaseUrl(input) ?: return IdentifierResolutionResult.Pass
        val directMediaUrl = isNeteaseDirectMediaUrl(url)

        return when (val result = callUpstream("resolve identifier", gateway::resolveNeteaseUrl, url)) {
            is ApiResult.Success -> when (val resolved = result.data) {
                is NeteaseUrlResult.SongResult -> {
                    val track = resolved.song.toNcmTrackInfo()
                    if (track.id.isBlank()) {
                        if (directMediaUrl) {
                            IdentifierResolutionResult.Pass
                        } else {
                            IdentifierResolutionResult.Blocked(invalidSongIdMessage())
                        }
                    } else if (directMediaUrl && !track.hasUsableNcmMetadata()) {
                        IdentifierResolutionResult.Pass
                    } else {
                        IdentifierResolutionResult.Resolved(track)
                    }
                }
                is NeteaseUrlResult.DjProgramResult -> {
                    resolved.program.toNcmTrackInfo()?.let(IdentifierResolutionResult::Resolved)
                        ?: IdentifierResolutionResult.Blocked(programMissingSongMessage())
                }
                is NeteaseUrlResult.PlaylistResult -> {
                    val trackIds = resolved.playlist.trackIds?.mapNotNull { it.id } ?: emptyList()
                    val entries = try {
                        fetchSongsByIds(currentState, trackIds)
                            .map { it.toNcmSelectionEntry() }
                    } catch (e: SourceRateLimitException) {
                        logger.warn("NCM resolveIdentifier(playlist) rate-limited: {}", e.cause?.message ?: e.message)
                        return IdentifierResolutionResult.Blocked(LocalizedText.key("error.moemusic.source.rate_limit"))
                    }
                    if (entries.isEmpty()) {
                        IdentifierResolutionResult.Blocked(playlistEmptyMessage())
                    } else {
                        IdentifierResolutionResult.Choices(entries)
                    }
                }
                is NeteaseUrlResult.AlbumResult -> {
                    val entries = resolved.songs
                        .map { it.toNcmTrackInfo() }
                        .filter { it.id.isNotBlank() }
                        .map { it.toNcmSelectionEntry() }
                    if (entries.isEmpty()) {
                        IdentifierResolutionResult.Blocked(albumEmptyMessage())
                    } else {
                        IdentifierResolutionResult.Choices(entries)
                    }
                }
                is NeteaseUrlResult.DjChannelResult -> {
                    val entries = try {
                        fetchChannelPrograms(currentState, resolved.channel)
                            .mapNotNull { it.toNcmTrackInfo() }
                            .map { it.toNcmSelectionEntry() }
                    } catch (e: SourceRateLimitException) {
                        logger.warn("NCM resolveIdentifier(djChannel) rate-limited: {}", e.cause?.message ?: e.message)
                        return IdentifierResolutionResult.Blocked(LocalizedText.key("error.moemusic.source.rate_limit"))
                    }
                    if (entries.isEmpty()) {
                        IdentifierResolutionResult.Blocked(channelEmptyMessage())
                    } else {
                        IdentifierResolutionResult.Choices(entries)
                    }
                }
                is NeteaseUrlResult.Unknown ->
                    if (directMediaUrl) IdentifierResolutionResult.Pass else IdentifierResolutionResult.Blocked(unsupportedLinkMessage())
            }
            is ApiResult.Error -> {
                logger.warn("{}", formatApiError("resolveIdentifier($url)", result))
                if (directMediaUrl) IdentifierResolutionResult.Pass else IdentifierResolutionResult.Blocked(apiErrorToText(result))
            }
        }
    }

    override suspend fun search(query: SearchQuery, submitter: MoeMusicUser?): UserResult<SearchResult> {
        val gateway = state.gateway
        return when (
            val result = callUpstream(
                action = "search",
                call = { text, limit, offset -> gateway.searchSongs(text, limit = limit, offset = offset) },
                query.query,
                query.limit.takeIf { it > 0 } ?: SEARCH_LIMIT,
                query.offset,
            )
        ) {
            is ApiResult.Success -> UserResult.Success(
                SearchResult(
                    entries = result.data.items.map { it.toNcmTrackInfo().toNcmSelectionEntry() },
                    sourceId = SOURCE_ID,
                    total = result.data.totalCount,
                )
            )
            is ApiResult.Error -> {
                logger.warn("{}", formatApiError("search(query='${query.query}')", result))
                UserResult.Error(apiErrorToText(result))
            }
        }
    }

    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
        val currentState = state
        val gateway = currentState.gateway
        val key = parseNcmTrackKey(track.id) ?: throw SourceFormatException()
        val playbackSongId = resolvePlaybackSongId(gateway, key)
        val result = callUpstream("resolve playback url", gateway::getSongUrl, listOf(playbackSongId), currentState.config.maxSoundQuality)

        return when (result) {
            is ApiResult.Success -> {
                val urlInfo = result.data.firstOrNull()
                    ?: throw SourceException(LocalizedText.key("error.moemusic.ncmlite.bad_response"))
                if (urlInfo.freeTrialInfo != null) {
                    throw TrackUnavailableException(LocalizedText.key("error.moemusic.ncmlite.resolve.vip_required"))
                }
                val url = urlInfo.url
                if (url.isNullOrBlank()) {
                    throw TrackUnavailableException(
                        track.unavailableReason?.let { track.unavailabilityMessage() }
                            ?: LocalizedText.key("error.moemusic.ncmlite.resolve.no_stream_url")
                    )
                }
                val expiresAt = urlInfo.expi?.takeIf { it > 0L }?.let { seconds ->
                    runCatching { Math.addExact(clockMs(), Math.multiplyExact(seconds, 1_000L)) }.getOrNull()
                }
                PlaybackResolution(PlaybackResource(url) {
                    expiresAtEpochMs = expiresAt
                }) {
                    urlInfo.gain.takeIf { it != null && it != 0.0f }?.also { gain ->
                        trackPatch = ResolvedTrackPatch {
                            loudness = LoudnessInfo {
                                integratedLufs = -18.0 - (gain.toDouble())
                                urlInfo.peak.takeIf { it != null && it != 0.0f }?.also {
                                    peak = PeakInfo(it.toDouble()) {
                                        kind = PeakKind.UNKNOWN
                                    }
                                }
                            }
                        }
                    }
                }
            }
            is ApiResult.Error -> throw apiErrorToException("getSongUrl(songId=$playbackSongId)", result)
        }
    }

    override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
        val gateway = state.gateway
        val key = parseNcmTrackKey(trackId) ?: return UserResult.Error(invalidSongIdMessage())
        return when (val result = fetchTrackInfoByKey(gateway, key)) {
            is UserResult.Success -> {
                val track = result.value ?: return UserResult.Success(null)
                when (key) {
                    is NCMTrackKey.Song -> enrichLyrics(gateway, key.songId, track)
                    is NCMTrackKey.DjProgram -> UserResult.Success(track)
                }
            }
            is UserResult.Error -> result
        }
    }

    override suspend fun getAutoplayTracks(): List<TrackInfo> {
        val currentState = state
        val base = if (currentState.config.playlistId.isBlank()) emptyList() else fetchFixedPlaylist(currentState)
        return applyOverrides(currentState, base)
    }

    private suspend fun fetchTrackInfoByKey(gateway: NCMGateway, key: NCMTrackKey): UserResult<TrackInfo?> =
        when (key) {
            is NCMTrackKey.Song -> fetchTrackInfoBySongId(gateway, key.songId)
            is NCMTrackKey.DjProgram -> fetchTrackInfoByDjProgramId(gateway, key.programId)
        }

    private suspend fun resolvePlaybackSongId(gateway: NCMGateway, key: NCMTrackKey): String =
        when (key) {
            is NCMTrackKey.Song -> key.songId
            is NCMTrackKey.DjProgram -> key.mainSongId ?: fetchMainSongIdByDjProgramId(gateway, key.programId)
        }

    private suspend fun fetchMainSongIdByDjProgramId(gateway: NCMGateway, programId: String): String =
        when (val result = callUpstream("get dj program detail", gateway::getDjProgramDetail, programId)) {
            is ApiResult.Success -> result.data
                ?.mainSong
                ?.id
                ?.let(::parseNcmNumericId)
                ?: throw TrackUnavailableException(programMissingSongMessage())
            is ApiResult.Error -> throw apiErrorToException("getDjProgramDetail(programId=$programId)", result)
        }

    private suspend fun fetchTrackInfoBySongId(gateway: NCMGateway, songId: String): UserResult<TrackInfo?> =
        when (val result = callUpstream("get song detail", gateway::getSongDetail, listOf(songId))) {
            is ApiResult.Success -> {
                val track = result.data.firstOrNull()?.toNcmTrackInfo()?.takeIf { it.id.isNotBlank() }
                UserResult.Success(track)
            }
            is ApiResult.Error -> {
                logger.warn("{}", formatApiError("getSongDetail(songId=$songId)", result))
                UserResult.Error(apiErrorToText(result))
            }
        }

    private suspend fun fetchTrackInfoByDjProgramId(gateway: NCMGateway, programId: String): UserResult<TrackInfo?> =
        when (val result = callUpstream("get dj program detail", gateway::getDjProgramDetail, programId)) {
            is ApiResult.Success -> result.data
                ?.toNcmTrackInfo()
                ?.let { UserResult.Success(it) }
                ?: UserResult.Success(null)
            is ApiResult.Error -> {
                logger.warn("{}", formatApiError("getDjProgramDetail(programId=$programId)", result))
                UserResult.Error(apiErrorToText(result))
            }
        }

    private suspend fun enrichLyrics(gateway: NCMGateway, songId: String, track: TrackInfo): UserResult<TrackInfo> {
        // Lyrics are optional non-critical data: skip upstream retries so failures (including
        // sporadic -460 risk control or transient network hiccups) degrade immediately without
        // stalling track submission or playback.
        return when (val result = gateway.getSongLyric(songId)) {
            is ApiResult.Success -> UserResult.Success(
                track.copy {
                    lyricLrc = result.data.lrc?.lyric?.takeIf { it.isNotBlank() }
                    secondaryLyricLrc = result.data.tlyric?.lyric?.takeIf { it.isNotBlank() }
                        ?: result.data.romalrc?.lyric?.takeIf { it.isNotBlank() }
                    lyricsFetched = true
                }
            )
            is ApiResult.Error -> {
                logger.warn("{}", formatApiError("getSongLyric(songId=$songId)", result))
                UserResult.Success(track.copy { lyricsFetched = true })
            }
        }
    }

    private suspend fun fetchFixedPlaylist(state: RuntimeState): List<TrackInfo> {
        val config = state.config
        if (config.playlistId.isBlank()) {
            return emptyList()
        }
        val trackIds = when (val result = callUpstream("get playlist tracks", state.gateway::getPlaylistTracks, config.playlistId)) {
            is ApiResult.Success -> result.data.trackIds?.mapNotNull { it.id } ?: emptyList()
            is ApiResult.Error -> {
                if (result.isRateLimit()) throw apiErrorToException("getPlaylistTracks(playlistId=${config.playlistId})", result)
                logger.warn("{}", formatApiError("getPlaylistTracks(playlistId=${config.playlistId})", result))
                return emptyList()
            }
        }
        return fetchSongsByIds(state, trackIds).filter(TrackInfo::isAvailable)
    }

    private suspend fun fetchSongsByIds(state: RuntimeState, ids: List<String>): List<TrackInfo> {
        if (ids.isEmpty()) return emptyList()
        val tracksById = LinkedHashMap<String, TrackInfo>()
        ids.chunked(SONG_DETAIL_BATCH_SIZE).forEach { chunk ->
            when (val result = callUpstream("get song detail batch", state.gateway::getSongDetail, chunk)) {
                is ApiResult.Success -> result.data.forEach { song ->
                    val songId = parseNcmNumericId(song.id.orEmpty()) ?: return@forEach
                    val track = song.toNcmTrackInfo().takeIf { it.id.isNotBlank() } ?: return@forEach
                    tracksById.putIfAbsent(songId, track)
                }
                is ApiResult.Error -> {
                    if (result.isRateLimit()) throw apiErrorToException("getSongDetail(batchSize=${chunk.size})", result)
                    logger.warn("{}", formatApiError("getSongDetail(batchSize=${chunk.size})", result))
                }
            }
        }
        return ids.mapNotNull(tracksById::get)
    }

    private suspend fun fetchChannelPrograms(state: RuntimeState, channel: DjChannel): List<DjProgram> {
        val channelId = parseNcmNumericId(channel.id.orEmpty()) ?: return emptyList()
        val expectedCount = channel.programCount.coerceAtLeast(0)
        val pageSize = 100
        val programs = mutableListOf<DjProgram>()
        var offset = 0

        while (expectedCount == 0 || programs.size < expectedCount) {
            when (val result = callUpstream(
                action = "get dj channel programs",
                call = { id, limit, pageOffset -> state.gateway.getDjChannelPrograms(id, limit = limit, offset = pageOffset) },
                channelId,
                pageSize,
                offset,
            )) {
                is ApiResult.Success -> {
                    val page = result.data
                    if (page.isEmpty()) break
                    programs += page
                    if (page.size < pageSize) break
                    offset += page.size
                }
                is ApiResult.Error -> {
                    if (result.isRateLimit()) throw apiErrorToException("getDjChannelPrograms(channelId=$channelId)", result)
                    logger.warn("{}", formatApiError("getDjChannelPrograms(channelId=$channelId)", result))
                    return emptyList()
                }
            }
        }

        return programs
    }

    private suspend fun applyOverrides(state: RuntimeState, tracks: List<TrackInfo>): List<TrackInfo> {
        val config = state.config
        val removeSet = config.removeTrackIds.mapNotNull { parseNcmNumericId(it.trim()) }.toSet()
        val result = tracks.filterNot { it.ncmSongIdOrNull() in removeSet }.toMutableList()

        val addIds = config.addTrackIds.mapNotNull { parseNcmNumericId(it.trim()) }
        if (addIds.isNotEmpty()) {
            val addTracks = fetchSongsByIds(state, addIds)
            val existingSongIds = result.mapNotNullTo(HashSet()) { it.ncmSongIdOrNull() }
            result.addAll(addTracks.filterNot { it.ncmSongIdOrNull() in existingSongIds })
        }

        return result
    }

    internal fun ApiResult.Error.isRateLimit(): Boolean =
        this is ApiResult.Error.Business && code in RATE_LIMIT_CODES

    private fun apiErrorToText(error: ApiResult.Error): LocalizedText = when (error) {
        is ApiResult.Error.Transport -> when (error.cause) {
            is HttpTimeoutException, is InterruptedIOException -> LocalizedText.key("error.moemusic.source.timeout")
            is UnknownHostException, is ConnectException, is SocketException, is SSLException ->
                LocalizedText.key("error.moemusic.source.network")
            else -> LocalizedText.key("error.moemusic.source.network")
        }
        is ApiResult.Error.Parse -> LocalizedText.key("error.moemusic.ncmlite.bad_response")
        is ApiResult.Error.Business -> when {
            error.code in AUTH_ERROR_CODES -> LocalizedText.key("error.moemusic.source.auth")
            error.isRateLimit() -> LocalizedText.key("error.moemusic.source.rate_limit")
            else -> LocalizedText.key("error.moemusic.ncmlite.request_failed", error.code)
        }
    }

    private class NcmUpstreamException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    private fun formatApiErrorDetail(error: ApiResult.Error): String = when (error) {
        is ApiResult.Error.Business ->
            "business code=${error.code}, message='${error.message}'"
        is ApiResult.Error.Transport ->
            "transport ${error.cause.javaClass.simpleName}: ${error.cause.message ?: error.message}"
        is ApiResult.Error.Parse ->
            "parse error (${error.message})"
    }

    private fun formatApiError(action: String, error: ApiResult.Error): String =
        "NCM $action failed: ${formatApiErrorDetail(error)}"

    private fun apiErrorToException(action: String, error: ApiResult.Error): SourceException {
        val detail = formatApiError(action, error)
        return when (error) {
            is ApiResult.Error.Transport -> when (error.cause) {
                is HttpTimeoutException, is InterruptedIOException -> SourceTimeoutException(NcmUpstreamException(detail, error.cause))
                is UnknownHostException, is ConnectException, is SocketException, is SSLException -> SourceNetworkException(NcmUpstreamException(detail, error.cause))
                else -> SourceNetworkException(NcmUpstreamException(detail, error.cause))
            }
            is ApiResult.Error.Parse -> SourceException(LocalizedText.key("error.moemusic.ncmlite.bad_response"), NcmUpstreamException(detail, error.cause))
            is ApiResult.Error.Business -> when {
                error.code in AUTH_ERROR_CODES -> SourceAuthException(NcmUpstreamException(detail))
                error.isRateLimit() -> SourceRateLimitException(NcmUpstreamException(detail))
                else -> SourceException(LocalizedText.key("error.moemusic.ncmlite.request_failed", error.code), NcmUpstreamException(detail))
            }
        }
    }

    private fun ApiResult.Error.isRiskControl(): Boolean =
        this is ApiResult.Error.Business && code in RISK_CONTROL_CODES

    private fun ApiResult.Error.isRetryable(): Boolean = when (this) {
        is ApiResult.Error.Transport -> when (cause) {
            is HttpTimeoutException, is InterruptedIOException, is UnknownHostException,
            is ConnectException, is SocketException, is SSLException -> true
            else -> false
        }
        is ApiResult.Error.Parse -> false
        is ApiResult.Error.Business -> code in 500..599
    }

    private suspend fun <T> executeUpstream(
        action: String,
        invoke: suspend () -> ApiResult<T>,
    ): ApiResult<T> {
        var transientRetries = 0
        var riskControlRetried = false
        while (true) {
            when (val result = invoke()) {
                is ApiResult.Success -> return result
                is ApiResult.Error -> when {
                    result.isRiskControl() && !riskControlRetried -> {
                        riskControlRetried = true
                        val retryDelayMs = riskControlRetryDelayMs.coerceAtLeast(0L)
                        logger.warn(
                            "NCM {} hit risk control (code={}, message='{}'); retrying once in {}ms",
                            action,
                            result.code,
                            result.message,
                            retryDelayMs,
                        )
                        if (retryDelayMs > 0L) {
                            delay(retryDelayMs.milliseconds)
                        }
                    }

                    result.isRetryable() && transientRetries < UPSTREAM_RETRY_ATTEMPTS - 1 -> {
                        transientRetries += 1
                        logger.warn(
                            "NCM {} transient failure on attempt {}/{}: {}",
                            action,
                            transientRetries,
                            UPSTREAM_RETRY_ATTEMPTS,
                            formatApiErrorDetail(result),
                        )
                        delay((UPSTREAM_RETRY_DELAY_MS * transientRetries).milliseconds)
                    }

                    else -> return result
                }
            }
        }
    }

    private suspend fun <A, T> callUpstream(
        action: String,
        call: suspend (A) -> ApiResult<T>,
        arg: A,
    ): ApiResult<T> = executeUpstream(action) { call(arg) }

    private suspend fun <A, B, T> callUpstream(
        action: String,
        call: suspend (A, B) -> ApiResult<T>,
        arg1: A,
        arg2: B,
    ): ApiResult<T> = executeUpstream(action) { call(arg1, arg2) }

    private suspend fun <A, B, C, T> callUpstream(
        action: String,
        call: suspend (A, B, C) -> ApiResult<T>,
        arg1: A,
        arg2: B,
        arg3: C,
    ): ApiResult<T> = executeUpstream(action) { call(arg1, arg2, arg3) }

}
