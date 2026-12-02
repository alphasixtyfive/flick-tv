package app.flick.tv.notifications

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import app.flick.tv.R
import app.flick.tv.homeassistant.CameraWebRtcSignaling
import app.flick.tv.homeassistant.HaCamera
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.webrtc.SurfaceViewRenderer

private const val playbackTimeoutMillis = 15_000L

/** Owns a single live video feed. */
@OptIn(UnstableApi::class)
internal class CameraViewer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val stream: suspend (String) -> String,
    private val webRtc: suspend (String, suspend (CameraWebRtcSignaling) -> Unit) -> Unit,
) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val font = context.resources.getFont(R.font.google_sans_flex_tv)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
    private val freshPlaylist = CacheControl.Builder().noCache().noStore().build()
    private var popup: CameraPopup? = null

    @MainThread
    fun show(title: String, camera: String, activity: Activity?, onBack: () -> Unit): Boolean {
        dismiss()
        val frame = CameraFrame(activity ?: context, title, onBack)
        val dialog = activity?.let { Dialog(it, R.style.Theme_Flick) }
        // Post playback cleanup to Main rather than releasing inside a Media3 callback.
        val playback = scope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) { playCamera(frame, camera) }
        popup = CameraPopup(frame, dialog, playback)
        try {
            if (dialog == null) {
                val params = WindowManager.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.OPAQUE)
                    .apply { setTitle("Flick camera") }
                windows.addView(frame, params)
            } else {
                dialog.setContentView(frame)
                dialog.setOnDismissListener { frame.close() }
                dialog.show()
                dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        } catch (_: RuntimeException) {
            dismiss()
            return false
        }
        playback.start()
        return true
    }

    private suspend fun playCamera(frame: CameraFrame, camera: String) {
        try {
            playWebRtc(frame, camera)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            Log.i("FlickTvCamera", "WebRTC ended (${problem.javaClass.simpleName})")
        } catch (_: LinkageError) {
            Log.i("FlickTvCamera", "WebRTC runtime unavailable")
        }

        if (!isCurrent(frame)) return
        frame.showConnecting()
        try {
            playHls(frame, camera)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            Log.i("FlickTvCamera", "HLS ended (${problem.javaClass.simpleName})")
        }
        if (isCurrent(frame)) frame.showUnavailable()
    }

    private suspend fun playHls(frame: CameraFrame, camera: String) = coroutineScope {
        val startedAt = SystemClock.elapsedRealtime()
        val source = cameraHlsSource(stream(camera))
        ensureActive()
        val buffer = DefaultLoadControl.Builder().setBufferDurationsMs(10_000, 20_000, 500, 1_500).build()
        val video = ExoPlayer.Builder(context).setLoadControl(buffer).build()
        val finished = CompletableDeferred<Unit>()
        val frames = CameraHlsFrames()
        var deadline: Job? = null

        fun startDeadline() {
            if (deadline?.isActive == true) return
            deadline = launch {
                delay(playbackTimeoutMillis)
                finished.complete(Unit)
            }
        }

        fun clearDeadline() {
            deadline?.cancel()
            deadline = null
        }

        val listener = object : Player.Listener {
            private val window = Timeline.Window()
            private var checkedStartupPosition = false
            private val active get() = isCurrent(frame) && !finished.isCompleted

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val index = video.currentMediaItemIndex
                if (!active || checkedStartupPosition || frames.hasRendered || index !in 0 until timeline.windowCount) return
                timeline.getWindow(index, window)
                if (!window.isLive || !window.isDynamic || !window.isSeekable || window.durationMs <= 0L) return
                checkedStartupPosition = true
                cameraHlsStart(window.durationMs, window.defaultPositionMs, video.currentPosition)?.let { video.seekTo(it) }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (active && size.width > 0 && size.height > 0) {
                    frame.updateVideoAspectRatio(size.width * size.pixelWidthHeightRatio / size.height)
                }
            }

            override fun onRenderedFirstFrame() {
                if (!active) return
                clearDeadline()
                if (frames.renderedFrame()) {
                    val offset = video.currentLiveOffset.takeUnless { it == C.TIME_UNSET }
                    val behind = video.duration.takeUnless { it == C.TIME_UNSET }
                        ?.let { (it - video.currentPosition).coerceAtLeast(0) }
                    Log.i("FlickTvCamera", "hls_first_frame startup_ms=${SystemClock.elapsedRealtime() - startedAt} live_offset_ms=$offset playlist_behind_ms=$behind")
                }
                frame.showLive()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (!active) return
                when (state) {
                    Player.STATE_ENDED -> finished.complete(Unit)
                    Player.STATE_BUFFERING -> {
                        startDeadline()
                        if (frames.hasRendered) frame.showBuffering()
                    }
                    Player.STATE_READY -> if (frames.readyIsLive) {
                        clearDeadline()
                        frame.showLive()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!active) return
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && frames.beginRecovery()) {
                    startDeadline()
                    frame.showBuffering()
                    video.seekToDefaultPosition()
                    video.prepare()
                } else {
                    finished.complete(Unit)
                }
            }
        }

        try {
            video.trackSelectionParameters = video.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            video.setVideoTextureView(frame.texture)
            video.addListener(listener)
            startDeadline()
            video.setMediaSource(source)
            video.playWhenReady = true
            video.prepare()
            finished.await()
        } finally {
            clearDeadline()
            video.removeListener(listener)
            video.release()
        }
    }

    private fun cameraHlsSource(url: String): HlsMediaSource {
        val origin = url.toHttpUrl()
        val client = http.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            if (!HaCamera.sameOrigin(origin, request.url)) throw IOException("Unexpected camera stream host")
            chain.proceed(if (request.url.encodedPath.endsWith(".m3u8", ignoreCase = true))
                request.newBuilder().cacheControl(freshPlaylist).build() else request)
        }.build()
        val item = MediaItem.Builder().setUri(url)
            .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(1_000).build()).build()
        return HlsMediaSource.Factory(OkHttpDataSource.Factory(client)).createMediaSource(item)
    }

    private suspend fun playWebRtc(frame: CameraFrame, camera: String) = coroutineScope {
        val started = SystemClock.elapsedRealtime()
        val startup = launch {
            delay(8_000)
            throw IOException("WebRTC did not show a frame in time")
        }
        try {
            webRtc(camera) { signaling ->
                if (!isCurrent(frame)) return@webRtc
                val renderer = SurfaceViewRenderer(frame.context)
                frame.addView(renderer, 0, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                try {
                    playCameraWebRtc(context, renderer, signaling) {
                        startup.cancel()
                        Log.i("FlickTvCamera", "WebRTC first frame in ${SystemClock.elapsedRealtime() - started} ms")
                        if (isCurrent(frame)) frame.showLive()
                    }
                } finally { frame.removeView(renderer) }
            }
        } finally { startup.cancel() }
    }

    @MainThread
    fun dismiss() {
        val current = popup ?: return
        popup = null
        current.playback.cancel()
        if (current.dialog != null) current.dialog.dismiss()
        else runCatching { windows.removeViewImmediate(current.frame) }
    }

    private fun isCurrent(frame: CameraFrame) = popup?.frame === frame

    private class CameraPopup(val frame: CameraFrame, val dialog: Dialog?, val playback: Job)

    private fun dp(value: Int) = (value * density + .5f).toInt()
    private fun label(context: Context, value: String, size: Float) = TextView(context).apply {
        text = value
        textSize = size
        typeface = Typeface.create(font, Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
    }
    private fun control(context: Context, value: String, onClick: () -> Unit) = label(context, value, 16f).apply {
        val active = intArrayOf(android.R.attr.state_focused)
        val idle = intArrayOf()
        gravity = Gravity.CENTER
        background = StateListDrawable().apply {
            addState(active, pill(Color.rgb(237, 240, 245)))
            addState(idle, pill(0xee16212a.toInt()))
        }
        setTextColor(ColorStateList(arrayOf(active, idle), intArrayOf(Color.rgb(23, 33, 49), Color.WHITE)))
        setPadding(dp(19), 0, dp(19), 0)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(64).toFloat()
    }

    private inner class CameraFrame(context: Context, title: String, private val onBack: () -> Unit) : FrameLayout(context) {
        val texture = TextureView(context)
        private var videoAspectRatio = 0f
        private val status = label(context, "Connecting…", 14f).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = pill(0xee16212a.toInt())
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        private val live = SpannableString("●  Live").apply {
            setSpan(ForegroundColorSpan(Color.rgb(119, 227, 173)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        init {
            setBackgroundColor(Color.BLACK)
            addView(texture, LayoutParams(1, 1, Gravity.CENTER))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
            val back = control(context, "‹  Back", ::close)
            val heading = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(48), dp(28), dp(48), dp(22))
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xe6080d15.toInt(), Color.TRANSPARENT))
                addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
                addView(label(context, title.ifBlank { "Camera" }, 22f).apply { maxLines = 1 },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
                addView(status)
            }
            addView(heading, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            back.post { if (isCurrent(this)) back.requestFocus() }
        }

        fun close() { if (isCurrent(this)) onBack() }

        fun showConnecting() { status.text = "Connecting…" }
        fun showBuffering() { status.text = "Buffering…" }
        fun showLive() { status.text = live }
        fun showUnavailable() { status.text = "Camera unavailable" }

        fun updateVideoAspectRatio(aspectRatio: Float) {
            videoAspectRatio = aspectRatio
            fitVideo()
        }

        private fun fitVideo() {
            if (videoAspectRatio <= 0f || width <= 0 || height <= 0) return
            val videoWidth = minOf(width, (height * videoAspectRatio).toInt()).coerceAtLeast(1)
            val videoHeight = minOf(height, (videoWidth / videoAspectRatio).toInt()).coerceAtLeast(1)
            val layout = texture.layoutParams
            if (layout.width != videoWidth || layout.height != videoHeight) {
                texture.layoutParams = LayoutParams(videoWidth, videoHeight, Gravity.CENTER)
            }
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) close()
            return true
        }
    }
}

/** A ready player can resume after ordinary buffering. Starting and re-seeking need a frame. */
internal class CameraHlsFrames {
    var hasRendered = false
        private set
    private var recovering = false
    val readyIsLive get() = hasRendered && !recovering

    fun renderedFrame(): Boolean {
        val firstFrame = !hasRendered
        hasRendered = true
        recovering = false
        return firstFrame
    }

    fun beginRecovery(): Boolean {
        if (recovering) return false
        recovering = true
        return true
    }
}

internal fun cameraHlsStart(durationMs: Long, defaultPositionMs: Long, currentPositionMs: Long): Long? {
    if (durationMs <= 2_000 || defaultPositionMs < 0 || currentPositionMs < 0) return null
    val nearLive = durationMs - 2_000
    return nearLive.takeIf { it - maxOf(defaultPositionMs, currentPositionMs) >= 2_000 }
}
