# Tasks

The whole change goes into one implementation pull request, titled `feat: …`. It touches `:core`, the contract and the
web UI's generated types; no `:android` and no web UI screens. Check the places named here against `main` before
editing.

## 1. A second rotating log

- [ ] 1.1 In `core/.../log/AppLog.kt`, give `RotatingFileLog` a `name` parameter (default `openframe.log`); the old
  file is `"$name.1"`. Verify: `RotatingFileLogTest` gets "A log with another name rotates on its own" (two logs in
  one folder, each rotates at its limit and reads only its own lines) and is green.
- [ ] 1.2 In `FrameCore.kt`, create the slide log as a second `AppLog` with `RotatingFileLog(dir, "slides.log")`,
  512 KB, no sinks (design decision 1), and make it available to the slideshow and the server. Verify:
  `:core:compileKotlin` is green and `FrameCoreTest` still passes.

## 2. Passes and positions

- [ ] 2.1 In `core/.../slideshow/Playlist.kt`, add a pass counter that `rebuild` and `newPass` increase, and expose
  the pass number, the 1-based position of the current photo and the size of the pass (design decision 4). Verify:
  `PlaylistTest` gets "Passes are counted from 1 and a change of order starts a new one" and "The position counts from
  1 and a photo added in the pass raises its size", both green.

## 3. Entries from the slideshow

- [ ] 3.1 In `SlideshowController`, keep the current appearance (entry, monotonic start, pass, position, size) and
  write `shown N s, <reason>, pass P, I of S: <path>` when it ends, with the reasons `timer`, `step`, `display off`,
  `removed`, `failed` and `stopped` (design decisions 2 and 3). `refreshShown` does not end an appearance; `Rest(true)`
  does; waking begins a new one. Verify: in `SlideshowControllerTest`, new tests "The slide log has an entry with the
  time on screen when the timer changes the photo", "A step from a client is logged as step", "The display going off
  ends the entry and waking begins a new one", "Another part of the same photo does not end its entry" and "A deleted
  photo on screen is logged as removed" are green.
- [ ] 3.2 Write `pass P begins: S photos, <order>` at the first photo shown from a new pass. Verify:
  `SlideshowControllerTest` › "The slide log names each new pass with its size and order" is green, with a library
  of 3 photos run through two passes.
- [ ] 3.3 In `show`, collect the photos the search moves past and, once a later photo is shown, write `passed over,
  not rendered, …` or `passed over, shown shortly before, …` for each (design decision 5). Nothing is written when
  the search renders on demand and returns to its start. Verify: `SlideshowControllerTest` › "A photo without a
  display size is logged as passed over when a later one is shown" and "No passed-over entry when the search waits for
  a rendering" are green.
- [ ] 3.4 Paths: with one source the entry has the path in the source; with more than one, `<source id>/<path>`.
  Verify: a test with two sources in `SlideshowControllerTest` or `FrameCoreTest` is green.

## 4. API

- [ ] 4.1 In `api/openapi.yaml`, add the query parameter `log` (enum `app`, `slides`, default `app`) to `getLogs`
  with a description naming the slide log; keep `LogList`. Run `npm run gen:api` in `webadmin/`. Verify:
  `npm run lint` and `npm run typecheck` in `webadmin/` are green.
- [ ] 4.2 In `DiagnosticsRoutes.kt`, pick the log by the parameter; an unknown value answers 400. Verify: a test with
  `TestHttp(..., checkContract = true)` fetches both logs and gets 400 for `log=other`; `RouteAccessTest` is green.

## 5. Checks

- [ ] 5.1 `./gradlew check` is green, and `openspec validate slide-log` ends with exit 0 and without warnings.
- [ ] 5.2 Device row in the private device checklist: on a frame with this build, fetch `GET /logs?log=slides` after an
  hour and check that the entries add up to the hour, that a pass entry appears after the size of the library, and
  that the app log has no slide entries.
