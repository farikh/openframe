# Design

## Context

`Playlist` holds the order of the slideshow. With `shuffle`, `rebuild` shuffles all visible photos (first library,
change of order), and `newPass` shuffles the pass again after its last photo. The only rule at the boundary today:
if the last photo would come first, it swaps with a random other one. `SlideshowController` creates the playlist and
reads the settings as a `StateFlow` (`settings.value.intervalSeconds`, 5 to 86,400 seconds). Looking ahead with
`mark`/`next`/`reset` can call `newPass` and then go back; the real `newPass` shuffles again.

## Goals / Non-Goals

**Goals:**

- No photo comes again across a pass boundary sooner than the minimum gap.
- Every visible photo still comes exactly once per pass, and the new pass is otherwise as random as today.
- No new setting, nothing stored, no change to the API.

**Non-Goals:**

- A gap after a start of the app or a change of order. Then there is no previous pass (the order is not stored), and
  the first pass is shuffled freely, as today.
- A setting for the gap in the web UI. It can come later if 30 minutes does not suit.
- Weighting photos (newer, less often shown) or a history across more than one pass.

## Decisions

### 1. The gap is counted in slides and comes from the interval

A photo at position `i` (from 0) of a pass of `n` photos that comes at position `j` of the next pass has `n - i + j`
slides between its two appearances (counting the second one). The gap `G` is:

```
G = max(2, min(ceil(1800 / intervalSeconds), n / 2))   (n / 2 rounded down)
```

- 30 minutes as the target, because the slide log showed the short gaps (4.5 to 30 minutes) as the ones the user
  notices, while the median was 70 minutes. At 30 seconds that is 60 slides, so only the last 59 photos of a 156-photo
  pass are bound at all.
- Slides, not time, because the slideshow advances by slides: a video or a step from a client changes the time per
  slide, but the order is decided in slides. With videos the gap in time only gets longer.
- At most half the pass: if `G` came close to `n`, the photos from the end of a pass would always go to the end of the
  next, and the order would hardly change from pass to pass. With half, the second half of the next pass still mixes
  freely. A library of 10 photos gets `G = 5`.
- At least 2: the same as today's rule that the last photo of a pass does not come first in the next. For 2 or 3
  photos this wins over the cap. A pass of one photo stays as it is.

Alternative: a fixed number of slides. Rejected: at an interval of an hour 60 slides would be 60 hours.

Alternative: the gap in time, checked when a photo is shown. Rejected: it would decide outside the order and could pass
over photos, which `show` already does for other reasons and which the slide log reports as `passed over`.

### 2. Placing the bound photos by random insertion

In `newPass`, a photo from position `i` of the old pass needs `j >= G - (n - i)` in the new one. Photos with
`i <= n - G` are free. The new pass is built in two steps:

1. Shuffle the free photos into a list.
2. Take the bound photos in random order and insert each at a random index from its own minimum `G - (n - i)` up to the
   current end of the list.

An insertion only moves photos behind it one place back, so every photo inserted before keeps its minimum. The list is
always long enough: before the first insertion it has `n - G + 1` photos and the largest minimum is `G - 1`, which fits
because `2G <= n + 2` (from `G <= n / 2`, or `G = 2` for 2 or 3 photos). The result is a permutation of the pass, so every photo comes once. The free photos are as random
as today; a bound photo is uniform over the positions it may take at the moment it is inserted.

Alternative: shuffle and repeat until the gap holds. Rejected: with 59 bound photos almost no shuffle passes, and the
time would not be bounded.

Alternative: shuffle and then move each violating photo back. Rejected: moving one breaks the minimum of others and
needs a loop of its own; the insertion is simpler to reason about.

### 3. The playlist asks the controller for the gap target

`Playlist` gets a function for the target in slides, `minGap: () -> Int` with the default `{ 2 }`, and reads it in
`newPass`; the cap by the size of the pass is the playlist's own rule. `SlideshowController` passes
`{ gapSlides(settings.value.intervalSeconds) }`, with `gapSlides` the rounded-up division in the companion. So a change
of the interval applies from the next pass on, without a new command. The old pass for the positions `i` is the pass
as it is when it ends, with photos added and removed during the pass.

### 4. What stays as it is

`rebuild`, `previous` across the start of a pass (it goes back to the stored previous pass), photos added in a pass,
`mark`/`reset` and `upcoming` do not change. `upcoming` still stops at the end of a pass with `shuffle`, so the prefetch
never looks into a pass that is not shuffled yet.

## Risks / Trade-offs

- [The new pass is less random at its start] → Only the photos from the last `G - 1` places of the old pass are bound,
  and only away from the start. The first slides of a new pass come from the first part of the old pass, which is the
  point.
- [A photo from the end of a pass tends to come later in the next one, and could stay in the late part over several
  passes] → Its range of positions is at least half the pass, and photos from the first half of a pass mix freely, so a
  photo leaves the bound part as soon as it lands early. No photo comes less than once per pass.
- [Steps from a client shorten the gap in time] → Accepted; the gap is about the order, and a person who steps does so
  on purpose.
- [Start of the app] → No gap to the photos before the start. Storing the order is a larger change for a rare event.

## Migration Plan

Nothing to migrate. The order is not stored; the first new pass after the update follows the new rule.
