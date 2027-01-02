package com.scviewer.fire.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.scviewer.fire.R
import com.scviewer.fire.data.ProgressStore
import com.scviewer.fire.data.WatchProgress
import com.scviewer.fire.download.AudioSyncMatcher
import com.scviewer.fire.download.DownloadEntry
import com.scviewer.fire.download.DownloadManager
import com.scviewer.fire.cast.DeviceProfile
import java.io.File

/**
 * Player OFFLINE (Media3/ExoPlayer) per un download completato.
 *
 * Usa la STESSA interfaccia del player principale: top bar con titolo,
 * scrubber, e i tasti centrali (play, ±10s, muto, velocità). Il tasto play è
 * bianco a riposo e nero con anello quando è fuocato (TV).
 *
 * Legge il master HLS locale (file:///…/downloads/<id>/master.m3u8) con
 * segmenti e chiavi AES già su disco: nessuna rete. Salva l'avanzamento nello
 * stesso ProgressStore dello stream live.
 */
class OfflinePlayerActivity : Activity() {

    private var player: ExoPlayer? = null
    private var entry: DownloadEntry? = null
    private var profileId: String = "default"

    private lateinit var tapLayer: View
    private lateinit var topBar: View
    private lateinit var titleBlock: View
    private lateinit var bottomBar: View
    private lateinit var backBtn: TextView
    private lateinit var titleView: TextView
    private lateinit var episodeView: TextView
    private lateinit var playBtn: TextView
    private lateinit var rewBtn: TextView
    private lateinit var ffwBtn: TextView
    private lateinit var muteBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var timeCur: TextView
    private lateinit var timeTot: TextView
    private lateinit var scrubber: SeekBar

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var userSeeking = false
    private var muted = false
    private var speedIdx = 0
    private var lastSaved = 0L
    /** Su telefono i controlli sono touch: niente fuoco (il play resta
     *  bianco); su TV si navega col D-pad e il fuoco mostra il ring. */
    private val isPhone by lazy { DeviceProfile.isPhone(this) }

    private val focusOrder: List<View>
        get() = listOf(backBtn, playBtn, rewBtn, ffwBtn, muteBtn, speedBtn)
    private var focusIdx = 1

    private val hideRunnable = Runnable {
        if (player?.isPlaying == true) hideControls()
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            refreshTimeline()
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val saveRunnable = object : Runnable {
        override fun run() {
            saveProgress(force = false)
            mainHandler.postDelayed(this, 5_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_offline_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isPhone) applyImmersive()
        DownloadManager.init(applicationContext)

        bindViews()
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
        setupPlayer(item, master)
        wireControls()
        showControls()
    }

    private fun bindViews() {
        tapLayer = findViewById(R.id.offlineTapLayer)
        topBar = findViewById(R.id.offlineTopBar)
        titleBlock = findViewById(R.id.offlineTitleBlock)
        bottomBar = findViewById(R.id.offlineBottomBar)
        backBtn = findViewById(R.id.offlineBack)
        titleView = findViewById(R.id.offlineTitle)
        episodeView = findViewById(R.id.offlineEpisode)
        playBtn = findViewById(R.id.offlinePlay)
        rewBtn = findViewById(R.id.offlineRew)
        ffwBtn = findViewById(R.id.offlineFfw)
        muteBtn = findViewById(R.id.offlineMute)
        speedBtn = findViewById(R.id.offlineSpeed)
        timeCur = findViewById(R.id.offlineTimeCur)
        timeTot = findViewById(R.id.offlineTimeTot)
        scrubber = findViewById(R.id.offlineScrubber)
    }

    private fun setupPlayer(item: DownloadEntry, master: File) {
        val view = findViewById<PlayerView>(R.id.offlinePlayerView)
        view.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        view.player = exo
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)

        titleView.text = item.title
        episodeView.text = when {
            item.type == "tv" && item.episodeTitle.isNotBlank() ->
                "${item.seasonEpisodeTag()} · ${item.episodeTitle}"
            item.type == "tv" -> item.seasonEpisodeTag()
            else -> ""
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.episodeTitle.ifBlank { null })
            .build()
        val mediaSource = buildOfflineMediaSource(master, item, metadata)
        exo.setMediaSource(mediaSource)

        val resume = resumePosition(item)
        if (resume > 0) exo.seekTo(resume)
        exo.prepare()
        exo.playWhenReady = true

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayGlyph()
                if (isPlaying) scheduleHide() else showControls()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    showControls()
                    updatePlayGlyph()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "offline playback error", error)
                Toast.makeText(
                    this@OfflinePlayerActivity,
                    getString(R.string.download_offline_error, error.errorCodeName),
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        updatePlayGlyph()
        mainHandler.postDelayed(tickRunnable, 500L)
        mainHandler.postDelayed(saveRunnable, 5_000L)
    }

    /**
     * Costruisce la sorgente Media3 locale:
     * - Per i download combinati Movy+SC (`sync.json` con `mode="movy_sc"`),
     *   usa SOLO la traccia video da `video/index.m3u8` (scartando l'audio
     *   inglese muxato nel fMP4 Movy tramite [FilteringMediaSource]) e la
     *   traccia audio ITA da `audio/index.m3u8`, allineate con l'offset
     *   calcolato via [ClippingMediaSource] + [MergingMediaSource]. Se il
     *   punteggio non certifica l'allineamento (vecchi download o match fallito),
     *   riproduce il video Movy con la sua traccia muxata invece di unire audio
     *   italiano potenzialmente fuori sync.
     * - Per i download SC standard legge `master.m3u8` direttamente.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun buildOfflineMediaSource(
        master: File,
        item: DownloadEntry,
        metadata: MediaMetadata
    ): MediaSource {
        val hlsFactory = HlsMediaSource.Factory(DefaultDataSource.Factory(this))
        val dir = master.parentFile
        val syncMeta = dir?.let { AudioSyncMatcher.readSyncMeta(it) }
        val mode = syncMeta?.mode?.takeIf { it.isNotBlank() } ?: item.syncMode
        val offsetSec = syncMeta?.offsetSec ?: item.syncOffsetSec

        if (dir != null && mode == AudioSyncMatcher.MODE_MOVY_SC) {
            val videoPlaylist = File(dir, "video/index.m3u8")
            val audioPlaylist = File(dir, "audio/index.m3u8")
            if (videoPlaylist.exists() && videoPlaylist.length() > 0) {
                val videoItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(videoPlaylist))
                    .setMediaMetadata(metadata)
                    .build()
                val syncScore = syncMeta?.score ?: 0.0
                if (!audioPlaylist.exists() || audioPlaylist.length() <= 0 || syncScore < 0.55) {
                    Log.w(TAG, "offline Movy+SC senza offset affidabile (score=$syncScore): uso audio muxato")
                    return hlsFactory.createMediaSource(videoItem)
                }
                val audioItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(audioPlaylist))
                    .build()
                val videoOnly: MediaSource = FilteringMediaSource(
                    hlsFactory.createMediaSource(videoItem),
                    C.TRACK_TYPE_VIDEO
                )
                val audioOnly: MediaSource = hlsFactory.createMediaSource(audioItem)
                val offsetUs = (offsetSec * 1_000_000.0).toLong()
                val alignedVideo: MediaSource
                val alignedAudio: MediaSource
                when {
                    offsetUs > 10_000L -> {
                        alignedVideo = videoOnly
                        alignedAudio = ClippingMediaSource(audioOnly, offsetUs, C.TIME_END_OF_SOURCE)
                    }
                    offsetUs < -10_000L -> {
                        alignedVideo = ClippingMediaSource(videoOnly, -offsetUs, C.TIME_END_OF_SOURCE)
                        alignedAudio = audioOnly
                    }
                    else -> {
                        alignedVideo = videoOnly
                        alignedAudio = audioOnly
                    }
                }
                Log.i(TAG, "offline Movy+SC: offset=${"%.3f".format(offsetSec)}s score=$syncScore (offsetUs=$offsetUs)")
                return MergingMediaSource(true, true, alignedVideo, alignedAudio)
            }
        }

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(master))
            .setMediaMetadata(metadata)
            .build()
        return hlsFactory.createMediaSource(mediaItem)
    }

    private fun wireControls() {
        tapLayer.setOnClickListener {
            if (controlsVisible) hideControls() else showControls()
        }
        backBtn.setOnClickListener { finish() }
        playBtn.setOnClickListener {
            val exo = player ?: return@setOnClickListener
            if (exo.isPlaying) exo.pause() else {
                if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                exo.play()
            }
            updatePlayGlyph()
            showControls()
        }
        rewBtn.setOnClickListener { seekBy(-10_000L) }
        ffwBtn.setOnClickListener { seekBy(10_000L) }
        muteBtn.setOnClickListener {
            val exo = player ?: return@setOnClickListener
            muted = !muted
            exo.volume = if (muted) 0f else 1f
            muteBtn.text = if (muted) "MUTO" else "AUDIO"
            showControls()
        }
        speedBtn.setOnClickListener {
            val exo = player ?: return@setOnClickListener
            speedIdx = (speedIdx + 1) % SPEEDS.size
            val rate = SPEEDS[speedIdx]
            exo.setPlaybackSpeed(rate)
            speedBtn.text = when (rate) {
                1f -> "1x"
                1.25f -> "1.25x"
                1.5f -> "1.5x"
                else -> "0.75x"
            }
            showControls()
        }
        scrubber.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val exo = player ?: return
                if (exo.duration <= 0) return
                timeCur.text = formatMs(exo.duration * progress / 100L)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {
                userSeeking = true
                mainHandler.removeCallbacks(hideRunnable)
            }

            override fun onStopTrackingTouch(bar: SeekBar?) {
                val exo = player
                if (exo != null && exo.duration > 0) {
                    exo.seekTo(exo.duration * (bar?.progress ?: 0) / 100L)
                }
                userSeeking = false
                scheduleHide()
            }
        })
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration
        val target = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        exo.seekTo(if (dur > 0) target.coerceAtMost(dur) else target)
        refreshTimeline()
        showControls()
    }

    // -- Controlli: visibilità + fuoco ---------------------------------------

    private fun showControls() {
        controlsVisible = true
        topBar.visibility = View.VISIBLE
        titleBlock.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        if (!isPhone && !focusOrder.contains(currentFocus())) {
            focusOrder.getOrNull(focusIdx)?.requestFocus()
        }
        scheduleHide()
    }

    private fun hideControls() {
        controlsVisible = false
        topBar.visibility = View.GONE
        titleBlock.visibility = View.GONE
        bottomBar.visibility = View.GONE
        currentFocus()?.clearFocus()
    }

    private fun currentFocus(): View? = window?.currentFocus?.takeIf { it !== window?.decorView }

    private fun scheduleHide() {
        mainHandler.removeCallbacks(hideRunnable)
        if (player?.isPlaying == true) mainHandler.postDelayed(hideRunnable, 4_000L)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (controlsVisible) hideControls() else finish()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (event.action == KeyEvent.ACTION_DOWN) playBtn.performClick()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (event.action == KeyEvent.ACTION_DOWN) seekBy(-10_000L)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (event.action == KeyEvent.ACTION_DOWN) seekBy(10_000L)
                return true
            }
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        showControls()
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> moveFocus(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> moveFocus(1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                focusOrder.getOrNull(focusIdx)?.performClick()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun moveFocus(delta: Int) {
        val list = focusOrder
        if (list.isEmpty()) return
        focusIdx = ((focusIdx + delta) % list.size + list.size) % list.size
        list.forEach {
            it.background = if (it === playBtn) {
                resources.getDrawable(R.drawable.player_play_button, theme)
            } else {
                resources.getDrawable(R.drawable.player_pill, theme)
            }
        }
        // Play: selector proprio (bianco/nеro su focus). Gli altri: anello.
        if (list[focusIdx] !== playBtn) {
            list[focusIdx].background = resources.getDrawable(R.drawable.player_focus, theme)
        }
        list[focusIdx].requestFocus()
    }

    // -- Timeline -------------------------------------------------------------

    private fun refreshTimeline() {
        val exo = player ?: return
        val dur = exo.duration
        val pos = exo.currentPosition
        timeTot.text = formatMs(dur)
        if (!userSeeking) {
            timeCur.text = formatMs(pos)
            if (dur > 0) scrubber.progress = ((pos * 100L) / dur).toInt().coerceIn(0, 100)
        }
    }

    private fun updatePlayGlyph() {
        val playing = player?.isPlaying == true
        playBtn.text = if (playing) "❚❚" else "▶"
    }

    private fun formatMs(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000L
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    // -- Progresso ------------------------------------------------------------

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
        ProgressStore.get(this).save(
            WatchProgress(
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
            ),
            profileId
        )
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


    /** Immersive sticky (solo telefono): barre di sistema via durante il
     *  film, riappaiono con lo swipe dal bordo. Su TV non fa nulla. */
    private fun applyImmersive() {
        if (!isPhone) return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    companion object {
        private const val TAG = "OfflinePlayer"
        private val SPEEDS = listOf(1f, 1.25f, 1.5f, 0.75f)
        const val EXTRA_DOWNLOAD_ID = "downloadId"
        const val EXTRA_PROFILE_ID = "profileId"

        fun intent(context: Context, downloadId: String, profileId: String): Intent =
            Intent(context, OfflinePlayerActivity::class.java)
                .putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                .putExtra(EXTRA_PROFILE_ID, profileId)
    }
}
