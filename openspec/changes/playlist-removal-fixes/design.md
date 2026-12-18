# Design

## Context

`Playlist` holds the order of the slideshow: the current pass, the position `pos` in it and the flag `advanced`.
`update` takes over a new library. When the photo on screen has left it, `update` removes the photo from the pass,
leaves `pos` on the photo after it and sets `advanced`, so the next `next()` returns `current` instead of moving on.
`SlideshowController.onLibrary` then switches at once if the photo was deleted. If it was only hidden, it stays on
screen until the next change and `prefetchUpcoming` renders ahead from `upcoming(10)`; the same happens on a change of
presentation and when the display comes on. The slide log writes "pass N begins" when `passNumber` is higher than the
last pass it logged (`notePass`).

Today:

- `upcoming` always starts at `pos + 1`. With `advanced`, `pos` is already the next photo, so the list leaves it out.
  `images.ahead` then gets a window without it and drops its waiting rendering (spec "Bounded rendering ahead").
- With `shuffle`, `update` removes the photo and sets `pos = 0` when `pos` falls off the end. With `chronological`,
  `rebuild` looks for the first photo after the one that left and takes 0 when there is none. Neither counts a pass.

## Goals / Non-Goals

**Goals:**

- The photos rendered ahead always begin with the photo the next change shows.
- Leaving the order at the end of a pass starts a new pass in both orders, as a normal change after the last photo
  does: a new shuffle with the gap at the start of a pass, and a new pass in the slide log.

**Non-Goals:**

- `reset(mark)` when the marked photo has left the order. The controller drops its marks on every library update
  (`demandMarks`, `demandStart`), and `show` takes and resets its mark within one command, so the playlist cannot change
  in between. It stays as it is.
- Any change to what the controller does when the photo on screen leaves the order (switch at once when deleted, at the
  next change when hidden).

## Decisions

### 1. `upcoming` starts at `pos` while `advanced`

With `advanced` the photo on screen is no longer in the pass, so every photo of the pass is still to come:
`upcoming(n)` starts at `pos` and may return up to `pass.size` photos instead of `pass.size - 1`. Otherwise nothing
changes: with `chronological` it wraps to the start of the pass, with `shuffle` it stops at the end of the pass,
because the next pass is not shuffled yet.

Alternative: clear `advanced` and move `pos` back. Rejected: `pos` would then point to a photo that is no longer in
the pass, which `current`, `position` and the slide log read.

### 2. A new pass when the photo on screen leaves the order at the end of its pass

In `update` with `shuffle`, after removing the photos that left and inserting the new ones: if the photo on screen left
and `pos` is past the end of a non-empty pass, call `newPass()` instead of `pos = 0`. `newPass` counts the pass,
keeps the old pass as `previousPass` (so a swipe back from the first photo goes to the end of the old pass, as
today) and shuffles it with the gap at the start of a pass.

The gap is measured from the old pass without the photo that left. The photos at its end were shown one slide earlier
than their index says, so the gap in slides is one more than `shuffledWithGap` counts: it can only be longer, never
shorter.

New photos of the same update are inserted first. With `pos` past the end they go to the end of the pass, so `pos`
points to the first of them and no new pass begins: they still come in the current pass, as the requirement "Apply
changes without restart" wants for new photos, and the new pass begins after them at a normal change.

With `chronological`, `rebuild` finds the photo after the one that left by date. When there is none and the pass is
not empty, `update` counts a new pass (`passNumber++`) and the order starts at the oldest photo, as today.

Alternative: leave `pos = 0` and only count the pass. Rejected: with `shuffle` the old order would come again, which is
the error itself.

## Risks / Trade-offs

- [The slide log has a new pass entry with one photo fewer than the pass before] → That is the real size of the new
  pass; the analysis of the gaps reads passes by their entries, not by a fixed size.
- [A photo hidden and shown again within one pass changes nothing here] → It goes into the current pass as a new photo
  after the one on screen, as today.
