# Tasks

The whole change goes into one implementation pull request, titled `feat: …`. It touches only `:core`: no contract,
no `:android`, no web UI. Check the places named here against `main` before editing.

## 1. The gap in the playlist

- [ ] 1.1 In `core/.../slideshow/Playlist.kt`, add the constructor parameter `minGap: () -> Int` (default `{ 2 }`) and
  build the new pass in `newPass` as in design decision 2: `G = max(2, min(minGap(), n / 2))`, free photos shuffled,
  bound photos inserted at random from their minimum `G - (n - i)`; a pass of one photo stays as it is. The old swap of
  the first photo goes, as `G >= 2` covers it. Verify: `PlaylistTest` gets "Across a pass boundary no photo comes back
  within the gap" (156 photos, target 60, 200 seeded passes, checks `n - i + j >= 60` for every photo),
  "The gap is at most half the pass" (10 photos, target 60, gap 5 and the bound photos not always at the same
  positions over many seeds), "With 2 and 3 photos the last one does not come first", and "Every photo comes once in
  each pass with a gap" (156 photos, several passes); the existing `PlaylistTest` tests stay green.

## 2. The gap from the interval

- [ ] 2.1 In `core/.../slideshow/SlideshowController.kt`, add `gapSlides(intervalSeconds)` (30 minutes in slides,
  rounded up) to the companion and create the playlist with `minGap = { gapSlides(settings.value.intervalSeconds) }`.
  Verify: `SlideshowControllerTest` gets "gapSlides covers 30 minutes" (5 s → 360, 30 s → 60, 45 s → 40, 3600 s → 1)
  and "The pass after the first keeps the gap at the configured interval" (a library of 8 photos at 30 seconds, the
  last photo of pass 1 does not come within the first 3 of pass 2 over several seeds); `:core:test` is green.

## 3. Checks

- [ ] 3.1 `./gradlew check` is green, and `openspec validate shuffle-min-gap` ends with exit 0 and without warnings.
- [ ] 3.2 Device row in the private device checklist: on the frame with the large library, read `GET /logs?log=slides`
  after two pass boundaries and check that no photo comes again across a boundary within 60 slides (at 30 seconds),
  and that every pass still has as many `shown` entries as photos.
