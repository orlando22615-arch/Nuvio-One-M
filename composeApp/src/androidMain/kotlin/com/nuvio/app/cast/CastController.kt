package com.nuvio.app.cast

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.app.MediaRouteControllerDialog
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.nuvio.app.features.cast.CastHost
import com.nuvio.app.features.cast.CastLoad
import com.nuvio.app.features.cast.CastSubtitle
import com.nuvio.app.features.cast.CastUi
import java.util.concurrent.Executors

/**
 * Google Cast for the shared player. The player hands over whatever it is playing; the Cast device
 * fetches that link itself, so links only this phone can reach (its own P2P or YouTube server, local
 * files) can't be sent.
 */
object CastController {
    private const val TAG = "NuvioCast"
    private var context: CastContext? = null
    private var activity: Activity? = null

    fun install(app: Application) {
        DlnaCastController.install(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { activity = a }
            override fun onActivityPaused(a: Activity) { if (activity === a) activity = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        // Keep device discovery available even when Google Play services (and Cast) aren't installed.
        CastHost.chooser = { showCombinedChooser(app) }
        CastHost.load = { req ->
            if (DlnaCastController.isActive()) {
                DlnaCastController.load(req) { dlnaSourceFor(req) }
            } else {
                context?.let { send(it, req) } ?: false
            }
        }
        CastHost.stop = {
            if (DlnaCastController.isActive()) DlnaCastController.stop()
            else context?.sessionManager?.endCurrentSession(true)
        }
        // Needs Google Play services: without them there is simply no Cast button.
        runCatching {
            CastContext.getSharedInstance(app, Executors.newSingleThreadExecutor()).addOnSuccessListener { ctx ->
                context = ctx
                ctx.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                bindGoogleControls(ctx)
                CastHost.noteAudio = { codec -> audioNote(codec) }
                ctx.sessionManager.currentCastSession?.let { attach(it) }
            }.addOnFailureListener { Log.w(TAG, "Cast isn't available: ${it.message}") }
        }.onFailure { Log.w(TAG, "Cast isn't available: ${it.message}") }
    }

    private fun client(ctx: CastContext): RemoteMediaClient? = ctx.sessionManager.currentCastSession?.remoteMediaClient

    private fun bindGoogleControls(ctx: CastContext) {
        CastHost.togglePlayback = { client(ctx)?.togglePlayback() }
        CastHost.seekTo = { ms ->
            pendingSkip = null
            mainThread.removeCallbacks(sendSkip)
            client(ctx)?.seek(MediaSeekOptions.Builder().setPosition(ms.coerceAtLeast(0L)).build())
        }
        // Each jump makes the device (and the phone, for a remade film) start loading anew: quick presses of
        // the 10-second buttons become one jump, sent once they stop.
        CastHost.skip = skip@{ delta ->
            if (DlnaCastController.isActive()) {
                CastHost.ui.value?.let { ui -> CastHost.seekTo?.invoke((ui.positionMs + delta).coerceAtLeast(0L)) }
                return@skip
            }
            val base = pendingSkip ?: client(ctx)?.approximateStreamPosition ?: 0L
            val target = (base + delta).coerceAtLeast(0L)
            pendingSkip = target
            CastHost.ui.value = CastHost.ui.value?.copy(positionMs = target)
            mainThread.removeCallbacks(sendSkip)
            sendSkip = Runnable {
                val to = pendingSkip ?: return@Runnable
                pendingSkip = null
                client(ctx)?.seek(MediaSeekOptions.Builder().setPosition(to).build())
            }
            mainThread.postDelayed(sendSkip, 450L)
        }
        CastHost.stop = {
            if (DlnaCastController.isActive()) DlnaCastController.stop()
            else ctx.sessionManager.endCurrentSession(true)
        }
        CastHost.selectAudio = { id ->
            val remux = currentRemux
            if (remux != null && id >= REMUX_AUDIO_BASE) switchRemuxAudio(ctx, (id - REMUX_AUDIO_BASE).toInt())
            else selectDeviceAudio(ctx, id)
        }
        CastHost.offerSubtitles = { subs -> offerSubtitles(subs) }
        CastHost.selectSubtitle = { id ->
            if (!resendWithSubtitle(ctx, id)) {
                val rmc = client(ctx)
                val tracks = rmc?.mediaInfo?.mediaTracks.orEmpty()
                val keep = rmc?.mediaStatus?.activeTrackIds?.toList().orEmpty()
                    .filter { activeId -> tracks.none { it.id == activeId && it.type == com.google.android.gms.cast.MediaTrack.TYPE_TEXT } }
                rmc?.setActiveMediaTracks((keep + listOfNotNull(id)).toLongArray())
            }
        }
        CastHost.shiftAudio = { delta ->
            StereoAudio.offsetMs = (StereoAudio.offsetMs + delta).coerceIn(-2_000, 2_000)
            CastHost.ui.value = CastHost.ui.value?.copy(audioOffsetMs = StereoAudio.offsetMs)
        }
        CastHost.setVolume = { v -> runCatching { ctx.sessionManager.currentCastSession?.volume = v.toDouble().coerceIn(0.0, 1.0) } }
        CastHost.setMuted = { m -> runCatching { ctx.sessionManager.currentCastSession?.isMute = m } }
    }

    @Volatile private var pendingSkip: Long? = null
    private var sendSkip = Runnable {}

    private const val REMUX_AUDIO_BASE = 1_000L
    private const val SUBTITLE_ID_BASE = 2_000L

    /** The film or episode the phone is turning into HLS for the device, and what was last sent. */
    @Volatile private var currentRemux: VodRemux? = null
    @Volatile private var lastRequest: CastLoad? = null
    @Volatile private var languageApplied = false
    @Volatile private var subtitleApplied = false
    /** The link and type last given to the device, to send again with subtitles. */
    @Volatile private var lastSent: Pair<String, String>? = null

    /**
     * Add-on subtitles often arrive a few seconds after casting has started. They're kept with what was sent and
     * offered in the subtitle list; picking one sends the film again with them (the device can't add tracks later).
     */
    private fun offerSubtitles(subs: List<CastSubtitle>) {
        val req = lastRequest ?: return
        if (req.live || subs.isEmpty() || req.subtitles.map { it.url } == subs.map { it.url }) return
        Log.i(TAG, "Subtitles from the phone after sending: ${subs.size}")
        lastRequest = req.copy(subtitles = subs)
        val ui = CastHost.ui.value ?: return
        if (ui.subtitleTracks.isEmpty()) {
            CastHost.ui.value = ui.copy(subtitleTracks = subs.mapIndexed { i, sub -> (SUBTITLE_ID_BASE + i) to sub.label })
        }
    }

    /**
     * Subtitles the phone found after the film was sent aren't on the device: send it again with them, from where
     * it is. False when the device already has the track (or subtitles go off), so it's simply switched there.
     */
    private fun resendWithSubtitle(ctx: CastContext, id: Long?): Boolean {
        val rmc = client(ctx) ?: return false
        val req = lastRequest ?: return false
        val sent = lastSent ?: return false
        if (id == null || rmc.mediaInfo?.mediaTracks.orEmpty().any { it.id == id }) return false
        val sub = req.subtitles.getOrNull((id - SUBTITLE_ID_BASE).toInt()) ?: return false
        CastHost.ui.value = CastHost.ui.value?.copy(message = "Adding the subtitles…")
        sendToDevice(ctx, req.copy(positionMs = rmc.approximateStreamPosition, subtitleUrl = sub.url), sent.first, sent.second)
        return true
    }

    private fun selectDeviceAudio(ctx: CastContext, id: Long) {
        run {
            val rmc = client(ctx)
            val tracks = rmc?.mediaInfo?.mediaTracks.orEmpty()
            val current = rmc?.mediaStatus?.activeTrackIds?.toList().orEmpty()
            val keep = current.filter { activeId -> tracks.none { it.id == activeId && it.type == com.google.android.gms.cast.MediaTrack.TYPE_AUDIO } }
            rmc?.setActiveMediaTracks((keep + id).toLongArray())
        }
    }

    /** Another sound track of a film or episode the phone is remaking: remake it with that track, from where it is. */
    private fun switchRemuxAudio(ctx: CastContext, track: Int) {
        val req = lastRequest ?: return
        val position = client(ctx)?.approximateStreamPosition ?: req.positionMs
        CastHost.ui.value = CastHost.ui.value?.copy(message = "Switching the sound…")
        worker.execute {
            val mime = mimeFor(req.url, req.live, req.filename)
            val remux = runCatching { VodRemux.open(playableSource(req.url), req.headers, mime, forcedTrack = track) }.getOrNull()
            val url = remux?.let { CastRelay.shareVod(it) }
            if (remux == null || url == null) {
                remux?.release()
                CastHost.ui.value = CastHost.ui.value?.copy(message = "Couldn't switch the sound.")
                return@execute
            }
            currentRemux = remux
            mainThread.post { sendToDevice(ctx, req.copy(positionMs = position), url, "application/x-mpegURL") }
        }
    }

    private fun showDialog(ctx: CastContext) {
        val a = activity
        Log.i(TAG, "Cast button pressed; activity=${a?.javaClass?.simpleName} session=${ctx.sessionManager.currentCastSession != null} selector=${ctx.mergedSelector != null}")
        if (a == null) return
        a.runOnUiThread {
            runCatching {
                if (ctx.sessionManager.currentCastSession != null) MediaRouteControllerDialog(a).show()
                else MediaRouteChooserDialog(a).apply { ctx.mergedSelector?.let { routeSelector = it } }.show()
            }.onFailure { Log.w(TAG, "Cast dialog failed", it) }
        }
    }

    private fun showCombinedChooser(app: Application) {
        val a = activity ?: return
        val dialog = AlertDialog.Builder(a)
            .setTitle("Searching for TVs…")
            .setMessage("Looking for Samsung, LG, and other DLNA TVs on your Wi-Fi.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Google Cast") { _, _ ->
                if (DlnaCastController.isActive()) DlnaCastController.stop()
                val ctx = context
                if (ctx != null) {
                    bindGoogleControls(ctx)
                    showDialog(ctx)
                } else Toast.makeText(a, "Google Cast isn't available on this device.", Toast.LENGTH_LONG).show()
            }
            .create()
        dialog.show()
        DlnaCastController.discover { devices ->
            a.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                dialog.dismiss()
                val names = devices.map { it.name }.toTypedArray()
                AlertDialog.Builder(a)
                    .setTitle(if (devices.isEmpty()) "No DLNA TVs found" else "Choose a TV")
                    .setMessage(if (devices.isEmpty()) "Check that the TV and phone are on the same Wi-Fi network." else null)
                    .setItems(names) { _, index ->
                        context?.sessionManager?.currentCastSession?.let { context?.sessionManager?.endCurrentSession(true) }
                        DlnaCastController.select(devices[index])
                    }
                    .setNegativeButton("Close", null)
                    .setNeutralButton("Google Cast") { _, _ ->
                        if (DlnaCastController.isActive()) DlnaCastController.stop()
                        val ctx = context
                        if (ctx != null) {
                            bindGoogleControls(ctx)
                            showDialog(ctx)
                        }
                        else Toast.makeText(a, "Google Cast isn't available on this device.", Toast.LENGTH_LONG).show()
                    }
                    .setPositiveButton("Rescan") { _, _ -> showCombinedChooser(app) }
                    .show()
            }
        }
    }

    /** Links only this phone can open can't be cast. */
    private fun castable(url: String): Boolean {
        val u = Uri.parse(url)
        val scheme = u.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        val host = u.host?.lowercase() ?: return false
        return host != "localhost" && !host.startsWith("127.") && host != "0.0.0.0" && host != "::1" && host != "10.0.2.2"
    }

    private fun mimeFor(url: String, live: Boolean, filename: String?): String {
        val urlPath = Uri.parse(url).path.orEmpty().lowercase()
        val filenamePath = filename.orEmpty().substringBefore('?').lowercase()
        val path = if (listOf(".m3u8", ".mpd", ".mp4", ".m4v", ".mkv", ".webm", ".ts")
                .any(urlPath::endsWith)) urlPath else filenamePath
        return when {
            path.endsWith(".m3u8") || "m3u8" in url.lowercase() ||
                (live && (path.endsWith(".ts") || path.matches(Regex(""".*/live/[^/]+/[^/]+/\d+""")))) -> "application/x-mpegURL"
            path.endsWith(".mpd") -> "application/dash+xml"
            path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".ts") -> "video/mp2t"
            live -> "video/mp2t"
            else -> "video/mp4"
        }
    }

    /**
     * What the Cast device is told to open. Its standard receiver reads HLS, MP4 and DASH, not a bare transport
     * stream, so a live channel asks the provider for the HLS version of the link (".ts" -> ".m3u8", which Xtream
     * providers serve beside it); YouTube's local manifest is swapped for the video's own single stream.
     */
    /** A Stalker portal's channel: the device is given the portal's own (temporary) stream link. */
    private fun playableSource(url: String): String =
        if (com.nuvio.app.livetv.data.StalkerLinks.isStalker(url)) com.nuvio.app.livetv.data.StalkerLinks.resolveOffMain(url) else url

    /** The provider's HLS version of a live channel link (".ts" -> ".m3u8", as Xtream providers serve it), or null. */
    private fun hlsVersionOf(url: String): String? {
        val u = Uri.parse(url)
        val path = u.path.orEmpty()
        return when {
            path.endsWith(".m3u8", ignoreCase = true) || "m3u8" in url.lowercase() -> url
            path.endsWith(".ts", ignoreCase = true) -> u.buildUpon().path(path.dropLast(3) + ".m3u8").build().toString()
            path.matches(Regex(""".*/live/[^/]+/[^/]+/\d+""")) -> u.buildUpon().path("$path.m3u8").build().toString()
            else -> null
        }
    }

    /**
     * What a DLNA TV is given, worked out off the main thread. Live TV and HLS always go through the phone's relay as
     * one plain TS stream: DLNA TVs such as the LG C1 can't play HLS (they answer "Resource not found"), can't send the
     * provider's headers, and can't reach the phone's own P2P links.
     */
    private fun dlnaSourceFor(req: CastLoad): Pair<String, String>? {
        val mime = mimeFor(req.url, req.live, req.filename)
        if (req.live || mime == "application/x-mpegURL") {
            val source = playableSource(req.url)
            val shared = CastRelay.shareHttp(source, req.headers, liveTs = true) ?: return null
            Log.i(TAG, "DLNA: live=${req.live} from=${source.substringBefore('?').takeLast(40)} as one TS stream")
            return shared to "video/mp2t"
        }
        // A film: through the phone, under a name with the right extension and with DLNA's headers. TVs refuse many
        // providers' links themselves (they check them with HEAD, or are sent elsewhere first).
        val source = playableSource(req.url)
        if ("/yt/" !in source) {
            val (name, dlnaMime) = when (mime) {
                "video/x-matroska" -> "film.mkv" to "video/x-mkv"
                "video/mp4" -> "film.mp4" to "video/mp4"
                else -> null to mime
            }
            if (name != null) {
                CastRelay.shareHttp(source, req.headers, fileName = name, dlna = true)?.let { shared ->
                    Log.i(TAG, "DLNA: film through the phone as $name")
                    return shared to dlnaMime
                }
            }
        }
        return castUrlFor(req) to mime
    }

    /**
     * What a Google Cast device (Shield, Chromecast) is given, worked out off the main thread. Its standard receiver
     * plays HLS but not a bare TS stream, and only when every playlist and segment answers with CORS headers, which
     * IPTV providers don't send: then the receiver just shows its logo. So a live channel goes as the provider's HLS
     * version, checked first, and always through the phone's relay, which adds those headers (and the provider's own).
     */
    private fun googleCastSourceFor(req: CastLoad): Pair<String, String> {
        stereoRelay = false
        currentRemux = null
        StereoAudio.transcoding = false
        if (!req.live) {
            val mime = mimeFor(req.url, req.live, req.filename)
            // A film or episode the receiver can't play as it is (Dolby or 5.1 sound, or MKV): the phone makes HLS of it.
            if (mime == "video/x-matroska" || mime == "video/mp4") {
                val source = playableSource(req.url)
                if ("/yt/" !in source) {
                    VodRemux.open(source, req.headers, mime, req.audioLanguage, req.audioPosition)?.let { remux ->
                        val shared = CastRelay.shareVod(remux)
                        if (shared != null) {
                            stereoRelay = true
                            currentRemux = remux
                            return shared to "application/x-mpegURL"
                        }
                        remux.release()
                    }
                }
            }
            return castUrlFor(req) to mime
        }
        val source = playableSource(req.url)
        val hls = hlsVersionOf(source)?.takeIf { CastRelay.isHlsPlaylist(it, req.headers) }
        if (hls == null) Log.w(TAG, "No HLS version of this channel; sending the TS stream, which the receiver may not play")
        val url = hls ?: source
        // 5.1 sound is folded into stereo on the way: many Cast receivers (the Shield's) stop at once on 5.1.
        stereoRelay = hls != null
        return (CastRelay.shareHttp(url, req.headers, stereoAudio = hls != null) ?: url) to
            if (hls != null) "application/x-mpegURL" else "video/mp2t"
    }

    private fun castUrlFor(req: CastLoad): String {
        var sourceUrl = playableSource(req.url)
        com.nuvio.app.youtube.YouTubeMpdServer.castUrlFor(sourceUrl)?.let { return it }
        // YouTube's picture and sound come from a manifest only this phone holds: share it on the Wi-Fi, for this cast only.
        Regex("""/yt/([^./]+)\.mpd""").find(sourceUrl)?.groupValues?.get(1)?.let { id ->
            com.nuvio.app.youtube.YouTubeMpdServer.manifestBytes(id)?.let { mpd ->
                CastRelay.share(id, mpd, req.headers["User-Agent"])?.let { return it }
            }
        }
        if (req.live) {
            val u = Uri.parse(sourceUrl)
            val path = u.path.orEmpty()
            if (path.endsWith(".ts", ignoreCase = true)) sourceUrl = u.buildUpon().path(path.dropLast(3) + ".m3u8").build().toString()
            else if (path.matches(Regex(""".*/live/[^/]+/[^/]+/\d+"""))) sourceUrl = u.buildUpon().path("$path.m3u8").build().toString()
        }
        val uri = Uri.parse(sourceUrl)
        val host = uri.host?.lowercase().orEmpty()
        val phoneLocal = host == "localhost" || host == "::1" || host.startsWith("127.") || host == "10.0.2.2"
        // Cast receivers cannot reach loopback/P2P URLs, and they cannot attach the phone's
        // provider headers. Relay those requests over the same Wi-Fi instead.
        if (phoneLocal || req.headers.isNotEmpty()) {
            return CastRelay.shareHttp(sourceUrl, req.headers) ?: sourceUrl
        }
        return sourceUrl
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val mainThread = Handler(Looper.getMainLooper())

    private fun send(ctx: CastContext, req: CastLoad): Boolean {
        if (client(ctx) == null) return false
        lastRequest = req
        languageApplied = false
        subtitleApplied = false
        // Working out the link may ask the provider first, so it runs off the main thread; the device is told on it.
        worker.execute {
            val (castUrl, mime) = runCatching { googleCastSourceFor(req) }
                .onFailure { Log.w(TAG, "Couldn't prepare the stream", it) }
                .getOrElse { req.url to mimeFor(req.url, req.live, req.filename) }
            mainThread.post { sendToDevice(ctx, req, castUrl, mime) }
        }
        return true
    }

    private fun sendToDevice(ctx: CastContext, req: CastLoad, castUrl: String, mime: String) {
        val rmc = client(ctx) ?: return
        val a = activity
        lastSent = castUrl to mime
        Log.i(TAG, "Sending: live=${req.live} from=${req.url.substringBefore('?').takeLast(40)} to=${castUrl.substringBefore('?').takeLast(40)} mime=$mime")
        if (!castable(castUrl)) {
            a?.runOnUiThread { Toast.makeText(a, "This one only plays on the phone, so it can't be cast.", Toast.LENGTH_LONG).show() }
            CastHost.stop?.invoke()
            return
        }
        if (req.headers.isNotEmpty()) Log.i(TAG, "Provider headers relayed from phone: ${req.headers.keys}")
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, req.title)
            req.subtitle?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            req.poster?.takeIf { it.startsWith("http") }?.let { addImage(WebImage(Uri.parse(it))) }
        }
        // The phone's add-on subtitles, as WebVTT through the phone (the device reads no SRT); the one on there is on here.
        val subtitleTracks = if (req.live) emptyList() else req.subtitles.mapIndexedNotNull { i, sub ->
            val shared = CastRelay.shareSubtitle(sub.url, emptyMap()) ?: return@mapIndexedNotNull null
            com.google.android.gms.cast.MediaTrack.Builder(SUBTITLE_ID_BASE + i, com.google.android.gms.cast.MediaTrack.TYPE_TEXT)
                .setContentId(shared)
                .setContentType("text/vtt")
                .setSubtype(com.google.android.gms.cast.MediaTrack.SUBTYPE_SUBTITLES)
                .setName(sub.label)
                .apply { sub.language?.takeIf { it.isNotBlank() }?.let { setLanguage(it) } }
                .build()
        }
        val activeSubtitle = req.subtitles.indexOfFirst { it.url == req.subtitleUrl }.takeIf { it >= 0 && subtitleTracks.isNotEmpty() }
        Log.i(TAG, "Subtitles: ${req.subtitles.size} from the phone, ${subtitleTracks.size} sent, active=$activeSubtitle")
        val info = MediaInfo.Builder(castUrl)
            .setStreamType(if (req.live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mime)
            .setMetadata(meta)
            .apply { if (subtitleTracks.isNotEmpty()) setMediaTracks(subtitleTracks) }
            .build()
        rmc.load(
            MediaLoadRequestData.Builder()
                .setMediaInfo(info)
                .setAutoplay(true)
                .setCurrentTime(if (req.live) 0L else req.positionMs.coerceAtLeast(0L))
                .apply { activeSubtitle?.let { setActiveTrackIds(longArrayOf(SUBTITLE_ID_BASE + it)) } }
                .build()
        ).setResultCallback { r ->
            val ok = r.status.isSuccess
            Log.i(TAG, "Load ${if (ok) "ok" else "failed: ${r.status.statusMessage ?: r.status.statusCode}"}")
            val current = CastHost.ui.value ?: return@setResultCallback
            CastHost.ui.value = current.copy(message = if (ok) null else "The Cast device couldn't play this one (${r.status.statusMessage ?: "error ${r.status.statusCode}"}).")
        }
    }

    /** Sound formats the standard receiver often can't play (the picture plays, but silently). */
    /** Whether the live channel now on the Cast device has its sound turned into stereo AAC on the way. */
    @Volatile private var stereoRelay = false

    private fun audioNote(codec: String?) {
        val c = codec?.lowercase().orEmpty()
        if (stereoRelay) {
            Log.i(TAG, "Stream sound codec: ${codec ?: "unknown"} (sent as stereo AAC)")
            return
        }
        Log.i(TAG, "Stream sound codec: ${codec ?: "unknown"}")
        val risky = listOf("eac3", "e-ac-3", "ec-3", "ac3", "ac-3", "dts", "truehd", "mlp", "opus").any { c.contains(it) } && !c.contains("aac")
        val old = CastHost.ui.value ?: return
        CastHost.ui.value = old.copy(
            note = if (risky) "This stream's sound is $codec, which many Cast devices can't play. If it's silent, try another sound track below, or another source." else null,
        )
    }

    private fun attach(session: CastSession) {
        val name = session.castDevice?.friendlyName ?: "Cast device"
        Log.i(TAG, "Connected to ${session.castDevice?.friendlyName} model=${session.castDevice?.modelName} volume=${session.volume} muted=${session.isMute}")
        CastHost.ui.value = CastUi(deviceName = name)
        val rmc = session.remoteMediaClient ?: return
        rmc.registerCallback(object : RemoteMediaClient.Callback() {
            override fun onStatusUpdated() { publish(rmc, name) }
        })
        rmc.addProgressListener({ progress, duration -> publish(rmc, name, progress, duration) }, 1000L)
    }

    private var lastState = -1

    private fun publish(rmc: RemoteMediaClient, name: String, progress: Long = rmc.approximateStreamPosition, duration: Long = rmc.streamDuration) {
        val old = CastHost.ui.value ?: return
        CastHost.lastPositionMs = progress
        val status = rmc.mediaStatus
        val tracks = rmc.mediaInfo?.mediaTracks.orEmpty().filter { it.type == com.google.android.gms.cast.MediaTrack.TYPE_AUDIO }
        val remux = currentRemux
        // A remade film's sound tracks are the phone's to switch; otherwise they're the device's.
        val named = remux?.audioChoices?.map { (track, label) -> (REMUX_AUDIO_BASE + track) to label }
            ?: tracks.mapIndexed { i, t -> t.id to (t.name?.takeIf { n -> n.isNotBlank() } ?: t.language?.takeIf { l -> l.isNotBlank() } ?: "Track ${i + 1}") }
        val active = if (remux != null) REMUX_AUDIO_BASE + remux.audioTrack
            else status?.activeTrackIds?.toList()?.firstOrNull { id -> tracks.any { it.id == id } }
        // The sound language chosen on the phone, on the device too (once, so a choice made here stays).
        if (remux == null && !languageApplied && tracks.isNotEmpty() && status != null) {
            languageApplied = true
            val wanted = VodRemux.normalizeLanguage(lastRequest?.audioLanguage)
            tracks.firstOrNull { wanted != null && VodRemux.normalizeLanguage(it.language) == wanted }
                ?.takeIf { it.id != active }
                ?.let { CastHost.selectAudio?.invoke(it.id) }
        }
        val textTracks = rmc.mediaInfo?.mediaTracks.orEmpty().filter { it.type == com.google.android.gms.cast.MediaTrack.TYPE_TEXT }
        val subtitles = textTracks.map { it.id to (it.name?.takeIf { n -> n.isNotBlank() } ?: it.language ?: "Subtitles") }
            .ifEmpty { lastRequest?.takeIf { !it.live }?.subtitles.orEmpty().mapIndexed { i, sub -> (SUBTITLE_ID_BASE + i) to sub.label } }
        val activeSubtitle = status?.activeTrackIds?.toList()?.firstOrNull { id -> textTracks.any { it.id == id } }
        // The film's own subtitles, which the device lists from the playlist: the one on on the phone, on here too (once).
        if (!subtitleApplied && textTracks.isNotEmpty() && status != null) {
            subtitleApplied = true
            Log.i(TAG, "Device subtitle tracks: " + textTracks.joinToString { "${it.id}:${it.name}/${it.language}" } + " active=$activeSubtitle")
            val wanted = VodRemux.normalizeLanguage(lastRequest?.builtInSubtitleLanguage)
            if (activeSubtitle == null && wanted != null && lastRequest?.subtitleUrl == null) {
                textTracks.firstOrNull { VodRemux.normalizeLanguage(it.language) == wanted || VodRemux.normalizeLanguage(it.name) == wanted }
                    ?.let { CastHost.selectSubtitle?.invoke(it.id) }
            }
        }
        val session = context?.sessionManager?.currentCastSession
        if (status != null && status.playerState != lastState) {
            lastState = status.playerState
            Log.i(TAG, "Device state: ${status.playerState} idle=${status.idleReason} streamVolume=${status.streamVolume} streamMuted=${status.isMute}")
        }
        if (named.isNotEmpty() && old.audioTracks != named) Log.i(TAG, "Device sound tracks: " + tracks.joinToString { "${it.id}:${it.name}/${it.language}/${it.contentType}" } + " active=$active")
        CastHost.ui.value = old.copy(
            deviceName = name, playing = rmc.isPlaying, positionMs = pendingSkip ?: progress, durationMs = duration.coerceAtLeast(0L),
            audioTracks = named, activeAudio = active,
            subtitleTracks = subtitles, activeSubtitle = activeSubtitle,
            audioOffsetMs = if (StereoAudio.transcoding) StereoAudio.offsetMs else null,
            note = if (StereoAudio.transcoding) null else old.note,
            volume = session?.volume?.toFloat() ?: old.volume, muted = session?.isMute ?: old.muted,
        )
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = attach(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = attach(session)
        override fun onSessionEnded(session: CastSession, error: Int) {
            currentRemux = null
            lastSent = null
            if (!DlnaCastController.isActive()) { CastHost.ui.value = null; CastRelay.stop() }
        }
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {}
        override fun onSessionEnding(session: CastSession) {
            session.remoteMediaClient?.let { CastHost.lastPositionMs = it.approximateStreamPosition }
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) { CastHost.ui.value = null }
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }
}
