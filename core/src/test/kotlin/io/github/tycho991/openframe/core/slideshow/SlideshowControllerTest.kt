@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.tycho991.openframe.core.slideshow

import io.github.tycho991.openframe.core.library.Crop
import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.library.RenderPriority
import io.github.tycho991.openframe.core.log.AppLog
import io.github.tycho991.openframe.core.log.LogLevel
import io.github.tycho991.openframe.core.platform.MediaType
import io.github.tycho991.openframe.core.settings.FillMode
import io.github.tycho991.openframe.core.settings.Order
import io.github.tycho991.openframe.core.settings.Orientation
import io.github.tycho991.openframe.core.settings.Settings
import io.github.tycho991.openframe.core.testing.TestClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Duration

/** Spec `slideshow-display` with virtual time. */
class SlideshowControllerTest {
    private fun photo(n: Int): PhotoEntry {
        val path = "p%02d.jpg".format(n)
        return PhotoEntry(PhotoEntry.idFor("local", path), "local", path, 4, 3, n * 1000L, 1, 1, 1)
    }

    /**
     * Display sizes as the render cache keeps them: a photo in [readyIds] has a finished file. A new presentation
     * ([variant]) or section makes it an older one: [ready] still returns it, [current] not until it is rendered again.
     */
    private class FakeImages : DisplayImages {
        val readyIds = mutableSetOf<String>()
        val broken = mutableSetOf<String>()
        val outOfMemory = mutableSetOf<String>()
        val prefetched = mutableListOf<Pair<String, RenderPriority>>()
        val pending = mutableMapOf<String, CompletableDeferred<File>>()
        val demanded = mutableListOf<String>()
        val priorities = mutableListOf<Pair<String, RenderPriority>>()

        /** Variant and part (section and own rotation) each finished file was rendered for; without an entry, for the current ones. */
        private val renderedVariant = mutableMapOf<String, String>()
        private val renderedPart = mutableMapOf<String, Part>()

        /** What a display size shows of an item besides the presentation: its section and its own rotation. */
        private data class Part(
            val crop: Crop?,
            val turn: Int,
        )

        private fun partOf(entry: PhotoEntry) = Part(entry.crop, entry.turn)

        /** Part of the file names, so a new presentation gives new files. The finished ones keep the old one. */
        var variant = ""
            set(value) {
                readyIds.forEach { renderedVariant.putIfAbsent(it, field) }
                field = value
            }

        /** [ready] throws, so that handling a step fails. */
        var failing = false

        /** The files of [photos] are rendered for their sections and rotations as they are now. */
        fun renderedFor(photos: List<PhotoEntry>) = photos.forEach { renderedPart[it.id] = partOf(it) }

        private fun file(
            entry: PhotoEntry,
            variant: String,
            part: Part,
        ) = File(
            entry.path + variant + (part.crop?.let { "-${it.x}-${it.y}-${it.zoom}" } ?: "") +
                (if (part.turn != 0) "-r${part.turn}" else ""),
        )

        private fun shownVariant(entry: PhotoEntry) = renderedVariant[entry.id] ?: variant

        private fun shownPart(entry: PhotoEntry) = renderedPart[entry.id] ?: partOf(entry)

        override fun ready(entry: PhotoEntry): File? {
            check(!failing) { "failing" }
            return if (entry.id in readyIds) file(entry, shownVariant(entry), shownPart(entry)) else null
        }

        /** Videos whose original is not on the frame. */
        val missingOriginals = mutableSetOf<String>()

        override fun video(entry: PhotoEntry): File? =
            if (entry.isVideo && entry.id !in missingOriginals) File(entry.path + ".original") else null

        override fun current(entry: PhotoEntry): File? =
            if (entry.id in readyIds && shownVariant(entry) == variant && shownPart(entry) == partOf(entry)) {
                file(entry, variant, partOf(entry))
            } else {
                null
            }

        override suspend fun render(
            entry: PhotoEntry,
            priority: RenderPriority,
        ): File {
            demanded += entry.id
            priorities += entry.id to priority
            if (entry.id in broken) throw IllegalStateException("broken")
            if (entry.id in outOfMemory) throw OutOfMemoryError("test")
            return pending.getOrPut(entry.id) { CompletableDeferred() }.await().also {
                readyIds += entry.id
                renderedVariant[entry.id] = variant
                renderedPart[entry.id] = partOf(entry)
                pending.remove(entry.id)
            }
        }

        /** Every window set with [ahead]: the IDs of next and later, and the files kept. */
        val windows = mutableListOf<Triple<List<String>, List<String>, List<File>>>()

        override fun ahead(
            next: List<PhotoEntry>,
            later: List<PhotoEntry>,
            keep: List<File>,
        ) {
            next.forEach { prefetched += it.id to RenderPriority.NEXT }
            later.forEach { prefetched += it.id to RenderPriority.PREFETCH }
            windows += Triple(next.map { it.id }, later.map { it.id }, keep)
        }
    }

    private class Setup(
        scope: TestScope,
        photos: List<PhotoEntry>,
        allReady: Boolean = true,
        settings: Settings = Settings.defaults("x").copy(order = Order.CHRONOLOGICAL, intervalSeconds = 30),
        configure: FakeImages.() -> Unit = {},
    ) {
        val visible = MutableStateFlow(photos)
        val library = photos.map { it.id }.toMutableSet()
        val settings = MutableStateFlow(settings)
        val images =
            FakeImages().apply {
                if (allReady) {
                    readyIds += photos.map { it.id }
                    renderedFor(photos)
                }
                configure()
            }
        val clock = TestClock()
        val log = AppLog(clock)
        val slides = AppLog(clock)
        val controller =
            SlideshowController(
                visible,
                { it in library },
                this.settings,
                images,
                scope.backgroundScope,
                log,
                clock = clock,
                slideLog = slides,
            ).also {
                it.start()
                scope.runCurrent()
            }

        fun shown(): PhotoEntry? = (controller.state.value as? SlideState.Showing)?.photo

        fun showing(): SlideState.Showing = controller.state.value as SlideState.Showing

        fun errors(): List<String> = log.recent(1000).filter { it.level == LogLevel.ERROR }.map { it.message }

        /** The entries of the slide log, oldest first. */
        fun slideLines(): List<String> = slides.recent(1000).map { it.message }

        /** [seconds] pass on the clock and in virtual time. */
        fun pass(
            scope: TestScope,
            seconds: Long,
        ) {
            clock.advance(Duration.ofSeconds(seconds))
            scope.advanceTimeBy(seconds * 1000)
            scope.runCurrent()
        }
    }

    private val photos = (1..5).map(::photo)

    /** Spec `slideshow-display`: Slide log › Photo replaced by the timer. */
    @Test
    fun `The slide log has an entry with the time on screen when the timer changes the photo`() =
        runTest {
            val s = Setup(this, photos)
            assertEquals(listOf("pass 1 begins: 5 photos, chronological"), s.slideLines())
            s.pass(this, 30)
            assertEquals(photos[1], s.shown())
            assertEquals("shown 30 s, timer, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
            assertTrue(s.log.recent(1000).none { it.tag == "slides" }, "the app log has no slide entries")
        }

    /** Spec `slideshow-display`: Slide log; the reason `step`. */
    @Test
    fun `A step from a client is logged as step`() =
        runTest {
            val s = Setup(this, photos)
            s.clock.advance(Duration.ofSeconds(12))
            s.controller.next()
            runCurrent()
            assertEquals("shown 12 s, step, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
            s.pass(this, 30)
            assertEquals("shown 30 s, timer, pass 1, 2 of 5: p02.jpg", s.slideLines().last(), "the next one is by the timer again")
        }

    /** Spec `slideshow-display`: Slide log › Display off at night. */
    @Test
    fun `The display going off ends the entry and waking begins a new one`() =
        runTest {
            val s = Setup(this, photos)
            s.clock.advance(Duration.ofSeconds(20))
            s.controller.setResting(true)
            runCurrent()
            assertEquals("shown 20 s, display off, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
            val atNight = s.slideLines().size
            s.clock.advance(Duration.ofHours(9))
            s.controller.setResting(false)
            runCurrent()
            assertEquals(atNight, s.slideLines().size, "nothing for the night")
            val first = s.shown()!!
            s.pass(this, 30)
            assertEquals("shown 30 s, timer, pass 1, ${first.path.substring(1, 3).toInt()} of 5: ${first.path}", s.slideLines().last())
        }

    /** Spec `slideshow-display`: Slide log › Next part of a panorama. */
    @Test
    fun `Another part of the same photo does not end its entry`() =
        runTest {
            val s = Setup(this, photos)
            val before = s.slideLines().size
            s.pass(this, 10)
            s.images.variant = "-fit"
            s.settings.value = s.settings.value.copy(fillMode = FillMode.FIT)
            runCurrent()
            s.images.pending
                .getValue(photos[0].id)
                .complete(File(photos[0].path + "-fit"))
            runCurrent()
            assertEquals(File(photos[0].path + "-fit"), s.showing().file, "the new part is on screen")
            assertEquals(before, s.slideLines().size, "no entry for the new part")
            s.images.readyIds += photos.map { it.id }
            s.pass(this, 20)
            assertEquals("shown 30 s, timer, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
        }

    /** Spec `slideshow-display`: Slide log; the reason `removed`. */
    @Test
    fun `A deleted photo on screen is logged as removed`() =
        runTest {
            val s = Setup(this, photos)
            s.clock.advance(Duration.ofSeconds(7))
            s.library -= photos[0].id
            s.visible.value = photos.drop(1)
            runCurrent()
            assertEquals(photos[1], s.shown())
            assertEquals("shown 7 s, removed, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
        }

    /** Spec `slideshow-display`: Slide log; with more than one source the path names its source. */
    @Test
    fun `With two sources the slide log names the source before the path`() =
        runTest {
            val remote = PhotoEntry(PhotoEntry.idFor("s1a2b3c4d", "Album/p09.jpg"), "s1a2b3c4d", "Album/p09.jpg", 4, 3, 9000L, 1, 1, 1)
            val s = Setup(this, photos.take(2) + remote)
            s.pass(this, 30)
            s.pass(this, 30)
            assertEquals(remote, s.shown())
            assertEquals(
                listOf("shown 30 s, timer, pass 1, 1 of 3: local/p01.jpg", "shown 30 s, timer, pass 1, 2 of 3: local/p02.jpg"),
                s.slideLines().filter { it.startsWith("shown") },
            )
            // The source of the photo on screen is removed: one source is left, so paths stand alone again.
            s.library -= remote.id
            s.visible.value = photos.take(2)
            runCurrent()
            assertEquals("shown 0 s, removed, pass 1, 3 of 3: Album/p09.jpg", s.slideLines().last { it.startsWith("shown") })
        }

    /** Spec `slideshow-display`: Passes in the slide log › Second pass. */
    @Test
    fun `The slide log names each new pass with its size and order`() =
        runTest {
            val three = photos.take(3)
            val s = Setup(this, three)
            repeat(4) { s.pass(this, 30) }
            val lines = s.slideLines()
            assertEquals(
                listOf(
                    "pass 1 begins: 3 photos, chronological",
                    "shown 30 s, timer, pass 1, 1 of 3: p01.jpg",
                    "shown 30 s, timer, pass 1, 2 of 3: p02.jpg",
                    "shown 30 s, timer, pass 1, 3 of 3: p03.jpg",
                    "pass 2 begins: 3 photos, chronological",
                    "shown 30 s, timer, pass 2, 1 of 3: p01.jpg",
                ),
                lines,
            )
        }

    /** Spec `slideshow-display`: Passed-over photos in the slide log › Display size not ready. */
    @Test
    fun `A photo without a display size is logged as passed over when a later one is shown`() =
        runTest {
            val s = Setup(this, photos)
            s.images.readyIds -= photos[1].id
            s.pass(this, 30)
            assertEquals(photos[2], s.shown())
            assertEquals(
                listOf(
                    "shown 30 s, timer, pass 1, 1 of 5: p01.jpg",
                    "passed over, not rendered, pass 1, 2 of 5: p02.jpg",
                ),
                s.slideLines().takeLast(2),
            )
        }

    /** Spec `slideshow-display`: Passed-over photos in the slide log; a search that waits passes over nothing. */
    @Test
    fun `No passed-over entry when the search waits for a rendering`() =
        runTest {
            val s = Setup(this, photos)
            s.images.readyIds.retainAll(setOf(photos[0].id))
            s.pass(this, 30)
            assertEquals(photos[1].id, s.images.demanded.first(), "the next one is rendered on demand")
            assertTrue(s.slideLines().none { it.startsWith("passed over") })
            s.images.pending
                .getValue(photos[1].id)
                .complete(File(photos[1].path))
            runCurrent()
            assertEquals(photos[1], s.shown())
            assertTrue(s.slideLines().none { it.startsWith("passed over") }, "it came in its turn")
            assertEquals("shown 30 s, timer, pass 1, 1 of 5: p01.jpg", s.slideLines().last())
        }

    /**
     * Spec `slideshow-display`: Bounded rendering ahead › Cold cache with 5,000 photos, › Server of all photos
     * unreachable; counted with 1,000 photos (design decision 13 of `library-performance`).
     */
    @Test
    fun `A cold cache of 1,000 photos asks for at most 10 ahead and renders at most 3 on demand`() =
        runTest {
            val many = (1..1000).map(::photo)
            val s = Setup(this, many, allReady = false) { broken += many.map { it.id } }
            runCurrent()
            val ahead =
                s.images.prefetched
                    .map { it.first }
                    .toSet()
            assertTrue(ahead.size <= 10, "${ahead.size} photos asked for ahead")
            assertTrue(s.images.demanded.size <= 3, "${s.images.demanded.size} photos rendered on demand")
        }

    /** Spec `slideshow-display`: Bounded rendering ahead › Server of all photos unreachable. */
    @Test
    fun `After three failed renderings on demand the next interval tries the following photos`() =
        runTest {
            val many = (1..20).map(::photo)
            val s = Setup(this, many, allReady = false) { broken += many.map { it.id } }
            runCurrent()
            assertEquals(many.take(3).map { it.id }, s.images.demanded, "three in a row")
            assertEquals(SlideState.Loading, s.controller.state.value)
            advanceTimeBy(29_000)
            runCurrent()
            assertEquals(3, s.images.demanded.size, "then it waits")
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(many.take(6).map { it.id }, s.images.demanded, "one interval later the following ones")
            s.images.broken -= many[6].id
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(many[6].id, s.images.demanded.last())
            s.images.pending
                .getValue(many[6].id)
                .complete(File("p07.jpg"))
            runCurrent()
            assertEquals(many[6], s.shown(), "and keeps trying every interval")
        }

    /** Spec `slideshow-display`: Bounded rendering ahead › Window moves on. */
    @Test
    fun `Swiping forward moves the window, so waiting renderings that left it are dropped`() =
        runTest {
            val many = (1..30).map(::photo)
            val s = Setup(this, many)
            val first = s.images.windows.last()
            assertEquals(many.subList(1, 3).map { it.id }, first.first, "the next two")
            assertEquals(many.subList(3, 11).map { it.id }, first.second, "and eight more")
            repeat(5) { s.controller.next() }
            runCurrent()
            val moved = s.images.windows.last()
            assertEquals(many.subList(6, 8).map { it.id }, moved.first)
            assertEquals(many.subList(8, 16).map { it.id }, moved.second)
            assertTrue((first.first + first.second).take(5).none { it in moved.first + moved.second }, "the passed ones left it")
            assertEquals(
                listOfNotNull(
                    (s.controller.state.value as SlideState.Showing).file,
                    s.controller.nextUp.value
                        ?.second,
                ),
                moved.third,
                "the files on screen and next up are kept",
            )
        }

    /** Spec `display-schedule`: Slideshow rests while the display is off › Renderings queued before the night. */
    @Test
    fun `Resting empties the window and waking sets it again`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            val night = s.images.windows.last()
            assertEquals(emptyList<String>(), night.first + night.second, "nothing is rendered ahead at night")
            assertTrue((s.controller.state.value as SlideState.Showing).file in night.third, "the photo on screen stays")
            s.controller.setResting(false)
            runCurrent()
            val morning = s.images.windows.last()
            assertEquals(photos.subList(1, 3).map { it.id }, morning.first)
        }

    /** A controller of its own with a seeded shuffle; [setup] runs on its images before it starts. */
    private fun TestScope.seeded(
        photos: List<PhotoEntry>,
        order: Order,
        seed: Int,
    ): Triple<SlideshowController, FakeImages, MutableStateFlow<Settings>> {
        val images = FakeImages().apply { readyIds += photos.map { it.id } }
        val settings = MutableStateFlow(Settings.defaults("x").copy(order = order, intervalSeconds = 30))
        val controller =
            SlideshowController(
                MutableStateFlow(photos),
                { true },
                settings,
                images,
                backgroundScope,
                AppLog(TestClock()),
                kotlin.random.Random(seed),
            )
        controller.start()
        runCurrent()
        return Triple(controller, images, settings)
    }

    private fun SlideshowController.shown() = (state.value as SlideState.Showing).photo

    /** Design decision 1 of `shuffle-min-gap`: 30 minutes in slides, rounded up. */
    @Test
    fun `gapSlides covers 30 minutes`() {
        assertEquals(360, SlideshowController.gapSlides(5))
        assertEquals(60, SlideshowController.gapSlides(30))
        assertEquals(40, SlideshowController.gapSlides(45))
        assertEquals(1, SlideshowController.gapSlides(3600))
    }

    /** [count] photos stepped through by a seeded controller with `shuffle` at [intervalSeconds], as shown. */
    private fun TestScope.steppedIds(
        photos: List<PhotoEntry>,
        seed: Int,
        intervalSeconds: Int,
        count: Int,
    ): List<String> {
        val (controller, _, settings) = seeded(photos, Order.SHUFFLE, seed)
        settings.value = settings.value.copy(intervalSeconds = intervalSeconds)
        runCurrent()
        val shown = mutableListOf(controller.shown().id)
        repeat(count - 1) {
            controller.next()
            runCurrent()
            shown += controller.shown().id
        }
        return shown
    }

    /** Spec `slideshow-display`, "Gap at the start of a pass": the gap follows the configured interval. */
    @Test
    fun `The pass after the first keeps the gap at the configured interval`() =
        runTest {
            val eight = (1..8).map(::photo)
            for (seed in 1..10) {
                val shown = steppedIds(eight, seed, intervalSeconds = 30, count = 16)
                // 60 slides capped at half the pass: 4, so the last photo of pass 1 is not among the first 3 of pass 2.
                assertTrue(shown.subList(8, 16).indexOf(shown[7]) >= 3, "seed $seed: $shown")
                assertEquals(eight.map { it.id }.toSet(), shown.subList(8, 16).toSet(), "seed $seed: pass 2 is complete")
            }
            // At 5 minutes the gap is 6 slides, below the cap of 10 for 20 photos: some photo comes back after exactly 6.
            val twenty = (1..20).map(::photo)
            val shown = steppedIds(twenty, seed = 3, intervalSeconds = 300, count = 20 * 30)
            val last = HashMap<String, Int>()
            var shortest = Int.MAX_VALUE
            shown.forEachIndexed { i, id ->
                last[id]?.let { shortest = minOf(shortest, i - it) }
                last[id] = i
            }
            assertEquals(6, shortest)
        }

    /** Review of `library-performance`: a result of a rendering on demand after the order changed follows the new order. */
    @Test
    fun `A result on demand after the order changed goes by the new order`() =
        runTest {
            val many = (1..8).map(::photo)
            val (controller, images, settings) = seeded(many, Order.SHUFFLE, 5)
            val before = controller.shown()
            images.readyIds.retainAll(setOf(before.id))
            controller.next()
            runCurrent()
            val demanded = images.demanded.last()
            settings.value = settings.value.copy(order = Order.CHRONOLOGICAL)
            runCurrent()
            images.readyIds += many.map { it.id }
            images.pending.getValue(demanded).complete(File("x.jpg"))
            runCurrent()
            val order = mutableListOf(controller.shown())
            repeat(3) {
                controller.next()
                runCurrent()
                order += controller.shown()
            }
            for ((a, b) in order.zipWithNext()) assertEquals(many[(many.indexOf(a) + 1) % many.size], b, "chronological after $a")
        }

    /** Review of `library-performance`: a failed search after a change of the library does not try the same photos again. */
    @Test
    fun `A failed search after a library change goes on after the last one tried`() =
        runTest {
            val many = (1..10).map(::photo)
            val visible = MutableStateFlow(many)
            val images = FakeImages().apply { readyIds += many[0].id }
            val settings = MutableStateFlow(Settings.defaults("x").copy(order = Order.CHRONOLOGICAL, intervalSeconds = 30))
            val controller = SlideshowController(visible, { true }, settings, images, backgroundScope, AppLog(TestClock()))
            controller.start()
            runCurrent()
            assertEquals(many[0], controller.shown())
            controller.next()
            runCurrent()
            assertEquals(listOf(many[1].id), images.demanded)
            // The library changes while the renderings on demand run; then all three fail.
            visible.value = many + photo(11)
            runCurrent()
            for (photo in many.subList(1, 4)) {
                images.pending.getValue(photo.id).completeExceptionally(IllegalStateException("broken"))
                runCurrent()
            }
            assertEquals(many.subList(1, 4).map { it.id }, images.demanded)
            images.broken += many.map { it.id }
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(many.subList(1, 7).map { it.id }, images.demanded, "the following ones, not the same again")
        }

    /** Review of `library-performance`: renderings on demand after a step back. */
    @Test
    fun `A step back renders on demand backwards and a failure does not try the same photos again`() =
        runTest {
            val (controller, images, _) = seeded(photos, Order.CHRONOLOGICAL, 1)
            repeat(2) { controller.next() }
            runCurrent()
            assertEquals(photos[2], controller.shown())
            images.readyIds.retainAll(setOf(photos[2].id))
            controller.previous()
            runCurrent()
            assertEquals(photos[1].id, images.demanded.last())
            images.pending.getValue(photos[1].id).complete(File("p02.jpg"))
            runCurrent()
            assertEquals(photos[1], controller.shown(), "the photo before")
            images.readyIds += photos.map { it.id }
            controller.previous()
            runCurrent()
            assertEquals(photos[0], controller.shown(), "and on backwards")

            // Back again with every photo before failing: the next tick goes forward, not to the failed ones.
            controller.next()
            controller.next()
            runCurrent()
            assertEquals(photos[2], controller.shown())
            images.readyIds.retainAll(setOf(photos[2].id))
            images.broken += listOf(photos[1].id, photos[0].id, photos[4].id)
            images.demanded.clear()
            controller.previous()
            runCurrent()
            assertEquals(listOf(photos[1].id, photos[0].id, photos[4].id), images.demanded)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[3].id, images.demanded.last(), "the tick tries the photo after the one on screen")
            assertEquals(4, images.demanded.size)
        }

    /** Review of `library-performance`: a rendering on demand across the end of a shuffled pass keeps that pass. */
    @Test
    fun `A result on demand across the end of a pass keeps the new pass`() =
        runTest {
            val (controller, images, _) = seeded(photos, Order.SHUFFLE, 9)
            repeat(4) { controller.next() }
            runCurrent()
            images.readyIds.retainAll(setOf(controller.shown().id))
            controller.next()
            runCurrent()
            val demanded = images.demanded.last()
            images.pending.getValue(demanded).complete(File("x.jpg"))
            runCurrent()
            assertEquals(demanded, controller.shown().id)
            images.readyIds += photos.map { it.id }
            val pass = mutableListOf(controller.shown())
            repeat(4) {
                controller.next()
                runCurrent()
                pass += controller.shown()
            }
            assertEquals(photos.toSet(), pass.toSet(), "every photo once in the new pass")
        }

    @Test
    fun `Change after interval and wrap-around`() =
        runTest {
            val s = Setup(this, photos)
            assertEquals(photos[0], s.shown())
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[0], s.shown())
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown(), "after 30 seconds the next visible photo")
            advanceTimeBy(30_000 * 4L)
            runCurrent()
            assertEquals(photos[0], s.shown(), "the first again after the last")
        }

    @Test
    fun `Swiping back restarts the interval`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(30_001)
            runCurrent()
            advanceTimeBy(20_000)
            s.controller.previous()
            runCurrent()
            assertEquals(photos[0], s.shown())
            assertEquals(-1, (s.controller.state.value as SlideState.Showing).step)
            advanceTimeBy(29_000)
            runCurrent()
            assertEquals(photos[0], s.shown(), "the interval starts over")
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `Pause`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.togglePause()
            runCurrent()
            assertTrue(s.controller.paused.value)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals(photos[0], s.shown(), "stays until resumed")
            s.controller.togglePause()
            runCurrent()
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `A new fill mode shows the current photo again at once, also while paused`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.togglePause()
            runCurrent()
            val before = s.controller.state.value as SlideState.Showing
            s.images.variant = "-fit"
            s.settings.value = s.settings.value.copy(fillMode = FillMode.FIT)
            runCurrent()
            assertTrue(photos[0].id in s.images.demanded, "the photo on screen is rendered for the new fill mode")
            s.images.pending
                .getValue(photos[0].id)
                .complete(File(photos[0].path + "-fit"))
            runCurrent()
            val after = s.controller.state.value as SlideState.Showing
            assertEquals(photos[0], after.photo)
            assertEquals(File(photos[0].path + "-fit"), after.file)
            assertTrue(after.seq > before.seq)
            assertTrue(s.controller.paused.value, "still paused")
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals(photos[0], s.shown())
        }

    @Test
    fun `Interval takes effect at the next change`() =
        runTest {
            val s = Setup(this, photos)
            s.settings.value = s.settings.value.copy(intervalSeconds = 5)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(photos[2], s.shown())
        }

    @Test
    fun `Photos not yet rendered are skipped and rendered ahead`() =
        runTest {
            val s = Setup(this, photos)
            s.images.readyIds -= photos[1].id
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[2], s.shown())
            assertTrue(photos[1].id to RenderPriority.NEXT in s.images.prefetched)
        }

    @Test
    fun `Next photo is prepared`() =
        runTest {
            val s = Setup(this, photos)
            assertEquals(
                photos[1],
                s.controller.nextUp.value
                    ?.first,
            )
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(
                photos[2],
                s.controller.nextUp.value
                    ?.first,
            )
        }

    @Test
    fun `Next photos are rendered ahead`() =
        runTest {
            val s = Setup(this, photos)
            assertTrue(s.images.prefetched.contains(photos[1].id to RenderPriority.NEXT))
            assertTrue(s.images.prefetched.contains(photos[2].id to RenderPriority.NEXT))
            assertTrue(s.images.prefetched.contains(photos[3].id to RenderPriority.PREFETCH))
        }

    @Test
    fun `First start with an empty cache renders the first photo first`() =
        runTest {
            val s = Setup(this, photos, allReady = false)
            assertEquals(SlideState.Loading, s.controller.state.value)
            assertEquals(listOf(photos[0].id), s.images.demanded, "the first photo of the order first")
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01.jpg"))
            runCurrent()
            assertEquals(photos[0], s.shown())
        }

    @Test
    fun `Broken file on first render`() =
        runTest {
            val images = FakeImages().apply { broken += photos[0].id }
            val s = Setup(this, photos, allReady = false)
            // Own setup with a broken first photo.
            val controller =
                SlideshowController(
                    MutableStateFlow(photos),
                    { true },
                    s.settings,
                    images,
                    backgroundScope,
                    AppLog(TestClock()),
                ).also { it.start() }
            runCurrent()
            assertEquals(listOf(photos[0].id, photos[1].id), images.demanded, "after the error the photo that follows")
            images.pending.getValue(photos[1].id).complete(File("p02.jpg"))
            runCurrent()
            assertEquals(photos[1], (controller.state.value as SlideState.Showing).photo)
        }

    /** Spec `slideshow-display`: Skip faulty files › Out of memory while rendering. */
    @Test
    fun `Out of memory while rendering skips the photo and the slideshow goes on`() =
        runTest {
            val images = FakeImages().apply { outOfMemory += photos[0].id }
            val s = Setup(this, photos, allReady = false)
            val controller =
                SlideshowController(
                    MutableStateFlow(photos),
                    { true },
                    s.settings,
                    images,
                    backgroundScope,
                    AppLog(TestClock()),
                ).also { it.start() }
            runCurrent()
            assertEquals(listOf(photos[0].id, photos[1].id), images.demanded, "after the error the photo that follows")
            images.pending.getValue(photos[1].id).complete(File("p02.jpg"))
            runCurrent()
            assertEquals(photos[1], (controller.state.value as SlideState.Showing).photo)

            // The command loop still runs: a swipe reaches the next photo.
            images.readyIds += photos[2].id
            controller.next()
            runCurrent()
            assertEquals(photos[2], (controller.state.value as SlideState.Showing).photo)
        }

    @Test
    fun `Broken file in the display`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.reportUndecodable(photos[0])
            runCurrent()
            assertEquals(photos[1], s.shown(), "shows the photo that follows instead")
        }

    @Test
    fun `Current photo deleted`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
            s.library -= photos[1].id
            s.visible.value = photos - photos[1]
            runCurrent()
            assertEquals(photos[2], s.shown(), "immediately to the next photo")
        }

    @Test
    fun `Hidden album takes effect at the next change`() =
        runTest {
            val s = Setup(this, photos)
            s.visible.value = listOf(photos[0], photos[3])
            runCurrent()
            assertEquals(photos[0], s.shown(), "hidden, not deleted: no immediate change")
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[3], s.shown())
        }

    /** Spec `slideshow-display`: Next photo after the photo on screen left the order › Album hidden while its photo is on screen. */
    @Test
    fun `Hiding the photo on screen keeps the next photo rendered ahead`() =
        runTest {
            val s = Setup(this, photos)
            s.visible.value = photos.drop(1)
            runCurrent()
            assertEquals(photos[0], s.shown(), "hidden: it stays until the next change")
            assertEquals(
                photos.subList(1, 3).map { it.id },
                s.images.windows
                    .last()
                    .first,
                "the next two",
            )
            assertEquals(
                photos[1],
                s.controller.nextUp.value
                    ?.first,
            )
            s.pass(this, 30)
            assertEquals(photos[1], s.shown())
            assertTrue(s.slideLines().none { it.startsWith("passed over") })
        }

    /** Spec `slideshow-display`: New pass after the last photo left the order; the slide log counts it. */
    @Test
    fun `Deleting the last photo of a pass logs a new pass`() =
        runTest {
            val three = photos.take(3)
            val s = Setup(this, three)
            repeat(2) { s.pass(this, 30) }
            assertEquals(three[2], s.shown())
            s.library -= three[2].id
            s.visible.value = three.take(2)
            runCurrent()
            assertEquals(three[0], s.shown())
            assertEquals(
                listOf(
                    "shown 0 s, removed, pass 1, 3 of 3: p03.jpg",
                    "pass 2 begins: 2 photos, chronological",
                ),
                s.slideLines().takeLast(2),
            )
        }

    // Spec `display-schedule` › Slideshow rests while the display is off.

    @Test
    fun `Morning`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            advanceTimeBy(9 * 3600_000L)
            runCurrent()
            assertEquals(photos[0], s.shown(), "no change through the night")
            val evening = s.controller.state.value
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[0], s.shown(), "the photo from the evening")
            assertTrue(s.controller.state.value === evening, "shown again as it was, without a new slide")
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[0], s.shown())
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the next photo after one full interval")
        }

    @Test
    fun `Off and on by hand`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(25_000)
            s.controller.setResting(true)
            runCurrent()
            s.images.prefetched.clear()
            advanceTimeBy(60_000)
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[0], s.shown(), "the same photo as before")
            assertEquals(photos[1].id to RenderPriority.NEXT, s.images.prefetched.first(), "the upcoming photos are rendered again")
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[0], s.shown(), "not the 5 s left from before")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `Paused before the night`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setPaused(true)
            s.controller.setResting(true)
            runCurrent()
            advanceTimeBy(9 * 3600_000L)
            s.controller.setResting(false)
            runCurrent()
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals(photos[0], s.shown(), "the same photo")
            assertTrue(s.controller.paused.value, "still paused")
        }

    @Test
    fun `Nothing is rendered ahead while resting`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            s.images.prefetched.clear()
            // Swipes, ticks, a broken file and a changed library do not render anything for the display.
            s.controller.next()
            s.controller.reportUndecodable(photos[0])
            s.controller.setPaused(true)
            s.controller.setPaused(false)
            s.visible.value = photos + photo(6)
            runCurrent()
            advanceTimeBy(3600_000L)
            runCurrent()
            assertEquals(emptyList<Pair<String, RenderPriority>>(), s.images.prefetched)
            assertEquals(emptyList<String>(), s.images.demanded)
            assertEquals(photos[0], s.shown())
        }

    @Test
    fun `A deleted current photo is replaced only when resting ends`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setPaused(true)
            s.controller.setResting(true)
            runCurrent()
            s.library -= photos[0].id
            s.visible.value = photos - photos[0]
            runCurrent()
            assertEquals(photos[0], s.shown(), "not while the display is off")
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[1], s.shown(), "replaced, although paused")
        }

    @Test
    fun `Photo deleted at night`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            s.library -= photos[0].id
            s.visible.value = photos - photos[0]
            runCurrent()
            advanceTimeBy(9 * 3600_000L)
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the next visible photo at once")
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[1], s.shown())
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[2], s.shown(), "the interval starts over")
        }

    @Test
    fun `Photo hidden at night`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            // Hidden, not deleted: it stays in the library but leaves the visible photos.
            s.visible.value = photos - photos[0]
            runCurrent()
            assertEquals(photos[0], s.shown(), "not while the display is off")
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the next visible photo at once")
        }

    // Spec `slideshow-display` › Current part of the photo on screen.

    private val head = Crop(0.5, 0.2, 1.0)

    /** The library with [photo] changed, as a new section of it arrives. */
    private fun Setup.change(photo: PhotoEntry) {
        visible.value = visible.value.map { if (it.id == photo.id) photo else it }
    }

    private fun Setup.file(): File = (controller.state.value as SlideState.Showing).file

    @Test
    fun `Section of the photo on screen`() =
        runTest {
            val s = Setup(this, photos)
            val before = s.file()
            advanceTimeBy(10_000)
            s.change(photos[0].copy(crop = head))
            runCurrent()
            assertEquals(before, s.file(), "the older part until the new one is rendered")
            assertEquals(listOf(photos[0].id to RenderPriority.NEXT), s.images.priorities)
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01-head.jpg"))
            runCurrent()
            val after = s.controller.state.value as SlideState.Showing
            assertEquals(File("p01-head.jpg"), after.file, "the new section once it is rendered")
            assertEquals(head, after.photo.crop)
            assertEquals(0, after.step)
            advanceTimeBy(19_999)
            runCurrent()
            assertEquals(photos[0].id, s.shown()?.id, "the interval that was running goes on")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown(), "after 30 seconds from the start, not from the switch")
        }

    /** Spec `slideshow-display` › Current part of the photo on screen › Photo on screen turned (`rotate-photos`). */
    @Test
    fun `A photo on screen switches to its turned part without starting the interval over`() =
        runTest {
            val s = Setup(this, photos)
            val before = s.file()
            advanceTimeBy(10_000)
            s.change(photos[0].copy(turn = 90))
            runCurrent()
            assertEquals(before, s.file(), "the older part until the turned one is rendered")
            assertEquals(listOf(photos[0].id to RenderPriority.NEXT), s.images.priorities)
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01-r90.jpg"))
            runCurrent()
            val after = s.controller.state.value as SlideState.Showing
            assertEquals(File("p01-r90.jpg"), after.file, "the turned part once it is rendered")
            assertEquals(90, after.photo.turn)
            assertEquals(0, after.step)
            advanceTimeBy(19_999)
            runCurrent()
            assertEquals(photos[0].id, s.shown()?.id, "the interval that was running goes on")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown(), "after 30 seconds from the start, not from the switch")
        }

    @Test
    fun `Back with previous`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
            val old = s.images.ready(photos[0])
            s.change(photos[0].copy(crop = head))
            runCurrent()
            assertEquals(emptyList<String>(), s.images.demanded, "the photo on screen did not change")
            s.controller.previous()
            runCurrent()
            assertEquals(photos[0].id, s.shown()?.id)
            assertEquals(old, s.file(), "at once with the older part")
            assertTrue(photos[0].id in s.images.demanded, "and its current part is rendered")
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01-head.jpg"))
            runCurrent()
            assertEquals(File("p01-head.jpg"), s.file(), "then the new section, not the old part for good")
        }

    @Test
    fun `Section removed on screen`() =
        runTest {
            val withHead = listOf(photos[0].copy(crop = head)) + photos.drop(1)
            val s = Setup(this, withHead)
            s.change(photos[0])
            runCurrent()
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01-auto.jpg"))
            runCurrent()
            assertEquals(File("p01-auto.jpg"), s.file())
            assertEquals(null, s.shown()?.crop, "the fill mode applies again")
        }

    @Test
    fun `Next photo before the switch`() =
        runTest {
            val s = Setup(this, photos)
            s.change(photos[0].copy(crop = head))
            runCurrent()
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
            s.images.pending
                .getValue(photos[0].id)
                .complete(File("p01-head.jpg"))
            runCurrent()
            assertEquals(photos[1], s.shown(), "the next photo stays")
            assertTrue(s.images.current(photos[0].copy(crop = head)) != null, "rendered for its next appearance")
        }

    @Test
    fun `A failed render of the current part keeps the older one`() =
        runTest {
            val s = Setup(this, photos)
            val before = s.file()
            s.images.broken += photos[0].id
            s.change(photos[0].copy(crop = head))
            runCurrent()
            assertEquals(before, s.file())
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the slideshow goes on")
        }

    @Test
    fun `A comment does not render the photo on screen again`() =
        runTest {
            val s = Setup(this, photos)
            s.change(photos[0].copy(comment = "Summer"))
            runCurrent()
            assertEquals(emptyList<String>(), s.images.demanded)
            assertEquals("Summer", s.shown()?.comment, "the entry on screen follows the library")
        }

    @Test
    fun `Orientation changed at night`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            s.images.variant = "-portrait"
            s.settings.value = s.settings.value.copy(orientation = Orientation.PORTRAIT)
            runCurrent()
            assertEquals(emptyList<String>(), s.images.demanded, "nothing rendered while the display is off")
            s.controller.setResting(false)
            runCurrent()
            assertEquals(listOf(photos[0].id), s.images.demanded, "the photo that stays is rendered for portrait")
            s.images.pending
                .getValue(photos[0].id)
                .complete(File(photos[0].path + "-portrait"))
            runCurrent()
            val after = s.controller.state.value as SlideState.Showing
            assertEquals(photos[0], after.photo, "the same photo")
            assertEquals(File(photos[0].path + "-portrait"), after.file, "laid out for portrait")
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[0], s.shown())
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `A presentation change at night also reaches a paused photo`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setPaused(true)
            s.controller.setResting(true)
            runCurrent()
            s.images.variant = "-fit"
            s.settings.value = s.settings.value.copy(fillMode = FillMode.FIT)
            runCurrent()
            s.controller.setResting(false)
            runCurrent()
            s.images.pending
                .getValue(photos[0].id)
                .complete(File(photos[0].path + "-fit"))
            runCurrent()
            assertEquals(File(photos[0].path + "-fit"), (s.controller.state.value as SlideState.Showing).file)
            assertTrue(s.controller.paused.value, "still paused")
        }

    @Test
    fun `All photos gone while resting`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            runCurrent()
            s.library.clear()
            s.visible.value = emptyList()
            runCurrent()
            s.controller.setResting(false)
            runCurrent()
            assertEquals(SlideState.Empty, s.controller.state.value)
        }

    @Test
    fun `Empty state and new photo`() =
        runTest {
            val s = Setup(this, emptyList())
            assertEquals(SlideState.Empty, s.controller.state.value)
            s.images.readyIds += photos[0].id
            s.library += photos[0].id
            s.visible.value = listOf(photos[0])
            runCurrent()
            assertEquals(photos[0], s.shown())
            s.visible.value = emptyList()
            runCurrent()
            assertEquals(SlideState.Empty, s.controller.state.value)
        }

    // Spec `slideshow-display` › Operating the slideshow through the API: control() returns once the command took effect.

    @Test
    fun `Next photo from afar returns with the new photo and restarts the interval`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(20_000)
            s.controller.control(SlideshowAction.NEXT)
            assertEquals(photos[1], s.shown(), "already shown when control returns")
            assertEquals(+1, (s.controller.state.value as SlideState.Showing).step)
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the interval starts over")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(photos[2], s.shown())
            s.controller.control(SlideshowAction.PREVIOUS)
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `Pause and resume from afar return with the new pause state`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.control(SlideshowAction.PAUSE)
            assertTrue(s.controller.paused.value)
            s.controller.control(SlideshowAction.PAUSE)
            assertTrue(s.controller.paused.value, "pause twice stays paused")
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals(photos[0], s.shown())
            s.controller.control(SlideshowAction.RESUME)
            assertFalse(s.controller.paused.value)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(photos[1], s.shown())
        }

    @Test
    fun `Resume from afar while running keeps the interval`() =
        runTest {
            val s = Setup(this, photos)
            advanceTimeBy(25_000)
            s.controller.control(SlideshowAction.RESUME)
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(photos[1], s.shown(), "the change comes after 30 seconds, not 55")
        }

    @Test
    fun `A step from afar while resting returns with the photo unchanged`() =
        runTest {
            val s = Setup(this, photos)
            s.controller.setResting(true)
            s.controller.control(SlideshowAction.NEXT)
            assertTrue(s.controller.resting.value)
            assertEquals(photos[0], s.shown())
            s.controller.control(SlideshowAction.PAUSE)
            s.controller.setResting(false)
            runCurrent()
            assertEquals(photos[0], s.shown(), "paused at night: the paused photo stays in the morning")
        }

    @Test
    fun `control returns also when handling the command fails`() =
        runTest {
            val s = Setup(this, photos)
            s.images.failing = true
            s.controller.control(SlideshowAction.NEXT)
            s.images.failing = false
            s.controller.control(SlideshowAction.NEXT)
            assertTrue(s.shown() != photos[0], "the slideshow goes on after the error")
        }

    private fun video(
        n: Int,
        durationMs: Long,
    ): PhotoEntry {
        val path = "v%02d.mp4".format(n)
        return PhotoEntry(
            PhotoEntry.idFor("local", path),
            "local",
            path,
            16,
            9,
            n * 1000L,
            1,
            1,
            1,
            mediaType = MediaType.VIDEO,
            durationMs = durationMs,
        )
    }

    /** A video first, then photos, in a [Setup] with [intervalSeconds]. */
    private fun TestScope.videoSetup(
        durationMs: Long,
        intervalSeconds: Int = 30,
    ): Setup =
        Setup(
            this,
            listOf(video(1, durationMs), photo(2), photo(3)),
            settings = Settings.defaults("x").copy(order = Order.CHRONOLOGICAL, intervalSeconds = intervalSeconds),
        )

    /**
     * Moves the virtual time and the clock the watchdog measures with together, after the reports sent so far are
     * handled. Timers that run out meanwhile do not read the clock.
     */
    private fun TestScope.play(
        s: Setup,
        ms: Long,
    ) {
        runCurrent()
        s.clock.advance(Duration.ofMillis(ms))
        advanceTimeBy(ms)
        runCurrent()
    }

    private val v1 = video(1, 0).id

    @Test
    fun `A video slide carries its original, a photo slide none`() =
        runTest {
            val s = videoSetup(20_000)
            assertEquals(v1, s.shown()?.id)
            assertEquals(File("v01.mp4.original"), s.showing().video)
            s.controller.next()
            runCurrent()
            assertEquals(photo(2), s.shown())
            assertEquals(null, s.showing().video)
        }

    /** Spec `video-playback`: Length of a video item › Long video. */
    @Test
    fun `A video of three minutes stays until its end with an interval of 30 seconds`() =
        runTest {
            val s = videoSetup(180_000)
            val seq = s.showing().seq
            play(s, 1_000)
            s.controller.videoStarted(seq)
            runCurrent()
            play(s, 31_000)
            assertEquals(v1, s.shown()?.id, "the interval alone does not end the video")
            play(s, 148_000)
            assertEquals(v1, s.shown()?.id, "still playing after 3 minutes")
            s.controller.videoEnded(seq)
            runCurrent()
            assertEquals(photo(2), s.shown(), "the next item when the video ends")
            assertEquals(1, s.showing().step)
        }

    /** Spec `video-playback`: Length of a video item › Short clip. */
    @Test
    fun `The last frame of a short clip stays until the interval is over`() =
        runTest {
            val s = videoSetup(4_000)
            val seq = s.showing().seq
            play(s, 500)
            s.controller.videoStarted(seq)
            play(s, 4_000)
            s.controller.videoEnded(seq)
            runCurrent()
            assertEquals(v1, s.shown()?.id, "ended after 4.5 seconds, the item stays")
            play(s, 25_499)
            assertEquals(v1, s.shown()?.id)
            play(s, 2)
            assertEquals(photo(2), s.shown(), "30 seconds after the video item appeared")
        }

    /** Spec `slideshow-display`: Change photos in fullscreen › Video longer than the interval. */
    @Test
    fun `A video of 90 seconds is followed by the next item when it has ended`() =
        runTest {
            val s = videoSetup(90_000)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 89_000)
            assertEquals(v1, s.shown()?.id)
            s.controller.videoEnded(seq)
            runCurrent()
            assertEquals(photo(2), s.shown())
        }

    /** Spec `video-playback`: Pause during playback › Pause and resume. */
    @Test
    fun `A pause holds the video and a resume starts the interval over`() =
        runTest {
            val s = videoSetup(30_000, intervalSeconds = 5)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 10_000)
            s.controller.control(SlideshowAction.PAUSE)
            play(s, 60_000)
            assertEquals(v1, s.shown()?.id, "held through the minute")
            s.controller.control(SlideshowAction.RESUME)
            play(s, 19_000)
            assertEquals(v1, s.shown()?.id, "the interval of 5 seconds has passed, the video plays its last 20 seconds")
            play(s, 1_000)
            s.controller.videoEnded(seq)
            runCurrent()
            assertEquals(photo(2), s.shown())
            assertEquals(emptyList<String>(), s.errors(), "the watchdog did not count the pause")
        }

    /** Spec `video-playback`: Next and previous during playback › Next in the middle of a video (the core side). */
    @Test
    fun `Next and previous during playback switch at once and late reports of the video are ignored`() =
        runTest {
            val s = videoSetup(60_000)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 10_000)
            s.controller.control(SlideshowAction.NEXT)
            assertEquals(photo(2), s.shown(), "the next item at once")
            s.controller.videoEnded(seq)
            s.controller.videoFailed(seq)
            runCurrent()
            assertEquals(photo(2), s.shown(), "reports of the video that left are stale")
            s.controller.previous()
            runCurrent()
            assertEquals(v1, s.shown()?.id)
            val again = s.showing().seq
            s.controller.videoStarted(again)
            play(s, 5_000)
            s.controller.next()
            runCurrent()
            assertEquals(photo(2), s.shown(), "also with the gesture")
        }

    /** Spec `video-playback`: Playback errors › Damaged video. */
    @Test
    fun `A failed video is skipped and logged`() =
        runTest {
            val s = videoSetup(20_000)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 1_000)
            s.controller.videoFailed(seq)
            runCurrent()
            assertEquals(photo(2), s.shown(), "the next item at once")
            assertTrue(s.errors().any { "v01.mp4" in it }, s.errors().toString())
            play(s, 30_001)
            assertEquals(photo(3), s.shown(), "the slideshow keeps running")
        }

    /**
     * Spec `video-playback`: Playback errors › Playback hangs. The watchdog fires at the video's length plus 30 seconds
     * of playing time, as the requirement says.
     */
    @Test
    fun `A video whose end is not reported is ended by the watchdog`() =
        runTest {
            val s = videoSetup(20_000)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 49_999)
            assertEquals(v1, s.shown()?.id)
            play(s, 2)
            assertEquals(photo(2), s.shown(), "20 seconds of length plus 30 seconds")
            assertTrue(s.errors().any { "v01.mp4" in it }, s.errors().toString())
        }

    /** Spec `video-playback`: Playback errors › Hang with a long interval. */
    @Test
    fun `After the watchdog the next item follows at once, also with a long interval`() =
        runTest {
            val s = videoSetup(20_000, intervalSeconds = 300)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 49_999)
            assertEquals(v1, s.shown()?.id)
            play(s, 2)
            assertEquals(photo(2), s.shown(), "long before the interval of 5 minutes")
            assertTrue(s.errors().any { "v01.mp4" in it }, s.errors().toString())
            s.controller.videoEnded(seq)
            runCurrent()
            assertEquals(photo(2), s.shown(), "a late end of the video that left is stale")
        }

    /** Spec `video-playback`: Playback errors › Playback hangs, with a pause: the watchdog counts only playing time. */
    @Test
    fun `The watchdog does not count a pause`() =
        runTest {
            val s = videoSetup(20_000)
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 5_000)
            s.controller.control(SlideshowAction.PAUSE)
            play(s, 100_000)
            s.controller.control(SlideshowAction.RESUME)
            play(s, 44_999)
            assertEquals(v1, s.shown()?.id, "45 of the 50 seconds of playing time")
            play(s, 2)
            assertEquals(photo(2), s.shown())
        }

    /** Spec `video-playback`: Playback errors: a video that does not start within 30 seconds counts as failed. */
    @Test
    fun `A video that does not start within 30 seconds is skipped`() =
        runTest {
            val s = videoSetup(20_000, intervalSeconds = 300)
            play(s, 29_999)
            assertEquals(v1, s.shown()?.id)
            play(s, 2)
            assertEquals(photo(2), s.shown(), "long before the interval of 5 minutes")
            assertTrue(s.errors().any { "v01.mp4" in it }, s.errors().toString())
        }

    @Test
    fun `A video whose original is not on the frame is not shown`() =
        runTest {
            val s = Setup(this, listOf(video(1, 20_000), photo(2))) { missingOriginals += video(1, 0).id }
            assertEquals(photo(2), s.shown())
        }

    @Test
    fun `The only item of the order, a video, plays again`() =
        runTest {
            val s = Setup(this, listOf(video(1, 10_000)))
            val seq = s.showing().seq
            s.controller.videoStarted(seq)
            play(s, 10_000)
            s.controller.videoEnded(seq)
            play(s, 20_001)
            assertEquals(v1, s.shown()?.id)
            assertTrue(s.showing().seq > seq, "a new slide, so the display plays it from its start")
        }

    /** Spec `display-schedule`: Slideshow rests while the display is off › Video in the evening. */
    @Test
    fun `A video playing when the display goes off plays from its start in the morning`() =
        runTest {
            val s = videoSetup(20_000)
            val evening = s.showing()
            s.controller.videoStarted(evening.seq)
            play(s, 10_000)
            s.controller.setResting(true)
            runCurrent()
            play(s, 9 * 3600_000L)
            assertEquals(v1, s.shown()?.id, "no change and no watchdog through the night")
            s.controller.setResting(false)
            runCurrent()
            val morning = s.showing()
            assertEquals(evening.photo, morning.photo, "the same video")
            assertEquals(evening.video, morning.video)
            assertTrue(morning.seq > evening.seq, "a new slide, so the display plays it from its start")
            assertEquals(0, morning.step)
            s.controller.videoEnded(evening.seq)
            runCurrent()
            assertEquals(morning, s.showing(), "a report from the evening is stale")
            s.controller.videoStarted(morning.seq)
            play(s, 20_000)
            s.controller.videoEnded(morning.seq)
            runCurrent()
            assertEquals(v1, s.shown()?.id, "ended, but a full interval has not passed yet")
            play(s, 10_001)
            assertEquals(photo(2), s.shown(), "ended and one full interval passed")
            assertEquals(emptyList<String>(), s.errors())
        }
}
