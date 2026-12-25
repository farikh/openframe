package io.github.tycho991.openframe.core.library

import io.github.tycho991.openframe.core.http.HttpException
import io.github.tycho991.openframe.core.http.HttpRequest
import io.github.tycho991.openframe.core.http.MultipartReader
import io.github.tycho991.openframe.core.log.AppLog
import io.github.tycho991.openframe.core.platform.DecoderUnavailableException
import io.github.tycho991.openframe.core.platform.ImageException
import io.github.tycho991.openframe.core.platform.MediaEngine
import io.github.tycho991.openframe.core.platform.MediaFormats
import io.github.tycho991.openframe.core.platform.MediaInfo
import io.github.tycho991.openframe.core.platform.MediaStoreNotifier
import io.github.tycho991.openframe.core.platform.PlatformInfo
import io.github.tycho991.openframe.core.platform.SkipReason
import io.github.tycho991.openframe.core.readAtMost
import java.io.File
import java.util.UUID

/** Changes to the library that come through the API or the display. */
class PhotoLibrary(
    val index: PhotoIndexStore,
    val local: LocalPhotoSource,
    val cache: RenderCache,
    private val engine: MediaEngine,
    private val notifier: MediaStoreNotifier,
    private val platform: PlatformInfo,
    private val log: AppLog,
    /** Where deleted local photos go (spec "Trash for deleted photos"). */
    val trash: TrashStore,
    /** The storage reserve an upload leaves free ([StorageReserve]). */
    val reserveBytes: Long = StorageReserve.MARGIN_BYTES,
) {
    fun setHidden(
        id: String,
        hidden: Boolean,
    ): PhotoEntry = update(id) { it.copy(hidden = hidden) }

    /**
     * Changes the photo's state in one step, so a patch of several fields (hidden state, section) is one change of the
     * library. Allowed for every source: nothing is written to it.
     */
    fun update(
        id: String,
        change: (PhotoEntry) -> PhotoEntry,
    ): PhotoEntry =
        index.edit { edit ->
            val entry = edit.get(id) ?: throw HttpException.notFound("No such photo")
            change(entry).also(edit::put)
        }

    fun setAlbumHidden(
        album: String,
        hidden: Boolean,
    ) = index.edit { edit ->
        // Inside edit the state does not change, and its album list is computed once per state anyway.
        if (album !in index.library.value.albums) throw HttpException.notFound("No such album")
        edit.setAlbumHidden(album, hidden)
    }

    /** What a batch did with each ID: every ID ends in exactly one of the lists (spec "Batch changes"). */
    class BatchResult(
        val processed: List<String>,
        val missing: List<String>,
        val failed: List<String>,
        /** The failed IDs of photos of a remote source, which the frame only reads; the others failed to delete. */
        val readOnly: Set<String> = emptySet(),
    )

    /**
     * Hides or shows the photos with [ids] in one edit, so the library version changes at most once (design decision 8
     * of `library-performance`). Unknown IDs are missing; a photo already in that state counts as processed.
     */
    fun setHiddenAll(
        ids: Collection<String>,
        hidden: Boolean,
    ): BatchResult {
        val processed = ArrayList<String>()
        val missing = ArrayList<String>()
        index.edit { edit ->
            for (id in ids.distinct()) {
                val entry = edit.get(id)
                if (entry == null) {
                    missing += id
                } else {
                    if (entry.hidden != hidden) edit.put(entry.copy(hidden = hidden))
                    processed += id
                }
            }
        }
        return BatchResult(processed, missing, emptyList())
    }

    /**
     * Moves the files of the local photos with [ids] into the folder of [album] (`null`: the photo folder itself), which
     * is created if needed. A path is what a photo is known by, so a moved photo has another ID; its own state (hidden,
     * comment, section, rotation, quarantine) goes with it. As in [restore], the files are renamed and their entries put
     * in one edit under the library's lock, so no scan sees a file without its entry. Unknown IDs are missing, a photo of
     * a remote source and a file that cannot be renamed are failed, a photo that is in the album already is processed
     * without a change. [BatchResult.processed] has the IDs asked for, not the new ones. 503 while the photo folder is
     * unavailable.
     */
    fun moveToAlbum(
        ids: Collection<String>,
        album: String?,
        clientId: String?,
    ): BatchResult {
        if (!local.available()) throw storageUnavailable()
        val processed = ArrayList<String>()
        val missing = ArrayList<String>()
        val failed = ArrayList<String>()
        val readOnly = HashSet<String>()
        val changed = ArrayList<File>()
        synchronized(this) {
            val (dir, created) = albumFolder(album)
            index.edit { edit ->
                for (id in ids.distinct()) {
                    val entry = edit.get(id)
                    if (entry == null) {
                        missing += id
                        continue
                    }
                    if (entry.source != LocalPhotoSource.SOURCE_ID) {
                        failed += id
                        readOnly += id
                        continue
                    }
                    val from = local.fileOf(entry)
                    if (from.parentFile == dir) {
                        processed += id
                        continue
                    }
                    val to = uniqueFile(dir, entry.name)
                    if (!from.isFile || !renameFile(from, to)) {
                        failed += id
                        continue
                    }
                    val path = to.relativeTo(local.root).invariantSeparatorsPath
                    val version = edit.newVersion
                    edit.remove(id)
                    edit.put(
                        entry.copy(
                            id = PhotoEntry.idFor(LocalPhotoSource.SOURCE_ID, path),
                            path = path,
                            version = version,
                            quarantinedVersion = if (entry.quarantined) version else null,
                        ),
                    )
                    changed += from
                    changed += to
                    processed += id
                }
            }
            // An album nothing could be moved to is not left behind; delete() leaves a folder that is not empty.
            removeFolders(created)
        }
        if (changed.isNotEmpty()) {
            notifier.notifyChanged(changed)
            log.i(TAG, "Moved ${changed.size / 2} photos to ${album ?: "no album"} by ${clientId ?: "?"}")
        }
        return BatchResult(processed, missing, failed, readOnly)
    }

    /**
     * Moves the files of the photos with [ids] into the trash and removes them in one edit, with one report to the media
     * store (design decision 4 of `paired-device-guards`, on top of decision 8 of `library-performance`); the renderings
     * go through the index's notification. [clientId] is the deleting device, kept with each trash entry and logged.
     * Unknown IDs are missing; a photo of a remote source, which would come back with the next sync, and a file that
     * cannot be moved are failed; a file already gone has nothing to keep and counts as deleted. While the photo folder
     * is unavailable a missing file says nothing, so a batch with a local photo deletes nothing: 503
     * `storage_unavailable` (spec "Photo folder kept"). A batch of remote and unknown IDs answers as before.
     */
    fun deleteAll(
        ids: Collection<String>,
        clientId: String?,
    ): BatchResult {
        val library = index.library.value
        val distinct = ids.distinct()
        if (distinct.any { library.photos[it]?.source == LocalPhotoSource.SOURCE_ID } && !local.available()) throw storageUnavailable()
        val gone = ArrayList<PhotoEntry>()
        val toMove = ArrayList<String>()
        val missing = ArrayList<String>()
        val failed = ArrayList<String>()
        val readOnly = HashSet<String>()
        for (id in distinct) {
            val entry = library.photos[id]
            when {
                entry == null -> {
                    missing += id
                }

                entry.source != LocalPhotoSource.SOURCE_ID -> {
                    failed += id
                    readOnly += id
                }

                !local.fileOf(entry).exists() -> {
                    gone += entry
                }

                else -> {
                    toMove += id
                }
            }
        }
        // Each record takes the entry as the index has it at the moment of its move, so a change saved meanwhile is kept.
        val moved =
            trash.moveAllIn(
                toMove,
                { id ->
                    index.library.value.photos[id]
                        ?.takeIf { it.source == LocalPhotoSource.SOURCE_ID }
                },
                local::fileOf,
                clientId,
            )
        val movedIds = moved.mapTo(HashSet()) { it.id }
        for (id in toMove) {
            if (id in movedIds) continue
            if (index.library.value.photos[id] == null) missing += id else failed += id
        }
        val deleted = moved + gone
        if (deleted.isNotEmpty()) {
            // Only the entries as they were moved or found gone: one that a restore put at the same path meanwhile has
            // another version and stays (as in the scan's removal step).
            index.edit { edit ->
                for (entry in deleted) if (edit.get(entry.id)?.version == entry.version) edit.remove(entry.id)
            }
            notifier.notifyChanged(deleted.map(local::fileOf))
            for (entry in moved) log.i(TAG, "Moved to trash: ${entry.path} by ${clientId ?: "?"}")
            if (gone.isNotEmpty()) log.i(TAG, "Deleted: ${gone.size} photos whose files were gone already")
        }
        return BatchResult(deleted.map { it.id }, missing, failed, readOnly)
    }

    /**
     * Moves file and removes index entry and rendered sizes: [deleteAll] of one ID. `false` if the photo does not exist,
     * 409 for a photo of a read-only source, 500 if its file cannot be moved, 503 while the photo folder is unavailable.
     */
    fun delete(
        id: String,
        clientId: String?,
    ): Boolean {
        val result = deleteAll(listOf(id), clientId)
        if (result.missing.isNotEmpty()) return false
        if (result.failed.isEmpty()) return true
        // A photo that the frame only reads would come back with the next sync.
        if (id in result.readOnly) {
            throw HttpException(
                409,
                "read_only_source",
                "This photo comes from a remote source and cannot be deleted here. Hide it instead.",
            )
        }
        throw HttpException(500, "delete_failed", "File could not be moved to the trash")
    }

    /** What a restore did with each ID; every ID ends in exactly one of the lists. */
    class RestoreResult(
        /** Trash ID to the ID of the restored photo. */
        val restored: List<Pair<String, String>>,
        val missing: List<String>,
        val failed: List<String>,
    )

    /** A trash entry to restore, with the entry it gets and the decision whether its file was probed. */
    private class Restoring(
        val item: TrashItem,
        val file: File,
        /** The entry without ID, path and version, which the edit assigns. */
        val entry: PhotoEntry,
        /** The saved entry was quarantined and the file is the same: it stays quarantined. */
        val quarantined: Boolean,
    )

    /**
     * Restores the trash entries [ids] (design decision 5 of `paired-device-guards`): an ID that does not have the form
     * of a trash ID, an unknown one and one whose file is gone are missing, a damaged entry, one whose changed file
     * fails its check and one that cannot be put in place are failed and stay in the trash. A file that is the one saved
     * is not probed, so a quarantined photo is never decoded here. Under the library's lock the album levels are resolved
     * against the existing folders and the targets chosen, also against each other; one edit of the index, under the
     * trash's lock, renames the files into place and puts their entries with a new image version, so no scan sees a file
     * before its entry. 503 while the photo folder is unavailable; the route refuses in safe mode.
     */
    fun restore(
        ids: Collection<String>,
        clientId: String?,
    ): RestoreResult {
        if (!local.available()) throw storageUnavailable()
        val missing = ArrayList<String>()
        val failed = ArrayList<String>()
        val candidates = ArrayList<Restoring>()
        for (id in ids.distinct()) {
            // Checked before any File is built from it; read again from its folder, not from a mirror up to an hour old.
            val item = if (TrashStore.PATTERN.matches(id)) trash.fresh(id) else null
            val file = item?.file
            when {
                item == null -> missing += id
                item.damaged || item.path == null -> failed += id
                file == null || !file.isFile -> missing += id
                else -> prepare(item, file)?.let(candidates::add) ?: failed.add(id)
            }
        }
        val restored = ArrayList<Pair<String, PhotoEntry>>()
        val created = ArrayList<File>()
        val renderings =
            synchronized(this) {
                trash.locked {
                    // Resolved for every entry first, also against each other, and then all renamed in one edit. Each album
                    // is resolved once per request.
                    val folders = HashMap<String?, Pair<File, List<File>>>()
                    val targets = LinkedHashMap<Restoring, File>()
                    val taken = HashSet<String>()
                    for (c in candidates) {
                        // Purged or re-stamped since it was read: it is no longer under this ID.
                        if (trash.get(c.item.id) == null) {
                            missing += c.item.id
                            continue
                        }
                        val path = c.item.path!!
                        val album = AlbumPaths.parent(path)
                        try {
                            val (dir, made) = folders[album] ?: albumFolder(album).also { folders[album] = it }
                            created += made
                            val target = uniqueFile(dir, path.substringAfterLast('/')) { it.exists() || it.path.lowercase() in taken }
                            taken += target.path.lowercase()
                            targets[c] = target
                        } catch (e: HttpException) {
                            failed += c.item.id
                        }
                    }
                    index.edit { edit ->
                        for ((c, target) in targets) {
                            if (!c.file.isFile) {
                                missing += c.item.id
                                continue
                            }
                            if (!trash.renameFile(c.file, target)) {
                                failed += c.item.id
                                continue
                            }
                            val path = target.relativeTo(local.root).invariantSeparatorsPath
                            val version = edit.newVersion
                            val entry =
                                c.entry.copy(
                                    id = PhotoEntry.idFor(LocalPhotoSource.SOURCE_ID, path),
                                    path = path,
                                    version = version,
                                    quarantinedVersion = if (c.quarantined) version else null,
                                )
                            edit.put(entry)
                            restored += c.item.id to entry
                        }
                    }
                    // Folders created for an entry that could not be put in place go again; delete() leaves full ones.
                    removeFolders(created.distinct())
                    trash.restored(restored.map { it.first })
                }
            }
        trash.takeRenderings(renderings)
        if (restored.isNotEmpty()) {
            notifier.notifyChanged(restored.map { local.fileOf(it.second) })
            for ((_, entry) in restored) log.i(TAG, "Restored: ${entry.path} by ${clientId ?: "?"}")
        }
        return RestoreResult(restored.map { (trashId, entry) -> trashId to entry.id }, missing, failed)
    }

    /**
     * The entry [item] gets, outside the locks: the saved one if the file is unchanged, else the probed file with the
     * saved state, or hidden without a record. `null` if the probe fails.
     */
    private fun prepare(
        item: TrashItem,
        file: File,
    ): Restoring? {
        val saved = item.record?.entry
        if (saved != null && file.length() == saved.fileSize && file.lastModified() == saved.modifiedMs) {
            return Restoring(item, file, saved, quarantined = saved.quarantined)
        }
        val probed =
            try {
                local.read(item.path!!, file)
            } catch (e: Exception) {
                log.w(TAG, "Trash entry ${item.id} could not be restored: its file failed the check (${e.message})")
                return null
            }
        val entry = if (saved != null) probed.withStateOf(saved) else probed.copy(hidden = true)
        return Restoring(item, file, entry, quarantined = false)
    }

    private fun storageUnavailable() =
        HttpException(
            503,
            "storage_unavailable",
            "The photo folder is not available; is the storage mounted?",
        )

    /**
     * Upload of photos and videos by `multipart/form-data` with an optional field `album` and files
     * in the field `file`. Streamed into a hidden folder inside the photo folder, moved
     * only after all files have been checked. All or nothing.
     */
    fun upload(request: HttpRequest): List<PhotoEntry> {
        val boundary =
            MultipartReader.boundaryOf(request.header("content-type"))
                ?: throw HttpException(415, "unsupported_media_type", "Expected multipart/form-data")
        val root = local.root
        if (!local.available()) throw storageUnavailable()
        val staging = File(root, STAGING).apply { mkdirs() }
        // The announced length deletes nothing from the trash, but counts what the trash could free while the body is
        // written: a client could announce any length for a body that never comes (design decision 9).
        request.contentLength?.let { length ->
            if (platform.freeBytes(root) - length < reserveBytes &&
                platform.freeBytes(root) + trash.reclaimableBytes(root) - length < reserveBytes
            ) {
                throw insufficientStorage()
            }
        }
        val staged = mutableListOf<Staged>()
        var album: String? = null
        try {
            val reader = MultipartReader(request.bodyStream(), boundary)
            while (true) {
                val part = reader.next() ?: break
                when {
                    part.name == "album" && part.filename == null -> {
                        album = sanitizeAlbum(part.body.readAtMost(1024).toString(Charsets.UTF_8))
                    }

                    part.name == "file" && part.filename != null -> {
                        val tmp = File(staging, UUID.randomUUID().toString() + PART)
                        val name = sanitizeName(part.filename)
                        staged += Staged(name, tmp)
                        if (!copyWithSpaceCheck(part.body, tmp, root)) throw tooLarge(name, tmp)
                    }

                    else -> {
                        part.body.skip(Long.MAX_VALUE)
                    }
                }
            }
            if (staged.isEmpty()) throw HttpException.badRequest("No file in the field file")
            for (s in staged) s.info = check(s)
            return moveAll(staged, album)
        } finally {
            staged.forEach { it.tmp.delete() }
        }
    }

    /**
     * Deletes the partial files of uploads that a crash, a kill or an update interrupted (spec "Partial uploads after
     * a crash"). At the start, before the server accepts uploads.
     */
    fun removePartialUploads() {
        if (!local.available()) return
        val parts = File(local.root, STAGING).listFiles { f -> f.isFile && f.name.endsWith(PART) }.orEmpty()
        val removed = parts.count { it.delete() }
        if (removed > 0) log.i(TAG, "$removed partial uploads removed")
    }

    private class Staged(
        val name: String,
        val tmp: File,
    ) {
        var info: MediaInfo? = null
    }

    private fun check(s: Staged): MediaInfo {
        val format = MediaFormats.detect(s.tmp) ?: throw unsupported(s.name)
        return try {
            engine.probe(s.tmp)
        } catch (e: ImageException) {
            if (e.reason == SkipReason.TOO_LARGE) {
                if (format.isVideo) throw videoTooLarge(s.name)
                throw HttpException(415, "image_too_large", "${s.name} is too large: ${e.message}")
            }
            if (e.reason == SkipReason.CRASHED) log.w(TAG, "Upload of ${s.name} refused: it made the decoder crash")
            // Spec `web-admin`, "Upload in the interface" › Video the frame cannot play: the interface says why.
            if (format.isVideo && e.reason == SkipReason.UNSUPPORTED) {
                throw HttpException(415, "unsupported_video", "${s.name} is a video this frame cannot play")
            }
            throw unsupported(s.name)
        } catch (e: DecoderUnavailableException) {
            throw HttpException(503, "decoder_unavailable", "The decoder is not available; try again later")
        }
    }

    /** Renames a staged file into place; a test makes it fail. */
    @Volatile
    internal var renameFile: (File, File) -> Boolean = { from, to -> from.renameTo(to) }

    /**
     * Puts all [staged] files in place, all or nothing (design decision 9 of `library-performance`): under one lock the
     * targets of all files are resolved, also against each other, and then all are renamed; if one rename fails, the
     * ones already renamed are deleted before anything is indexed. Then one edit adds all of them, and one report goes
     * to the media store.
     */
    private fun moveAll(
        staged: List<Staged>,
        album: String?,
    ): List<PhotoEntry> {
        // Concurrent uploads with the same name must not overwrite each other.
        val targets =
            synchronized(this) {
                val (dir, created) = albumFolder(album)
                val taken = HashSet<String>()
                val targets =
                    staged.map { s ->
                        val name = if (MediaFormats.hasMediaExtension(s.name)) s.name else "${s.name}.${s.info!!.format.extension}"
                        // Compared without letter case: the photo folder of the reference devices does not tell it apart.
                        uniqueFile(dir, name) { it.exists() || it.name.lowercase() in taken }.also { taken += it.name.lowercase() }
                    }
                val moved = ArrayList<File>()
                for ((s, target) in staged.zip(targets)) {
                    if (!renameFile(s.tmp, target)) {
                        moved.forEach { it.delete() }
                        // Folders this upload created go as well, deepest first; delete() leaves one that is not empty.
                        removeFolders(created)
                        throw HttpException(500, "move_failed", "File could not be put in place")
                    }
                    moved += target
                }
                targets
            }
        val entries = local.addAll(staged.zip(targets).map { (s, target) -> target to s.info!! })
        notifier.notifyChanged(targets)
        entries.forEach { log.i(TAG, "Uploaded: ${it.path}") }
        return entries
    }

    /** The names in a folder; a test makes the photo folder behave as one that does not tell letter case apart. */
    @Volatile
    internal var listNames: (File) -> Array<String>? = { it.list() }

    /**
     * The folder of [album], created if needed, and the folders created for it, top first. Each level is resolved from
     * the listing of its parent: the same name if it is there, else a folder whose name differs only in letter case
     * (spec "Upload into an album in another letter case"), else a new one. Never by `exists()`, which says yes for
     * `holiday` on the frames' file system when only `Holiday` is there, so that the index path would not match the
     * listing of the next scan. A level that exists as a file is 400 `invalid_album`.
     */
    private fun albumFolder(album: String?): Pair<File, List<File>> {
        var dir = local.root
        val levels = ArrayList<File>()
        if (album != null) {
            for (level in album.split('/')) {
                val names =
                    when {
                        // Below a level that is still to be created there is nothing.
                        !dir.exists() -> emptyArray()

                        !dir.isDirectory -> throw invalidAlbum()

                        // A folder that cannot be listed says nothing about what is in it.
                        else -> listNames(dir) ?: throw HttpException(500, "album_unreadable", "The album folder could not be read")
                    }
                val name =
                    when {
                        level in names -> level
                        else -> names.firstOrNull { it.equals(level, ignoreCase = true) && File(dir, it).isDirectory } ?: level
                    }
                dir = File(dir, name)
                levels += dir
            }
        }
        // Level by level, so that only folders this upload really created are recorded, never an existing file.
        val created = ArrayList<File>()
        for (level in levels) {
            if (!level.exists() && level.mkdir()) created += level
            if (!level.isDirectory) {
                removeFolders(created)
                throw invalidAlbum()
            }
        }
        return dir to created
    }

    /** Deletes the folders this upload created, deepest first: only folders, and only empty ones. */
    private fun removeFolders(created: List<File>) {
        created.asReversed().forEach { if (it.isDirectory) it.delete() }
    }

    private fun invalidAlbum() =
        HttpException(
            400,
            "invalid_album",
            "The album path is invalid",
            mapOf("album" to "A level of the album path is a file in the photo folder"),
        )

    /**
     * Copies one part to [target], checking the storage reserve on the way. Stops and returns `false` once the part has
     * more than [maxPartBytes] (design decision 8 of `video-support`): no file the library takes is that large.
     */
    private fun copyWithSpaceCheck(
        input: java.io.InputStream,
        target: File,
        root: File,
    ): Boolean {
        val buf = ByteArray(64 * 1024)
        var sinceCheck = 0L
        var total = 0L
        val limit = maxPartBytes
        target.outputStream().use { out ->
            while (true) {
                // At most one byte over the limit is read, enough to know the part is too large.
                val n = input.read(buf, 0, minOf(buf.size.toLong(), limit + 1 - total).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                if (total > limit) return false
                sinceCheck += n
                if (sinceCheck >= SPACE_CHECK_BYTES) {
                    sinceCheck = 0
                    ensureRoom(root)
                }
            }
        }
        ensureRoom(root)
        return true
    }

    /** The most bytes one part of an upload may have; a test makes it smaller. */
    @Volatile
    internal var maxPartBytes: Long = MediaEngine.MAX_VIDEO_BYTES

    /**
     * The 415 for a part over [maxPartBytes], after its file [tmp] is removed: `image_too_large` if its first bytes are an
     * image, which the pixel limit would refuse anyway, else `video_too_large` (spec "Video size limit" › Upload over the
     * limit).
     */
    private fun tooLarge(
        name: String,
        tmp: File,
    ): HttpException {
        val format = runCatching { MediaFormats.detect(tmp) }.getOrNull()
        tmp.delete()
        if (format != null && !format.isVideo) return HttpException(415, "image_too_large", "$name is too large")
        return videoTooLarge(name)
    }

    private fun videoTooLarge(name: String) =
        HttpException(415, "video_too_large", "$name is larger than ${MediaEngine.MAX_VIDEO_BYTES / (1L shl 30)} GiB")

    /** Below the storage reserve, old trash entries make room if they free enough (design decision 9); else 507. */
    private fun ensureRoom(root: File) {
        if (platform.freeBytes(root) >= reserveBytes) return
        if (!trash.makeRoom(root, reserveBytes)) throw insufficientStorage()
    }

    private fun insufficientStorage() =
        HttpException(
            507,
            "insufficient_storage",
            "Not enough storage: less than the storage reserve of ${reserveBytes / StorageReserve.MIB} MiB would remain free after the upload.",
        )

    private fun unsupported(name: String) = HttpException(415, "unsupported_format", "$name has no supported format")

    companion object {
        private const val SPACE_CHECK_BYTES = 4L * 1024 * 1024
        private const val STAGING = ".upload"
        private const val PART = ".part"
        private const val TAG = "library"
        private const val FORBIDDEN = "<>:\"/\\|?*"

        /** The most bytes of UTF-8 an uploaded file's name keeps, below the limit of 255 for ` (n)` and an extension. */
        const val MAX_NAME_BYTES = 200

        /**
         * File name without path and without characters that lead outside the target folder or upset file systems, at
         * most [MAX_NAME_BYTES] bytes of UTF-8 with its image or video extension kept, cut at code point boundaries (design
         * decision 9 of `library-performance`). A long extension of another kind counts as part of the stem.
         */
        fun sanitizeName(raw: String): String {
            val base = cleanLevel(raw.substringAfterLast('/').substringAfterLast('\\'))
            val extension = if (MediaFormats.hasMediaExtension(base)) "." + base.substringAfterLast('.') else ""
            val stem = cutToBytes(base.dropLast(extension.length), MAX_NAME_BYTES - utf8Bytes(extension)).trimEnd()
            return if (stem.isEmpty()) "upload$extension" else stem + extension
        }

        /** [text] cut at a code point boundary to at most [maxBytes] bytes of UTF-8. */
        internal fun cutToBytes(
            text: String,
            maxBytes: Int,
        ): String {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val codePoint = text.codePointAt(i)
                bytes += utf8Bytes(codePoint)
                if (bytes > maxBytes) break
                i += Character.charCount(codePoint)
            }
            return text.substring(0, i)
        }

        private fun utf8Bytes(codePoint: Int): Int =
            when {
                codePoint < 0x80 -> 1
                codePoint < 0x800 -> 2
                codePoint < 0x10000 -> 3
                else -> 4
            }

        private fun utf8Bytes(text: String): Int {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val codePoint = text.codePointAt(i)
                bytes += utf8Bytes(codePoint)
                i += Character.charCount(codePoint)
            }
            return bytes
        }

        /** [text] cut to at most [n] UTF-16 units, but never inside a surrogate pair. */
        private fun takeUnits(
            text: String,
            n: Int,
        ): String {
            if (text.length <= n) return text
            val end = if (Character.isHighSurrogate(text[n - 1])) n - 1 else n
            return text.substring(0, end)
        }

        /**
         * One folder level or file name without forbidden characters and without leading dots, so it
         * is neither hidden nor `.` or `..`. Dots and spaces are trimmed together: `.. ..` is empty.
         */
        private fun cleanLevel(raw: String): String =
            raw
                .filter { it >= ' ' && it !in FORBIDDEN }
                .trimStart { it == '.' || it.isWhitespace() }
                .trimEnd()

        const val MAX_ALBUM_PATH = 255

        /** UTF-16 units of one album level; a longer level is cut. */
        const val MAX_ALBUM_LEVEL = 64

        /**
         * Album path below the photo folder, `null` for no album. Each level is sanitized on its own,
         * so empty levels, `.` and `..` disappear; more than [MAX_ALBUM_PATH] characters is 400.
         */
        fun sanitizeAlbum(raw: String): String? {
            val path =
                raw
                    .split('/')
                    .map { takeUnits(cleanLevel(it), MAX_ALBUM_LEVEL).trimEnd() }
                    .filter { it.isNotEmpty() }
                    .joinToString("/")
            if (path.length > MAX_ALBUM_PATH) {
                throw HttpException(
                    400,
                    "invalid_album",
                    "The album path is too long",
                    mapOf("album" to "At most $MAX_ALBUM_PATH characters"),
                )
            }
            return path.ifEmpty { null }
        }

        /** [name] in [dir], or `name (n).ext` with the first `n` for which [taken] is false. */
        fun uniqueFile(
            dir: File,
            name: String,
            taken: (File) -> Boolean = { it.exists() },
        ): File {
            val stem = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "")
            var candidate = File(dir, name)
            var n = 1
            while (taken(candidate)) {
                candidate = File(dir, if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext")
                n++
            }
            return candidate
        }
    }
}
