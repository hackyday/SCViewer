package com.scviewer.fire.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.PlayerView
import com.scviewer.fire.R
import com.scviewer.fire.data.ProgressStore
import com.scviewer.fire.data.WatchProgress
import com.scviewer.fire.download.DownloadEntry
import com.scviewer.fire.download.DownloadManager
import java.io.File

/**
 * Player OFFLINE (Media3/ExoPlayer) per un download completato.
 *
 * Legge il master HLS locale (file:///…/downloads/<id>/master.m3u8) con i
 * segmenti e le chiavi AES già su disco: nessuna rete. Salva l'avanzamento
 * nello stesso [ProgressStore] usato dallo stream live, così "Continua a
 * guardare" funziona anche dopo la visione offline.
 */
class OfflinePlayerActivity : Activity() {

    private var player: ExoPlayer? = null
    private var entry: DownloadEntry? = null
    private var profileId: String = "default"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastSaved = 0L

    private val saveRunnable = object : Runnable {
        override fun run() {
            saveProgress(force = false)
            mainHandler.postDelayed(this, 5_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_offline_player)
        DownloadManager.init(applicationContext)

        val downloadId = intent.getStringExtra(EXTRA_DOWNLOAD_ID).orEmpty()
        profileId = intent.getStringExtra(EXTRA_PROFILE_ID) ?: "default"
        val item = DownloadManager.find(downloadId)
        if (item == null || !item.isPlayable) {
            Toast.makeText(this, R.string.download_offline_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val master: File? = DownloadManager.localMaster(downloadId)
        if (master == null || !master.exists()) {
            Toast.makeText(this, R.string.download_offline_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        entry = item
        playLocal(item, master)
    }

    private fun playLocal(item: DownloadEntry, master: File) {
        val view = findViewById<PlayerView>(R.id.offlinePlayerView)
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        view.player = exo
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)

        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.episodeTitle.ifBlank { null })
            .build()
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(master))
            .setMediaMetadata(metadata)
            .build()
        val hls = HlsMediaSource.Factory(DefaultDataSource.Factory(this))
            .createMediaSource(mediaItem)
        exo.setMediaSource(hls)

        val resume = resumePosition(item)
        if (resume > 0) exo.seekTo(resume)
        exo.prepare()
        exo.playWhenReady = true

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "offline playback error", error)
                Toast.makeText(
                    this@OfflinePlayerActivity,
                    getString(R.string.download_offline_error, error.errorCodeName),
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        mainHandler.postDelayed(saveRunnable, 5_000L)
    }

    private fun resumePosition(item: DownloadEntry): Long {
        val p = ProgressStore.get(this).get(item.titleId, profileId) ?: return 0L
        val sameEpisode = p.type == "movie" ||
            (p.season == item.season && p.episode == item.episode)
        if (!sameEpisode) return 0L
        if (p.durationSec < 60 || p.positionSec < 30) return 0L
        if (p.positionSec >= p.durationSec - 5) return 0L
        return p.positionSec * 1000L
    }

    private fun saveProgress(force: Boolean) {
        val exo = player ?: return
        val item = entry ?: return
        val dur = (exo.duration / 1000L).toInt()
        val pos = (exo.currentPosition / 1000L).toInt()
        if (dur <= 60 || pos < 5) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSaved < 4_000L) return
        lastSaved = now
        val progress = WatchProgress(
            titleId = item.titleId,
            name = item.title,
            slug = item.slug,
            type = item.type,
            season = if (item.type == "tv") item.season else null,
            episode = if (item.type == "tv") item.episode else null,
            episodeName = item.episodeTitle.ifBlank { null },
            positionSec = pos,
            durationSec = dur,
            url = offlineWatchPath(item),
            poster = item.posterUrl.ifBlank { null },
            updatedAt = now
        )
        ProgressStore.get(this).save(progress, profileId)
    }

    private fun offlineWatchPath(item: DownloadEntry): String = buildString {
        append("/it/watch/").append(item.titleId)
        if (item.episodeId > 0) append("?e=").append(item.episodeId)
    }

    override fun onPause() {
        super.onPause()
        saveProgress(force = true)
        player?.pause()
    }

    override fun onStop() {
        super.onStop()
        saveProgress(force = true)
        player?.pause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    /** BACK: chiude (il controller Media3 gestisce già la sua visibilità). */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        saveProgress(force = true)
        finish()
    }

    companion object {
        private const val TAG = "OfflinePlayer"
        const val EXTRA_DOWNLOAD_ID = "downloadId"
        const val EXTRA_PROFILE_ID = "profileId"

        fun intent(context: Context, downloadId: String, profileId: String): Intent =
            Intent(context, OfflinePlayerActivity::class.java)
                .putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                .putExtra(EXTRA_PROFILE_ID, profileId)
    }
}
