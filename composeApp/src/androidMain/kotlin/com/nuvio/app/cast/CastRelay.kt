package com.nuvio.app.cast

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Lets a network receiver play phone-local or header-protected media. It can hand over a DASH manifest copy
 * whose streams point back here, rewrite HLS/DASH references, or proxy a direct/ranged media request while
 * forwarding the provider headers the receiver cannot send itself.
 *
 * It listens on the phone's Wi-Fi address only (not on every network), only while a video is being cast, and
 * only answers for a key made up for that video. It stops when casting ends.
 */
object CastRelay {
    private const val TAG = "NuvioCast"
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    /** DLNA: a live stream that can't be sought, sent as it comes (the flags LG and Samsung TVs expect). */
    internal const val DLNA_TS_FEATURES = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    /** DLNA: a film file that can be sought by byte range. */
    internal const val DLNA_FILE_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private class Session(
        val key: String,
        val manifest: String?,
        val upstream: MutableList<String>,
        val userAgent: String,
        val headers: Map<String, String>,
        val proxyBaseUrl: String,
        val direct: Boolean = false,
        /** Served at /live.ts as one endless MPEG-TS stream, for DLNA TVs (an HLS source is joined segment by segment). */
        val liveTs: Boolean = false,
        /** Segments with 5.1 sound get stereo sound, for Cast receivers that stop on 5.1 (the Shield's). */
        val stereo: StereoAudio? = null,
        /** A film or episode the phone turns into HLS itself (/vod.m3u8, /v.m3u8, /v/N.ts and its subtitles /tT...). */
        val vod: VodRemux? = null,
        /** A film for a DLNA TV: answered with the DLNA headers, and a HEAD with a GET's headers (sources often refuse HEAD). */
        val dlna: Boolean = false,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val pool = Executors.newCachedThreadPool()
    private val http = OkHttpClient.Builder().followRedirects(true).retryOnConnectionFailure(true).build()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var host: String? = null

    private fun ensureServer(address: InetAddress): ServerSocket {
        return server?.takeIf { !it.isClosed && host == address.hostAddress } ?: run {
            server?.close()
            ServerSocket(0, 16, address).also { socket ->
                server = socket
                host = address.hostAddress
                Thread({
                    while (!socket.isClosed) {
                        val client = runCatching { socket.accept() }.getOrNull() ?: break
                        pool.execute { runCatching { handle(client) }.onFailure { Log.w(TAG, "Relay request failed", it) } }
                    }
                }, "cast-relay").apply { isDaemon = true }.start()
            }
        }
    }

    private fun resolveReference(baseUrl: String, reference: String): String = runCatching {
        val base = URI(baseUrl)
        val resolved = base.resolve(reference)
        if (resolved.rawQuery == null && base.rawQuery != null && !reference.contains('?')) {
            resolved.toString() + "?" + base.rawQuery
        } else {
            resolved.toString()
        }
    }.getOrDefault(reference)

    /** The phone's address on the local network, or null when it isn't on one. */
    private fun lanAddress(): InetAddress? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .sortedByDescending { it.name.startsWith("wlan") }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    /**
     * Shares [manifest] for [videoId]; returns the address a Cast device opens it at, or null when there is
     * no local network to share it on.
     */
    @Synchronized
    fun share(videoId: String, manifest: ByteArray, userAgent: String?): String? {
        val address = lanAddress() ?: return null
        val socket = ensureServer(address)
        val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val upstream = ArrayList<String>()
        val proxyBaseUrl = "http://${host}:${socket.localPort}/c/$key"
        val rewritten = castFriendly(manifest) { original ->
            upstream += original
            "$proxyBaseUrl/s/${upstream.size - 1}"
        }
        sessions.clear()
        sessions[key] = Session(
            key = key,
            manifest = rewritten,
            upstream = CopyOnWriteArrayList(upstream),
            userAgent = userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_UA,
            headers = emptyMap(),
            proxyBaseUrl = proxyBaseUrl,
        )
        Log.i(TAG, "Relay ready: ${upstream.size} streams on $host:${socket.localPort}")
        if (upstream.isEmpty()) return null
        return "$proxyBaseUrl/m.mpd"
    }

    /**
     * Shares a phone-local or header-protected HTTP stream with the Cast receiver.
     *
     * With [liveTs] the receiver gets one endless MPEG-TS stream at `/live.ts` instead: DLNA TVs (LG webOS, Samsung)
     * don't play HLS and refuse it ("Resource not found"), so an HLS source is fetched here segment by segment and
     * passed on as plain TS, with the DLNA streaming headers those TVs ask for.
     */
    @Synchronized
    fun shareHttp(
        url: String,
        requestHeaders: Map<String, String>,
        liveTs: Boolean = false,
        stereoAudio: Boolean = false,
        /** Served under this file name (such as film.mkv), for TVs that go by the link's extension; then not rewritten. */
        fileName: String? = null,
        dlna: Boolean = false,
    ): String? {
        val upstreamUrl = runCatching { URI(url) }.getOrNull() ?: return null
        if (upstreamUrl.scheme !in setOf("http", "https") || upstreamUrl.host.isNullOrBlank()) return null
        val address = lanAddress() ?: return null
        val socket = ensureServer(address)
        val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val safeHeaders = requestHeaders.filterKeys { key ->
            key.lowercase() !in setOf("host", "connection", "content-length", "transfer-encoding", "range")
        }
        val proxyBaseUrl = "http://${host}:${socket.localPort}/c/$key"
        releaseSessions()
        sessions[key] = Session(
            key = key,
            manifest = null,
            upstream = CopyOnWriteArrayList(listOf(url)),
            userAgent = safeHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                ?.takeIf { it.isNotBlank() } ?: DEFAULT_UA,
            headers = safeHeaders,
            proxyBaseUrl = proxyBaseUrl,
            direct = fileName == null,
            liveTs = liveTs,
            stereo = if (stereoAudio) StereoAudio() else null,
            dlna = dlna,
        )
        Log.i(TAG, "HTTP relay ready: host=$host:${socket.localPort} headers=${safeHeaders.keys} sourceScheme=${upstreamUrl.scheme} liveTs=$liveTs")
        return when {
            liveTs -> "$proxyBaseUrl/live.ts"
            fileName != null -> "$proxyBaseUrl/s/0/$fileName"
            else -> "$proxyBaseUrl/s/0"
        }
    }

    /**
     * Whether [url] answers with an HLS playlist. Xtream providers usually serve a channel's ".m3u8" beside its ".ts",
     * but not all of them do, and a Cast device that is handed a link that doesn't exist just shows its logo.
     */
    fun isHlsPlaylist(url: String, requestHeaders: Map<String, String>): Boolean = runCatching {
        http.newCall(upstreamRequest(url, userAgentOf(requestHeaders), requestHeaders)).execute().use { response ->
            if (!response.isSuccessful) {
                Log.i(TAG, "HLS check: HTTP ${response.code} for ${url.substringBefore('?').takeLast(40)}")
                return@use false
            }
            val prefix = runCatching { response.body?.source()?.peek()?.readUtf8(7) }.getOrNull().orEmpty()
            prefix == "#EXTM3U" || response.header("Content-Type").orEmpty().contains("mpegurl", true)
        }
    }.getOrElse {
        Log.w(TAG, "HLS check failed: ${it.message}")
        false
    }

    private fun userAgentOf(headers: Map<String, String>): String =
        headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.takeIf { it.isNotBlank() } ?: DEFAULT_UA

    private fun upstreamRequest(url: String, userAgent: String, headers: Map<String, String>): Request =
        Request.Builder().url(url).header("User-Agent", userAgent).apply {
            headers.forEach { (name, value) ->
                if (name.lowercase() !in setOf("user-agent", "host", "connection", "content-length", "transfer-encoding", "range")) {
                    header(name, value)
                }
            }
        }.build()

    /**
     * YouTube's manifest lists every picture and sound format it has (a hundred and more streams, in many codecs
     * and languages). Cast devices all play H.264 picture and AAC sound, so the copy sent to them keeps just
     * those (the picture up to 1080p, and one language of sound), and leaves out the captions. When a video has
     * no H.264 or no AAC, its other formats stay in.
     */
    private fun castFriendly(manifest: ByteArray, rewrite: (String) -> String): String = runCatching {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(java.io.ByteArrayInputStream(manifest))
        val period = doc.getElementsByTagName("Period").item(0) ?: return@runCatching String(manifest, Charsets.UTF_8)
        fun kids(n: org.w3c.dom.Node, name: String) = (0 until n.childNodes.length).map { n.childNodes.item(it) }.filter { it.nodeName == name }
        fun attr(n: org.w3c.dom.Node, a: String) = (n as? org.w3c.dom.Element)?.getAttribute(a).orEmpty()
        fun mime(set: org.w3c.dom.Node, rep: org.w3c.dom.Node) = attr(rep, "mimeType").ifBlank { attr(set, "mimeType") }
        fun codecs(set: org.w3c.dom.Node, rep: org.w3c.dom.Node) = attr(rep, "codecs").ifBlank { attr(set, "codecs") }
        val sets = kids(period, "AdaptationSet")
        val videoSets = sets.filter { s -> kids(s, "Representation").any { mime(s, it).startsWith("video") } }
        val audioSets = sets.filter { s -> kids(s, "Representation").any { mime(s, it).startsWith("audio") } }
        // Anything that isn't picture or sound (captions) goes.
        (sets - videoSets.toSet() - audioSets.toSet()).forEach { period.removeChild(it) }
        // Picture: H.264 up to 1080p.
        val avc = videoSets.flatMap { s -> kids(s, "Representation").map { s to it } }
            .filter { (s, r) -> codecs(s, r).startsWith("avc1") && (attr(r, "height").toIntOrNull() ?: 0) in 1..1080 }
        if (avc.isNotEmpty()) {
            val keep = avc.map { it.second }.toSet()
            videoSets.forEach { s -> kids(s, "Representation").filter { it !in keep }.forEach { s.removeChild(it) } }
        }
        videoSets.filter { kids(it, "Representation").isEmpty() }.forEach { period.removeChild(it) }
        // Sound: AAC, and one language (the first set, which YouTube lists as the original).
        val aac = audioSets.flatMap { s -> kids(s, "Representation").map { s to it } }.filter { (s, r) -> codecs(s, r).startsWith("mp4a") }
        // Which language: YouTube tags each sound track "original", "dubbed", "dubbed-auto" or "descriptive" in its language.
        val candidates = (aac.map { it.first }.distinct().ifEmpty { audioSets })
        fun isMain(set: org.w3c.dom.Node) = kids(set, "Role").any { attr(it, "value") == "main" }
        Log.i(TAG, "Sound tracks in the manifest: " + audioSets.joinToString { "'${attr(it, "lang")}'${if (isMain(it)) "*" else ""}" })
        val chosenSet = candidates.firstOrNull { isMain(it) } ?: candidates.firstOrNull()
        Log.i(TAG, "Sound track chosen: '${chosenSet?.let { attr(it, "lang") }}'")
        audioSets.filter { it != chosenSet }.forEach { period.removeChild(it) }
        if (chosenSet != null && aac.isNotEmpty()) {
            val keep = aac.filter { it.first == chosenSet }.map { it.second }.toSet()
            kids(chosenSet, "Representation").filter { it !in keep }.forEach { chosenSet.removeChild(it) }
        }
        // Every stream's address now points at this phone (read from the tree, so nothing depends on how it's written out).
        val bases = doc.getElementsByTagName("BaseURL")
        for (i in 0 until bases.length) {
            val node = bases.item(i)
            val address = node.textContent.trim()
            if (address.startsWith("http")) node.textContent = rewrite(address)
        }
        val out = java.io.StringWriter()
        javax.xml.transform.TransformerFactory.newInstance().newTransformer().transform(javax.xml.transform.dom.DOMSource(doc), javax.xml.transform.stream.StreamResult(out))
        Log.i(TAG, "Cast manifest: video=${kids(period, "AdaptationSet").sumOf { s -> kids(s, "Representation").count { mime(s, it).startsWith("video") } }} " +
            "audio=${kids(period, "AdaptationSet").sumOf { s -> kids(s, "Representation").count { mime(s, it).startsWith("audio") } }} (from ${sets.sumOf { kids(it, "Representation").size }})")
        out.toString()
    }.getOrElse {
        Log.w(TAG, "Couldn't simplify the manifest: ${it.message}")
        Regex("<BaseURL>(.*?)</BaseURL>").replace(String(manifest, Charsets.UTF_8)) { m -> "<BaseURL>" + rewrite(m.groupValues[1].replace("&amp;", "&")) + "</BaseURL>" }
    }

    /** Casting ended: close the door. */
    @Synchronized
    fun stop() {
        releaseSessions()
        subtitles.clear()
        runCatching { server?.close() }
        server = null
    }

    /** Subtitle files shared with the Cast device: key -> (link, the provider's headers). Kept until casting ends. */
    private val subtitles = ConcurrentHashMap<String, Pair<String, Map<String, String>>>()

    /** Shares a subtitle file as WebVTT (what a Cast device reads); returns its address, or null off Wi-Fi. */
    @Synchronized
    fun shareSubtitle(url: String, requestHeaders: Map<String, String>): String? {
        val address = lanAddress() ?: return null
        val socket = ensureServer(address)
        val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        subtitles[key] = url to requestHeaders
        return "http://${host}:${socket.localPort}/t/$key.vtt"
    }

    /** Shares a film or episode as an HLS stream the phone makes itself; returns its playlist's address. */
    @Synchronized
    internal fun shareVod(remux: VodRemux): String? {
        val address = lanAddress() ?: return null
        val socket = ensureServer(address)
        val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val proxyBaseUrl = "http://${host}:${socket.localPort}/c/$key"
        releaseSessions()
        sessions[key] = Session(
            key = key,
            manifest = null,
            upstream = CopyOnWriteArrayList(),
            userAgent = DEFAULT_UA,
            headers = emptyMap(),
            proxyBaseUrl = proxyBaseUrl,
            vod = remux,
        )
        Log.i(TAG, "VOD relay ready on $host:${socket.localPort}")
        return "$proxyBaseUrl/vod.m3u8"
    }

    private fun releaseSessions() {
        sessions.values.forEach { it.vod?.release() }
        sessions.values.forEach { it.stereo?.release() }
        sessions.clear()
    }

    private fun cors(h: StringBuilder) {
        h.append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        h.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
    }

    private fun simple(out: java.io.OutputStream, status: String, type: String? = null, body: ByteArray? = null) {
        val h = StringBuilder("HTTP/1.1 $status\r\n")
        cors(h)
        if (type != null) h.append("Content-Type: $type\r\n")
        h.append("Content-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n")
        out.write(h.toString().toByteArray())
        if (body != null) out.write(body)
        out.flush()
    }

    /** Whether the other side has closed this connection (it gave up waiting), checked without waiting. */
    private fun Socket.peerGone(): Boolean = runCatching {
        val before = soTimeout
        soTimeout = 1
        try {
            getInputStream().read() == -1
        } catch (_: java.net.SocketTimeoutException) {
            false
        } finally {
            soTimeout = before
        }
    }.getOrDefault(true)

    private fun handle(client: Socket) = client.use { c ->
        val input = c.getInputStream().bufferedReader()
        val request = input.readLine().orEmpty()
        val headers = HashMap<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val out = c.getOutputStream()
        if (request.startsWith("OPTIONS")) return@use simple(out, "204 No Content")
        Regex("""^(GET|HEAD) /t/([0-9a-f]+)\.vtt[ ?]""").find(request)?.let { t ->
            val (url, subtitleHeaders) = subtitles[t.groupValues[2]] ?: return@use simple(out, "404 Not Found")
            val vtt = runCatching {
                http.newCall(upstreamRequest(url, userAgentOf(subtitleHeaders), subtitleHeaders)).execute().use { r ->
                    if (r.isSuccessful) r.body?.bytes()?.let { SubtitleVtt.convert(it) } else null
                }
            }.onFailure { Log.w(TAG, "Subtitle failed: ${it.message}") }.getOrNull()
                ?: return@use simple(out, "404 Not Found")
            return@use simple(out, "200 OK", "text/vtt; charset=utf-8", vtt.takeUnless { t.groupValues[1] == "HEAD" })
        }
        // A film's own subtitles: per track a playlist (tT.m3u8) and WebVTT segments (tT/N.vtt) of the same spans.
        Regex("""^(GET|HEAD) /c/([0-9a-f]+)/t(\d+)(\.m3u8|/(\d+)\.vtt)[ ?]""").find(request)?.let { t ->
            val remux = sessions[t.groupValues[2]]?.vod ?: return@use simple(out, "404 Not Found")
            val head = t.groupValues[1] == "HEAD"
            val track = t.groupValues[3].toInt()
            if (t.groupValues[4] == ".m3u8") {
                val list = remux.textPlaylist(track) ?: return@use simple(out, "404 Not Found")
                return@use simple(out, "200 OK", "application/vnd.apple.mpegurl", list.toByteArray().takeUnless { head })
            }
            if (head) return@use simple(out, "200 OK", "text/vtt; charset=utf-8")
            val index = t.groupValues[5].toInt()
            val vtt = runCatching { remux.textSegment(track, index) { c.peerGone() } }.getOrElse {
                if (it is VodRemux.Abandoned) return@use
                Log.w(TAG, "VOD subtitle segment $index of track $track failed", it)
                return@use simple(out, "500 Internal Server Error")
            } ?: return@use simple(out, "404 Not Found")
            return@use simple(out, "200 OK", "text/vtt; charset=utf-8", vtt.toByteArray())
        }
        Regex("""^(GET|HEAD) /c/([0-9a-f]+)/(vod\.m3u8|v\.m3u8|v/(\d+)\.ts)[ ?]""").find(request)?.let { v ->
            val remux = sessions[v.groupValues[2]]?.vod ?: return@use simple(out, "404 Not Found")
            val head = v.groupValues[1] == "HEAD"
            if (v.groupValues[3] == "vod.m3u8") {
                return@use simple(out, "200 OK", "application/vnd.apple.mpegurl", remux.playlist().toByteArray().takeUnless { head })
            }
            if (v.groupValues[3] == "v.m3u8") {
                return@use simple(out, "200 OK", "application/vnd.apple.mpegurl", remux.mediaPlaylist().toByteArray().takeUnless { head })
            }
            if (head) return@use simple(out, "200 OK", "video/mp2t")
            val index = v.groupValues[4].toInt()
            val body = runCatching { remux.segment(index) { c.peerGone() } }.getOrElse {
                if (it is VodRemux.Abandoned) return@use
                Log.w(TAG, "VOD segment $index failed", it)
                return@use simple(out, "500 Internal Server Error")
            }
            return@use simple(out, "200 OK", "video/mp2t", body.takeUnless { head })
        }
        val m = Regex("""^(GET|HEAD) /c/([0-9a-f]+)/(m\.mpd|live\.ts|s/(\d+)(/[^ ?]*)?(\?[^ ]*)?) """).find(request) ?: return@use simple(out, "404 Not Found")
        val session = sessions[m.groupValues[2]] ?: return@use simple(out, "404 Not Found")
        val head = m.groupValues[1] == "HEAD"
        if (m.groupValues[3] == "live.ts") {
            if (!session.liveTs) return@use simple(out, "404 Not Found")
            return@use serveLiveTs(out, session, head)
        }
        if (m.groupValues[3] == "m.mpd") {
            Log.i(TAG, "Relay: the Cast device asked for the manifest")
            val body = session.manifest?.toByteArray() ?: return@use simple(out, "404 Not Found")
            return@use simple(out, "200 OK", "application/dash+xml", if (head) null else body)
        }
        val index = m.groupValues[4].toInt()
        val upstreamBase = session.upstream.getOrNull(index) ?: return@use simple(out, "404 Not Found")
        val suffix = m.groupValues.getOrNull(5).orEmpty().removePrefix("/") + m.groupValues.getOrNull(6).orEmpty()
        val url = if (!session.direct || suffix.isBlank() || (index == 0 && suffix == "manifest.mpd")) {
            upstreamBase
        } else {
            resolveReference(upstreamBase, suffix)
        }
        val req = Request.Builder().url(url).header("User-Agent", session.userAgent).apply {
            session.headers.forEach { (name, value) ->
                if (!name.equals("User-Agent", true)) header(name, value)
            }
            headers["range"]?.let { header("Range", it) }
            headers["if-range"]?.let { header("If-Range", it) }
            headers["if-none-match"]?.let { header("If-None-Match", it) }
            headers["if-modified-since"]?.let { header("If-Modified-Since", it) }
            if (head && !session.dlna) head()
        }.build()
        http.newCall(req).execute().use { r ->
            if (index < 6 || !r.isSuccessful) Log.i(TAG, "Relay: stream $index range=${headers["range"]} -> YouTube ${r.code} ${r.header("Content-Type")} ${r.header("Content-Length")}")
            val isHls = session.direct && (
                url.substringBefore('?').endsWith(".m3u8", true) ||
                    r.header("Content-Type").orEmpty().contains("mpegurl", true)
                )
            val hlsBody = if (!head && r.isSuccessful && isHls) {
                r.body?.string()?.let { rewriteHls(it, r.request.url.toString(), session) }
            } else null
            val isDash = session.direct && (
                url.substringBefore('?').endsWith(".mpd", true) ||
                    r.header("Content-Type").orEmpty().contains("dash+xml", true)
                )
            val dashBody = if (!head && r.isSuccessful && isDash) {
                r.body?.string()?.let { rewriteDash(it, r.request.url.toString(), session) }
            } else null
            val h = StringBuilder("HTTP/1.1 ${r.code} ${r.message.ifBlank { "OK" }}\r\n")
            cors(h)
            // A live channel's segment, for a Cast device: 5.1 sound becomes stereo (the picture stays as it is).
            val isTs = !isHls && !isDash && session.stereo != null && (
                url.substringBefore('?').endsWith(".ts", true) ||
                    r.header("Content-Type").orEmpty().contains("mp2t", true) ||
                    (!head && r.isSuccessful && runCatching { r.body?.source()?.peek()?.readByte() == 0x47.toByte() }.getOrDefault(false))
                )
            val tsBody = if (!head && r.isSuccessful && isTs && session.stereo != null && headers["range"] == null) {
                r.body?.bytes()?.let { session.stereo.process(url, it) }
            } else null
            val contentType = when {
                hlsBody != null -> "application/vnd.apple.mpegurl"
                dashBody != null -> "application/dash+xml"
                // A TV wants a video type, also when the source says something general such as octet-stream.
                session.dlna && r.isSuccessful && !r.header("Content-Type").orEmpty().startsWith("video/", true) ->
                    if (suffix.endsWith(".mkv")) "video/x-mkv" else "video/mp4"
                else -> r.header("Content-Type")
            }
            contentType?.let { h.append("Content-Type: $it\r\n") }
            val contentLength = hlsBody?.size?.toString() ?: dashBody?.size?.toString() ?: tsBody?.size?.toString() ?: r.header("Content-Length")
            contentLength?.let { h.append("Content-Length: $it\r\n") }
            for (name in listOf("Content-Range", "Accept-Ranges", "ETag", "Last-Modified")) {
                r.header(name)?.let { h.append("$name: $it\r\n") }
            }
            if (session.dlna && r.isSuccessful) {
                h.append("transferMode.dlna.org: Streaming\r\n")
                h.append("contentFeatures.dlna.org: $DLNA_FILE_FEATURES\r\n")
            }
            h.append("Connection: close\r\n\r\n")
            out.write(h.toString().toByteArray())
            if (!head) {
                if (hlsBody != null) out.write(hlsBody)
                else if (dashBody != null) out.write(dashBody)
                else if (tsBody != null) out.write(tsBody)
                else r.body?.byteStream()?.use { it.copyTo(out, 32 * 1024) }
            }
            out.flush()
        }
    }

    private fun liveTsHeaders(out: java.io.OutputStream) {
        val h = StringBuilder("HTTP/1.1 200 OK\r\n")
        cors(h)
        h.append("Content-Type: video/mp2t\r\n")
        h.append("transferMode.dlna.org: Streaming\r\n")
        h.append("contentFeatures.dlna.org: $DLNA_TS_FEATURES\r\n")
        h.append("Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
        out.write(h.toString().toByteArray())
        out.flush()
    }

    /**
     * The DLNA TV's stream. A HEAD (TVs check the link before they accept it) is answered here without touching the
     * provider, which often allows just one connection. A GET opens the provider's link: a TS stream is passed on as it
     * comes, an HLS playlist is followed and its segments are sent one after another, as one TS stream.
     */
    private fun serveLiveTs(out: java.io.OutputStream, session: Session, head: Boolean) {
        if (head) return liveTsHeaders(out)
        val source = session.upstream.firstOrNull() ?: return simple(out, "404 Not Found")
        http.newCall(upstreamRequest(source, session.userAgent, session.headers)).execute().use { r ->
            Log.i(TAG, "Relay: the TV opened the live stream -> provider ${r.code} ${r.header("Content-Type")}")
            if (!r.isSuccessful) return simple(out, "502 Bad Gateway")
            val body = r.body ?: return simple(out, "502 Bad Gateway")
            val prefix = runCatching { body.source().peek().readUtf8(7) }.getOrNull().orEmpty()
            val hls = prefix == "#EXTM3U" || r.header("Content-Type").orEmpty().contains("mpegurl", true)
            if (!hls) {
                liveTsHeaders(out)
                body.byteStream().use { it.copyTo(out, 64 * 1024) }
                out.flush()
                return
            }
            val playlist = body.string()
            pumpHls(out, session, r.request.url.toString(), playlist)
        }
    }

    private class MediaPlaylist(val sequence: Long, val targetSeconds: Int, val segments: List<String>, val ended: Boolean)

    private fun parseMediaPlaylist(text: String): MediaPlaylist {
        var sequence = 0L
        var target = 6
        var ended = false
        val segments = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-TARGETDURATION:") -> target = line.substringAfter(':').trim().toDoubleOrNull()?.toInt() ?: 6
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#") -> Unit
                else -> segments += line
            }
        }
        return MediaPlaylist(sequence, target.coerceIn(1, 20), segments, ended)
    }

    /** A playlist's text and the address it finally came from (after redirects). */
    private fun fetchText(session: Session, url: String): Pair<String, String>? = runCatching {
        http.newCall(upstreamRequest(url, session.userAgent, session.headers)).execute().use { r ->
            if (r.isSuccessful) r.body?.string()?.let { it to r.request.url.toString() } else null
        }
    }.getOrNull()

    private fun pumpHls(out: java.io.OutputStream, session: Session, firstUrl: String, firstText: String) {
        var url = firstUrl
        var text = firstText
        if (text.contains("#EXT-X-STREAM-INF")) {
            // A list of qualities: take the best one, so the TV gets the picture the tablet would.
            val lines = text.lines().map { it.trim() }
            val variants = lines.mapIndexedNotNull { i, line ->
                if (!line.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
                val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
                (Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L) to uri
            }
            val best = variants.maxByOrNull { it.first } ?: return simple(out, "502 Bad Gateway")
            val fetched = fetchText(session, resolveReference(url, best.second)) ?: return simple(out, "502 Bad Gateway")
            text = fetched.first
            url = fetched.second
        }
        if (text.contains("#EXT-X-MAP") || Regex("#EXT-X-KEY:.*METHOD=(?!NONE)").containsMatchIn(text)) {
            Log.w(TAG, "Relay: this HLS stream uses fMP4 or encrypted segments, which can't be sent on as TS")
            return simple(out, "415 Unsupported Media Type")
        }
        liveTsHeaders(out)
        var lastSent = Long.MIN_VALUE
        var first = true
        var failures = 0
        while (sessions[session.key] === session) {
            val playlist = parseMediaPlaylist(text)
            val numbered = playlist.segments.mapIndexed { i, uri -> (playlist.sequence + i) to uri }
            // The provider restarted its numbering: carry on from its current segments.
            if (numbered.isNotEmpty() && lastSent != Long.MIN_VALUE && numbered.last().first < lastSent - 5) lastSent = Long.MIN_VALUE
            var pending = numbered.filter { it.first > lastSent }
            // Live: start near the live edge, like a player does.
            if (first && !playlist.ended) pending = pending.takeLast(3)
            first = false
            for ((number, uri) in pending) {
                if (sessions[session.key] !== session) return
                runCatching {
                    http.newCall(upstreamRequest(resolveReference(url, uri), session.userAgent, session.headers)).execute()
                }.onFailure { Log.w(TAG, "Relay: segment $number failed: ${it.message}") }.getOrNull()?.use { r ->
                    // An error writing to the TV (it stopped or switched) ends this stream.
                    if (r.isSuccessful) r.body?.byteStream()?.use { it.copyTo(out, 64 * 1024) }
                    else Log.w(TAG, "Relay: segment $number -> provider ${r.code}")
                }
                lastSent = number
            }
            out.flush()
            if (playlist.ended) return
            Thread.sleep((playlist.targetSeconds * 500L).coerceIn(1_000L, 5_000L))
            val next = fetchText(session, url)
            if (next == null) {
                if (++failures >= 5) return
            } else {
                failures = 0
                text = next.first
            }
        }
    }

    private fun rewriteHls(manifest: String, responseUrl: String, session: Session): ByteArray {
        fun relay(uri: String): String {
            val resolved = resolveReference(responseUrl, uri)
            val index = synchronized(session.upstream) {
                val existing = session.upstream.indexOf(resolved)
                if (existing >= 0) existing else session.upstream.size.also { session.upstream.add(resolved) }
            }
            return "${session.proxyBaseUrl}/s/$index"
        }
        val rewritten = manifest.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                // The sound becomes stereo AAC on the way, so the playlist mustn't announce Dolby any more.
                trimmed.startsWith("#EXT-X-STREAM-INF") && session.stereo != null ->
                    Regex("(?i)\\b(ac-3|ec-3|mp4a\\.a5|mp4a\\.a6)\\b").replace(line, "mp4a.40.2")
                trimmed.startsWith("#") -> Regex("URI=\"([^\"]+)\"").replace(line) { m -> "URI=\"${relay(m.groupValues[1])}\"" }
                else -> relay(trimmed)
            }
        }
        return rewritten.toByteArray(Charsets.UTF_8)
    }

    private fun rewriteDash(manifest: String, responseUrl: String, session: Session): ByteArray = runCatching {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(manifest.byteInputStream())

        fun register(url: String): Int = synchronized(session.upstream) {
            val existing = session.upstream.indexOf(url)
            if (existing >= 0) existing else session.upstream.size.also { session.upstream.add(url) }
        }

        val bases = document.getElementsByTagName("BaseURL")
        for (i in 0 until bases.length) {
            val node = bases.item(i)
            val value = node.textContent.trim()
            if (value.isBlank()) continue
            val resolved = resolveReference(responseUrl, value)
            val base = if (resolved.endsWith('/')) resolved else "$resolved/"
            val index = register(base)
            node.textContent = "${session.proxyBaseUrl}/s/$index/"
        }

        val all = document.getElementsByTagName("*")
        for (i in 0 until all.length) {
            val element = all.item(i) as? org.w3c.dom.Element ?: continue
            for (name in listOf("media", "initialization", "sourceURL")) {
                if (!element.hasAttribute(name)) continue
                val value = element.getAttribute(name).trim()
                if (value.isBlank()) continue
                val resolved = resolveReference(responseUrl, value)
                val uri = URI(resolved)
                val parent = uri.resolve(".").toString().let { if (it.endsWith('/')) it else "$it/" }
                val prefix = uri.resolve(".").relativize(uri).toString()
                val index = register(parent)
                element.setAttribute(name, "${session.proxyBaseUrl}/s/$index/$prefix")
            }
        }
        val output = java.io.StringWriter()
        javax.xml.transform.TransformerFactory.newInstance().newTransformer().transform(
            javax.xml.transform.dom.DOMSource(document),
            javax.xml.transform.stream.StreamResult(output),
        )
        output.toString().toByteArray(Charsets.UTF_8)
    }.getOrElse {
        Log.w(TAG, "Couldn't rewrite DASH manifest: ${it.message}")
        manifest.toByteArray(Charsets.UTF_8)
    }
}
