package io.github.tycho991.openframe.core.testing

import io.github.tycho991.openframe.core.FrameCore
import io.github.tycho991.openframe.core.FrameDirs
import io.github.tycho991.openframe.core.drive.DriveClients
import io.github.tycho991.openframe.core.health.Health
import io.github.tycho991.openframe.core.health.RunJournal
import io.github.tycho991.openframe.core.nextcloud.NextcloudClients
import io.github.tycho991.openframe.core.platform.AppInstaller
import io.github.tycho991.openframe.core.platform.AssetSource
import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.platform.DisplayPower
import io.github.tycho991.openframe.core.platform.MediaStoreNotifier
import io.github.tycho991.openframe.core.platform.NetworkLink
import io.github.tycho991.openframe.core.platform.ProcessControl
import io.github.tycho991.openframe.core.platform.ScreenBrightness
import io.github.tycho991.openframe.core.update.ReleaseSource
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** A complete [FrameCore] on a free port of the loopback address, with a paired client and contract check. */
class TestFrame(
    dir: File,
    val engine: JvmMediaEngine = JvmMediaEngine(),
    val platform: FakePlatform = FakePlatform(),
    scanInterval: Duration = Duration.ofMillis(200),
    /** While the display is off; as often as with it on unless a test of the cadence says otherwise. */
    nightScanInterval: Duration = scanInterval,
    nextcloudClients: NextcloudClients? = null,
    driveClients: DriveClients? = null,
    clock: Clock = Clock.System,
    displayPower: DisplayPower = DisplayPower.None,
    networkLink: NetworkLink = NetworkLink.None,
    screenBrightness: ScreenBrightness = ScreenBrightness.None,
    health: Health = Health.normal(),
    processControl: ProcessControl = ProcessControl.None,
    stableAfterMs: Long = RunJournal.STABLE_AFTER_MS,
    /** A [FakeAppInstaller] gets its results wired to this frame's updater. */
    installer: AppInstaller = AppInstaller.None,
    releases: ReleaseSource = FakeReleaseSource(),
) : AutoCloseable {
    val dirs = FrameDirs(File(dir, "state"), File(dir, "cache"), File(dir, "photos"))
    val notified = CopyOnWriteArrayList<File>()

    /** Every report of several files at once, as one list each. */
    val notifiedTogether = CopyOnWriteArrayList<List<File>>()
    val assets = AssetSource { path -> if (path == "index.html") "<!doctype html>".byteInputStream() else null }
    val core =
        FrameCore(
            dirs,
            platform,
            engine,
            assets,
            object : MediaStoreNotifier {
                override fun notifyChanged(file: File) {
                    notified += file
                }

                override fun notifyChanged(files: List<File>) {
                    notifiedTogether += files
                    notified += files
                }
            },
            clock = clock,
            port = 0,
            scanInterval = scanInterval,
            nightScanInterval = nightScanInterval,
            nextcloudClients = nextcloudClients,
            driveClients = driveClients,
            displayPower = displayPower,
            networkLink = networkLink,
            screenBrightness = screenBrightness,
            bindLoopback = true,
            health = health,
            processControl = processControl,
            stableAfterMs = stableAfterMs,
            installer = installer,
            releases = releases,
        ).also {
            (installer as? FakeAppInstaller)?.onResult = it.update::onInstallResult
            runBlocking { it.start() }
        }
    val http = TestHttp("http://127.0.0.1:${core.server.boundPort}")
    val token: String = pair("Test")
    val auth: Map<String, String> = mapOf("Authorization" to "Bearer $token")

    val photos: File get() = dirs.photos

    /**
     * Pairs by code as a user would: the frame shows the hint, the user reads the code. A frame whose display starts
     * off shows it as if the display were on for a moment.
     */
    fun pair(name: String): String {
        core.pairing.setScreenUsable(true)
        core.pairing.setShownOnFrame(true)
        val code = core.pairing.display.value.code!!
        core.pairing.setShownOnFrame(false)
        core.pairing.setScreenUsable(core.display.state.value.on && !core.display.dark.value)
        return core.pairing.pair(code, name).first
    }

    fun get(path: String) = http.get(path, auth)

    fun send(
        method: String,
        path: String,
        body: String? = null,
    ) = http.request(method, path, body, auth)

    fun scan() = runBlocking { core.localSource.scan() }

    /** Builds a multipart request from fields and files. */
    fun multipart(
        album: String?,
        vararg files: Pair<String, ByteArray>,
    ): Pair<String, ByteArray> {
        val boundary = "----test${System.nanoTime()}"
        val out = ByteArrayOutputStream()
        if (album != null) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"album\"\r\n\r\n$album\r\n".toByteArray())
        }
        for ((name, data) in files) {
            out.write(
                "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: application/octet-stream\r\n\r\n"
                    .toByteArray(),
            )
            out.write(data)
            out.write("\r\n".toByteArray())
        }
        out.write("--$boundary--\r\n".toByteArray())
        return "multipart/form-data; boundary=$boundary" to out.toByteArray()
    }

    fun upload(
        album: String?,
        vararg files: Pair<String, ByteArray>,
    ): Res {
        val (type, body) = multipart(album, *files)
        return http.requestBytes("POST", "/api/v1/photos", body, auth, type)
    }

    override fun close() {
        runBlocking { core.stop() }
    }
}
