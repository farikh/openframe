package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.platform.ImageException
import io.github.tycho991.openframe.core.sources.Connection
import io.github.tycho991.openframe.core.sources.DownloadLimits
import io.github.tycho991.openframe.core.sources.RemoteFile
import io.github.tycho991.openframe.core.sources.SourceException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Spec `google-drive-source`: links, listings, downloads and failures of both kinds of access, against [FakeGoogle]. */
class DriveFolderTest {
    @TempDir
    lateinit var dir: File

    private val google = FakeGoogle(pageSize = 2)
    private val clients = DriveClients(client = google.client())
    private val public = Connection.DriveLinkShare(DriveLink.SERVER_URL, ROOT)
    private val private by lazy {
        val key = ServiceAccountKey.parse(google.keyFile)!!
        Connection.DriveAccount(DriveLink.SERVER_URL, ROOT, email = key.email, privateKey = key.privateKey)
    }

    private fun library() {
        google.folder(ROOT, "Family & friends")
        google.folder("folder-beach", "Beach", ROOT)
        google.folder("folder-empty", "Empty", ROOT)
        google.file("file-000001", ROOT, "a.jpg", byteArrayOf(1))
        google.file("file-000002", "folder-beach", "it's <b>.jpg", byteArrayOf(2, 2))
        google.file("file-000003", "folder-beach", "c.jpg", byteArrayOf(3, 3, 3))
        google.file("file-000004", "folder-beach", "d.jpg", byteArrayOf(4))
        google.public += ROOT
        google.shared += ROOT
    }

    private fun failure(block: () -> Unit) = assertThrows<SourceException> { block() }

    @Test
    fun `links of folders`() {
        assertEquals(DriveLink(ROOT, ""), DriveLink.parse(" https://drive.google.com/drive/folders/$ROOT?usp=sharing "))
        assertEquals(DriveLink(ROOT, ""), DriveLink.parse("https://drive.google.com/drive/u/1/folders/$ROOT"))
        assertEquals(DriveLink(ROOT, "0-abc"), DriveLink.parse("https://drive.google.com/drive/folders/$ROOT?resourcekey=0-abc"))
        assertEquals(DriveLink(ROOT, ""), DriveLink.parse("https://drive.google.com/open?id=$ROOT"))
        for (bad in listOf(
            "",
            ROOT,
            "http://drive.google.com/drive/folders/$ROOT",
            "https://drive.google.com.example.org/drive/folders/$ROOT",
            "https://drive.google.com/drive/my-drive",
            "https://drive.google.com/drive/folders/a'b",
            "https://drive.google.com/file/d/$ROOT/view",
        )) {
            assertNull(DriveLink.parse(bad), bad)
        }
    }

    @Test
    fun `both kinds of access list the same paths, subfolders only when asked`() {
        library()
        for (connection in listOf(public, private)) {
            val folder = clients.folder(connection, "/")
            assertEquals("Family & friends", folder.probe().name)
            assertEquals(setOf("a.jpg"), folder.list(false).map { it.path }.toSet())
            assertEquals(
                setOf("a.jpg", "Beach/it's <b>.jpg", "Beach/c.jpg", "Beach/d.jpg"),
                folder.list(true).map { it.path }.toSet(),
            )
            assertEquals(
                setOf("c.jpg", "d.jpg", "it's <b>.jpg"),
                clients
                    .folder(connection, "/Beach")
                    .list(true)
                    .map { it.path }
                    .toSet(),
            )
            assertEquals(SourceException.Kind.NOT_FOUND, failure { clients.folder(connection, "/Gone").list(true) }.kind)
        }
    }

    @Test
    fun `names become paths`() {
        google.folder(ROOT, "Root")
        google.public += ROOT
        google.file("file-000001", ROOT, "same.jpg", byteArrayOf(1))
        google.file("file-000002", ROOT, "same.jpg", byteArrayOf(2))
        google.file("file-000003", ROOT, "../up", byteArrayOf(3))
        google.file("file-000004", ROOT, "..", byteArrayOf(4), mime = "application/pdf")
        val paths = clients.folder(public, "/").list(true).map { it.path }
        assertEquals(setOf("same.jpg", "same (file-000002).jpg", ".._up.jpg", "_"), paths.toSet())
    }

    @Test
    fun `a generated name that another file has already does not drop a photo`() {
        google.folder(ROOT, "Root")
        google.public += ROOT
        google.file("file-000001", ROOT, "same.jpg", byteArrayOf(1))
        google.file("file-000002", ROOT, "same.jpg", byteArrayOf(2))
        google.file("file-000003", ROOT, "same (file-000002).jpg", byteArrayOf(3))
        val files = clients.folder(public, "/").list(true)
        assertEquals(setOf("file-000001", "file-000002", "file-000003"), files.map { it.etag.substringBefore(':') }.toSet())
        assertEquals(3, files.map { it.path }.toSet().size)
    }

    @Test
    fun `Google's own documents are no photos and no error`() {
        google.folder(ROOT, "Root")
        val entry = "<div class=\"flip-entry\"><a href=\"https://docs.google.com/document/d/doc-0000001/edit\">Notes</a></div>"
        google.override = { FakeGoogle.respond(it, 200, "<div class=\"flip-entries\">$entry</div>".toByteArray(), "text/html") }
        assertEquals(emptyList<RemoteFile>(), clients.folder(public, "/").list(true))
    }

    @Test
    fun `a page that is not understood fails and an empty folder does not`() {
        google.folder(ROOT, "Root")
        google.public += ROOT
        assertEquals(emptyList<RemoteFile>(), clients.folder(public, "/").list(true))
        for (html in listOf(
            "<html><body>We are sorry</body></html>",
            "<div class=\"flip-entries\"><div class=\"flip-entry\"><button>photo.jpg</button></div></div>",
            // A link of a kind the frame does not know may be a photo.
            "<div class=\"flip-entries\"><div class=\"flip-entry\"><a href=\"https://drive.google.com/open?id=file-000001\">a.jpg</a></div></div>",
            "<div class=\"flip-entries\"><a href=\"https://drive.google.com/open?id=file-000001\">a.jpg</a></div>",
        )) {
            google.override = { FakeGoogle.respond(it, 200, html.toByteArray(), "text/html") }
            assertEquals(SourceException.Kind.PROTOCOL, failure { clients.folder(public, "/").list(true) }.kind)
        }
    }

    @Test
    fun `a folder that is no longer shared fails instead of looking empty`() {
        library()
        google.public.clear()
        google.shared.clear()
        assertEquals(SourceException.Kind.UNAUTHORIZED, failure { clients.folder(public, "/").list(true) }.kind)
        assertEquals(SourceException.Kind.NOT_FOUND, failure { clients.folder(private, "/").list(true) }.kind)
    }

    @Test
    fun `the entity tag finds the file again and changes with its content for an account`() {
        library()
        val before = clients.folder(private, "/").list(false).single()
        val target = File(dir, "a")
        // Another client, as after a restart.
        DriveClients(client = google.client()).folder(private, "/").download(before, target)
        assertArrayEquals(byteArrayOf(1), target.readBytes())
        google.items["file-000001"]!!.content = byteArrayOf(9)
        assertNotEquals(
            before.etag,
            clients
                .folder(private, "/")
                .list(false)
                .single()
                .etag,
        )
    }

    @Test
    fun `a file the device cannot decode or Google refuses comes as Google's JPEG`() {
        library()
        val item = google.items["file-000001"]!!
        item.preview = byteArrayOf(7)
        for (connection in listOf(public, private)) {
            val folder = clients.folder(connection, "/")
            val file = folder.list(false).single()
            val target = File(dir, "a")
            folder.download(file, target, DownloadLimits(acceptHeader = { it[0] != 1.toByte() }))
            assertArrayEquals(byteArrayOf(7), target.readBytes())
            item.refused = true
            folder.download(file, target)
            assertArrayEquals(byteArrayOf(7), target.readBytes())
            item.refused = false
        }
        item.preview = null
        val file = clients.folder(public, "/").list(false).single()
        assertThrows<ImageException> {
            clients
                .folder(
                    public,
                    "/",
                ).download(file, File(dir, "b"), DownloadLimits(acceptHeader = { false }))
        }
        item.refused = true
        assertEquals(SourceException.Kind.NOT_FOUND, failure { clients.folder(public, "/").download(file, File(dir, "b")) }.kind)
        assertFalse(File(dir, "b").exists())
    }

    @Test
    fun `the token goes to the hosts of the API and of downloads only`() {
        library()
        val folder = clients.folder(private, "/")
        val file = folder.list(false).single()
        google.override = { request ->
            when {
                request.url.queryParameter("alt") == "media" -> FakeGoogle.redirect(request, "https://doc.google.com/x")
                request.url.host == "doc.google.com" -> FakeGoogle.respond(request, 200, byteArrayOf(5), "image/jpeg")
                else -> null
            }
        }
        folder.download(file, File(dir, "a"))
        assertNull(google.requests.last().header("Authorization"))
        for (target in listOf("https://example.org/x", "http://www.googleapis.com/x", "https://evilgoogle.com/x")) {
            google.override = { if (it.url.queryParameter("alt") == "media") FakeGoogle.redirect(it, target) else null }
            assertEquals(SourceException.Kind.PROTOCOL, failure { folder.download(file, File(dir, "a")) }.kind, target)
        }
    }

    @Test
    fun `one login serves many calls and a refused token is replaced`() {
        library()
        val folder = clients.folder(private, "/")
        folder.list(true)
        folder.list(true)
        assertEquals(1, google.requests.count { it.url.host == "oauth2.googleapis.com" })
        google.token = "token-2"
        folder.list(true)
        assertEquals(2, google.requests.count { it.url.host == "oauth2.googleapis.com" })
    }

    @Test
    fun `reasons of a refusal`() {
        library()

        fun kindFor(answer: String): SourceException.Kind {
            google.override = { if (it.url.host == "www.googleapis.com") FakeGoogle.json(it, 403, answer) else null }
            return failure { clients.folder(private, "/").list(true) }.kind
        }
        assertEquals(SourceException.Kind.THROTTLED, kindFor("""{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}"""))
        assertEquals(SourceException.Kind.NOT_READABLE, kindFor("""{"error":{"errors":[{"reason":"accessNotConfigured"}]}}"""))
        assertEquals(SourceException.Kind.UNAUTHORIZED, kindFor("""{"error":{"errors":[{"reason":"forbidden"}]}}"""))
    }

    @Test
    fun `no secret in a text`() {
        library()
        google.override = { FakeGoogle.respond(it, 500) }
        val texts =
            listOf(
                public.toString(),
                private.toString(),
                ServiceAccountKey.parse(google.keyFile).toString(),
                DriveLink(ROOT, "k").toString(),
            ) +
                listOf(public, private).map { failure { clients.folder(it, "/").list(true) }.message.orEmpty() }
        for (text in texts) {
            assertFalse(ROOT in text, text)
            assertFalse("PRIVATE KEY" in text, text)
        }
        assertTrue(google.email in private.toString())
    }

    private companion object {
        const val ROOT = "root-folder-0001"
    }
}
