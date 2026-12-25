package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.nextcloud.LimitedResponseStream
import io.github.tycho991.openframe.core.platform.ImageException
import io.github.tycho991.openframe.core.platform.MediaFormat
import io.github.tycho991.openframe.core.platform.MediaFormats
import io.github.tycho991.openframe.core.platform.SkipReason
import io.github.tycho991.openframe.core.readFully
import io.github.tycho991.openframe.core.sources.Connection
import io.github.tycho991.openframe.core.sources.DownloadLimits
import io.github.tycho991.openframe.core.sources.RemoteFile
import io.github.tycho991.openframe.core.sources.RemoteFolder
import io.github.tycho991.openframe.core.sources.SourceException
import io.github.tycho991.openframe.core.sources.SourceLimits
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

/** What a Drive folder is, read once before it is stored. */
data class DriveFolderInfo(
    val name: String,
    val isFolder: Boolean,
)

/**
 * A folder in Google Drive. Drive knows its files by ID and allows several of the same name, while a source knows them
 * by path: names are made into paths here, and the ID travels in the entity tag, with which a file is found again after
 * a restart. Subfolders are walked within the limits of [SourceLimits].
 */
abstract class DriveFolder(
    protected val http: DriveHttp,
    private val root: DriveLink,
    /** The configured folder below the root as `/a/b` (`/` for the root). */
    private val folder: String,
) : RemoteFolder {
    /** The files and folders directly in the folder [id], completely or a [SourceException]. */
    protected abstract fun children(
        id: String,
        resourceKey: String,
        cancelled: () -> Boolean,
    ): List<DriveItem>

    /** The request for the content of a file as it was uploaded. */
    protected abstract fun original(ref: FileRef): Request

    /** The request for Google's JPEG of an image, `null` if there is none. */
    protected abstract fun preview(ref: FileRef): Request?

    /** Throws if [response] refuses more than the one file, such as a request to wait. */
    protected abstract fun checkRefusal(response: Response)

    /** Reads the root once, before the folder is stored. Throws [SourceException]. */
    abstract fun probe(): DriveFolderInfo

    /** How a file is found again: its ID, what changes with its content, and its resource key, as one entity tag. */
    protected data class FileRef(
        val id: String,
        val revision: String,
        val resourceKey: String,
    ) {
        val etag: String get() = "$id:$revision:$resourceKey"

        companion object {
            fun parse(etag: String): FileRef? {
                val parts = etag.split(':')
                return if (parts.size == 3 && parts[0].isNotEmpty()) FileRef(parts[0], parts[1], parts[2]) else null
            }
        }
    }

    private class Folder(
        val id: String,
        val resourceKey: String,
        val path: String,
        val depth: Int,
    )

    override fun list(
        recursive: Boolean,
        cancelled: () -> Boolean,
    ): List<RemoteFile> {
        val found = ArrayList<Pair<String, DriveItem>>()
        val queue = ArrayDeque(listOf(start(cancelled)))
        // A folder can only be in one place, but nothing of the answers is relied on for the walk to end.
        val seen = hashSetOf(queue.first().id)
        var chars = 0L
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (item in read(current.id, current.resourceKey, cancelled)) {
                val name = fileName(item)
                val path = if (current.path.isEmpty()) name else "${current.path}/$name"
                if (path.length > SourceLimits.PATH_CHARS) {
                    throw limit("A path in the folder is longer than ${SourceLimits.PATH_CHARS} characters")
                }
                chars += path.length + item.id.length + item.revision.length
                if (chars > SourceLimits.LISTING_CHARS) throw limit("The names in the folder are too long together")
                if (item.isFolder) {
                    if (!recursive || !seen.add(item.id)) continue
                    if (current.depth + 1 > SourceLimits.DEPTH) {
                        throw limit("The folder has more than ${SourceLimits.DEPTH} levels of subfolders")
                    }
                    if (seen.size > SourceLimits.FOLDERS) throw limit("The folder has more than ${SourceLimits.FOLDERS} subfolders")
                    queue.add(Folder(item.id, item.resourceKey, path, current.depth + 1))
                } else {
                    if (found.size >= SourceLimits.FILES) throw limit("The folder has more than ${SourceLimits.FILES} files")
                    found += path to item
                }
            }
        }
        return unique(found)
    }

    /** The configured folder, found from the root by its names. */
    private fun start(cancelled: () -> Boolean): Folder {
        var id = root.folderId
        var key = root.resourceKey
        for (segment in folder.split('/').filter { it.isNotEmpty() }) {
            val next =
                read(id, key, cancelled).filter { it.isFolder && fileName(it) == segment }.minByOrNull { it.id }
                    ?: throw SourceException(SourceException.Kind.NOT_FOUND, "The folder $folder was not found in the Google Drive folder")
            id = next.id
            key = next.resourceKey
        }
        return Folder(id, key, "", 0)
    }

    private fun read(
        id: String,
        resourceKey: String,
        cancelled: () -> Boolean,
    ): List<DriveItem> {
        if (cancelled()) throw SourceException(SourceException.Kind.UNREACHABLE, "The listing was ended: the source was removed")
        return children(id, resourceKey, cancelled)
    }

    /** One path per file: of several files with the same path, all but the one with the first ID get theirs in the name. */
    private fun unique(found: List<Pair<String, DriveItem>>): List<RemoteFile> {
        val taken = found.mapTo(HashSet()) { it.first }
        val out = ArrayList<RemoteFile>(found.size)
        for ((path, items) in found.groupBy({ it.first }, { it.second })) {
            items.distinctBy { it.id }.sortedBy { it.id }.forEachIndexed { i, item ->
                val own = if (i == 0) path else unused(path, item.id, taken)
                out += RemoteFile(own, FileRef(item.id, item.revision, item.resourceKey).etag, item.size, item.modifiedMs)
            }
        }
        return out
    }

    /** [path] with [id] in the name, and a number if a file is called that already; added to [taken]. */
    private fun unused(
        path: String,
        id: String,
        taken: MutableSet<String>,
    ): String {
        val dot = path.lastIndexOf('.').takeIf { it > path.lastIndexOf('/') } ?: path.length
        val stem = "${path.substring(0, dot)} ($id)"
        val extension = path.substring(dot)
        return generateSequence(1) { it + 1 }
            .map { n -> if (n == 1) "$stem$extension" else "$stem ($n)$extension" }
            .first(taken::add)
    }

    /** The name as one segment of a path, with an extension for an image or video that has none in Drive. */
    private fun fileName(item: DriveItem): String {
        val clean =
            item.name
                .map { if (it == '/' || it < ' ') '_' else it }
                .joinToString("")
                .trim()
        val name = if (clean.isEmpty() || clean == "." || clean == "..") "_" else clean
        if (item.isFolder || MediaFormats.hasMediaExtension(name)) return name
        val format = MediaFormat.entries.firstOrNull { it.mimeType == item.mimeType } ?: return name
        return "$name.${format.extension}"
    }

    /**
     * The file as it was uploaded, with its capture date and full size. For an image that this device cannot decode (HEIC
     * on an old frame), or that Google does not hand out as a file, Google's JPEG of it. The answer is never an entity
     * tag of the file, so the caller compares the dimensions.
     */
    override fun download(
        file: RemoteFile,
        target: File,
        limits: DownloadLimits,
    ): String? {
        val ref =
            FileRef.parse(file.etag)
                ?: throw SourceException(SourceException.Kind.CHANGED, "${file.path} has to be listed again")
        var refused: ImageException? = null
        try {
            if (fetch(original(ref), file, target, limits)) return null
        } catch (e: ImageException) {
            refused = e
        }
        if (!MediaFormats.hasVideoExtension(file.path)) {
            val request = preview(ref)
            if (request != null && fetch(request, file, target, limits)) return null
        }
        throw refused ?: SourceException(SourceException.Kind.NOT_FOUND, "Google Drive does not hand out ${file.path}")
    }

    /** Writes the answer to [target]; `false` if Google refuses this file or answers with a page instead of it. */
    private fun fetch(
        request: Request,
        file: RemoteFile,
        target: File,
        limits: DownloadLimits,
    ): Boolean =
        http.execute(request, SourceLimits.DOWNLOAD_MS).use { response ->
            if (response.code == 403 || response.code == 404) {
                checkRefusal(response)
                return false
            }
            http.requireSuccess(response, "The file ${file.path}")
            val body = response.body ?: return false
            if (body.contentType()?.subtype == "html") return false
            val tolerance = SourceLimits.DOWNLOAD_TOLERANCE_BYTES
            val announced = body.contentLength()
            if (file.size > 0 && announced > file.size + tolerance) {
                throw SourceException(SourceException.Kind.CHANGED, "${file.path} was replaced in Google Drive after the listing")
            }
            val cap =
                when {
                    file.size > 0 -> file.size + tolerance
                    announced >= 0 -> announced + tolerance
                    else -> limits.unknownSizeBytes
                }
            val room = limits.roomBytes()
            if (announced > room) {
                throw SourceException(SourceException.Kind.STORAGE, "Not enough free storage on the frame for ${file.path}")
            }
            val stream =
                LimitedResponseStream(
                    body.byteStream(),
                    http.clock,
                    "The download of ${file.path}",
                    cap,
                    SourceLimits.DOWNLOAD_MS,
                    room,
                    limits.cancelled,
                )
            var complete = false
            try {
                stream.use { input ->
                    val header = ByteArray(HEADER_BYTES)
                    val n = input.readFully(header)
                    if (!limits.acceptHeader(header.copyOf(n))) {
                        throw ImageException(SkipReason.UNSUPPORTED, "The format of ${file.path} cannot be decoded on this device")
                    }
                    write(target, header, n, input, file.path)
                }
                complete = true
            } catch (e: IOException) {
                throw http.bodyFailure(e, request.url)
            } finally {
                if (!complete) target.delete()
            }
            return true
        }

    /** Writes [header] and the rest of [input]. A failure to write is the frame's own, such as a full storage. */
    private fun write(
        target: File,
        header: ByteArray,
        headerBytes: Int,
        input: LimitedResponseStream,
        path: String,
    ) {
        fun <T> local(block: () -> T): T =
            try {
                block()
            } catch (e: IOException) {
                throw SourceException(SourceException.Kind.STORAGE, "The frame could not store $path (${e.message})", e)
            }
        val output = local { FileOutputStream(target) }
        try {
            local { output.write(header, 0, headerBytes) }
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                local { output.write(buffer, 0, read) }
            }
        } finally {
            local { output.close() }
        }
    }

    protected fun get(url: HttpUrl): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()

    private fun limit(message: String) = SourceException(SourceException.Kind.LIMIT, message)

    private companion object {
        const val USER_AGENT = "openframe"
        const val HEADER_BYTES = 32
        const val BUFFER = 16 * 1024
    }
}

/** A folder shared with "anyone with the link", read without an account from the pages Google shows for it. */
class PublicDriveFolder(
    http: DriveHttp,
    private val link: DriveLink,
    folder: String,
) : DriveFolder(http, link, folder) {
    override fun children(
        id: String,
        resourceKey: String,
        cancelled: () -> Boolean,
    ): List<DriveItem> = DrivePage.items(page(id, resourceKey, cancelled))

    override fun probe(): DriveFolderInfo {
        val html = page(link.folderId, link.resourceKey) { false }
        // Read as a folder, or it is no source: the same rule as in every sync.
        DrivePage.items(html)
        return DriveFolderInfo(DrivePage.title(html), isFolder = true)
    }

    private fun page(
        id: String,
        resourceKey: String,
        cancelled: () -> Boolean,
    ): String {
        val url = "${DriveLink.SERVER_URL}/embeddedfolderview".toHttpUrl().withFile(id, resourceKey)
        return http.execute(get(url).build(), SourceLimits.LISTING_MS).use { response ->
            http.requireSuccess(response, "The Google Drive folder")
            http.text(response, "The page of the Google Drive folder", cancelled)
        }
    }

    override fun original(ref: FileRef): Request =
        get(
            "https://drive.usercontent.google.com/download"
                .toHttpUrl()
                .withFile(ref.id, ref.resourceKey)
                .newBuilder()
                .addQueryParameter("export", "download")
                // Without it Google asks first whether to load a large file it did not scan for viruses.
                .addQueryParameter("confirm", "t")
                .build(),
        ).build()

    override fun preview(ref: FileRef): Request =
        get(
            "${DriveLink.SERVER_URL}/thumbnail"
                .toHttpUrl()
                .withFile(ref.id, ref.resourceKey)
                .newBuilder()
                .addQueryParameter("sz", "w$PREVIEW_WIDTH")
                .build(),
        ).build()

    override fun checkRefusal(response: Response) = Unit

    private fun HttpUrl.withFile(
        id: String,
        resourceKey: String,
    ): HttpUrl =
        newBuilder()
            .addQueryParameter("id", id)
            .apply { if (resourceKey.isNotEmpty()) addQueryParameter("resourcekey", resourceKey) }
            .build()

    internal companion object {
        const val PREVIEW_WIDTH = 1920
    }
}

/** A folder shared only with a service account, read through Google's documented Drive API. */
class AccountDriveFolder(
    http: DriveHttp,
    private val account: Connection.DriveAccount,
    private val tokens: DriveTokens,
    folder: String,
) : DriveFolder(http, DriveLink(account.folderId, account.resourceKey), folder) {
    override fun list(
        recursive: Boolean,
        cancelled: () -> Boolean,
    ): List<RemoteFile> {
        // Google lists a folder that is no longer shared, or is in the trash, as an empty one: its photos would vanish.
        probe()
        return super.list(recursive, cancelled)
    }

    override fun probe(): DriveFolderInfo {
        val json = call(file(account.folderId).addQueryParameter("fields", "name,mimeType,trashed").build(), "The Google Drive folder")
        if (json.string("trashed") == "true") {
            throw SourceException(SourceException.Kind.NOT_FOUND, "The Google Drive folder is in the trash")
        }
        return DriveFolderInfo(json.string("name").orEmpty(), json.string("mimeType") == FOLDER_TYPE)
    }

    override fun children(
        id: String,
        resourceKey: String,
        cancelled: () -> Boolean,
    ): List<DriveItem> {
        val items = ArrayList<DriveItem>()
        var next: String? = null
        do {
            if (cancelled()) throw SourceException(SourceException.Kind.UNREACHABLE, "The listing was ended: the source was removed")
            val url =
                FILES
                    .toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("q", "'$id' in parents and trashed = false")
                    .addQueryParameter("pageSize", "1000")
                    .addQueryParameter("supportsAllDrives", "true")
                    .addQueryParameter("includeItemsFromAllDrives", "true")
                    .addQueryParameter(
                        "fields",
                        "nextPageToken,incompleteSearch,files(id,name,mimeType,md5Checksum,size,modifiedTime,resourceKey)",
                    )
            next?.let { url.addQueryParameter("pageToken", it) }
            val json = call(url.build(), "The Google Drive folder", resourceKeys(id, resourceKey), cancelled)
            val files = json["files"] as? JsonArray
            if (files == null || json.string("incompleteSearch") == "true") {
                throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive did not list the folder completely")
            }
            files.mapTo(items) { item(it as? JsonObject) }
            if (items.size > SourceLimits.FILES) {
                throw SourceException(SourceException.Kind.LIMIT, "The folder has more than ${SourceLimits.FILES} files")
            }
            next = json.string("nextPageToken")
        } while (next != null)
        return items
    }

    private fun item(json: JsonObject?): DriveItem {
        val id = json?.string("id")
        val name = json?.string("name")
        if (id == null || name == null) {
            throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive listed a file without an ID or a name")
        }
        val type = json.string("mimeType").orEmpty()
        return DriveItem(
            id = id,
            name = name,
            isFolder = type == FOLDER_TYPE,
            mimeType = type,
            revision = json.string("md5Checksum").orEmpty(),
            resourceKey = json.string("resourceKey").orEmpty(),
            size = json.string("size")?.toLongOrNull() ?: 0,
            modifiedMs = json.string("modifiedTime")?.let(::millis) ?: 0,
        )
    }

    private fun millis(time: String): Long? =
        try {
            Instant.parse(time).toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }

    override fun original(ref: FileRef): Request =
        authorized(file(ref.id).addQueryParameter("alt", "media").build(), resourceKeys(ref.id, ref.resourceKey))

    override fun preview(ref: FileRef): Request? {
        val json =
            try {
                call(
                    file(ref.id).addQueryParameter("fields", "thumbnailLink").build(),
                    "The file",
                    resourceKeys(ref.id, ref.resourceKey),
                )
            } catch (e: SourceException) {
                if (e.kind == SourceException.Kind.NOT_FOUND) return null
                throw e
            }
        val link = json.string("thumbnailLink")?.replace(THUMBNAIL_SIZE, "=s${PublicDriveFolder.PREVIEW_WIDTH}") ?: return null
        val url = link.toHttpUrl()
        // The token goes with it, so only to the host that Google serves thumbnails from.
        if (!url.isHttps || !url.host.endsWith(".googleusercontent.com")) return null
        return authorized(url)
    }

    override fun checkRefusal(response: Response) {
        if (response.code == 403) throwUnlessFile(http.text(response, "The answer of Google Drive"))
    }

    private fun file(id: String): HttpUrl.Builder =
        FILES
            .toHttpUrl()
            .newBuilder()
            .addPathSegment(id)
            .addQueryParameter("supportsAllDrives", "true")

    private fun resourceKeys(
        id: String,
        key: String,
    ): String? = if (key.isEmpty()) null else "$id/$key"

    private fun authorized(
        url: HttpUrl,
        resourceKeys: String? = null,
    ): Request =
        get(url)
            .header("Authorization", "Bearer ${tokens.tokenFor(account)}")
            .apply { resourceKeys?.let { header("X-Goog-Drive-Resource-Keys", it) } }
            .build()

    /** One call of the API. A token that Google no longer accepts is replaced once. */
    private fun call(
        url: HttpUrl,
        what: String,
        resourceKeys: String? = resourceKeys(account.folderId, account.resourceKey),
        cancelled: () -> Boolean = { false },
    ): JsonObject {
        var response = http.execute(authorized(url, resourceKeys), SourceLimits.LISTING_MS)
        if (response.code == 401) {
            response.close()
            tokens.forget(account)
            response = http.execute(authorized(url, resourceKeys), SourceLimits.LISTING_MS)
        }
        response.use {
            if (it.code == 403) throwUnlessFile(http.text(it, "The answer of Google Drive"))
            http.requireSuccess(it, what)
            val text = http.text(it, "The answer of Google Drive", cancelled)
            return try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (e: SerializationException) {
                null
            } ?: throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive sent an answer that is no JSON object")
        }
    }

    /** A 403 has many reasons: too many requests and a project without the Drive API are not about one file. */
    private fun throwUnlessFile(answer: String) {
        if (LIMIT_REASONS.any { it in answer }) {
            throw SourceException(SourceException.Kind.THROTTLED, "Google Drive asks to wait before the next request")
        }
        if (OFF_REASONS.any { it in answer }) {
            throw SourceException(
                SourceException.Kind.NOT_READABLE,
                "The Google Drive API is not switched on in the project of the service account",
            )
        }
    }

    private companion object {
        const val FILES = "https://www.googleapis.com/drive/v3/files"
        const val FOLDER_TYPE = "application/vnd.google-apps.folder"
        val THUMBNAIL_SIZE = Regex("=s\\d+(-[a-z]+)*$")
        val LIMIT_REASONS = listOf("rateLimitExceeded", "userRateLimitExceeded", "dailyLimitExceeded")
        val OFF_REASONS = listOf("accessNotConfigured", "SERVICE_DISABLED")
    }
}
