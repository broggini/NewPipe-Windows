/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat

/** The current picture. [Bitmap] must only be touched inside [read]. */
class VideoFrames {
    private val lock = Any()
    private var bytes = ByteArray(0)
    private var info = ImageInfo.DEFAULT
    private var bitmap = Bitmap()
    private var bitmapNumber = 0L
    private val mutableNumber = MutableStateFlow(0L)

    /** Increases with every frame, 0 as long as there is no picture. */
    val number: StateFlow<Long> = mutableNumber

    /**
     * Width divided by height, null if unknown. Not to be derived from the bitmap: VLC includes the
     * padding of the decoder in the size it asks for, and then stretches the picture to fill it.
     */
    val aspectRatio = MutableStateFlow<Float?>(null)

    internal fun resize(width: Int, height: Int) = synchronized(lock) {
        bytes = ByteArray(width * height * 4)
        info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
    }

    internal fun write(buffer: ByteBuffer) {
        synchronized(lock) {
            buffer.rewind()
            buffer.get(bytes, 0, minOf(bytes.size, buffer.remaining()))
        }
        mutableNumber.value++
    }

    internal fun clear() {
        mutableNumber.value = 0
        aspectRatio.value = null
    }

    fun <T> read(block: (Bitmap) -> T): T = synchronized(lock) {
        val current = mutableNumber.value
        if (bitmapNumber != current && bytes.isNotEmpty()) {
            bitmap.close()
            bitmap = Bitmap().apply {
                installPixels(info, bytes, info.width * 4)
                setImmutable() // So that it is not copied again for drawing
            }
            bitmapNumber = current
        }
        block(bitmap)
    }
}

/** Wraps one VLC player that draws into [frames]. */
class VlcPlayer private constructor(private val factory: MediaPlayerFactory) {
    interface Listener {
        fun onPlaying()
        fun onPaused()
        fun onBuffering(percent: Float)
        fun onPosition(milliseconds: Long)
        fun onDuration(milliseconds: Long)
        fun onFinished()
        fun onError()
    }

    val frames = VideoFrames()
    private val player = factory.mediaPlayers().newEmbeddedMediaPlayer()

    var listener: Listener? = null

    @Volatile
    private var target = 0L

    @Volatile
    private var targetValidUntil = 0L


    init {
        player.videoSurface().set(
            factory.videoSurfaces().newVideoSurface(
                object : BufferFormatCallback {
                    override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
                        // Every frame has to be copied. More than this is too much for that.
                        val scale = minOf(1.0, MAX_PIXELS.toDouble() / (sourceWidth * sourceHeight))
                            .let(Math::sqrt)
                        val width = (sourceWidth * scale).toInt().coerceAtLeast(2) / 2 * 2
                        val height = (sourceHeight * scale).toInt().coerceAtLeast(2) / 2 * 2
                        frames.resize(width, height)
                        return RV32BufferFormat(width, height)
                    }

                    override fun newFormatSize(w: Int, h: Int, displayW: Int, displayH: Int) = Unit

                    override fun allocatedBuffers(buffers: Array<out ByteBuffer>) = Unit
                },
                object : RenderCallback {
                    override fun lock(mediaPlayer: MediaPlayer?) = Unit

                    override fun display(
                        mediaPlayer: MediaPlayer,
                        nativeBuffers: Array<out ByteBuffer>,
                        bufferFormat: BufferFormat,
                        displayWidth: Int,
                        displayHeight: Int
                    ) = frames.write(nativeBuffers[0])

                    override fun unlock(mediaPlayer: MediaPlayer?) = Unit
                },
                true
            )
        )
        player.events().addMediaPlayerEventListener(
            object : MediaPlayerEventAdapter() {
                override fun playing(mediaPlayer: MediaPlayer) = listener?.onPlaying() ?: Unit

                override fun videoOutput(mediaPlayer: MediaPlayer, newCount: Int) {
                    mediaPlayer.submit(::updateAspectRatio)
                }

                override fun paused(mediaPlayer: MediaPlayer) = listener?.onPaused() ?: Unit
                override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) =
                    listener?.onBuffering(newCache) ?: Unit

                override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
                    // After a jump, VLC first reports the time of the last key frame before it
                    if (newTime < target - 500 && System.currentTimeMillis() < targetValidUntil) return
                    targetValidUntil = 0
                    listener?.onPosition(newTime)
                }

                override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) =
                    listener?.onDuration(newLength) ?: Unit

                override fun finished(mediaPlayer: MediaPlayer) = listener?.onFinished() ?: Unit
                override fun error(mediaPlayer: MediaPlayer) = listener?.onError() ?: Unit
            }
        )
    }

    private fun updateAspectRatio() {
        val track = player.media().info()?.videoTracks()?.firstOrNull() ?: return
        if (track.width() <= 0 || track.height() <= 0) return
        val pixelRatio = if (track.sampleAspectRatio() > 0 && track.sampleAspectRatioBase() > 0) {
            track.sampleAspectRatio().toFloat() / track.sampleAspectRatioBase()
        } else {
            1f
        }
        frames.aspectRatio.value = track.width() * pixelRatio / track.height()
    }

    // VLC may deadlock if it is controlled from one of its own callbacks, therefore submit()

    fun play(source: Source, startAt: Long, subtitleUrl: String? = null) {
        val options = buildList {
            add(":network-caching=$NETWORK_CACHE_MS")
            source.audioUrl?.let { add(":input-slave=$it") }
            source.userAgent?.let { add(":http-user-agent=$it") }
            if (startAt > 0) add(":start-time=${startAt / 1000.0}")
        }
        player.submit {
            frames.clear()
            player.media().play(source.url, *options.toTypedArray())
            subtitleUrl?.let { player.subpictures().setSubTitleUri(it) }
        }
    }

    fun setPaused(paused: Boolean) = player.submit { player.controls().setPause(paused) }

    fun stop() = player.submit {
        player.controls().stop()
        frames.clear()
    }

    fun seekTo(milliseconds: Long) = player.submit {
        target = milliseconds
        targetValidUntil = System.currentTimeMillis() + JUMP_TIMEOUT_MS
        player.controls().setTime(milliseconds)
    }

    /** @param percent 0 to 100 */
    fun setVolume(percent: Int) = player.submit { player.audio().setVolume(percent) }

    fun setSpeed(speed: Float) = player.submit { player.controls().setRate(speed) }

    fun setSubtitle(url: String?) = player.submit {
        if (url == null) {
            player.subpictures().setTrack(-1)
        } else {
            player.subpictures().setSubTitleUri(url)
        }
    }

    fun release() {
        player.controls().stop()
        player.release()
        factory.release()
    }

    companion object {
        private const val MAX_PIXELS = 1920 * 1200
        private const val NETWORK_CACHE_MS = 1500
        private const val JUMP_TIMEOUT_MS = 1500L

        /** @return null if VLC is not installed */
        fun create(): VlcPlayer? {
            if (!NativeDiscovery().discover()) return null
            return VlcPlayer(
                MediaPlayerFactory("--no-video-title-show", "--quiet", "--no-metadata-network-access")
            )
        }
    }
}
