/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.newpipe.desktop.data.AppSettings
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.download.YtDlpVideo
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.extract.mayWorkElsewhere
import net.newpipe.desktop.extract.userMessage
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.SubtitlesStream

enum class Repeat { OFF, ALL, ONE }

/** The ways to get a video, one after the other until it plays. */
enum class Attempt {
    FIRST,

    /** Most likely the media URL has expired while the video was paused. */
    REFRESHED,

    /** What NewPipe Extractor finds does not play, but yt-dlp goes about it differently. */
    YT_DLP;

    /** @return null if there is nothing else to try */
    fun next(hasYtDlp: Boolean): Attempt? = when (this) {
        FIRST -> REFRESHED
        REFRESHED -> YT_DLP.takeIf { hasYtDlp }
        YT_DLP -> null
    }
}

data class PlayerState(
    val queue: List<Video> = emptyList(),
    val index: Int = -1,
    /** Null while loading. */
    val info: StreamInfo? = null,
    val quality: Quality? = null,
    val qualities: List<Quality> = emptyList(),
    val subtitle: SubtitlesStream? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    /** Whether yt-dlp stands in for NewPipe Extractor. */
    val usesYtDlp: Boolean = false,
    val finished: Boolean = false,
    val error: String? = null,
    val duration: Long = 0,
    val audioOnly: Boolean = false,
    val speed: Float = 1f,
    val volume: Int = 100,
    val muted: Boolean = false,
    val repeat: Repeat = Repeat.OFF
) {
    val current: Video? get() = queue.getOrNull(index)
    val hasNext: Boolean get() = index + 1 < queue.size || (repeat == Repeat.ALL && queue.size > 1)
}

/** The queue and everything that can be done with it. To be called from the UI thread only. */
class PlayerController(
    private val scope: CoroutineScope,
    private val library: Library,
    private val settings: AppSettings,
    private val player: VlcPlayer?,
    private val ytDlp: YtDlp? = null
) {
    private val mutableState = MutableStateFlow(
        PlayerState(volume = settings.volume, audioOnly = settings.audioOnly)
    )
    val state: StateFlow<PlayerState> = mutableState.asStateFlow()

    private val mutablePosition = MutableStateFlow(0L)

    /** Separate from [state] because it changes several times per second. */
    val position: StateFlow<Long> = mutablePosition.asStateFlow()

    val frames: VideoFrames? get() = player?.frames
    val isAvailable: Boolean get() = player != null

    private var loading: Job? = null
    private var source: Source? = null
    private var segmentStarts: List<Long> = emptyList()
    private var attempt = Attempt.FIRST
    private var described: Described? = null

    /** What yt-dlp has found for the current video, because it takes some seconds to ask it. */
    private class Described(val video: YtDlpVideo, val time: Long = System.currentTimeMillis())

    private val hasYtDlp get() = player != null && ytDlp?.isInstalled == true

    init {
        player?.listener = object : VlcPlayer.Listener {
            override fun onPlaying() = onUi {
                mutableState.update { it.copy(playing = true, buffering = false) }
                player.setVolume(effectiveVolume())
                if (state.value.speed != 1f) player.setSpeed(state.value.speed)
            }

            override fun onPaused() = onUi {
                mutableState.update { it.copy(playing = false) }
                saveProgress()
            }

            override fun onBuffering(percent: Float) =
                mutableState.update { it.copy(buffering = percent < 100f) }

            override fun onPosition(milliseconds: Long) {
                mutablePosition.value = milliseconds
            }

            override fun onDuration(milliseconds: Long) =
                mutableState.update { if (milliseconds > 0) it.copy(duration = milliseconds) else it }

            override fun onFinished() = onUi { if (source != null) finished() }

            // Without a source it is about a video that has been given up already
            override fun onError() = onUi { if (source != null) retryOrFail() }
        }
        StreamProxy.onRefused = { url ->
            onUi { if (url == source?.url || url == source?.audioUrl) retryOrFail() }
        }
        scope.launch {
            while (isActive) {
                delay(SAVE_INTERVAL_MS)
                if (state.value.playing) {
                    saveProgress()
                    keepScreenOn()
                }
            }
        }
    }

    private fun onUi(block: () -> Unit) {
        scope.launch(Dispatchers.Main) { block() }
    }

    private fun effectiveVolume() = state.value.let { if (it.muted) 0 else it.volume }

    // region Queue

    /** Replaces the queue. */
    fun play(videos: List<Video>, index: Int = 0) {
        if (videos.isEmpty()) return
        saveProgress()
        mutableState.update { it.copy(queue = videos) }
        open(index)
    }

    /**
     * Plays [video] now. If it is in the queue already, jumps there.
     *
     * @param startAt where to start, null for the position where it was stopped last time
     */
    fun play(video: Video, startAt: Long? = null) {
        val current = state.value
        val position = current.queue.indexOfFirst { it.key == video.key }
        when {
            position < 0 -> {
                saveProgress()
                mutableState.update { it.copy(queue = listOf(video)) }
                open(0, startAt)
            }

            startAt == null -> jumpTo(position)
            position == current.index && current.error == null -> seekTo(startAt)
            else -> {
                saveProgress()
                open(position, startAt)
            }
        }
    }

    fun enqueue(videos: List<Video>, next: Boolean = false) {
        if (videos.isEmpty()) return
        if (state.value.current == null) return play(videos)
        mutableState.update {
            val at = if (next) it.index + 1 else it.queue.size
            it.copy(queue = it.queue.take(at) + videos + it.queue.drop(at))
        }
    }

    fun removeFromQueue(index: Int) {
        val current = state.value
        when {
            index !in current.queue.indices -> return
            current.queue.size == 1 -> close()
            else -> {
                val remaining = current.queue.filterIndexed { i, _ -> i != index }
                val removesCurrent = index == current.index
                if (removesCurrent) saveProgress()
                val newIndex = if (index < current.index) current.index - 1 else current.index
                mutableState.update { it.copy(queue = remaining, index = newIndex) }
                if (removesCurrent) open(newIndex.coerceAtMost(remaining.lastIndex))
            }
        }
    }

    fun shuffle() = mutableState.update { state ->
        val current = state.current ?: return@update state
        val others = state.queue.filterIndexed { i, _ -> i != state.index }
        state.copy(queue = listOf(current) + others.shuffled(), index = 0)
    }

    fun jumpTo(index: Int) {
        if (index == state.value.index && state.value.error == null) return
        saveProgress()
        open(index)
    }

    fun next() {
        val current = state.value
        when {
            current.index + 1 < current.queue.size -> jumpTo(current.index + 1)
            current.hasNext -> jumpTo(0)
        }
    }

    fun previous() {
        val current = state.value
        // The usual behaviour: first go back to the beginning
        if (position.value > RESTART_MS || current.index <= 0) seekTo(0) else jumpTo(current.index - 1)
    }

    // endregion
    // region Playback

    private fun open(
        index: Int,
        startAt: Long? = null,
        attempt: Attempt = Attempt.FIRST,
        keepInfo: Boolean = false
    ) {
        val video = state.value.queue.getOrNull(index) ?: return
        loading?.cancel()
        player?.stop()
        source = null
        mutablePosition.value = startAt ?: 0
        this.attempt = attempt
        if (!keepInfo) described = null
        mutableState.update {
            it.copy(
                index = index,
                info = if (keepInfo) it.info else null,
                quality = null,
                qualities = if (keepInfo) it.qualities else emptyList(),
                subtitle = if (keepInfo) it.subtitle else null,
                playing = false,
                buffering = true,
                usesYtDlp = attempt == Attempt.YT_DLP,
                finished = false,
                error = null,
                duration = video.duration.coerceAtLeast(0) * 1000
            )
        }
        loading = scope.launch {
            try {
                val selected = try {
                    if (attempt == Attempt.YT_DLP) selectWithYtDlp(index, video) else select(index, video)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt == Attempt.YT_DLP || !hasYtDlp || !e.mayWorkElsewhere()) throw e
                    this@PlayerController.attempt = Attempt.YT_DLP
                    mutableState.update { it.copy(usesYtDlp = true) }
                    try {
                        selectWithYtDlp(index, video)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (other: Exception) {
                        throw e.apply { addSuppressed(other) }
                    }
                }
                if (player == null || selected == null) {
                    mutableState.update { it.copy(buffering = false) }
                    return@launch
                }
                val complete = state.value.info?.let { Video(it) } ?: video
                val start = withContext(Dispatchers.IO) {
                    if (settings.keepHistory && !keepInfo) library.addToHistory(complete)
                    startAt ?: resumePosition(complete)
                }
                mutablePosition.value = start
                source = selected
                mutableState.update { it.copy(quality = selected.quality, qualities = selected.qualities) }
                player.play(selected, start, state.value.subtitle?.content)
                keepScreenOn()
                segmentStarts = emptyList()
                segmentStarts = withContext(Dispatchers.IO) { selected.segmentStarts() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.update { it.copy(buffering = false, error = e.userMessage()) }
            }
        }
    }

    private fun show(index: Int, info: StreamInfo) {
        // Lists and links do not contain everything
        val complete = Video(info)
        mutableState.update { state ->
            val queue = state.queue.mapIndexed { i, queued ->
                if (i == index) complete.copy(url = queued.url) else queued
            }
            state.copy(info = info, queue = queue)
        }
    }

    /** @return null if there is no player */
    private suspend fun select(index: Int, video: Video): Source? {
        val info = Extraction.stream(video.serviceId, video.url, fresh = attempt == Attempt.REFRESHED)
        show(index, info)
        if (player == null) return null
        return withContext(Dispatchers.IO) { info.selectSource(settings.maxHeight, state.value.audioOnly) }
    }

    private suspend fun selectWithYtDlp(index: Int, video: Video): Source? {
        val program = ytDlp ?: return null
        val known = described?.takeIf { System.currentTimeMillis() - it.time < DESCRIPTION_VALID_MS }?.video
        val found = known ?: withContext(Dispatchers.IO) { program.describe(video.url) }
        if (known == null) described = Described(found)
        // NewPipe Extractor knows more, if it has found anything
        if (state.value.info == null) show(index, found.toInfo(video))
        return withContext(Dispatchers.IO) { found.selectSource(settings.maxHeight, state.value.audioOnly) }
    }

    private fun resumePosition(video: Video): Long {
        if (video.isLive || !settings.keepHistory) return 0
        val progress = library.progress(video.key) ?: return 0
        val duration = video.duration * 1000
        return if (progress < MIN_PROGRESS_MS || isNearlyFinished(progress, duration)) 0 else progress
    }

    /** Opens the same video again at the same position, for example with another quality. */
    private fun reopen(attempt: Attempt = if (this.attempt == Attempt.YT_DLP) Attempt.YT_DLP else Attempt.FIRST) {
        val video = state.value.current ?: return
        open(state.value.index, if (video.isLive) 0 else position.value, attempt, keepInfo = true)
    }

    private fun retryOrFail() {
        val next = attempt.next(hasYtDlp)
        if (next != null) return reopen(next)
        source = null
        player?.stop()
        val hint = if (hasYtDlp) "" else ". With yt-dlp from Settings › Downloads, NewPipe has another way to try."
        mutableState.update {
            it.copy(playing = false, buffering = false, error = "This video could not be played$hint")
        }
    }

    private fun finished() {
        val current = state.value
        val video = current.current ?: return
        // VLC reports the end as well if it loses the connection in the middle of a video
        val remaining = current.duration - position.value
        if (!video.isLive && current.duration > 0 && remaining > LOST_MS && attempt.next(hasYtDlp) != null) {
            return retryOrFail()
        }
        mutableState.update { it.copy(playing = false, buffering = false, finished = true) }
        val info = current.info
        if (info != null && settings.keepHistory && current.duration > 0 && !video.isLive) {
            saveProgress(Video(info), current.duration)
        }
        when {
            current.repeat == Repeat.ONE -> open(current.index, startAt = 0)
            current.hasNext -> next()
            settings.autoplayRelated -> {
                val played = current.queue.mapTo(HashSet()) { it.key }
                info?.relatedItems.orEmpty().filterIsInstance<StreamInfoItem>().map { Video(it) }
                    .firstOrNull { it.key !in played && !it.isLive }
                    ?.let {
                        enqueue(listOf(it))
                        next()
                    }
            }
        }
    }

    fun togglePlaying() {
        val current = state.value
        when {
            current.current == null || player == null -> return
            current.error != null -> retry()
            current.finished -> open(current.index, startAt = 0)
            else -> player.setPaused(current.playing)
        }
    }

    fun retry() = open(state.value.index, attempt = Attempt.REFRESHED)

    fun seekTo(milliseconds: Long) {
        val current = state.value
        if (current.current?.isLive != false) return
        val wanted = milliseconds.coerceIn(0, current.duration.coerceAtLeast(0))
        if (current.finished) return open(current.index, wanted)
        val target = reachablePosition(segmentStarts, position.value, wanted) ?: return
        mutablePosition.value = target
        player?.seekTo(target)
    }

    fun seekBy(milliseconds: Long) = seekTo(position.value + milliseconds)

    fun setMaxHeight(height: Int) {
        settings.maxHeight = height
        if (state.value.audioOnly) setAudioOnly(false) else reopen()
    }

    fun setAudioOnly(audioOnly: Boolean) {
        settings.audioOnly = audioOnly
        mutableState.update { it.copy(audioOnly = audioOnly) }
        reopen()
    }

    fun setSubtitle(subtitle: SubtitlesStream?) {
        mutableState.update { it.copy(subtitle = subtitle) }
        player?.setSubtitle(subtitle?.content)
    }

    fun setSpeed(speed: Float) {
        mutableState.update { it.copy(speed = speed) }
        player?.setSpeed(speed)
    }

    fun setVolume(percent: Int) {
        settings.volume = percent.coerceIn(0, 100)
        mutableState.update { it.copy(volume = settings.volume, muted = false) }
        player?.setVolume(settings.volume)
    }

    fun toggleMuted() {
        mutableState.update { it.copy(muted = !it.muted) }
        player?.setVolume(effectiveVolume())
    }

    fun cycleRepeat() = mutableState.update {
        it.copy(repeat = Repeat.entries[(it.repeat.ordinal + 1) % Repeat.entries.size])
    }

    fun close() {
        saveProgress()
        loading?.cancel()
        player?.stop()
        mutablePosition.value = 0
        mutableState.update {
            PlayerState(volume = it.volume, muted = it.muted, audioOnly = it.audioOnly, repeat = it.repeat)
        }
    }

    // endregion

    /** @return the video and position to remember, or null if there is nothing worth it */
    private fun progressToSave(): Pair<Video, Long>? {
        val current = state.value
        val info = current.info ?: return null
        if (!settings.keepHistory || current.finished || position.value < MIN_PROGRESS_MS) return null
        return (Video(info) to position.value).takeUnless { (video, _) -> video.isLive }
    }

    private fun saveProgress() {
        progressToSave()?.let { (video, milliseconds) -> saveProgress(video, milliseconds) }
    }

    private fun saveProgress(video: Video, milliseconds: Long) {
        scope.launch(Dispatchers.IO) { library.saveProgress(video, milliseconds) }
    }

    /** Last chance before the program ends, when no coroutine would be run any more. */
    fun shutdown() {
        progressToSave()?.let { (video, milliseconds) -> library.saveProgress(video, milliseconds) }
        player?.release()
    }

    private fun keepScreenOn() {
        val required = if (state.value.audioOnly) {
            WinBase.ES_SYSTEM_REQUIRED
        } else {
            WinBase.ES_SYSTEM_REQUIRED or WinBase.ES_DISPLAY_REQUIRED
        }
        // Without ES_CONTINUOUS this only restarts the idle timer, so nothing has to be undone
        runCatching { Kernel32.INSTANCE.SetThreadExecutionState(required) }
    }

    companion object {
        private const val SAVE_INTERVAL_MS = 10_000L
        private const val RESTART_MS = 5_000L
        private const val MIN_PROGRESS_MS = 5_000L
        private const val LOST_MS = 10_000L
        private const val DESCRIPTION_VALID_MS = 60 * 60 * 1000L

        /** The same rule as in the Android app. */
        fun isNearlyFinished(progress: Long, duration: Long): Boolean =
            duration > 0 && progress > duration - 60_000 && progress >= duration * 3 / 4
    }
}
