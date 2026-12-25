package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.api.PhotoPageDto
import io.github.tycho991.openframe.core.api.SourceDto
import io.github.tycho991.openframe.core.http.ApiJson
import io.github.tycho991.openframe.core.testing.Fixtures
import io.github.tycho991.openframe.core.testing.Res
import io.github.tycho991.openframe.core.testing.TestFrame
import io.github.tycho991.openframe.core.testing.waitFor
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Spec `google-drive-source` through the API, every response checked against the contract. */
class DriveSourceApiTest {
    @TempDir
    lateinit var dir: File

    private val google = FakeGoogle()
    private val frame by lazy { TestFrame(dir, driveClients = DriveClients(client = google.client())) }

    @AfterEach
    fun close() = frame.close()

    private fun library() {
        google.folder(ROOT, "Family")
        google.folder("folder-beach", "Beach", ROOT)
        google.file("file-000001", ROOT, "a.jpg", Fixtures.file("landscape.jpg").readBytes())
        google.file("file-000002", "folder-beach", "b.jpg", Fixtures.file("landscape.jpg").readBytes())
    }

    private fun add(
        key: String? = null,
        link: String = "https://drive.google.com/drive/folders/$ROOT?usp=sharing",
        name: String? = null,
    ) = frame.send(
        "POST",
        "/api/v1/sources",
        buildJsonObject {
            put("kind", "google-drive")
            put("link", link)
            key?.let { put("serviceAccountKey", it) }
            name?.let { put("name", it) }
        }.toString(),
    )

    private fun paths() =
        ApiJson
            .decodeFromString(PhotoPageDto.serializer(), frame.get("/api/v1/photos").body())
            .items
            .map { it.path }
            .toSet()

    private fun source(id: String) = ApiJson.decodeFromString(SourceDto.serializer(), frame.get("/api/v1/sources/$id").body())

    @Test
    fun `a public folder is synced, and photos deleted in Drive go`() {
        library()
        google.public += ROOT
        val res = add()
        assertEquals(201, res.statusCode(), res.body())
        val added = ApiJson.decodeFromString(SourceDto.serializer(), res.body())
        assertEquals("google-drive", added.kind)
        assertEquals("Family", added.settings.name)
        assertFalse(ROOT in res.body())
        waitFor { paths() == setOf("a.jpg", "Beach/b.jpg") }
        waitFor { !source(added.id).status.syncing }

        google.items -= "file-000001"
        frame.send("POST", "/api/v1/sources/${added.id}/sync")
        waitFor { paths() == setOf("Beach/b.jpg") }
        waitFor { !source(added.id).status.syncing }

        // No longer shared: an error, and the photos stay.
        google.public.clear()
        frame.send("POST", "/api/v1/sources/${added.id}/sync")
        waitFor { source(added.id).status.errorCode == "unauthorized" }
        assertEquals(setOf("Beach/b.jpg"), paths())

        assertEquals(409, add().statusCode())
    }

    @Test
    fun `a private folder with a service account`() {
        library()
        google.shared += ROOT
        val res = add(key = google.keyFile, name = "Private")
        assertEquals(201, res.statusCode(), res.body())
        val added = ApiJson.decodeFromString(SourceDto.serializer(), res.body())
        assertEquals("Private", added.settings.name)
        assertEquals(google.email, added.user)
        assertFalse("PRIVATE KEY" in res.body())
        waitFor { paths() == setOf("a.jpg", "Beach/b.jpg") }
    }

    @Test
    fun `each refusal at its field`() {
        library()

        fun check(
            code: String,
            field: String,
            res: Res,
        ) {
            assertEquals(400, res.statusCode(), res.body())
            assertTrue("\"$code\"" in res.body() && "\"$field\"" in res.body(), res.body())
        }
        check("drive_not_shared", "link", add())
        check("drive_not_shared", "link", add(key = google.keyFile))
        check("validation_failed", "link", add(link = "https://example.org/"))
        check("validation_failed", "serviceAccountKey", add(key = "{}"))
        check("drive_key_refused", "serviceAccountKey", add(key = FakeGoogle().keyFile))
        google.shared += "file-000001"
        val file = "https://drive.google.com/drive/folders/file-000001"
        check("share_not_a_folder", "link", add(key = google.keyFile, link = file))
        google.override = { if (it.url.host == "www.googleapis.com") FakeGoogle.json(it, 403, "accessNotConfigured") else null }
        check("drive_api_disabled", "serviceAccountKey", add(key = google.keyFile))
        google.override = { FakeGoogle.respond(it, 503) }
        assertEquals(502, add().statusCode())
        assertTrue("\"sources\":[]" in frame.get("/api/v1/sources").body())
    }

    private companion object {
        const val ROOT = "root-folder-0001"
    }
}
