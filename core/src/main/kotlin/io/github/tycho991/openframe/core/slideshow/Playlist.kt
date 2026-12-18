package io.github.tycho991.openframe.core.slideshow

import io.github.tycho991.openframe.core.library.Library.Companion.DATE_ORDER
import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.settings.Order
import kotlin.random.Random

/**
 * Order of the slideshow. With `shuffle` every visible photo appears
 * once per pass before any repeats. With `chronological`
 * ascending by capture date. After the last photo a new pass begins.
 *
 * [minGap] is the target for the gap in slides between two appearances of a photo across the boundary of two passes
 * with `shuffle` (spec `slideshow-display`, "Gap at the start of a pass"). It is read at each new pass; the playlist
 * caps it at half the pass and keeps it at 2 or more.
 */
class Playlist(
    private val random: Random = Random.Default,
    private val minGap: () -> Int = { 2 },
) {
    private var order = Order.SHUFFLE
    private var photos: Map<String, PhotoEntry> = emptyMap()

    /** IDs of the current pass. */
    private var pass: MutableList<String> = mutableListOf()
    private var previousPass: List<String> = emptyList()
    private var pos = 0

    /** The current photo has dropped out and [pos] already points to the next one. */
    private var advanced = false

    val current: PhotoEntry? get() = pass.getOrNull(pos)?.let(photos::get)

    val size: Int get() = pass.size

    /**
     * The number of the current pass, counted from 1; 0 before the first. The first library, a change of order and every
     * new pass after the last photo count one up (spec `slideshow-display`, "Passes in the slide log").
     */
    var passNumber = 0
        private set

    /** The position of the current photo in its pass, counted from 1. */
    val position: Int get() = pos + 1

    /** The order of the current pass. */
    val currentOrder: Order get() = order

    /**
     * Takes over the visible photos ([visible], by capture date) and the
     * order. Returns `true` if the current photo has dropped out.
     */
    fun update(
        visible: List<PhotoEntry>,
        order: Order,
    ): Boolean {
        val before = pass.getOrNull(pos)
        val beforeEntry = before?.let(photos::get)
        photos = visible.associateBy { it.id }
        if (order != this.order || pass.isEmpty()) {
            this.order = order
            rebuild(keep = before, keepEntry = beforeEntry)
            passNumber++
            return (before != null && before !in photos).also { if (it) advanced = true }
        }
        when (order) {
            Order.CHRONOLOGICAL -> {
                // The photo on screen was the newest and left: the order starts over, a new pass (spec
                // `slideshow-display`, "New pass after the last photo left the order").
                if (rebuild(keep = before, keepEntry = beforeEntry)) passNumber++
            }

            Order.SHUFFLE -> {
                val removedBeforePos = pass.take(pos).count { it !in photos }
                pass.retainAll { it in photos }
                pos -= removedBeforePos
                val known = pass.toHashSet()
                // New photos go to random positions after the current one so that they still appear in this pass.
                for (id in visible.map { it.id }.filter { it !in known }) {
                    val from = (pos + 1).coerceAtMost(pass.size)
                    pass.add(from + random.nextInt(pass.size - from + 1), id)
                }
                previousPass = previousPass.filter { it in photos }
                // The photo on screen was the last of its pass and left, and no new photo came after it: nothing of
                // this pass is left, so a new one begins, shuffled with the gap as after the last photo (design
                // decision 2 of `playlist-removal-fixes`). Starting this pass over would show it in the same order.
                if (pos >= pass.size && pass.isNotEmpty() && before != null && before !in photos) newPass()
            }
        }
        if (pos >= pass.size) pos = 0
        return (before != null && before !in photos).also { if (it) advanced = true }
    }

    /** Moves to the next photo and begins a new pass after the last one. */
    fun next(): PhotoEntry? {
        if (pass.isEmpty()) return null
        if (advanced) {
            advanced = false
            return current
        }
        pos++
        if (pos >= pass.size) newPass()
        return current
    }

    /** Moves to the previous photo, also across the start of the pass. */
    fun previous(): PhotoEntry? {
        if (pass.isEmpty()) return null
        advanced = false
        pos--
        if (pos < 0) {
            when {
                order == Order.CHRONOLOGICAL -> {
                    pos = pass.size - 1
                }

                previousPass.size == pass.size && previousPass.toSet() == pass.toSet() -> {
                    previousPass = pass.toList().also { pass = previousPass.toMutableList() }
                    pos = pass.size - 1
                    passNumber = (passNumber - 1).coerceAtLeast(1)
                }

                else -> {
                    pos = 0
                }
            }
        }
        return current
    }

    /** The position in the order, to go back to with [reset] after looking ahead with [next] or [previous]. */
    class Mark internal constructor(
        internal val pass: List<String>,
        internal val previousPass: List<String>,
        internal val pos: Int,
        internal val advanced: Boolean,
        internal val passNumber: Int,
    )

    fun mark(): Mark = Mark(pass.toList(), previousPass, pos, advanced, passNumber)

    /**
     * Goes back to [mark], also to the pass it was in: looking ahead across the end of a pass must not shuffle away the
     * photos of this pass that have not been shown yet. Photos that left the order since are dropped.
     */
    fun reset(mark: Mark) {
        val id = mark.pass.getOrNull(mark.pos)
        passNumber = mark.passNumber
        pass = mark.pass.filter { it in photos }.toMutableList()
        previousPass = mark.previousPass.filter { it in photos }
        val found = id?.let { pass.indexOf(it) }?.takeIf { it >= 0 }
        // The marked photo left the order: as in [update], the position points to the one after it already.
        pos = found ?: mark.pass
            .take(mark.pos)
            .count { it in photos }
            .coerceAtMost((pass.size - 1).coerceAtLeast(0))
        advanced = if (found == null) pass.isNotEmpty() else mark.advanced
        if (pass.size < photos.size) {
            // A photo that came meanwhile goes after the current one, as in [update].
            val known = pass.toHashSet()
            photos.keys.filter { it !in known }.forEach { pass.add((pos + 1).coerceAtMost(pass.size), it) }
        }
    }

    /** Jumps to the photo [id] if it is in the current pass. */
    fun moveTo(id: String): PhotoEntry? {
        val i = pass.indexOf(id)
        if (i < 0) return null
        pos = i
        advanced = false
        return current
    }

    /** The next [n] photos after the current one, without moving. */
    fun upcoming(n: Int): List<PhotoEntry> {
        if (pass.isEmpty()) return emptyList()
        val result = ArrayList<PhotoEntry>(n)
        // The photo on screen left the order: [pos] already points to the one that comes next, and every photo of the
        // pass is still to come (spec `slideshow-display`, "Next photo after the photo on screen left the order").
        var i = if (advanced) pos else pos + 1
        while (result.size < minOf(n, if (advanced) pass.size else pass.size - 1)) {
            if (i >= pass.size) {
                // In the new pass the order is still open with shuffle.
                if (order == Order.SHUFFLE) break
                i = 0
            }
            photos[pass[i]]?.let(result::add)
            i++
        }
        return result
    }

    /**
     * Builds the pass anew and keeps the position at [keep], or after [keepEntry] in the sort order if it left. Returns
     * `true` if it left and no photo comes after it, so the order starts over at the first photo.
     */
    private fun rebuild(
        keep: String?,
        keepEntry: PhotoEntry?,
    ): Boolean {
        val ids = photos.keys.toList()
        pass =
            when (order) {
                Order.CHRONOLOGICAL -> photos.values.sortedWith(DATE_ORDER).map { it.id }
                Order.SHUFFLE -> ids.shuffled(random)
            }.toMutableList()
        previousPass = emptyList()
        val kept = keep?.let { pass.indexOf(it) }?.takeIf { it >= 0 }
        // Dropped out: continue with the photo that comes after it in the sort order.
        val after =
            if (kept == null) keepEntry?.let { gone -> pass.indexOfFirst { DATE_ORDER.compare(photos.getValue(it), gone) > 0 } } else null
        pos = kept ?: after?.takeIf { it >= 0 } ?: 0
        if (order == Order.SHUFFLE && keep != null && keep in photos) {
            // The current photo is at the start so that the pass is complete from here on.
            pass.remove(keep)
            pass.add(0, keep)
            pos = 0
        }
        return after == -1 && pass.isNotEmpty()
    }

    private fun newPass() {
        passNumber++
        previousPass = pass.toList()
        if (order == Order.SHUFFLE) pass = shuffledWithGap(pass)
        pos = 0
    }

    /**
     * A new random order of [old] in which no photo comes back within the gap (design decision 2 of `shuffle-min-gap`).
     * The photo at index `i` of [old], `n` photos long, has `n - i + j` slides to its next appearance at index `j`, so it
     * needs `j >= gap - (n - i)`. The free photos are shuffled, then the bound ones are inserted in random order, each at
     * a random index from its minimum on. An insertion only moves the photos behind it back, so none falls below its
     * minimum, and with `gap <= n / 2` (or 2 for 2 or 3 photos) the list is always long enough.
     */
    private fun shuffledWithGap(old: List<String>): MutableList<String> {
        val n = old.size
        if (n < 2) return old.toMutableList()
        val gap = maxOf(2, minOf(minGap(), n / 2))
        val firstBound = n - gap + 1
        val next = old.subList(0, firstBound).shuffled(random).toMutableList()
        for (i in (firstBound until n).shuffled(random)) {
            val min = gap - (n - i)
            next.add(min + random.nextInt(next.size - min + 1), old[i])
        }
        return next
    }
}
