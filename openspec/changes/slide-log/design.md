# Design

## Context

`AppLog` keeps the latest entries in memory and writes them to `RotatingFileLog` (`openframe.log` and
`openframe.log.1`, 512 KB each, in `state/logs`). `GET /api/v1/logs` (`DiagnosticsRoutes`) returns its latest entries.
On a frame that has been running for a while, the two files cover about four weeks.

`SlideshowController` handles everything that changes the photo on screen in one command loop: `Step` (from the
timer, a gesture or a client, with `manual`), `Tick`, `Rest` (display off and on), `Library` (photos added or gone),
`Undecodable`, the reports of a video, and the renderings on demand. `emit` puts a photo on screen. `refreshShown`
replaces only the file of the photo on screen (another part, fill mode, orientation). `Playlist` holds the pass and the
position. `show` searches the order for the next photo with a rendered display size and moves the position past every
photo it does not take.

## Goals / Non-Goals

**Goals:**

- One entry per appearance of a photo, with enough data to compute the gap between two appearances of the same photo
  and to tell normal reshuffling from photos passed over.
- The app log keeps what it keeps today.
- No change to the order or the timing of the slideshow.

**Non-Goals:**

- A view of the slide log in the web UI. It can come later from the same API.
- Statistics on the frame (counts, gaps). Whoever reads the log computes them.
- A minimum gap between two appearances of a photo. That is a possible later change, which this log is meant to
  inform.

## Decisions

### 1. A file of its own, not the app log

At 30 seconds and 15 hours a day the frame shows about 1800 slides a day. In the app log that would be about 170 KB
a day, against about 35 KB of all other entries today. The two files would then cover about six days instead of four
weeks, and crash reports and sync errors would be gone sooner.

So the slide log is a second `AppLog` with its own `RotatingFileLog`, file `slides.log` and `slides.log.1` in the same
folder, 512 KB each. An entry is about 100 bytes, so the files hold about 10,000 entries, about five days. The slide
log has no sinks (no Logcat: 1800 lines a day would push the system log's other lines out) and the usual small memory
buffer.

Alternative: the app log with larger files. Rejected because `RotatingFileLog.read` reads both files for every request
and because a single log of mixed kinds is harder to read.

Alternative: a JSON file per pass. Rejected: one line per event can be appended cheaply, survives a crash in the middle
of a pass, and reuses the existing rotation, escaping and API.

### 2. The entry is written when the photo leaves the screen

Only then is the time on screen known. The controller keeps the current appearance: the entry, the monotonic time it
came on screen, its pass, its position and the size of the pass at that moment. Each `emit` of a photo ends the
appearance before it and begins a new one. `refreshShown` does not touch it, so another part of the same photo
continues the appearance. `Rest(true)` ends it with the reason `display off`. When the display comes on, the photo on
screen begins a new appearance. A video that starts over because it is the only photo is a new appearance.

The reasons are a closed list: `timer` (a tick, also the end of a video), `step` (a gesture or a client, `manual`),
`display off`, `removed` (the photo left the library, also when the library becomes empty) and `failed` (not
decodable, video failed or did not start, video watchdog). The controller has no end of its own; it ends with the
process. So an appearance cut short by a crash, a kill or an update of the app has no entry, and the next start shows
that through the app log's entry about the previous run.

The time on screen is measured with `Clock.monotonicMillis` and written in whole seconds, rounded. The entry's
timestamp is the time it is written, so the start is the timestamp minus the seconds.

### 3. Format of the entries

All entries use the tag `slides` and the level INFO. The path comes last, because it may contain commas and colons:

```
shown 30 s, timer, pass 3, 17 of 120: Holiday/IMG_0042.jpg
pass 4 begins: 120 photos, shuffle
passed over, not rendered, pass 4, 3 of 120: Holiday/IMG_0007.jpg
passed over, shown shortly before, pass 4, 4 of 120: Holiday/IMG_0011.jpg
```

The path is the photo's path in its source, as in the index. When the visible photos come from more than one source,
the source id comes before the path (`s1a2b3c4d/Holiday/IMG_0042.jpg`); with one source it is left out, as the log is
meant to be read. The controller decides this from the visible photos when it writes the entry.

### 4. Passes are counted by `Playlist`

`Playlist` gets a pass counter. `rebuild` (first library, change of order) and `newPass` each increase it, and the
controller asks for the number, the position (1-based) and the size of the pass when a photo comes on screen. The
"pass begins" entry is written when the controller sees the counter change, that is, at the first photo shown from the
new pass. A pass in which nothing is shown, which does not happen with a non-empty library, has no entry.

Photos added in the middle of a pass go into the current pass (as today) and raise its size. The position written is
the one at the moment the photo came on screen.

### 5. Passed-over photos

In `show`, a photo the search moves past is passed over only if the search then shows a later photo. If the search
renders on demand instead and later comes back to the start, nothing was passed over yet. So `show` collects the
photos it moved past and writes their entries only when `emit` succeeds for a later one. The reason is `not rendered`
when `images.ready` returned nothing, and `shown shortly before` when the photo was not eligible because it is in
`recent`. The photo on screen, which a step skips on purpose, is not written.

### 6. API

`GET /api/v1/logs` gets the query parameter `log`, an enum `app` | `slides`, default `app`. An unknown value answers
400 like an invalid `limit`. The answer keeps the schema `LogList`. `DiagnosticsRoutes` gets both logs. The contract
test and `RouteAccessTest` see the same endpoint with the same security.

## Risks / Trade-offs

- [The slide log holds the paths of the photos] → Only paired clients can fetch it, as with the app log, which already
  names skipped files. Nothing is sent anywhere by itself. When a photo is deleted, its old entries stay until the log
  rotates, about five days.
- [One write every 30 seconds wears the flash] → About 170 KB a day; the render cache writes far more.
- [Writing fails] → `AppLog` never throws and keeps the entries in memory, as for the app log.
- [An entry about passed-over photos is not proof of a bug] → Passing over is designed behavior when the rendering is
  late. The log shows how often it happens, which is the point.

## Migration Plan

Nothing to migrate. An older build ignores `slides.log`. After a downgrade the file stays until the app's data is
cleared; it is at most 1 MB.
