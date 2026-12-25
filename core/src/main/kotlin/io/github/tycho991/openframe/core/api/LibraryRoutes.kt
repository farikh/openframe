package io.github.tycho991.openframe.core.api

import io.github.tycho991.openframe.core.ValidationException
import io.github.tycho991.openframe.core.http.Access
import io.github.tycho991.openframe.core.http.HttpException
import io.github.tycho991.openframe.core.http.HttpRequest
import io.github.tycho991.openframe.core.http.HttpResponse
import io.github.tycho991.openframe.core.http.JsonFields
import io.github.tycho991.openframe.core.http.Router
import io.github.tycho991.openframe.core.library.AlbumPaths
import io.github.tycho991.openframe.core.library.Comments
import io.github.tycho991.openframe.core.library.Crop
import io.github.tycho991.openframe.core.library.Library
import io.github.tycho991.openframe.core.library.PhotoEntry
import io.github.tycho991.openframe.core.library.PhotoLibrary
import io.github.tycho991.openframe.core.library.RenderSize
import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.platform.MediaFormats
import io.github.tycho991.openframe.core.platform.PlatformInfo
import io.github.tycho991.openframe.core.settings.SettingsRepository
import io.github.tycho991.openframe.core.slideshow.TransitionGovernor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.io.IOException
import java.time.Instant
import java.util.Base64

@Serializable
data class ImageUrlsDto(
    val thumb: String,
    val display: String,
    val full: String,
    /** The signed URL of the video file, `null` for a photo. */
    val video: String?,
)

@Serializable
data class PresentationDto(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val zoom: Double,
)

@Serializable
data class PhotoDto(
    val id: String,
    /** `photo` or `video`. */
    val mediaType: String,
    /** The length of a video in milliseconds, `null` for a photo. */
    val durationMs: Long?,
    val source: String,
    val path: String,
    val album: String?,
    val hidden: Boolean,
    val visible: Boolean,
    val quarantined: Boolean,
    /** As shown, after the own rotation (design decision 3 of `rotate-photos`), like [crop] and [presentation]. */
    val width: Int,
    val height: Int,
    val takenAt: String,
    val fileSize: Long,
    val version: Int,
    val crop: Crop?,
    /** The item's own rotation, `PhotoEntry.turn`. */
    val rotation: Int,
    val presentation: PresentationDto,
    val urls: ImageUrlsDto,
    val comment: String?,
    val location: LocationDto?,
)

@Serializable
data class LocationDto(
    val lat: Double,
    val lon: Double,
    /** "Place, country" in the frame's language, `null` without a place within 50 km. */
    val place: String?,
)

@Serializable
data class PhotoPageDto(
    val items: List<PhotoDto>,
    val total: Int,
    val nextCursor: String?,
)

@Serializable
data class UploadResultDto(
    val photos: List<PhotoDto>,
)

@Serializable
data class BatchRequestDto(
    val action: String,
    val ids: List<String>,
    /** Only for `move`: the album to move to, empty for no album. */
    val album: String? = null,
)

@Serializable
data class BatchResultDto(
    val processed: Int,
    val missing: List<String>,
    val failed: List<String>,
)

@Serializable
data class TrashEntryDto(
    val id: String,
    val photoId: String?,
    val path: String?,
    val album: String?,
    val fileSize: Long,
    val deletedAt: String,
    val purgeAfter: String?,
    val deletedBy: String?,
    val quarantined: Boolean,
    val damaged: Boolean,
    val thumb: String?,
)

@Serializable
data class TrashListDto(
    val items: List<TrashEntryDto>,
    val totalBytes: Long,
)

@Serializable
data class TrashRestoreRequestDto(
    val ids: List<String>,
)

@Serializable
data class RestoredDto(
    val id: String,
    val photoId: String,
)

@Serializable
data class TrashRestoreResultDto(
    val restored: List<RestoredDto>,
    val missing: List<String>,
    val failed: List<String>,
)

@Serializable
data class SkippedFileDto(
    val path: String,
    val reason: String,
    val fileSize: Long,
    val modifiedAt: String,
)

@Serializable
data class SkippedFileListDto(
    val items: List<SkippedFileDto>,
)

@Serializable
data class AlbumDto(
    val name: String,
    val count: Int,
    val visibleCount: Int,
    val hidden: Boolean,
    val overridesParent: Boolean,
    val cover: ImageUrlsDto?,
)

@Serializable
data class AlbumListDto(
    val albums: List<AlbumDto>,
    val noAlbum: AlbumCountsDto,
)

@Serializable
data class AlbumCountsDto(
    val count: Int,
    val visibleCount: Int,
)

@Serializable
data class AlbumPatchDto(
    val name: String,
    val hidden: Boolean,
)

@Serializable
data class StateDto(
    val libraryVersion: Long,
    val settingsVersion: Long,
    val transitionFallback: Boolean,
    val safeMode: Boolean,
    /** The installed version, so that the web UI sees on every page that the frame updated itself. */
    val appVersion: String,
    /** The device's time zone as [reportedZoneId] gives it, read on each request. */
    val timeZone: String,
)

/** Position in a sorted list: key of the last entry of the previous page. */
@Serializable
private data class Cursor(
    val t: Long,
    val p: String,
    val i: String,
)

private enum class Sort(
    val apiName: String,
) {
    DATE_DESC("date_desc"),
    DATE_ASC("date_asc"),
    NAME_ASC("name_asc"),
    NAME_DESC("name_desc"),
    ;

    fun comparator(): Comparator<PhotoEntry> =
        when (this) {
            DATE_ASC -> Library.DATE_ORDER
            DATE_DESC -> Library.DATE_ORDER.reversed()
            NAME_ASC -> Library.NAME_ORDER
            NAME_DESC -> Library.NAME_ORDER.reversed()
        }

    fun list(library: Library): List<PhotoEntry> =
        when (this) {
            DATE_ASC -> library.byDate
            DATE_DESC -> library.byDate.asReversed()
            NAME_ASC -> library.byName
            NAME_DESC -> library.byName.asReversed()
        }
}

/** Photos, albums, upload, image sizes, skipped files and state. */
fun Router.libraryRoutes(
    library: PhotoLibrary,
    settings: SettingsRepository,
    photos: PhotoDtos,
    transitions: TransitionGovernor,
    platform: PlatformInfo,
    /** Its zone is the frame's time zone in the state. */
    clock: Clock,
    /** Safe mode: images and uploads answer 503 `safe_mode`, so that nothing decodes. */
    safeMode: () -> Boolean = { false },
    /**
     * A client fetches photos, albums or skipped files: the frame may scan its folder now (design decision 7 of
     * `library-performance`). Not for `GET /state`, which clients poll.
     */
    onListed: () -> Unit = {},
) {
    val index = library.index

    fun refuseInSafeMode() {
        if (safeMode()) throw safeModeRefusal()
    }

    fun entryOrThrow(id: String) = index.library.value.photos[id] ?: throw HttpException.notFound("No such photo")

    get("/api/v1/photos") { req ->
        onListed()
        val sort =
            req.queryParam("sort")?.let { s ->
                Sort.entries.firstOrNull { it.apiName == s }
                    ?: throw HttpException.badRequest("Unknown sort order $s")
            }
                ?: Sort.DATE_DESC
        val limit =
            req.queryParam("limit")?.let {
                it.toIntOrNull()?.takeIf { n -> n in 1..500 }
                    ?: throw HttpException.badRequest("limit 1 to 500")
            }
                ?: 100
        val visible = req.booleanParam("visible")
        val album = req.queryParam("album")
        val subalbums = req.booleanParam("subalbums") ?: true
        val noAlbum = req.booleanParam("noalbum") ?: false
        if (noAlbum && album != null) throw HttpException.badRequest("noalbum and album exclude each other")
        val lib = index.library.value
        val filtered =
            sort.list(lib).filter {
                val inAlbum =
                    when {
                        noAlbum -> it.album == null
                        album == null -> true
                        subalbums -> AlbumPaths.inBranch(it.album, album)
                        else -> it.album == album
                    }
                inAlbum && (visible == null || lib.isVisible(it) == visible)
            }
        val start =
            req.queryParam("cursor")?.let { raw ->
                val c =
                    runCatching { Json.decodeFromString(Cursor.serializer(), String(Base64.getUrlDecoder().decode(raw))) }
                        .getOrElse { throw HttpException.badRequest("Invalid cursor") }
                val probe = PhotoEntry(c.i, "", c.p, 1, 1, c.t, 0, 0, 0)
                val pos = filtered.binarySearch(probe, sort.comparator())
                if (pos >= 0) pos + 1 else -pos - 1
            } ?: 0
        val page = filtered.subList(start.coerceAtMost(filtered.size), (start + limit).coerceAtMost(filtered.size))
        val next =
            if (start + limit < filtered.size) {
                val last = page.last()
                Base64.getUrlEncoder().withoutPadding().encodeToString(
                    Json.encodeToString(Cursor.serializer(), Cursor(last.takenAtMs, last.path, last.id)).toByteArray(),
                )
            } else {
                null
            }
        HttpResponse.json(PhotoPageDto.serializer(), PhotoPageDto(page.map { photos.dto(it, lib, req.clientId!!) }, filtered.size, next))
    }

    post("/api/v1/photos") { req ->
        refuseInSafeMode()
        val entries = library.upload(req)
        val lib = index.library.value
        HttpResponse.json(UploadResultDto.serializer(), UploadResultDto(entries.map { photos.dto(it, lib, req.clientId!!) }), 201)
    }

    post("/api/v1/photos:batch") { req ->
        val body = req.bodyAs(BatchRequestDto.serializer())
        if (body.ids.isEmpty() || body.ids.size > 10_000) throw HttpException.badRequest("1 to 10000 IDs")
        if (body.action !in BATCH_ACTIONS) throw HttpException.badRequest("action is hide, show, move or delete")
        if ((body.action == "move") != (body.album != null)) throw HttpException.badRequest("move, and only move, needs an album")
        // One change of the library for the whole batch; every ID ends in exactly one list (spec "Batch changes").
        val result =
            when (body.action) {
                "delete" -> library.deleteAll(body.ids, req.clientId)
                "move" -> library.moveToAlbum(body.ids, PhotoLibrary.sanitizeAlbum(body.album.orEmpty()), req.clientId)
                else -> library.setHiddenAll(body.ids, body.action == "hide")
            }
        HttpResponse.json(BatchResultDto.serializer(), BatchResultDto(result.processed.size, result.missing, result.failed))
    }

    patch("/api/v1/photos/{photoId}") { req ->
        val change = photoPatch(req.bodyObject())
        val entry = library.update(req.pathParam("photoId"), change)
        HttpResponse.json(PhotoDto.serializer(), photos.dto(entry, index.library.value, req.clientId!!))
    }

    delete("/api/v1/photos/{photoId}") { req ->
        if (!library.delete(req.pathParam("photoId"), req.clientId)) throw HttpException.notFound("No such photo")
        HttpResponse.noContent()
    }

    get("/api/v1/photos/{photoId}/image", Access.TOKEN_OR_IMAGE_SIGNATURE) { req ->
        refuseInSafeMode()
        val entry = entryOrThrow(req.pathParam("photoId"))
        val size =
            RenderSize.entries.firstOrNull { it.apiName == req.queryParam("size") }
                ?: throw HttpException.badRequest("size is thumb, display or full")
        val target = library.cache.target(entry, size)
        // The file name holds image version, size and, for the display size, the key of the window.
        val etag = "\"${target.name.removeSuffix(".jpg")}\""
        // Immutable only for the URL of what is current: an older display URL would otherwise keep its old part, and an
        // older URL of a turned photo its old turn (design decision 8 of rotate-photos; a missing `r` counts as 0).
        val current =
            req.queryParam("v") == entry.version.toString() &&
                req.queryParam("p") == target.key &&
                (req.queryParam("r") ?: "0") == entry.turn.toString()
        val cacheControl =
            if (current) {
                "private, max-age=31536000, immutable"
            } else {
                "private, no-cache"
            }
        val headers = mapOf("ETag" to etag, "Cache-Control" to cacheControl)
        if (req.header("if-none-match") == etag) return@get HttpResponse.Empty(304, headers)
        val file =
            try {
                library.cache.get(entry, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw HttpException(503, "render_failed", "The image could not be rendered")
            }
        HttpResponse.FileBody(200, file, "image/jpeg", headers)
    }

    // The original of a video, for the browser's player (design decision 9 of `video-support`). Byte ranges come from
    // the server for every file body.
    get("/api/v1/photos/{photoId}/video", Access.TOKEN_OR_IMAGE_SIGNATURE) { req ->
        refuseInSafeMode()
        val entry = entryOrThrow(req.pathParam("photoId"))
        if (!entry.isVideo) throw HttpException(404, "not_a_video", "The photo is not a video")
        // A remote video's original may have left the frame's budget; the API never downloads it for a client.
        val file = library.cache.original(entry) ?: throw HttpException.notFound("The video is not on the frame")
        val format =
            try {
                MediaFormats.detect(file)?.takeIf { it.isVideo }
            } catch (e: IOException) {
                null
            } ?: throw HttpException.notFound("The video is not on the frame")
        val etag = "\"${entry.id}-v${entry.version}-video\""
        val current = req.queryParam("v") == entry.version.toString()
        val cacheControl =
            if (current) {
                "private, max-age=31536000, immutable"
            } else {
                "private, no-cache"
            }
        val headers = mapOf("ETag" to etag, "Cache-Control" to cacheControl)
        if (req.header("if-none-match") == etag) return@get HttpResponse.Empty(304, headers)
        HttpResponse.FileBody(200, file, format.mimeType, headers)
    }

    get("/api/v1/skipped-files") {
        onListed()
        val items =
            index.library.value.skipped.map {
                SkippedFileDto(it.path, it.reason.apiName, it.fileSize, Instant.ofEpochMilli(it.modifiedMs).toString())
            }
        HttpResponse.json(SkippedFileListDto.serializer(), SkippedFileListDto(items))
    }

    fun albumList(clientId: String): HttpResponse {
        val lib = index.library.value
        val albums =
            lib.albums.values
                .map {
                    AlbumDto(
                        it.name,
                        it.count,
                        it.visibleCount,
                        it.hidden,
                        it.overridesParent,
                        it.newest?.let { cover ->
                            photos.urls(cover, clientId)
                        },
                    )
                }
        val noAlbum = AlbumCountsDto(lib.noAlbum.count, lib.noAlbum.visibleCount)
        return HttpResponse.json(AlbumListDto.serializer(), AlbumListDto(albums, noAlbum))
    }

    get("/api/v1/albums") { req ->
        onListed()
        albumList(req.clientId!!)
    }

    // The album is in the body because its path contains `/`, and the answer is the whole
    // list because switching an album resets its sub-albums.
    patch("/api/v1/albums") { req ->
        val body = req.bodyAs(AlbumPatchDto.serializer())
        library.setAlbumHidden(body.name, body.hidden)
        albumList(req.clientId!!)
    }

    get("/api/v1/state") {
        HttpResponse.json(
            StateDto.serializer(),
            StateDto(
                index.library.value.version,
                settings.version.value,
                transitions.cutFor(settings.settings.value),
                safeMode(),
                platform.appVersion,
                reportedZoneId(clock::zone),
            ),
        )
    }
}

private val BATCH_ACTIONS = setOf("hide", "show", "move", "delete")

/**
 * The change of a `PhotoPatch`: `hidden`, `comment`, `crop`, `rotation` and `quarantined` are all optional, at least one
 * is given, and `null` removes the comment or the section; `quarantined` takes only `false`, to try the photo again. A
 * `rotation` without `crop` turns the stored section with the picture; with `crop` the section is taken as given, in the
 * new rotation's coordinates (design decision 5 of `rotate-photos`). Every field is checked before anything changes, so
 * an invalid one rejects the whole patch.
 */
private fun photoPatch(body: JsonObject): (PhotoEntry) -> PhotoEntry {
    if (body.isEmpty()) throw HttpException.badRequest("hidden, comment, crop, rotation or quarantined is required")
    val errors = LinkedHashMap<String, String>()
    var hidden: Boolean? = null
    var comment: String? = null
    var crop: Crop? = null
    var rotation: Int? = null
    for ((key, value) in body) {
        when (key) {
            "hidden" -> {
                hidden = JsonFields.bool(value, key, errors)
            }

            Comments.FIELD -> {
                val text = value as? JsonPrimitive
                when {
                    value is JsonNull -> {
                        comment = null
                    }

                    text == null || !text.isString -> {
                        errors[key] = "Expected a string or null"
                    }

                    else -> {
                        try {
                            comment = Comments.normalize(text.content)
                        } catch (e: ValidationException) {
                            errors += e.fields
                        }
                    }
                }
            }

            "crop" -> {
                crop = cropOf(value, errors)
            }

            "rotation" -> {
                rotation = rotationOf(value, errors)
            }

            "quarantined" -> {
                // The message stays this one for any other value, a string or `true` included.
                if (JsonFields.bool(value, key, errors) != false) errors[key] = "Only false, to try the photo again"
            }

            else -> {
                errors[key] = "Unknown field"
            }
        }
    }
    if (errors.isNotEmpty()) throw ValidationException(errors)
    val setsComment = Comments.FIELD in body
    val setsCrop = "crop" in body
    val retries = "quarantined" in body
    return { entry ->
        var next = entry
        if (retries) next = next.copy(quarantinedVersion = null)
        hidden?.let { next = next.copy(hidden = it) }
        if (setsComment) next = next.copy(comment = comment)
        rotation?.let { turn ->
            next = next.copy(turn = turn, crop = if (setsCrop) next.crop else next.crop?.turned(next.turn, turn))
        }
        if (setsCrop) next = next.copy(crop = crop)
        next
    }
}

/** The rotation of a patch, 0, 90, 180 or 270 as a JSON integer; `null` with an error in [errors] for anything else. */
private fun rotationOf(
    value: JsonElement,
    errors: MutableMap<String, String>,
): Int? {
    val number = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
    return number?.takeIf { it in ROTATIONS } ?: null.also { errors["rotation"] = "0, 90, 180 or 270" }
}

private val ROTATIONS = setOf(0, 90, 180, 270)

/** `null` for `crop: null` or an invalid section, whose errors go to [errors]. */
private fun cropOf(
    value: JsonElement,
    errors: MutableMap<String, String>,
): Crop? {
    if (value is JsonNull) return null
    val obj = value as? JsonObject ?: return null.also { errors["crop"] = "Expected an object with x, y and zoom, or null" }
    for (key in obj.keys - CROP_FIELDS) errors["crop.$key"] = "Unknown field"
    val numbers =
        CROP_FIELDS.associateWith { name ->
            (obj[name] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull.also {
                if (it == null) errors["crop.$name"] = if (name in obj) "Expected a number" else "Required"
            }
        }
    val crop = Crop(numbers["x"] ?: return null, numbers["y"] ?: return null, numbers["zoom"] ?: return null)
    errors += crop.errors()
    return crop
}

private val CROP_FIELDS = listOf("x", "y", "zoom")

private fun HttpRequest.booleanParam(name: String): Boolean? =
    when (queryParam(name)) {
        null -> null
        "true" -> true
        "false" -> false
        else -> throw HttpException.badRequest("$name is true or false")
    }
