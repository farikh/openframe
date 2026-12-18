package io.github.tycho991.openframe.core.slideshow

import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.settings.Order
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import kotlin.random.Random

/** Spec `slideshow-display`: Order, wrap-around, changes without restart. */
class PlaylistTest {
    private fun photo(
        n: Int,
        album: String? = null,
    ): PhotoEntry {
        val path = (album?.let { "$it/" } ?: "") + "p%02d.jpg".format(n)
        return PhotoEntry(PhotoEntry.idFor("local", path), "local", path, 4, 3, n * 1000L, 1, 1, 1)
    }

    private val ten = (1..10).map { photo(it) }

    /** Design decision 6 of `library-performance`: looking ahead across the end of a pass keeps the pass. */
    @RepeatedTest(10)
    fun `Reset after looking ahead returns to the position and the pass`() {
        val p = Playlist(Random(System.nanoTime()))
        p.update(ten, Order.SHUFFLE)
        repeat(3) { p.next() }
        val mark = p.mark()
        val rest = p.upcoming(10)
        // Across the end of the pass: next() shuffles a new one.
        repeat(15) { p.next() }
        p.reset(mark)
        assertEquals(rest, p.upcoming(10), "the photos of this pass not shown yet")
        val shown = mutableListOf<PhotoEntry>()
        repeat(6) { shown += p.next()!! }
        assertEquals(rest, shown)
    }

    @Test
    fun `Reset drops photos that left the order meanwhile`() {
        val p = Playlist(Random(1))
        p.update(ten, Order.CHRONOLOGICAL)
        p.next()
        val mark = p.mark()
        p.update(ten - ten[1], Order.CHRONOLOGICAL)
        p.reset(mark)
        assertEquals(ten[2], p.next())
        assertEquals(9, p.size)
    }

    @RepeatedTest(20)
    fun `Shuffle without repeats within a pass`() {
        val p = Playlist(Random(System.nanoTime()))
        p.update(ten, Order.SHUFFLE)
        val shown = mutableListOf(p.current!!)
        repeat(9) { shown += p.next()!! }
        assertEquals(ten.toSet(), shown.toSet(), "Every photo exactly once in the first 10 changes")
        // The second pass is complete as well and does not begin with the last photo.
        val second = mutableListOf(p.next()!!)
        assertNotEquals(shown.last(), second.first())
        repeat(9) { second += p.next()!! }
        assertEquals(ten.toSet(), second.toSet())
    }

    /** Spec `slideshow-display`: Passes in the slide log. */
    @Test
    fun `Passes are counted from 1 and a change of order starts a new one`() {
        val p = Playlist(Random(3))
        assertEquals(0, p.passNumber)
        p.update(ten, Order.SHUFFLE)
        assertEquals(1, p.passNumber)
        repeat(9) { p.next() }
        assertEquals(1, p.passNumber, "the tenth photo is still in the first pass")
        p.next()
        assertEquals(2, p.passNumber)
        assertEquals(1, p.position)
        // A change of the library keeps the pass, a change of order begins a new one.
        p.update(ten - ten[0], Order.SHUFFLE)
        assertEquals(2, p.passNumber)
        p.update(ten, Order.CHRONOLOGICAL)
        assertEquals(3, p.passNumber)
        assertEquals(Order.CHRONOLOGICAL, p.currentOrder)
        p.update(ten - ten[3], Order.CHRONOLOGICAL)
        assertEquals(3, p.passNumber, "a change of the library in chronological order keeps the pass")
        // Looking ahead across the end of the pass and back restores its number.
        val mark = p.mark()
        repeat(12) { p.next() }
        assertEquals(4, p.passNumber)
        p.reset(mark)
        assertEquals(3, p.passNumber)
    }

    /** Spec `slideshow-display`: Slide log. */
    @Test
    fun `The position counts from 1 and a photo added in the pass raises its size`() {
        val p = Playlist(Random(5))
        p.update(ten.take(5), Order.SHUFFLE)
        assertEquals(1, p.position)
        assertEquals(5, p.size)
        p.next()
        p.next()
        assertEquals(3, p.position)
        p.update(ten.take(6), Order.SHUFFLE)
        assertEquals(6, p.size)
        assertEquals(1, p.passNumber)
        val rest = mutableListOf<PhotoEntry>()
        while (true) {
            val next = p.next()!!
            if (p.passNumber != 1) break
            rest += next
            assertEquals(3 + rest.size, p.position)
        }
        assertEquals(3, rest.size)
        assertTrue(ten[5] in rest, "the added photo comes in this pass")
    }

    @Test
    fun `Chronological and wrap-around`() {
        val p = Playlist()
        p.update(ten.shuffled(), Order.CHRONOLOGICAL)
        val shown = mutableListOf(p.current!!)
        repeat(9) { shown += p.next()!! }
        assertEquals(ten, shown, "ascending by capture date")
        assertEquals(ten.first(), p.next(), "the first again after the last")
    }

    @Test
    fun `Forward and back`() {
        val p = Playlist()
        p.update(ten, Order.CHRONOLOGICAL)
        assertEquals(ten[1], p.next())
        assertEquals(ten[0], p.previous())
        assertEquals(ten[9], p.previous(), "back across the start")
    }

    @Test
    fun `Back in shuffle across the pass boundary`() {
        val p = Playlist(Random(1))
        p.update(ten, Order.SHUFFLE)
        repeat(9) { p.next() }
        val lastOfPass = p.current
        p.next()
        assertEquals(lastOfPass, p.previous())
    }

    @Test
    fun `New photo still appears in the running pass`() {
        val p = Playlist(Random(3))
        p.update(ten, Order.SHUFFLE)
        repeat(3) { p.next() }
        val extra = photo(11)
        p.update(ten + extra, Order.SHUFFLE)
        val rest = generateSequence { p.next() }.take(7).toList()
        assertTrue(extra in rest)
    }

    @Test
    fun `Album hidden`() {
        val holiday = (1..3).map { photo(it, "holiday") }
        val other = (4..8).map { photo(it, "other") }
        val p = Playlist(Random(5))
        p.update(holiday + other, Order.SHUFFLE)
        p.update(other, Order.SHUFFLE)
        val shown = generateSequence { p.next() }.take(15).toList()
        assertTrue(shown.none { it in holiday }, "no photo of this album from the next change on")
    }

    @Test
    fun `Current photo deleted`() {
        val p = Playlist()
        p.update(ten, Order.CHRONOLOGICAL)
        p.next()
        p.next()
        assertEquals(ten[2], p.current)
        val removed = p.update(ten - ten[2], Order.CHRONOLOGICAL)
        assertTrue(removed)
        assertEquals(ten[3], p.current, "the next photo becomes the current one")
        assertFalse(p.update(ten - ten[2] - ten[7], Order.CHRONOLOGICAL))
    }

    @Test
    fun `Dropped current photo skips none at the next change`() {
        for (order in Order.entries) {
            val p = Playlist(Random(11))
            p.update(ten, order)
            val first = p.current!!
            val second = p.next()!!
            val third = p.upcoming(1).single()
            p.update(ten - second, order)
            assertEquals(third, p.next(), "$order")
            assertTrue(p.current != first)
        }
    }

    @Test
    fun `Changing the order keeps the current photo`() {
        val p = Playlist(Random(9))
        p.update(ten, Order.CHRONOLOGICAL)
        repeat(4) { p.next() }
        p.update(ten, Order.SHUFFLE)
        assertEquals(ten[4], p.current)
        val shown = listOf(p.current!!) + generateSequence { p.next() }.take(9).toList()
        assertEquals(ten.toSet(), shown.toSet())
    }

    @Test
    fun `Empty and one photo`() {
        val p = Playlist()
        p.update(emptyList(), Order.SHUFFLE)
        assertNull(p.current)
        assertNull(p.next())
        assertEquals(emptyList<PhotoEntry>(), p.upcoming(3))
        p.update(listOf(ten[0]), Order.SHUFFLE)
        assertEquals(ten[0], p.next())
        assertEquals(ten[0], p.previous())
    }

    @Test
    fun `Preview of the next photos`() {
        val p = Playlist()
        p.update(ten, Order.CHRONOLOGICAL)
        repeat(8) { p.next() }
        assertEquals(listOf(ten[9], ten[0], ten[1]), p.upcoming(3))
        assertEquals(ten[9], p.next(), "upcoming does not move")
    }

    /** The ids of [passes] passes of [photos] in the order shown, starting with the first photo after the library. */
    private fun shownIds(
        photos: List<PhotoEntry>,
        passes: Int,
        seed: Long,
        minGap: Int,
    ): List<String> {
        val p = Playlist(Random(seed)) { minGap }
        p.update(photos, Order.SHUFFLE)
        val shown = mutableListOf(p.current!!.id)
        repeat(photos.size * passes - 1) { shown += p.next()!!.id }
        return shown
    }

    /** The smallest number of slides between two appearances of the same photo. */
    private fun shortestGap(shown: List<String>): Int {
        val last = HashMap<String, Int>()
        var shortest = Int.MAX_VALUE
        shown.forEachIndexed { i, id ->
            last[id]?.let { shortest = minOf(shortest, i - it) }
            last[id] = i
        }
        return shortest
    }

    /** Spec `slideshow-display`, "Gap at the start of a pass" › Large library. */
    @Test
    fun `Across a pass boundary no photo comes back within the gap`() {
        val photos = (1..156).map { photo(it) }
        for (seed in 1L..5L) {
            assertEquals(60, shortestGap(shownIds(photos, passes = 40, seed = seed, minGap = 60)), "seed $seed")
        }
    }

    /** Spec `slideshow-display`, "Gap at the start of a pass" › Small library. */
    @Test
    fun `The gap is at most half the pass`() {
        val shown = shownIds(ten, passes = 200, seed = 7, minGap = 60)
        assertEquals(5, shortestGap(shown))
        // The last photo of a pass may go to any index from 4 on in the next: over many passes it takes several.
        val places =
            shown
                .chunked(10)
                .zipWithNext { a, b -> b.indexOf(a.last()) }
                .toSet()
        assertTrue(places.min() >= 4, "places $places")
        assertTrue(places.size >= 4, "places $places")
    }

    /** Spec `slideshow-display`, "Gap at the start of a pass" › Long interval. */
    @Test
    fun `With 2 and 3 photos the last one does not come first`() {
        for (n in 2..3) {
            val photos = (1..n).map { photo(it) }
            for (seed in 1L..20L) {
                val gap = shortestGap(shownIds(photos, passes = 20, seed = seed, minGap = 1))
                assertTrue(gap >= 2, "n $n, seed $seed: gap $gap")
            }
        }
    }

    /** Spec `slideshow-display`, "Gap at the start of a pass" › Every photo once per pass. */
    @Test
    fun `Every photo comes once in each pass with a gap`() {
        val photos = (1..156).map { photo(it) }
        val all = photos.map { it.id }.toSet()
        shownIds(photos, passes = 6, seed = 3, minGap = 60).chunked(156).forEachIndexed { i, pass ->
            assertEquals(156, pass.size, "pass ${i + 1}")
            assertEquals(all, pass.toSet(), "pass ${i + 1}")
        }
    }

    /** Spec `slideshow-display`, "Next photo after the photo on screen left the order". */
    @Test
    fun `Upcoming starts with the next photo after the one on screen was hidden`() {
        for (order in Order.entries) {
            for (seed in 1..10) {
                val p = Playlist(Random(seed))
                p.update(ten, order)
                repeat(3) { p.next() }
                val onScreen = p.current!!
                assertTrue(p.update(ten - onScreen, order))
                val upcoming = p.upcoming(10)
                if (order == Order.CHRONOLOGICAL) {
                    assertEquals(9, upcoming.size, "every photo of the pass once")
                    assertEquals((ten - onScreen).toSet(), upcoming.toSet())
                } else {
                    assertEquals(6, upcoming.size, "the rest of the pass, $seed")
                }
                assertEquals(upcoming, upcoming.indices.map { p.next() }, "$order, seed $seed")
            }
        }
    }

    /** Spec `slideshow-display`, "New pass after the last photo left the order" › Last photo of a shuffle pass deleted. */
    @Test
    fun `Deleting the last photo of a shuffle pass starts a new pass`() {
        var reordered = false
        for (seed in 1..20) {
            val p = Playlist(Random(seed)) { 60 }
            p.update(ten, Order.SHUFFLE)
            val first = listOf(p.current!!) + (1..9).map { p.next()!! }
            assertTrue(p.update(ten - first.last(), Order.SHUFFLE))
            assertEquals(2, p.passNumber, "seed $seed")
            assertEquals(1, p.position, "seed $seed")
            val second = (1..9).map { p.next()!! }
            assertEquals((ten - first.last()).toSet(), second.toSet(), "seed $seed")
            assertEquals(2, p.passNumber, "seed $seed")
            if (second != first.dropLast(1)) reordered = true
            // The gap at the start of a pass: capped at half the 9 photos left, so 4 slides.
            assertTrue(shortestGap((first + second).map { it.id }) >= 4, "seed $seed")
        }
        assertTrue(reordered, "a new random order, not the old pass again")
    }

    /** Spec `slideshow-display`, "New pass after the last photo left the order" › Last photo of a chronological pass hidden. */
    @Test
    fun `Hiding the newest photo with chronological starts a new pass`() {
        val p = Playlist()
        p.update(ten, Order.CHRONOLOGICAL)
        repeat(9) { p.next() }
        assertEquals(ten[9], p.current)
        assertTrue(p.update(ten - ten[9], Order.CHRONOLOGICAL))
        assertEquals(2, p.passNumber)
        assertEquals(ten[0], p.next())
        assertEquals(2, p.passNumber)
    }

    /** Spec `slideshow-display`, "New pass after the last photo left the order" › New photo in the same update. */
    @Test
    fun `A new photo in the same update comes before the new pass`() {
        for (seed in 1..10) {
            val p = Playlist(Random(seed))
            p.update(ten, Order.SHUFFLE)
            repeat(9) { p.next() }
            val added = photo(11)
            assertTrue(p.update(ten - p.current!! + added, Order.SHUFFLE))
            assertEquals(added, p.next(), "seed $seed")
            assertEquals(1, p.passNumber, "still the first pass, seed $seed")
            p.next()
            assertEquals(2, p.passNumber, "seed $seed")
        }
    }
}
