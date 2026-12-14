# Proposal

## Why

With shuffle, every photo is meant to come once per pass. With about 150 photos at 30 seconds, a pass takes more than
an hour. Still, the user feels that the same photos come again much more often than that. Today the frame keeps no
record of what it showed. The app log has no entry per photo, and the render cache keeps only coarse times of use. So
nobody can say how often a photo actually came, how long it stayed, or whether photos were passed over. Without a record
of the slides we can only argue from the code and a simulation.

## What Changes

- The frame keeps a second rotating log, the slide log, beside the app log. It has its own file and its own size limit,
  so the app log keeps its entries as long as today.
- When a photo or video leaves the screen, the slide log gets one entry. The entry says how many seconds it was on
  screen, in which pass it came and at which position of how many, why it left the screen, and its path in its source.
  A photo that comes again after the display was off gets a new entry.
- When a pass begins, the slide log gets an entry with the number of the pass, the number of photos in it and the
  order.
- When the search for the next photo passes over a photo, because its display size is not rendered yet or it was on
  screen just before, the slide log gets an entry for it. Such a photo is missing from the rest of this pass.
- `GET /logs` gets an optional query parameter `log` with the values `app` (default) and `slides`. The answer has the
  same shape for both. Without the parameter the answer is the app log, as today.
- Nothing else changes: not the order of the slideshow, not the web UI, not the app log.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `slideshow-display`: new requirements "Slide log", "Passes in the slide log" and "Passed-over photos in the slide
  log".
- `kiosk-host`: new requirement "Fetching the slide log". "Diagnostics" stays as it is.

## Impact

- `core/.../log/AppLog.kt`: `RotatingFileLog` gets the file name as a parameter. The app log keeps `openframe.log`.
- `core/.../FrameCore.kt`: creates the slide log (`slides.log` in the same folder, 2 × 512 KB) and hands it to the
  slideshow and to the server.
- `core/.../slideshow/Playlist.kt`: counts the passes and tells the position of the current photo in its pass.
- `core/.../slideshow/SlideshowController.kt`: notes when a photo comes on screen, writes the entry when it leaves,
  and writes the entries for a new pass and for photos passed over.
- `api/openapi.yaml`, the server's log route and the Kotlin DTOs: the parameter `log` of `getLogs`. `npm run gen:api`
  updates the web UI's types. The web UI does not use the parameter.
- Tests: `PlaylistTest`, `SlideshowControllerTest`, a test of the log route against the contract, `AppLogTest`.
- Privacy: the slide log holds the paths of the photos, as the app log already does for skipped files. Only a paired
  client can fetch it. Nothing leaves the frame by itself.
- Storage: at most about 1 MB more on the device. At 30 seconds per photo and 15 hours a day the slide log covers
  about five days.
