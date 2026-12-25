package io.github.tycho991.openframe.core.library

import io.github.tycho991.openframe.core.api.BatchResultDto
import io.github.tycho991.openframe.core.http.ApiJson
import io.github.tycho991.openframe.core.testing.Fixtures
import io.github.tycho991.openframe.core.testing.TestFrame
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Spec `photo-library`, "Move photos to an album", through the API. */
class MoveToAlbumTest {
    @TempDir
    lateinit var dir: File

    private val frame by lazy { TestFrame(dir) }

    @AfterEach
    fun close() = frame.close()

    private fun put(path: String) = Fixtures.copy("landscape.jpg", File(frame.photos, path))

    private fun entries() =
        frame.core.library.index.library.value.photos.values
            .associateBy { it.path }

    private fun move(
        album: String,
        vararg ids: String,
    ): BatchResultDto {
        val list = ids.joinToString(",") { "\"$it\"" }
        val res = frame.send("POST", "/api/v1/photos:batch", """{"action":"move","album":"$album","ids":[$list]}""")
        assertEquals(200, res.statusCode(), res.body())
        return ApiJson.decodeFromString(BatchResultDto.serializer(), res.body())
    }

    @Test
    fun `photos move into a new album with their state and the next scan changes nothing`() {
        put("a.jpg")
        put("old/b.jpg")
        frame.scan()
        val a = entries().getValue("a.jpg")
        frame.send("PATCH", "/api/v1/photos/${a.id}", """{"hidden":true,"comment":"Hello","rotation":90}""")
        val b = entries().getValue("old/b.jpg")
        val result = move("Trips/2026", a.id, b.id, "local-unknown")
        assertEquals(2, result.processed)
        assertEquals(listOf("local-unknown"), result.missing)
        assertEquals(setOf("Trips/2026/a.jpg", "Trips/2026/b.jpg"), entries().keys)
        val moved = entries().getValue("Trips/2026/a.jpg")
        assertTrue(moved.hidden)
        assertEquals("Hello", moved.comment)
        assertEquals(90, moved.turn)
        assertTrue(File(frame.photos, "Trips/2026/a.jpg").isFile)
        assertFalse(File(frame.photos, "a.jpg").exists())
        frame.scan()
        assertEquals(moved, entries().getValue("Trips/2026/a.jpg"))
        assertEquals(200, frame.get("/api/v1/photos/${moved.id}/image?size=thumb").statusCode())
    }

    @Test
    fun `a name that is taken gets a number and no album is the photo folder`() {
        put("x/a.jpg")
        put("a.jpg")
        frame.scan()
        assertEquals(1, move("", entries().getValue("x/a.jpg").id).processed)
        assertEquals(setOf("a.jpg", "a (1).jpg"), entries().keys)
        // In the album already: nothing happens.
        val before = entries()
        assertEquals(1, move("", before.getValue("a.jpg").id).processed)
        assertEquals(before, entries())
    }

    @Test
    fun `a file that cannot be moved stays, and the new album does not`() {
        put("a.jpg")
        frame.scan()
        frame.core.library.renameFile = { _, _ -> false }
        val id = entries().getValue("a.jpg").id
        assertEquals(listOf(id), move("New", id).failed)
        assertEquals(setOf("a.jpg"), entries().keys)
        assertFalse(File(frame.photos, "New").exists())
    }

    @Test
    fun `an album belongs to a move only`() {
        for (body in listOf("""{"action":"move","ids":["x"]}""", """{"action":"hide","album":"a","ids":["x"]}""")) {
            assertEquals(400, frame.send("POST", "/api/v1/photos:batch", body).statusCode())
        }
    }
}
