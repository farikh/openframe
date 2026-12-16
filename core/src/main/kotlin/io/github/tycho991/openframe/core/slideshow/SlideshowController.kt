package io.github.tycho991.openframe.core.slideshow

import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.library.RenderCache
import io.github.tycho991.openframe.core.library.RenderPriority
import io.github.tycho991.openframe.core.library.RenderSize
import io.github.tycho991.openframe.core.log.AppLog
import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.settings.Order
import io.github.tycho991.openframe.core.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import kotlin.random.Random

/** The display sizes as the slideshow needs them. */
interface DisplayImages {
    /**
     * A finished display size, if need be still the one from the old format or section, or `null`. For a video `null`
     * also while its original is not on the frame (design decision 6 of `video-support`).
     */
    fun ready(entry: PhotoEntry): File?

    /** The finished display size for the entry's current presentation, or `null` while it is not rendered. */
    fun current(entry: PhotoEntry): File?

    /**
     * The original a video plays from, if it is on the frame: the file itself for a local item, the `OriginalsStore`
     * entry for a remote one (design decision 5 of `video-support`). `null` for a video without it.
     */
    fun video(entry: PhotoEntry): File?

    /**
     * Renders the display size with [priority], by default before everything else, and awaits it: such a rendering is
     * never dropped and may go below the storage reserve. Throws if that fails.
     */
    suspend fun render(
        entry: PhotoEntry,
        priority: RenderPriority = RenderPriority.DEMAND,
    ): File

    /**
     * The window of renderings ahead (spec "Bounded rendering ahead"): the display sizes of [next] before those of
     * [later]; a waiting rendering of a photo in neither is dropped. [keep] are the files on screen and next up.
     */
    fun ahead(
        next: List<PhotoEntry>,
        later: List<PhotoEntry>,
        keep: List<File>,
    )
}

/** [DisplayImages] from the [RenderCache]. */
class CachedDisplayImages(
    private val cache: RenderCache,
) : DisplayImages {
    override fun ready(entry: PhotoEntry): File? {
        // Spec `remote-sources`, "Original of a video before it is shown": rendering ahead fetches it meanwhile.
        if (entry.isVideo && !cache.hasOriginal(entry)) return null
        return current(entry) ?: cache.peekAnyDisplay(entry)
    }

    override fun current(entry: PhotoEntry): File? = cache.peek(entry, RenderSize.DISPLAY)

    override fun video(entry: PhotoEntry): File? = cache.original(entry)

    override suspend fun render(
        entry: PhotoEntry,
        priority: RenderPriority,
    ): File = cache.get(entry, RenderSize.DISPLAY, priority)

    override fun ahead(
        next: List<PhotoEntry>,
        later: List<PhotoEntry>,
        keep: List<File>,
    ) = cache.prefetchAhead(next, later, keep)
}

/** A command from the API (spec `slideshow-display`, "Operating the slideshow through the API"). */
enum class SlideshowAction(
    val apiName: String,
) {
    NEXT("next"),
    PREVIOUS("previous"),
    PAUSE("pause"),
    RESUME("resume"),
}

sealed interface SlideState {
    /** No photo ready yet, for example on first start with an empty cache. */
    data object Loading : SlideState

    /** No visible photos. */
    data object Empty : SlideState

    /**
     * [photo] is shown with the display size [file]. [step] is +1 for forward,
     * -1 for back and 0 for the first change. [seq] increases with every change.
     *
     * For a video, [file] is its poster and [video] the original to play, `null` for a photo (design decision 5 of
     * `video-support`). The display plays it once from its start when a [Showing] of the item arrives while no player
     * runs for it: after a change to the item, and again on wake, which emits the same item with a new [seq]. A new
     * display size of the same item (step 0, same [video]) also has a new [seq] but does not restart a running video.
     * The display reports with the [seq] it shows: [SlideshowController.videoStarted],
     * [SlideshowController.videoEnded], [SlideshowController.videoFailed].
     */
    data class Showing(
        val photo: PhotoEntry,
        val file: File,
        val step: Int,
        val seq: Long,
        val video: File? = null,
    ) : SlideState
}

/**
 * Controls the slideshow: order, interval, pause and skipping
 * photos that are not yet rendered or are broken. The display only shows
 * [state] and reports gestures and decode errors back.
 */
class SlideshowController(
    private val visible: StateFlow<List<PhotoEntry>>,
    /** Whether the photo is still in the library. Deleted current photos switch immediately, hidden ones at the next change. */
    private val exists: (String) -> Boolean,
    private val settings: StateFlow<Settings>,
    private val images: DisplayImages,
    private val scope: CoroutineScope,
    private val log: AppLog,
    random: Random = Random.Default,
    /** Measures the playing time of a video for its watchdog, and the time a photo is on screen for the slide log. */
    private val clock: Clock = Clock.System,
    /** The slide log (spec "Slide log"); without it the slideshow writes no slide entries. */
    private val slideLog: AppLog? = null,
) {
    /** Why a photo leaves the screen, as the slide log names it (design decision 2 of `slide-log`). */
    private enum class Leave(
        val text: String,
    ) {
        TIMER("timer"),
        STEP("step"),
        DISPLAY_OFF("display off"),
        REMOVED("removed"),
        FAILED("failed"),
    }

    /** A photo on screen since [sinceMs] (monotonic), at [position] of [size] in pass [pass]. */
    private class Appearance(
        val entry: PhotoEntry,
        val sinceMs: Long,
        val pass: Int,
        val position: Int,
        val size: Int,
    )

    /** A photo the search of [show] moved past, with where it was in the order (spec "Passed-over photos in the slide log"). */
    private class PassedOver(
        val entry: PhotoEntry,
        val reason: String,
        val pass: Int,
        val position: Int,
        val size: Int,
    )

    /** What the display reports about the video on screen. */
    private enum class VideoReport {
        STARTED,
        ENDED,
        FAILED,
    }

    private sealed interface Command {
        data class Library(
            val photos: List<PhotoEntry>,
            val order: Order,
        ) : Command

        data class Step(
            val step: Int,
            val manual: Boolean,
        ) : Command

        /** The timer [timer] ran out; an older timer's tick is ignored. */
        data class Tick(
            val timer: Long,
        ) : Command

        /** The current display size of [photo] is ready, see [refreshShown]. */
        data class Rendered(
            val photo: PhotoEntry,
            val file: File,
        ) : Command

        data class Pause(
            val paused: Boolean?,
        ) : Command

        data class Undecodable(
            val id: String,
        ) : Command

        data class Rest(
            val resting: Boolean,
        ) : Command

        /** Fill mode or orientation changed: every display size is a new one. */
        data object Presentation : Command

        /** The display's [report] about the video of the slide [seq]; one of an older item is ignored. */
        data class Video(
            val seq: Long,
            val report: VideoReport,
        ) : Command

        /** The video timer [timer] ran out, see [armVideoTimer]; an older timer's run-out is ignored. */
        data class VideoTimeout(
            val timer: Long,
        ) : Command

        /** A photo rendered on demand by the search [generation] of [show] is ready. */
        data class Demanded(
            val generation: Long,
            val photo: PhotoEntry,
            val file: File,
            val step: Int,
        ) : Command

        /** Every photo the search [generation] of [show] rendered on demand failed; [last] was the last one tried. */
        data class DemandFailed(
            val generation: Long,
            val last: PhotoEntry,
            val step: Int,
        ) : Command

        /** [command], and [done] completes once it has been handled, also if handling it failed. */
        data class Awaited(
            val command: Command,
            val done: CompletableDeferred<Unit>,
        ) : Command
    }

    private val playlist = Playlist(random) { gapSlides(settings.value.intervalSeconds) }
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val _state = MutableStateFlow<SlideState>(SlideState.Loading)
    private val _paused = MutableStateFlow(false)
    private val _resting = MutableStateFlow(false)
    private var timer: Job? = null

    /** Counts the timers, so that a tick of a cancelled one is ignored. Apart from [seq]: switching a part keeps it. */
    private var timerGeneration = 0L
    private var seq = 0L

    /** The render of the current part of the photo on screen and the entry it is for, see [refreshShown]. */
    private var refresh: Job? = null
    private var refreshFor: PhotoEntry? = null

    /** Fill mode or orientation changed while resting: the photo that stays is rendered again on wake. */
    private var presentationChangedWhileResting = false

    /** The photos shown most recently, the newest last, at most [PREFETCH_AHEAD]; see [show]. */
    private val recent = ArrayDeque<String>()

    /** Where the latest search of [show] found each candidate: the order goes there for a result of it. */
    private var demandMarks: Map<String, Playlist.Mark> = emptyMap()

    /** Where the latest search of [show] began. */
    private var demandStart: Playlist.Mark? = null

    /** For each candidate of the latest search of [show] rendered on demand, the photos the search moved past before it. */
    private var demandPassed: Map<String, List<PassedOver>> = emptyMap()

    /** The photo on screen for the slide log; `null` while none is shown or the display is off. */
    private var appearance: Appearance? = null

    /** Why the photo on screen leaves it at the next photo; set by the command that looks for the next one. */
    private var leaving = Leave.TIMER

    /** The highest pass the slide log has named. */
    private var loggedPass = 0

    /** The renderings on demand of the latest search of [show]; a newer search, resting or a shown photo ends it. */
    private var demand: Job? = null
    private var demandGeneration = 0L

    val state: StateFlow<SlideState> = _state.asStateFlow()
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /**
     * The video on screen (design decision 5 of `video-support`): [videoSeq] is the slide at which it appeared or
     * started over, -1 while a photo is shown. A report counts from that slide on, also after a new display size of it.
     */
    private var videoSeq = -1L
    private var videoStarted = false

    /** Its end was reported, or the watchdog fired. */
    private var videoDone = false

    /** The interval since the item appeared or the last resume has passed. Only kept for a video. */
    private var intervalDone = false

    /** Playing time before the current run, and the monotonic time the current run began, `null` while not playing. */
    private var playedMs = 0L
    private var playingSince: Long? = null

    /** Waits for `videoStarted`, or the watchdog over the playing time. */
    private var videoTimer: Job? = null
    private var videoTimerGeneration = 0L

    /** The display is off: no photo changes and nothing is rendered for it. Apart from the user's pause. */
    val resting: StateFlow<Boolean> = _resting.asStateFlow()
    private val isResting get() = _resting.value

    private val _nextUp = MutableStateFlow<Pair<PhotoEntry, File>?>(null)

    /**
     * The photo that is expected to come at the next forward change, with a finished
     * display size. The display decodes it ahead so that the transition starts without waiting.
     */
    val nextUp: StateFlow<Pair<PhotoEntry, File>?> = _nextUp.asStateFlow()

    internal fun start() {
        scope.launch {
            combine(visible, settings.map { it.order }.distinctUntilChanged()) { photos, order -> Command.Library(photos, order) }
                .collect { commands.send(it) }
        }
        scope.launch {
            settings
                .map { it.fillMode to it.orientation }
                .distinctUntilChanged()
                .drop(1)
                .collect { commands.send(Command.Presentation) }
        }
        scope.launch {
            for (command in commands) {
                try {
                    handle(command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.e(TAG, "Error in the slideshow", e)
                }
            }
        }
    }

    /** Swipe left: next photo, the interval starts over. */
    fun next() {
        commands.trySend(Command.Step(+1, manual = true))
    }

    /** Swipe right: previous photo, the interval starts over. */
    fun previous() {
        commands.trySend(Command.Step(-1, manual = true))
    }

    internal fun setPaused(paused: Boolean) {
        commands.trySend(Command.Pause(paused))
    }

    fun togglePause() {
        commands.trySend(Command.Pause(null))
    }

    /**
     * A command from the API: the same as the gestures and the hint, but returns only once the command has been
     * handled, so that [state] and [paused] show its effect. A step while resting is ignored as from the display.
     */
    internal suspend fun control(action: SlideshowAction) {
        val command =
            when (action) {
                SlideshowAction.NEXT -> Command.Step(+1, manual = true)
                SlideshowAction.PREVIOUS -> Command.Step(-1, manual = true)
                SlideshowAction.PAUSE -> Command.Pause(true)
                SlideshowAction.RESUME -> Command.Pause(false)
            }
        val done = CompletableDeferred<Unit>()
        commands.send(Command.Awaited(command, done))
        done.await()
    }

    /** The display could not decode the file: log it and move on. */
    fun reportUndecodable(photo: PhotoEntry) {
        commands.trySend(Command.Undecodable(photo.id))
    }

    /** The video of the slide [seq] ([SlideState.Showing.seq]) shows its first moving frame; starts the watchdog. */
    fun videoStarted(seq: Long) {
        commands.trySend(Command.Video(seq, VideoReport.STARTED))
    }

    /** The video of the slide [seq] has played to its end: the next item follows once the interval has passed too. */
    fun videoEnded(seq: Long) {
        commands.trySend(Command.Video(seq, VideoReport.ENDED))
    }

    /** The video of the slide [seq] could not be played or failed part way: as an undecodable photo, the next item. */
    fun videoFailed(seq: Long) {
        commands.trySend(Command.Video(seq, VideoReport.FAILED))
    }

    /**
     * Rests while the display is off (spec `display-schedule`): the photo stays and nothing is rendered ahead. When
     * the display comes on, the next photo appears at once, unless the user paused the slideshow.
     */
    internal fun setResting(resting: Boolean) {
        commands.trySend(Command.Rest(resting))
    }

    private suspend fun handle(command: Command) {
        when (command) {
            is Command.Library -> {
                onLibrary(command)
            }

            is Command.Step -> {
                leaving = if (command.manual) Leave.STEP else Leave.TIMER
                if (!isResting) show(command.step)
            }

            is Command.Tick -> {
                if (command.timer == timerGeneration && !_paused.value && !isResting) {
                    leaving = Leave.TIMER
                    // A video goes on playing to its end (spec `video-playback`, "Length of a video item").
                    if (videoSeq >= 0 && !videoDone) intervalDone = true else show(+1)
                }
            }

            is Command.Video -> {
                onVideoReport(command)
            }

            is Command.VideoTimeout -> {
                onVideoTimeout(command)
            }

            is Command.Rendered -> {
                val shown = _state.value as? SlideState.Showing
                // Only for the photo still on screen and the entry the render was for: a newer section renders anew.
                if (shown != null && !isResting && command.photo == refreshFor && shown.photo.id == command.photo.id) {
                    refreshFor = null
                    if (shown.file != command.file) switchTo(command.photo, command.file)
                }
            }

            is Command.Rest -> {
                if (command.resting == isResting) return
                _resting.value = command.resting
                if (isResting) {
                    endAppearance(Leave.DISPLAY_OFF)
                    timer?.cancel()
                    // No video plays while the display is off; it starts over on wake.
                    videoTimer?.cancel()
                    endDemand()
                    // The current part of the photo on screen is rendered when the display comes on (wake()), not now.
                    refresh?.cancel()
                    refresh = null
                    if (refreshFor != null) presentationChangedWhileResting = true
                    refreshFor = null
                    // Renderings queued before the display went off are dropped (spec `display-schedule`).
                    images.ahead(emptyList(), emptyList(), keepFiles())
                } else {
                    wake()
                }
            }

            is Command.Demanded -> {
                if (command.generation != demandGeneration || isResting) return
                demand = null
                // Back to where the search found the photo, also in its pass.
                demandMarks[command.photo.id]?.let(playlist::reset)
                if (playlist.current?.id == command.photo.id) {
                    val passed = demandPassed[command.photo.id].orEmpty()
                    // A video whose original is gone meanwhile: the next tick goes on.
                    if (!emit(command.photo, command.file, command.step, passed)) armTimer()
                } else {
                    // Gone from the order meanwhile: the search goes on from where it was.
                    show(command.step)
                }
            }

            is Command.DemandFailed -> {
                if (command.generation != demandGeneration || isResting) return
                demand = null
                // The next tick tries the photos after the last one tried (spec "Bounded rendering ahead"), from where the
                // search found it. After a step back the tick goes forward, so the order goes back to where the search
                // began instead, and the tick does not render the failed photos behind it again.
                val mark = if (command.step < 0) demandStart else demandMarks[command.last.id]
                // Without a mark (the library changed meanwhile) the order goes to the last one tried, if it is still
                // there, so the tick does not render the failed photos again.
                if (mark != null) {
                    playlist.reset(mark)
                } else if (command.step >= 0) {
                    playlist.moveTo(command.last.id)
                }
                armTimer()
            }

            is Command.Pause -> {
                val paused = command.paused ?: !_paused.value
                // A resume of a running slideshow must not start the interval over.
                if (paused == _paused.value) return
                _paused.value = paused
                if (paused) timer?.cancel() else armTimer()
                pauseVideo(paused)
            }

            is Command.Undecodable -> {
                val current = (_state.value as? SlideState.Showing)?.photo
                if (current?.id == command.id && !isResting) {
                    log.e(TAG, "Photo not decodable, skipped: ${current.path}")
                    leaving = Leave.FAILED
                    show(+1)
                }
            }

            is Command.Presentation -> {
                if (isResting) {
                    presentationChangedWhileResting = true
                } else if (_state.value is SlideState.Showing) {
                    prefetchUpcoming()
                    refreshShown()
                }
            }

            is Command.Awaited -> {
                try {
                    handle(command.command)
                } finally {
                    command.done.complete(Unit)
                }
            }
        }
    }

    private suspend fun onLibrary(command: Command.Library) {
        val current = (_state.value as? SlideState.Showing)?.photo
        val removed = playlist.update(command.photos, command.order)
        // Positions found in the order before it changed no longer hold: a result of the renderings on demand then goes
        // through a new search from the photo on screen.
        demandMarks = emptyMap()
        demandStart = null
        // The order follows the library at once; what the display shows waits until it comes on.
        if (isResting) return
        when {
            command.photos.isEmpty() -> {
                endAppearance(Leave.REMOVED)
                timer?.cancel()
                endDemand()
                _nextUp.value = null
                _state.value = SlideState.Empty
            }

            _state.value !is SlideState.Showing -> {
                show(0)
            }

            // Deleted: move on immediately. The order already points to the next photo.
            removed && current != null && !exists(current.id) -> {
                leaving = Leave.REMOVED
                show(+1)
            }

            // A new section changes the display size: the photo on screen switches to it once it is rendered (spec
            // `slideshow-display`, "Current part of the photo on screen"), the others are rendered before their turn.
            else -> {
                prefetchUpcoming()
                val updated = command.photos.firstOrNull { it.id == current?.id }
                if (updated != null && updated != current) refreshShown(updated)
            }
        }
    }

    /**
     * The display came on: the photo from before stays and its interval starts over, also while paused (spec
     * `display-schedule`, "Slideshow rests while the display is off"). A photo deleted or hidden meanwhile has left the
     * order, which then already points to the next photo.
     */
    private suspend fun wake() {
        val current = (_state.value as? SlideState.Showing)?.photo
        val presentationChanged = presentationChangedWhileResting
        presentationChangedWhileResting = false
        when {
            playlist.size == 0 -> {
                _nextUp.value = null
                _state.value = SlideState.Empty
            }

            current == null -> {
                show(0)
            }

            playlist.current?.id != current.id || !exists(current.id) -> {
                leaving = Leave.REMOVED
                show(+1)
            }

            else -> {
                // The same photo again after the display was off: a new entry in the slide log.
                beginAppearance(current, emptyList())
                // The video on screen plays again from its start (spec `display-schedule` › Video in the evening).
                if (current.isVideo) restartVideo()
                // Nothing was rendered ahead while resting, and the library may have changed.
                prefetchUpcoming()
                armTimer()
                if (presentationChanged) refreshShown()
            }
        }
    }

    /**
     * Shows the next ([step] = +1), previous (-1) or current (0) photo of the order that has a finished display size,
     * an index lookup per photo. If no other photo is finished, the window of renderings ahead gets the first candidates,
     * and at most [MAX_DEMAND_ATTEMPTS] of them are rendered on demand in the background (spec "Bounded rendering
     * ahead"); a photo on screen stays meanwhile. If all of them fail, the next tick tries the following ones.
     *
     * A step skips the photo that is due only for one rendered ahead, not for one of the [recent] photos whose rendering
     * is left from its turn: below the storage reserve nothing is rendered ahead, and the photo on screen and one shown
     * before it, both still rendered, would take turns for good (spec `photo-library`, "Going below the storage
     * reserve" › Local photos below the reserve). The due photo is then rendered on demand.
     */
    private suspend fun show(step: Int) {
        if (playlist.size == 0) return
        endDemand()
        val showing = (_state.value as? SlideState.Showing)?.photo
        val start = playlist.mark()
        val candidates = ArrayList<PhotoEntry>()
        val marks = HashMap<String, Playlist.Mark>()
        val passedBefore = HashMap<String, List<PassedOver>>()
        val seen = HashSet<String>()
        // The photos this search moves past; written to the slide log once a later one is shown.
        val passed = ArrayList<PassedOver>()
        var due = true
        for (i in 0 until playlist.size) {
            val entry =
                (
                    if (i == 0 && step == 0) {
                        playlist.current
                    } else if (step < 0) {
                        playlist.previous()
                    } else {
                        playlist.next()
                    }
                ) ?: break
            // A step looks for another photo: the one on screen is the last resort, after renderings on demand.
            if (step != 0 && entry.id == showing?.id) continue
            val eligible = step == 0 || due || entry.id !in recent
            due = false
            val file = if (eligible) images.ready(entry) else null
            if (file != null && emit(entry, file, step, passed)) {
                // The file may be of an older section, fill mode or orientation: the current one follows
                refreshShown()
                return
            }
            // Across the end of a pass the same photo can come again: it is a candidate once.
            if (candidates.size < PREFETCH_AHEAD && entry.id !in seen) {
                seen += entry.id
                candidates += entry
                if (candidates.size <= MAX_DEMAND_ATTEMPTS) {
                    marks[entry.id] = playlist.mark()
                    passedBefore[entry.id] = passed.toList()
                }
            }
            // Only forward: a step back that moves past a photo does not take it from the rest of the pass.
            if (step >= 0 && file == null && passed.none { it.entry.id == entry.id }) {
                val reason = if (eligible) "not rendered" else "shown shortly before"
                passed += PassedOver(entry, reason, playlist.passNumber, playlist.position, playlist.size)
            }
        }
        // Back to where the search began, also in the pass: the candidates are rendered first.
        playlist.reset(start)
        val stays = showing != null && playlist.current?.id == showing.id
        if (candidates.isEmpty()) {
            // Only the photo on screen is left in the order. A video on it plays again.
            if (stays) {
                if (showing?.isVideo == true) {
                    // The only photo left starts over: a new entry in the slide log.
                    beginAppearance(showing, emptyList())
                    restartVideo()
                }
                armTimer()
            }
            return
        }
        images.ahead(candidates.take(NEXT_AHEAD), candidates.drop(NEXT_AHEAD), keepFiles())
        // First start with an empty cache: a photo is rendered now and waited for.
        if (!stays) _state.value = SlideState.Loading
        val generation = demandGeneration
        demandMarks = marks
        demandPassed = passedBefore
        demandStart = start
        val tries = candidates.take(MAX_DEMAND_ATTEMPTS)
        demand =
            scope.launch {
                for (entry in tries) {
                    val file =
                        try {
                            images.render(entry)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // An OutOfMemoryError skips the photo as well (spec `slideshow-display`, "Skip faulty files").
                            log.w(TAG, "Photo skipped, rendering failed: ${entry.path}")
                            continue
                        }
                    commands.send(Command.Demanded(generation, entry, file, step))
                    return@launch
                }
                commands.send(Command.DemandFailed(generation, tries.last(), step))
            }
    }

    /** Ends the renderings on demand of an earlier search; a result that still arrives is ignored. */
    private fun endDemand() {
        demand?.cancel()
        demand = null
        demandMarks = emptyMap()
        demandPassed = emptyMap()
        demandStart = null
        demandGeneration++
    }

    /** The files on screen and next up, which no trim of the render cache removes. */
    private fun keepFiles(): List<File> = listOfNotNull((_state.value as? SlideState.Showing)?.file, _nextUp.value?.second)

    /** Shows [entry]; `false` for a video whose original is not on the frame, which is then not shown. */
    private fun emit(
        entry: PhotoEntry,
        file: File,
        step: Int,
        passed: List<PassedOver> = emptyList(),
    ): Boolean {
        val video =
            if (entry.isVideo) {
                images.video(entry) ?: run {
                    log.w(TAG, "Video skipped, its original is not on the frame: ${entry.path}")
                    return false
                }
            } else {
                null
            }
        endDemand()
        beginAppearance(entry, passed)
        recent.remove(entry.id)
        recent.addLast(entry.id)
        while (recent.size > PREFETCH_AHEAD) recent.removeFirst()
        seq++
        _state.value = SlideState.Showing(entry, file, step, seq, video)
        if (video != null) beginVideo() else endVideo()
        armTimer()
        prefetchUpcoming()
        return true
    }

    /**
     * [entry] comes on screen: ends the entry of the photo before it with the reason [leaving], writes the photos the
     * search moved past ([passed]) and a new pass, and notes where [entry] is in the order (design decision 2 of
     * `slide-log`). The playlist stands at [entry].
     */
    private fun beginAppearance(
        entry: PhotoEntry,
        passed: List<PassedOver>,
    ) {
        endAppearance(leaving)
        leaving = Leave.TIMER
        val slides = slideLog ?: return
        for (p in passed) {
            notePass(slides, p.pass, p.size)
            slides.i(SLIDES_TAG, "passed over, ${p.reason}, pass ${p.pass}, ${p.position} of ${p.size}: ${slidePath(p.entry)}")
        }
        notePass(slides, playlist.passNumber, playlist.size)
        appearance = Appearance(entry, clock.monotonicMillis(), playlist.passNumber, playlist.position, playlist.size)
    }

    /** The photo on screen leaves it for [reason]: one entry with its time on screen. */
    private fun endAppearance(reason: Leave) {
        val shown = appearance ?: return
        appearance = null
        val seconds = (clock.monotonicMillis() - shown.sinceMs + 500) / 1000
        slideLog?.i(
            SLIDES_TAG,
            "shown $seconds s, ${reason.text}, pass ${shown.pass}, ${shown.position} of ${shown.size}: ${slidePath(shown.entry)}",
        )
    }

    /**
     * How [entry] is named in the slide log: its path in its source, with the source in front when the visible photos
     * come from more than one (design decision 3 of `slide-log`).
     */
    private fun slidePath(entry: PhotoEntry): String {
        val photos = visible.value
        val first = photos.firstOrNull()?.source
        return if (photos.any { it.source != first }) "${entry.source}/${entry.path}" else entry.path
    }

    /** Names pass [pass] in the slide log the first time a photo of it is written. */
    private fun notePass(
        slides: AppLog,
        pass: Int,
        size: Int,
    ) {
        if (pass <= loggedPass) return
        loggedPass = pass
        slides.i(SLIDES_TAG, "pass $pass begins: $size photos, ${playlist.currentOrder.name.lowercase()}")
    }

    /** The video on screen is shown again with a new slide, so that the display plays it from its start. */
    private fun restartVideo() {
        val shown = _state.value as? SlideState.Showing ?: return
        seq++
        _state.value = shown.copy(step = 0, seq = seq)
        beginVideo()
    }

    /** The slide [seq] shows a video that has not started yet; the display has [START_TIMEOUT_MS] to start it. */
    private fun beginVideo() {
        videoSeq = seq
        videoStarted = false
        videoDone = false
        playedMs = 0
        playingSince = null
        armVideoTimer()
    }

    private fun endVideo() {
        videoSeq = -1
        videoTimer?.cancel()
        videoTimer = null
    }

    private suspend fun onVideoReport(command: Command.Video) {
        // A report of an older item, or of a slide that is not out yet, is stale.
        if (videoSeq < 0 || command.seq < videoSeq || command.seq > seq || isResting) return
        val shown = (_state.value as? SlideState.Showing)?.photo ?: return
        when (command.report) {
            VideoReport.STARTED -> {
                if (videoStarted || videoDone) return
                videoStarted = true
                if (!_paused.value) playingSince = clock.monotonicMillis()
                armVideoTimer()
            }

            VideoReport.ENDED -> {
                if (videoDone) return
                videoDone = true
                stopVideoTimer()
                if (intervalDone && !_paused.value) {
                    leaving = Leave.TIMER
                    show(+1)
                }
            }

            VideoReport.FAILED -> {
                // As a photo that cannot be decoded (spec `video-playback`, "Playback errors").
                log.e(TAG, "Video not playable, skipped: ${shown.path}")
                leaving = Leave.FAILED
                show(+1)
            }
        }
    }

    private suspend fun onVideoTimeout(command: Command.VideoTimeout) {
        if (command.timer != videoTimerGeneration || videoSeq < 0 || videoDone || _paused.value || isResting) return
        val shown = (_state.value as? SlideState.Showing)?.photo ?: return
        if (!videoStarted) {
            log.e(TAG, "Video did not start within ${START_TIMEOUT_MS / 1000} s, skipped: ${shown.path}")
            leaving = Leave.FAILED
            show(+1)
            return
        }
        // As a failed video (spec `video-playback`, "Playback errors"): the next item at once, also before the
        // interval is over.
        log.e(TAG, "End of the video not reported within its length and ${WATCHDOG_MARGIN_MS / 1000} s, skipped: ${shown.path}")
        leaving = Leave.FAILED
        show(+1)
    }

    /** A pause holds the video and its watchdog; a resume goes on with the playing time left (or a new start wait). */
    private fun pauseVideo(paused: Boolean) {
        if (videoSeq < 0 || videoDone) return
        if (paused) {
            stopVideoTimer()
        } else {
            if (videoStarted) playingSince = clock.monotonicMillis()
            armVideoTimer()
        }
    }

    /** Ends the video timer; the playing time so far is kept. */
    private fun stopVideoTimer() {
        playingSince?.let { playedMs += clock.monotonicMillis() - it }
        playingSince = null
        videoTimer?.cancel()
        videoTimer = null
    }

    /**
     * Before `videoStarted`: [START_TIMEOUT_MS]. After it: the watchdog, at the video's length plus
     * [WATCHDOG_MARGIN_MS] of playing time, without pauses.
     */
    private fun armVideoTimer() {
        videoTimer?.cancel()
        videoTimer = null
        if (videoSeq < 0 || videoDone || _paused.value || isResting) return
        val shown = (_state.value as? SlideState.Showing)?.photo ?: return
        val wait =
            if (videoStarted) {
                // The probe rejects a video without a length; 0 keeps the watchdog for one that has none anyway.
                val running = playingSince?.let { clock.monotonicMillis() - it } ?: 0
                ((shown.durationMs ?: 0) + WATCHDOG_MARGIN_MS - playedMs - running).coerceAtLeast(0)
            } else {
                START_TIMEOUT_MS
            }
        val mine = ++videoTimerGeneration
        videoTimer =
            scope.launch {
                delay(wait)
                commands.send(Command.VideoTimeout(mine))
            }
    }

    /**
     * Brings the photo on screen to its current part, also while paused (spec `slideshow-display`, "Current part of the
     * photo on screen"): a step may have shown a display size of an older section, fill mode or orientation, and a new
     * section or presentation makes the shown one old. If the current part is not rendered yet, it is rendered without
     * blocking the commands and [Command.Rendered] switches to it; the older part stays until then. [photo] is the
     * library's entry of the photo on screen, newer than the shown one after a section changed.
     */
    private fun refreshShown(photo: PhotoEntry? = null) {
        val shown = _state.value as? SlideState.Showing ?: return
        if (isResting) return
        val entry = photo ?: shown.photo
        val current = images.current(entry)
        if (current == shown.file && entry == shown.photo) return
        refresh?.cancel()
        refreshFor = null
        if (current != null) {
            if (current != shown.file) switchTo(entry, current) else _state.value = shown.copy(photo = entry)
            return
        }
        refreshFor = entry
        refresh =
            scope.launch {
                val file =
                    try {
                        images.render(entry, RenderPriority.NEXT)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // An OutOfMemoryError as well: the older part stays on screen
                        log.w(TAG, "Current part not rendered, the older one stays: ${entry.path}")
                        return@launch
                    }
                commands.send(Command.Rendered(entry, file))
            }
    }

    /** The same photo with another display size; the interval that is running goes on, and so does a video. */
    private fun switchTo(
        photo: PhotoEntry,
        file: File,
    ) {
        val video = (_state.value as? SlideState.Showing)?.video
        seq++
        _state.value = SlideState.Showing(photo, file, 0, seq, if (photo.isVideo) images.video(photo) ?: video else null)
        // The file kept for the screen is the new one now.
        prefetchUpcoming()
    }

    private fun prefetchUpcoming() {
        val upcoming = playlist.upcoming(PREFETCH_AHEAD)
        // The photo the next step shows if it is ready: the due one, or one rendered ahead (see [show]).
        _nextUp.value =
            upcoming.withIndex().firstNotNullOfOrNull { (i, e) ->
                if (i == 0 || e.id !in recent) images.ready(e)?.let { e to it } else null
            }
        images.ahead(upcoming.take(NEXT_AHEAD), upcoming.drop(NEXT_AHEAD), keepFiles())
    }

    private fun armTimer() {
        timer?.cancel()
        intervalDone = false
        if (_paused.value || isResting) return
        val mine = ++timerGeneration
        val interval = settings.value.intervalSeconds * 1000L
        timer =
            scope.launch {
                delay(interval)
                commands.send(Command.Tick(mine))
            }
    }

    internal companion object {
        private const val TAG = "slideshow"
        private const val SLIDES_TAG = "slides"
        private const val NEXT_AHEAD = 2
        private const val PREFETCH_AHEAD = 10

        /** Photos rendered on demand in a row while none is ready, before the next tick tries the following ones. */
        private const val MAX_DEMAND_ATTEMPTS = 3

        /** A video that has not started this long after it appeared counts as failed. */
        private const val START_TIMEOUT_MS = 30_000L

        /** Playing time past a video's length after which its end counts as reported. */
        private const val WATCHDOG_MARGIN_MS = 30_000L

        /** The target gap in time between two appearances of a photo across a pass boundary, with `shuffle`. */
        private const val GAP_SECONDS = 30 * 60

        /**
         * The slides that fill [GAP_SECONDS] at [intervalSeconds], rounded up (design decision 1 of `shuffle-min-gap`);
         * the playlist caps it by the size of the pass.
         */
        internal fun gapSlides(intervalSeconds: Int): Int = (GAP_SECONDS + intervalSeconds - 1) / intervalSeconds
    }
}
