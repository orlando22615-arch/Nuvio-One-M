package com.nuvio.app.music

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import com.nuvio.app.music.engine.data.YtMusicRepository
import com.nuvio.app.music.engine.data.model.SearchFilter
import com.nuvio.app.music.engine.data.model.SearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Play <artist / song>" from a voice assistant or launcher (Android's MEDIA_PLAY_FROM_SEARCH):
 * searches YouTube Music for songs, plays them through the music player and brings the app to the
 * front on the Music tab with Now Playing open.
 *
 * Horizon (car / phone) sends the extra "horizon.background" = true: then the music only plays in the
 * background and the app stays out of sight, so Horizon's map stays on screen.
 */
class MusicVoiceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val query = (intent?.getStringExtra(SearchManager.QUERY)
            ?: intent?.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE)
            ?: intent?.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST)).orEmpty().trim()
        val background = intent?.getBooleanExtra(EXTRA_BACKGROUND, false) == true
        val app = applicationContext
        // Bring the app to the front, so the music is on screen and not only in the background
        // (not when Horizon asked for background play: its map stays in view).
        if (!background) {
            val open = (packageManager.getLeanbackLaunchIntentForPackage(packageName)
                ?: packageManager.getLaunchIntentForPackage(packageName))
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (open != null) runCatching { startActivity(open) }
        }
        finish()
        scope.launch {
            MusicPlayer.init(app)
            if (query.isEmpty()) {
                // "play music" without a name: carry on with what was playing
                if (MusicPlayer.state.value.queue.isNotEmpty()) {
                    MusicPlayer.toggle()
                    if (!background) com.nuvio.app.features.music.MusicHost.openMusicRequest++
                }
                return@launch
            }
            val songs = withContext(Dispatchers.IO) {
                YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull().orEmpty()
                    .mapNotNull {
                        when (it) {
                            is SearchResult.TopTrack -> it.song
                            is SearchResult.Track -> it.song
                            else -> null
                        }
                    }
                    .take(25)
            }
            if (songs.isEmpty()) {
                Toast.makeText(app, "Niets gevonden voor “$query”", Toast.LENGTH_LONG).show()
            } else {
                MusicPlayer.playQueue(songs, 0)
                if (!background) com.nuvio.app.features.music.MusicHost.openMusicRequest++
            }
        }
    }

    private companion object {
        /** Sent by Horizon (VoiceActivity.EXTRA_BACKGROUND): play without coming to the front. */
        const val EXTRA_BACKGROUND = "horizon.background"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
