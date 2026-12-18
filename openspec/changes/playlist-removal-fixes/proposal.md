# Proposal

## Why

A code review of `main` found two errors in the order of the slideshow when the photo on screen leaves it. Both were
found by reading the code; the tests do not cover these cases.

1. When the photo on screen is hidden (an album hidden, a source switched off), it stays on screen until the next
   change, and the order already points to the photo after it. Until that change, the list of upcoming photos starts
   one photo too late: it leaves out the photo that comes next. The frame renders the wrong photo ahead and drops a
   rendering of the real next one that was already waiting. At the next change that photo is then not ready, so the
   frame shows a later one first and passes over it (the slide log shows it as "not rendered").
2. With `shuffle`, when the photo on screen is the last of its pass and is deleted or hidden, the order goes back to
   the first photo of the same pass. The whole pass then comes again in the same order, without a new shuffle and
   without the gap at the start of a pass (change `shuffle-min-gap`), and the slide log counts no new pass. With
   `chronological` the order already starts again at the first photo, but the slide log counts no new pass either.

## What Changes

- While the photo on screen has left the order, the upcoming photos start with the one that comes next, so the frame
  renders the right photo ahead and keeps a rendering that is waiting for it.
- When the photo on screen was the last of its pass and leaves the order, a new pass begins, as after the last photo
  of a pass at a normal change: with `shuffle` a new random order with the gap at the start of a pass, and in both
  orders the slide log counts the new pass.
- New photos that come in the same library update still go into the current pass, as today; a new pass begins only
  when nothing of the current pass is left to show.
- No new setting and no change to the API, the contract, Android or the web UI.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `slideshow-display`: two new requirements, "Next photo after the photo on screen left the order" and "New pass
  after the last photo left the order". "Apply changes without restart" stays as it is.

## Impact

- `core/.../slideshow/Playlist.kt`: `upcoming` starts at the photo the order points to after the photo on screen left
  it; `update` begins a new pass when the photo on screen was the last of its pass and left it.
- Tests: `PlaylistTest` (both cases, both orders, new photos in the same update) and `SlideshowControllerTest` (the
  photo rendered ahead after hiding the photo on screen; the pass number in the slide log after removing the last
  photo of a pass).
- No change to storage, contract, Android or the web UI.
