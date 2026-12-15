# Proposal

## Why

With `shuffle`, every photo comes once per pass, and each new pass is shuffled anew. The only rule at the boundary is
that the last photo of a pass does not come first in the next one. So a photo from the end of one pass can come again
within minutes at the start of the next. The slide log (change `slide-log`) measured this on a frame with 156 photos at
30 seconds: the median gap between two appearances of a photo was 70 minutes, but 28 of 216 gaps were under 30
minutes, all across a pass boundary, the shortest 4.5 minutes. The user notices those and feels that the photos repeat
too often.

## What Changes

- When `shuffle` begins a new pass, a photo from the end of the previous pass is placed so that at least a minimum
  number of slides lies between its two appearances. Photos from earlier in the previous pass are shuffled freely, as
  today.
- The minimum gap is 30 minutes of slides at the configured interval (60 slides at 30 seconds), but at most half the
  pass, so that a small library still gets a random order. It is never less than 2 slides, which keeps today's rule
  that no photo comes twice in a row.
- Every visible photo still comes exactly once per pass. `chronological` does not change.
- No new setting and no change to the API or the web UI. The gap follows the interval by itself.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `slideshow-display`: new requirement "Gap at the start of a pass". "Order" stays as it is.

## Impact

- `core/.../slideshow/Playlist.kt`: `newPass` places the photos from the end of the previous pass according to the
  minimum gap; the playlist gets the gap in slides from the controller.
- `core/.../slideshow/SlideshowController.kt`: computes the gap from `intervalSeconds` and hands it to the playlist when
  the settings change.
- Tests: `PlaylistTest` (gap kept over many seeded passes, small libraries, every photo once per pass),
  `SlideshowControllerTest` (gap follows the interval).
- The slide log shows the effect: after the change no gap across a pass boundary is shorter than the minimum.
- No change to storage, contract, Android or the web UI.
