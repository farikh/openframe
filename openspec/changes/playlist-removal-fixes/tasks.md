# Tasks

The whole change goes into one implementation pull request, titled `fix: …`. It touches only `:core`: no contract,
no `:android`, no web UI. Check the places named here against `main` before editing.

## 1. Upcoming photos after the photo on screen left

- [x] 1.1 In `core/.../slideshow/Playlist.kt`, let `upcoming(n)` start at `pos` and return up to `pass.size` photos
  while `advanced` (design decision 1). Verify: `PlaylistTest` gets "Upcoming starts with the next photo after the one
  on screen was hidden" for `shuffle` and `chronological` (the first upcoming photo is the one the next `next()`
  returns, and with `chronological` the list holds every photo of the pass once); `SlideshowControllerTest` gets
  "Hiding the photo on screen keeps the next photo rendered ahead" (the next photo of the order is in the window
  rendered ahead and comes on screen at the next tick without a `passed over` entry in the slide log).

## 2. New pass after the last photo left

- [x] 2.1 In `Playlist.update`, begin a new pass with `newPass()` when the photo on screen left with `shuffle` and
  `pos` is past the end of a non-empty pass, and count a new pass with `chronological` when no photo comes after it by
  date (design decision 2). Verify: `PlaylistTest` gets "Deleting the last photo of a shuffle pass starts a new pass"
  (10 photos, several seeds: the pass number counts up, the next 9 photos are each photo once, the order differs from
  the old pass for some seed, and no photo from the end of the old pass comes within the gap), "Hiding the newest photo
  with chronological starts a new pass" (pass number counts up, the oldest comes next), and "A new photo in the same
  update comes before the new pass" (the new photo comes next with the same pass number, the pass after it counts up);
  `SlideshowControllerTest` gets "Deleting the last photo of a pass logs a new pass" (the slide log has the entry for
  pass 2 with one photo fewer).

## 3. Checks

- [x] 3.1 `./gradlew check` is green, and `openspec validate playlist-removal-fixes` ends with exit 0 and without
  warnings.
