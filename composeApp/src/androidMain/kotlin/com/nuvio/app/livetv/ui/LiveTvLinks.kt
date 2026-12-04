package com.nuvio.app.livetv.ui

import android.content.Context
import android.net.Uri
import com.nuvio.app.features.livetv.LiveTvPlayRequest
import com.nuvio.app.livetv.LiveTv
import com.nuvio.app.livetv.data.CatchupUrlBuilder
import com.nuvio.app.livetv.model.LiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Links from other apps (a launcher's own TV guide, for example) that open a Live TV channel:
 *
 *   nuvio://livetv/channel?stream=<Xtream stream id>&name=<channel name>
 *       plays the channel live.
 *   nuvio://livetv/channel?stream=..&name=..&start=<unix seconds>&end=<unix seconds>
 *       replays that programme from the channel's archive (catch-up), when the channel has one.
 *
 * The stream id is matched against the channel links (".../<id>.ts"); the name is the fallback, and
 * for a replay another copy of the same channel that does have an archive is used if needed.
 */
object LiveTvLinks {
    private val XTREAM_LINK = Regex("""/(?:live/)?[^/]+/[^/]+/\d+(\.[a-z0-9]+)?(\?.*)?$""", RegexOption.IGNORE_CASE)

    private fun streamIdOf(url: String): String? =
        Regex("""/(\d+)(?:\.[a-z0-9]+)?(?:\?.*)?$""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)

    private fun plain(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("""^[a-z0-9]{1,4}\s*[|:-]\s*"""), "").replace(Regex("""[^a-z0-9]"""), "")

    suspend fun resolve(context: Context, url: String): LiveTvPlayRequest? {
        val uri = Uri.parse(url)
        if (uri.pathSegments.firstOrNull() != "channel") return null
        val stream = uri.getQueryParameter("stream")?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val name = uri.getQueryParameter("name")?.trim().orEmpty()
        val startMs = uri.getQueryParameter("start")?.toLongOrNull()?.times(1000)
        val endMs = uri.getQueryParameter("end")?.toLongOrNull()?.times(1000)
        if (stream == null && name.isEmpty()) return null

        val live = LiveTv.get(context)
        live.repository.ensureLoaded()
        // A cold start: give the channel list a moment to load.
        val channels = withTimeoutOrNull(20_000) { live.repository.channels.first { it.isNotEmpty() } } ?: return null

        val byStream = if (stream != null) channels.filter { streamIdOf(it.url) == stream } else emptyList()
        val wanted = plain(name)
        val byName = if (wanted.isEmpty()) emptyList() else channels.filter { plain(it.name) == wanted }
        val candidates = (byStream + byName).distinctBy { it.key }
        if (candidates.isEmpty()) return null
        val now = System.currentTimeMillis()

        if (startMs != null && startMs < now) {
            val stop = (endMs ?: (startMs + 60 * 60_000L)).coerceAtLeast(startMs + 60_000L)
            for (ch in candidates) catchupRequest(live, ch, startMs, stop, now)?.let { return it }
        }
        val ch = candidates.first()
        return liveTvRequest(ch, live.repository.programs.value[ch.key], now)
    }

    /** The replay of [startMs]..[stopMs] on [channel], or null when it has no archive for that time. */
    private suspend fun catchupRequest(live: LiveTv, channel: LiveChannel, startMs: Long, stopMs: Long, now: Long): LiveTvPlayRequest? {
        val catchup = channel.catchup ?: return null
        if (!CatchupUrlBuilder.isAvailable(catchup, startMs, now)) return null
        val settings = live.prefs.currentSettings()
        val playlist = live.prefs.currentPlaylists().firstOrNull { it.id == channel.sourceId }
        var zone = playlist?.serverTimezone?.takeIf { it.isNotBlank() }
        if (zone == null && XTREAM_LINK.containsMatchIn(channel.url)) {
            zone = withTimeoutOrNull(4_000) { live.repository.learnServerZone(channel) }
        }
        // As in the guide: its time shift taken back off, the catch-up shift added.
        val shift = settings.epgOffsetMinutes * 60_000L - settings.catchupShiftMinutes * 60_000L
        val windowStop = maxOf(stopMs, minOf(now - 30_000, stopMs + 3 * 3_600_000L))
        val noHlsSince = playlist?.catchupNoHlsSince ?: 0L
        val link = CatchupUrlBuilder.build(
            channel.url, catchup, startMs - shift, windowStop - shift, now,
            preferHls = settings.catchupPreferHls && now - noHlsSince > 7 * 24 * 3_600_000L,
            serverTimezone = zone,
        ) ?: return null
        val program = live.repository.programs.value[channel.key]?.firstOrNull { it.startMs <= startMs + 60_000L && it.stopMs > startMs }
        return LiveTvPlayRequest(
            url = link,
            title = listOfNotNull(channel.name, program?.displayTitle()).joinToString(" \u00B7 "),
            poster = channel.logo,
            channelKey = channel.key,
            headers = channel.headers,
            subtitle = program?.displayTitle(),
            catchup = true,
        )
    }
}
