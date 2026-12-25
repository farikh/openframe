package io.github.tycho991.openframe.core.devserver

import fi.iki.elonen.NanoHTTPD
import io.github.tycho991.openframe.core.FrameCore
import io.github.tycho991.openframe.core.FrameDirs
import io.github.tycho991.openframe.core.display.BrightnessScale
import io.github.tycho991.openframe.core.drive.DriveClients
import io.github.tycho991.openframe.core.drive.FakeGoogle
import io.github.tycho991.openframe.core.health.Health
import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.nextcloud.FakeClients
import io.github.tycho991.openframe.core.nextcloud.FakeLoginFlow
import io.github.tycho991.openframe.core.platform.AssetSource
import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.platform.InstallResult
import io.github.tycho991.openframe.core.platform.MediaStoreNotifier
import io.github.tycho991.openframe.core.sources.FakeRemoteFolder
import io.github.tycho991.openframe.core.sources.SourceException
import io.github.tycho991.openframe.core.testing.FakeAppInstaller
import io.github.tycho991.openframe.core.testing.FakeDisplayPower
import io.github.tycho991.openframe.core.testing.FakePlatform
import io.github.tycho991.openframe.core.testing.FakeReleaseSource
import io.github.tycho991.openframe.core.testing.FakeScreenBrightness
import io.github.tycho991.openframe.core.testing.Fixtures
import io.github.tycho991.openframe.core.testing.JvmMediaEngine
import io.github.tycho991.openframe.core.testing.VideoFiles
import io.github.tycho991.openframe.core.update.OfficialCertificate
import io.github.tycho991.openframe.core.update.UpdateErrorCode
import io.github.tycho991.openframe.core.update.UpdateException
import io.github.tycho991.openframe.core.update.Versions
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * `:core` as a test server for the web UI's Playwright tests, with a fake MediaEngine.
 * Serves the built web UI and has a control port for the tests; both listen on loopback only.
 *
 * Usage: `./gradlew :core:runTestServer --args="<port> <control-port> <webadmin/dist>"`. The control port takes only
 * GET requests with the header `x-openframe-control: 1`, e.g. `curl -H 'x-openframe-control: 1' 127.0.0.1:8091/code`.
 * The data lives in `core/build/testserver/<port>`, emptied at every start and deleted when the server ends; a second
 * server on the same port refuses to start instead of emptying it.
 */
object TestServerMain {
    /** The header every request to the control port must carry, with the value `1`. */
    const val CONTROL_HEADER = "x-openframe-control"

    /** The folder for the data of the test servers, one subfolder per port; set by the task `runTestServer`. */
    private const val DATA_DIR_PROPERTY = "openframe.testserver.dir"

    private lateinit var core: FrameCore

    /** The Nextcloud the frame talks to, with its shares: in memory, steered through the control port. */
    private var nextcloud = FakeClients()
    private var google = FakeGoogle()

    /** The display, with device administration active; steered through the control port. */
    private var displayPower = FakeDisplayPower()

    /** Android's brightness, with the permission and a light sensor; steered through the control port. */
    private var screenBrightness = FakeScreenBrightness()

    /**
     * GitHub's releases and Android's installer, in memory; steered through the control port. They outlive a restart
     * of the core, as GitHub and Android's sessions outlive the app, and are new after a reset.
     */
    private var releases = FakeReleaseSource()

    @Volatile private lateinit var installer: FakeAppInstaller

    /** Builds Android's installer at the start and at a reset; a test may put in a slower one before [start]. */
    internal var installerFactory: () -> FakeAppInstaller = { FakeAppInstaller() }

    /** The test server's time zone: no summer time, so its name is the same all year, and not CI's UTC. */
    private val DEFAULT_ZONE: ZoneId = ZoneId.of("Asia/Tokyo")

    /**
     * The clips of the sample library (task 6.3 of `video-support`), from `core/src/test/resources/video`: H.264, 2 s
     * each, the second rotated by 90° and with a place. `/sample-videos` puts them into the album [SAMPLE_ALBUM].
     */
    private val SAMPLE_VIDEOS = listOf("clip-720p.mp4", "clip-rotated.mp4")

    private const val SAMPLE_ALBUM = "videos"

    /**
     * The video codecs the test server's "device" plays: all but HEVC, so that the HEVC fixture is refused like a
     * video the frame cannot play (`unsupported_video`).
     */
    internal val PLAYABLE_CODECS = VideoFiles.CODECS - "hevc"

    /** How long `/update/answer` waits for the installation dialog, which opens only once its session is committed. */
    private const val DIALOG_WAIT_MS = 5_000L

    /** The device; it reports the version of `version.txt`, so that the web UI built from it sees no update. */
    private var platform = platformOfVersionTxt()

    private fun platformOfVersionTxt(): FakePlatform {
        val version = File("version.txt").takeIf { it.isFile }?.readText()?.trim() ?: "0.1.0"
        return FakePlatform(appVersion = version, appVersionCode = Versions.code(version))
    }

    private lateinit var dataDir: File

    /** Held as long as the server runs, see [main]. */
    private var dataLock: FileLock? = null
    private var port = 0
    private lateinit var dist: File

    /**
     * System time plus an offset that `/advance` moves, e.g. to let a pairing link expire. Its zone is [DEFAULT_ZONE],
     * not the machine's, and `/zone` changes it: the browser of the e2e tests runs in another zone, so the tests see
     * which times the web UI shows in the frame's zone.
     */
    private object TestServerClock : Clock {
        @Volatile var offset: Duration = Duration.ZERO

        @Volatile var zone: ZoneId = DEFAULT_ZONE

        override fun zone(): ZoneId = zone

        override fun now(): Instant = Instant.now() + offset

        override fun monotonicMillis(): Long = java.lang.System.nanoTime() / 1_000_000 + offset.toMillis()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toInt() ?: 8090
        val controlPort = args.getOrNull(1)?.toInt() ?: 8091
        val dist = File(args.getOrNull(2) ?: "webadmin/dist").absoluteFile
        val home = File(System.getProperty(DATA_DIR_PROPERTY) ?: "core/build/testserver").absoluteFile
        start(port, controlPort, dist, home)
        // Only after a successful start: a server that could not start leaves the folder to the next start.
        Runtime.getRuntime().addShutdownHook(Thread(::shutdown, "testserver-shutdown"))
        println(
            "openframe test server on http://127.0.0.1:$port/ " +
                "(control on 127.0.0.1:$controlPort with the header $CONTROL_HEADER: 1, data in $dataDir)",
        )
        Thread.currentThread().join()
    }

    /** Starts the frame on [port] with its data in a folder of [home], and the control port; [stop] ends both. */
    internal fun start(
        port: Int,
        controlPort: Int,
        dist: File,
        home: File,
    ): Control {
        this.port = port
        this.dist = dist
        // One folder per port, so that the servers of parallel worktrees never share their data. Emptied first: a
        // server that was killed could not delete it.
        home.mkdirs()
        dataDir = File(home, port.toString())
        // Claimed before it is emptied: a second server on the same port must not wipe the data of the running one.
        // The system releases the lock when the process ends, also when it is killed.
        dataLock = RandomAccessFile(File(home, "$port.lock"), "rw").channel.tryLock()
            ?: error("Another test server already uses $dataDir")
        dataDir.deleteRecursively()
        dataDir.mkdirs()
        synchronized(TestServerMain) {
            installer = installerFactory()
            startCore()
        }
        return Control(controlPort).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
    }

    /** Ends what [start] started, for a test: the control port, the frame and its data, and the lock of the folder. */
    internal fun stop(control: Control) {
        control.stop()
        shutdown()
        dataLock?.let {
            it.release()
            it.channel().close()
        }
        dataLock = null
    }

    /**
     * On SIGTERM or Ctrl+C: stops the frame and deletes its data. Under the lock, so that it neither runs into a
     * reset nor into a start that has not finished.
     */
    private fun shutdown() {
        synchronized(TestServerMain) {
            if (::core.isInitialized) runCatching { runBlocking { core.stop() } }
            dataDir.deleteRecursively()
        }
    }

    /**
     * The file at [relative] inside [root], or `null` if it would lie outside of it: through `..`, as an absolute
     * path or through a symbolic link. [root] itself does not count as inside.
     */
    internal fun resolveInside(
        root: File,
        relative: String,
    ): File? {
        if (File(relative).isAbsolute) return null
        val base = root.canonicalFile
        val target = File(base, relative).canonicalFile
        return target.takeIf { it.path.startsWith(base.path + File.separator) }
    }

    /**
     * Why the control port refuses a request, or `null` if it takes it: only GET without a body, only with
     * [CONTROL_HEADER] and only for the host `127.0.0.1` or `localhost` on [controlPort]. The header keeps other web
     * pages out, because a browser asks before it sends such a header to another site and the control port refuses that
     * question. The host keeps out a page whose own name was pointed at 127.0.0.1 (DNS rebinding) and that could send
     * the header to itself. A refusal also closes the connection (see [Control]): NanoHTTPD would otherwise read the
     * unread body of a refused request, e.g. of a form sent by another page, as the next request.
     */
    internal fun controlRefusal(
        method: NanoHTTPD.Method?,
        headers: Map<String, String>,
        controlPort: Int,
    ): Pair<NanoHTTPD.Response.Status, String>? =
        when {
            method != NanoHTTPD.Method.GET -> {
                NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED to "GET only"
            }

            headers["content-length"].let { it != null && it != "0" } || "transfer-encoding" in headers -> {
                NanoHTTPD.Response.Status.BAD_REQUEST to "no body"
            }

            headers[CONTROL_HEADER] != "1" -> {
                NanoHTTPD.Response.Status.FORBIDDEN to "the header $CONTROL_HEADER: 1 is missing"
            }

            headers["host"] !in setOf("127.0.0.1:$controlPort", "localhost:$controlPort") -> {
                NanoHTTPD.Response.Status.FORBIDDEN to "unknown host ${headers["host"]}"
            }

            else -> {
                null
            }
        }

    /** Stops the core and starts it again on the same data, in normal or safe mode. */
    private fun restartCore(health: Health) {
        runBlocking { core.stop() }
        startCore(health)
    }

    private fun startCore(health: Health = Health.normal()) {
        val assets =
            AssetSource { path ->
                // With the separator, so that a neighbouring folder such as `dist-old` is not inside.
                File(dist, path).takeIf { it.isFile && it.canonicalPath.startsWith(dist.canonicalPath + File.separator) }?.inputStream()
            }
        val dirs = FrameDirs(File(dataDir, "state"), File(dataDir, "cache"), File(dataDir, "photos"), File(dataDir, "update"))
        nextcloud = FakeClients(login = FakeLoginFlow("http://127.0.0.1:$port"))
        google = FakeGoogle()
        displayPower = FakeDisplayPower()
        screenBrightness = FakeScreenBrightness()
        core =
            FrameCore(
                dirs,
                platform,
                JvmMediaEngine(supportsHeic = false, playableCodecs = PLAYABLE_CODECS),
                assets,
                MediaStoreNotifier.None,
                clock = TestServerClock,
                port = port,
                scanInterval = Duration.ofSeconds(2),
                nextcloudClients = nextcloud,
                driveClients = DriveClients(client = google.client()),
                displayPower = displayPower,
                screenBrightness = screenBrightness,
                bindLoopback = true,
                health = health,
                // "Start normally" as a restart in normal mode; on a thread of its own, the request comes from the core.
                processControl = { Thread { synchronized(TestServerMain) { restartCore(Health.normal()) } }.start() },
                installer = installer,
                releases = releases,
            )
        installer.onResult = core.update::onInstallResult
        runBlocking { core.start() }
    }

    private fun reset() {
        runBlocking { core.stop() }
        TestServerClock.offset = Duration.ZERO
        TestServerClock.zone = DEFAULT_ZONE
        releases = FakeReleaseSource()
        installer = installerFactory()
        platform = platformOfVersionTxt()
        dataDir.deleteRecursively()
        dataDir.mkdirs()
        startCore()
    }

    /**
     * Copies [source] to [target] under a hidden name and renames it: the scan running meanwhile never reads a
     * half-copied file, which it would take as corrupt and drop from the index.
     */
    private fun copyUnseen(
        source: File,
        target: File,
    ) {
        target.parentFile.mkdirs()
        val part = File(target.parentFile, ".${target.name}.part")
        source.copyTo(part, overwrite = true)
        check(part.renameTo(target)) { "Could not rename $part" }
    }

    internal class Control(
        private val controlPort: Int,
    ) : NanoHTTPD("127.0.0.1", controlPort) {
        override fun serve(session: IHTTPSession): Response {
            controlRefusal(session.method, session.headers, controlPort)?.let { (status, reason) ->
                return newFixedLengthResponse(status, "text/plain", reason).apply { closeConnection(true) }
            }
            // The answer waits for its dialog outside the lock, so that it holds up no other control request, such as
            // the next test's reset.
            val dialog = if (session.uri == "/update/answer") installer.awaitCommitted(DIALOG_WAIT_MS) else null
            return synchronized(TestServerMain) {
                val q = session.parameters.mapValues { it.value.first() }
                try {
                    when (session.uri) {
                        "/reset" -> {
                            reset().let { ok("reset") }
                        }

                        // The frame shows the hint on a display that is on, as the activity does on a request.
                        "/code" -> {
                            core.pairing.requestDisplay()
                            core.pairing.setShownOnFrame(true)
                            ok(core.pairing.display.value.code ?: "")
                        }

                        // The secret of the QR code the frame is currently showing.
                        "/qr" -> {
                            core.pairing.requestDisplay()
                            core.pairing.setShownOnFrame(true)
                            ok(
                                core.pairing.display.value.url
                                    ?.substringAfter("#pair=") ?: "",
                            )
                        }

                        // The frame's time zone: `/zone` answers its ID, `/zone?id=Europe/Berlin` sets it.
                        "/zone" -> {
                            val id = q["id"]
                            if (id == null) {
                                ok(TestServerClock.zone.id)
                            } else {
                                try {
                                    TestServerClock.zone = ZoneId.of(id)
                                    ok(id)
                                } catch (_: DateTimeException) {
                                    newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "unknown zone")
                                }
                            }
                        }

                        // Moves the frame's clock forward, e.g. `/advance?seconds=301`.
                        "/advance" -> {
                            TestServerClock.offset += Duration.ofSeconds(q.getValue("seconds").toLong())
                            core.pairing.tick()
                            ok("advanced")
                        }

                        // Simulates a file copied over USB, into the photo folder only.
                        "/usb" -> {
                            val target = resolveInside(core.localSource.root, q.getValue("to"))
                            if (target == null) {
                                newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "outside the photo folder")
                            } else {
                                Fixtures.copy(q.getValue("fixture"), target)
                                // Scan right away unless scan=0, so tests do not wait for the interval.
                                if (q["scan"] != "0") runBlocking { core.localSource.scan() }
                                ok("copied")
                            }
                        }

                        // Whether a file is in the photo folder, as a computer over USB would see it: `yes` or `no`.
                        "/usb/exists" -> {
                            val target = resolveInside(core.localSource.root, q.getValue("path"))
                            ok(if (target?.isFile == true) "yes" else "no")
                        }

                        // The sample library's clips in the album `videos`, scanned right away. Only on request, so that
                        // a reset still gives a frame without photos and the tests that count them stay as they are.
                        "/sample-videos" -> {
                            for (name in SAMPLE_VIDEOS) {
                                copyUnseen(Fixtures.video(name), File(core.localSource.root, "$SAMPLE_ALBUM/$name"))
                            }
                            runBlocking { core.localSource.scan() }
                            ok("added ${SAMPLE_VIDEOS.size}")
                        }

                        // Many photos at once, without the scan having to open them all.
                        "/many" -> {
                            val n = q.getValue("n").toInt()
                            val fixture = Fixtures.file("landscape.jpg")
                            core.library.index.edit { edit ->
                                for (i in 0 until n) {
                                    val path = "viele/foto%05d.jpg".format(i)
                                    val file = File(core.localSource.root, path)
                                    copyUnseen(fixture, file)
                                    edit.put(
                                        PhotoEntry(
                                            PhotoEntry.idFor("local", path),
                                            "local",
                                            path,
                                            400,
                                            300,
                                            1_600_000_000_000L + i * 60_000L,
                                            file.length(),
                                            file.lastModified(),
                                            1,
                                        ),
                                    )
                                }
                            }
                            ok("added $n")
                        }

                        // Restarts the frame in safe mode (`on=1`) or in normal mode (`on=0`), with its data.
                        "/safe-mode" -> {
                            restartCore(if (q["on"] == "1") Health.safe(TestServerClock.millis()) else Health.normal())
                            ok("restarted")
                        }

                        // A local photo as if its rendering had crashed the decoder, e.g. `/quarantine?path=a.jpg`; answers its ID.
                        "/quarantine" -> {
                            val id = PhotoEntry.idFor("local", q.getValue("path"))
                            core.library.index.edit { edit ->
                                val entry = edit.get(id) ?: error("No photo ${q.getValue("path")}")
                                edit.put(entry.copy(quarantinedVersion = entry.version))
                            }
                            ok(id)
                        }

                        // The caption the frame shows over the photo on screen: its line and its place, each on a line of
                        // its own (empty without one).
                        "/caption" -> {
                            val text = core.caption.value?.text
                            ok(text?.line.orEmpty() + "\n" + text?.place.orEmpty())
                        }

                        // The user approves the last login started in the Nextcloud tab; `slow=3000` makes the answer take
                        // that many ms, `user=other` approves it as another Nextcloud user than the default one.
                        "/nextcloud/approve" -> {
                            val login = nextcloud.login as FakeLoginFlow
                            login.donePollDelayMs = q["slow"]?.toLong() ?: 0L
                            if (login.flows.isEmpty()) {
                                newFixedLengthResponse(Response.Status.CONFLICT, "text/plain", "no login started")
                            } else {
                                login.approve(q["user"] ?: login.userId)
                                ok("approved")
                            }
                        }

                        // A public folder in Google Drive, or a folder or file in one:
                        // `/drive/folder?id=…&name=…&parent=…` and `/drive/file?id=…&name=…&parent=…&fixture=landscape.jpg`.
                        "/drive/folder" -> {
                            google.folder(q.getValue("id"), q.getValue("name"), q["parent"])
                            if (q["parent"] == null) google.public += q.getValue("id")
                            ok("added")
                        }

                        "/drive/file" -> {
                            val content = Fixtures.file(q.getValue("fixture")).readBytes()
                            google.file(q.getValue("id"), q.getValue("parent"), q.getValue("name"), content)
                            ok("added")
                        }

                        // A share on the server: `/nextcloud/share?token=AbC123&password=pw`, `file=1` for the share of a single file,
                        // `drop=1` for a "file drop" that only accepts uploads, `name` for the name of the shared folder.
                        "/nextcloud/share" -> {
                            nextcloud.share(
                                q.getValue("token"),
                                q["password"].orEmpty(),
                                q["file"] != "1",
                                q["drop"] == "1",
                                q["name"] ?: "Geteilt",
                            )
                            ok("shared")
                        }

                        // A file in the folder of the account, or of a share with `share=<token>`:
                        // `/nextcloud/put?fixture=landscape.jpg&path=holiday/a.jpg&etag=e1`.
                        "/nextcloud/put" -> {
                            val path = q.getValue("path")
                            remoteOf(q).put(path, Fixtures.file(q.getValue("fixture")).readBytes(), q["etag"] ?: "etag-$path")
                            ok("put")
                        }

                        "/nextcloud/remove" -> {
                            remoteOf(q).remove(q.getValue("path"))
                            ok("removed")
                        }

                        // `/nextcloud/fail?on=1` lets listing the folder fail like a server that is down, `on=0` ends it;
                        // `kind=unauthorized` (a value of the contract's SourceErrorCode) fails it with that kind instead.
                        "/nextcloud/fail" -> {
                            val kind =
                                q["kind"]?.let { code -> SourceException.Kind.entries.single { it.code == code } }
                                    ?: SourceException.Kind.UNREACHABLE
                            val text =
                                if (kind == SourceException.Kind.UNREACHABLE) {
                                    "The server cloud.example.org did not answer in time"
                                } else {
                                    "Fake failure: ${kind.code}"
                                }
                            remoteOf(q).listFailure = if (q["on"] == "1") SourceException(kind, text) else null
                            ok("fail ${q["on"]}")
                        }

                        // Device administration activated (`on=1`) or deactivated (`on=0`) on the frame.
                        "/display/admin" -> {
                            displayPower.setAvailable(q["on"] == "1")
                            ok("admin ${q["on"]}")
                        }

                        // Someone presses the frame's power button.
                        "/display/power" -> {
                            displayPower.powerButton()
                            ok(if (displayPower.screenOn) "on" else "off")
                        }

                        // Modifying system settings allowed (`on=1`) or withdrawn (`on=0`) on the frame.
                        "/brightness/permission" -> {
                            screenBrightness.available = q["on"] == "1"
                            core.display.recheck()
                            ok("permission ${q["on"]}")
                        }

                        // A device with (`on=1`) or without (`on=0`) a light sensor.
                        "/brightness/sensor" -> {
                            screenBrightness.autoSupported = q["on"] == "1"
                            core.display.recheck()
                            ok("sensor ${q["on"]}")
                        }

                        // Android's brightness now, in percent, and whether its automatic brightness is on: `40 manual`.
                        "/brightness" -> {
                            val raw = screenBrightness.current
                            ok("${BrightnessScale.toLevel(raw.value)} ${if (raw.auto) "auto" else "manual"}")
                        }

                        // A release on GitHub: `/update/publish?version=0.4.0&notes=…`, `apk=0` for one without an APK.
                        "/update/publish" -> {
                            val version = q.getValue("version")
                            releases.publish(version, notes = q["notes"] ?: "Fixes for $version")
                            if (q["apk"] == "0") releases.release = releases.release!!.copy(assets = emptyList())
                            ok("published $version")
                        }

                        // GitHub fails with a code of the update state, e.g. `/update/fail?code=update_unreachable`;
                        // without a code it answers again.
                        "/update/fail" -> {
                            releases.failure =
                                q["code"]?.let { code ->
                                    UpdateException(UpdateErrorCode.entries.single { it.api == code }, "Fake failure: $code")
                                }
                            ok("fail ${q["code"]}")
                        }

                        // The installed version changes without a restart, e.g. `/update/installed?version=9.9.9`.
                        "/update/installed" -> {
                            val version = q.getValue("version")
                            platform.appVersion = version
                            platform.appVersionCode = Versions.code(version)
                            ok("installed $version")
                        }

                        // Someone answers the installation dialog on the frame: `result=confirmed`, `cancelled` or
                        // `failed`. Confirmed, Android replaces the app: the ready version is installed and the core
                        // starts again. As on Android, the dialog is there only once its session is committed: the
                        // answer waits for that up to 5 s, and is a 409 without a dialog.
                        "/update/answer" -> {
                            val session =
                                dialog
                                    ?: return@synchronized newFixedLengthResponse(
                                        Response.Status.CONFLICT,
                                        "text/plain",
                                        "No installation dialog is open",
                                    )
                            when (q.getValue("result")) {
                                "confirmed" -> {
                                    val version = core.update.state.value.readyVersion ?: error("No dialog open")
                                    installer.answer(session, InstallResult.Success)
                                    runBlocking { core.stop() }
                                    platform.appVersion = version
                                    platform.appVersionCode = Versions.code(version)
                                    startCore()
                                }

                                "cancelled" -> {
                                    installer.answer(session, InstallResult.Cancelled)
                                }

                                else -> {
                                    installer.answer(session, InstallResult.Failed("INSTALL_FAILED_INTERNAL_ERROR"))
                                }
                            }
                            ok("answered ${q["result"]}")
                        }

                        // Android allows openframe to install apps (`on=1`) or not (`on=0`).
                        "/update/allowed" -> {
                            installer.allowed = q["on"] == "1"
                            ok("allowed ${q["on"]}")
                        }

                        // The app is signed with the official certificate (`on=1`) or with another (`on=0`); the
                        // core starts again, because it reads the certificate at the start.
                        "/update/official" -> {
                            installer.certificate = if (q["on"] == "1") OfficialCertificate.SHA256 else "00".repeat(32)
                            restartCore(Health.normal())
                            ok("official ${q["on"]}")
                        }

                        // The phase of the update, e.g. to wait for a download.
                        "/update/phase" -> {
                            ok(core.update.state.value.phase.api)
                        }

                        // The display measured that its GPU is too slow to fade: the frame changes photos instantly.
                        "/transitions/slow" -> {
                            core.transitions.judge(frameMs = 14f, refreshMs = 17.65f)
                            ok("slow")
                        }

                        else -> {
                            newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "unknown")
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.toString())
                }
            }
        }

        private fun ok(text: String) = newFixedLengthResponse(Response.Status.OK, "text/plain", text)

        /** The folder of the share named by `share`, or of the account without it. */
        private fun remoteOf(q: Map<String, String>): FakeRemoteFolder =
            q["share"]?.let { nextcloud.shares.getValue(it).remote } ?: nextcloud.remote
    }
}
