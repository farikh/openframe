package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.ValidationException
import io.github.tycho991.openframe.core.http.HttpException
import io.github.tycho991.openframe.core.sources.Connection
import io.github.tycho991.openframe.core.sources.SourceConfigStore
import io.github.tycho991.openframe.core.sources.SourceException
import io.github.tycho991.openframe.core.sources.SourceRegistry
import io.github.tycho991.openframe.core.sources.StoredSource

/** Adds a Google Drive folder as a source: it is read once before anything is stored. */
class DriveConnector(
    private val sources: SourceRegistry,
    private val clients: DriveClients,
) {
    /**
     * Adds the folder of [link], read with the key file [serviceAccountKey] or, without one, as shared by link. Throws
     * [ValidationException] for a field, a 400 for a folder that cannot be read, a 409 for a folder that is a source
     * already or a full frame, and a 502 if Google does not answer.
     */
    @Synchronized
    fun add(
        link: String,
        serviceAccountKey: String?,
        name: String?,
    ): StoredSource {
        val errors = LinkedHashMap<String, String>()
        val parsed = DriveLink.parse(link)
        if (parsed == null) errors["link"] = "The link of a Google Drive folder"
        val normalizedName = name?.let(SourceConfigStore::normalizeName)
        if (name != null && normalizedName == null) errors["name"] = "1 to ${StoredSource.NAME_MAX_LENGTH} characters"
        val key = serviceAccountKey?.let(ServiceAccountKey::parse)
        if (serviceAccountKey != null && key == null) errors["serviceAccountKey"] = "The JSON key file of a Google service account"
        if (parsed == null || errors.isNotEmpty()) throw ValidationException(errors)

        val stored = sources.configs.sources.value
        if (stored.any { folderOf(it.connection) == parsed.folderId }) {
            throw HttpException(409, "source_exists", "This folder is a source already")
        }
        if (stored.size >= StoredSource.MAX_SOURCES) throw SourceConfigStore.tooMany()
        val connection =
            if (key == null) {
                Connection.DriveLinkShare(DriveLink.SERVER_URL, parsed.folderId, parsed.resourceKey)
            } else {
                Connection.DriveAccount(DriveLink.SERVER_URL, parsed.folderId, parsed.resourceKey, key.email, key.privateKey)
            }
        val info =
            try {
                clients.folder(connection, "/").probe()
            } catch (e: SourceException) {
                throw refusal(e, withKey = key != null)
            }
        if (!info.isFolder) {
            throw HttpException(400, "share_not_a_folder", "The link is one of a single file", mapOf("link" to "Not a folder"))
        }
        val shownName = normalizedName ?: SourceConfigStore.normalizeName(info.name) ?: DriveLink.HOST
        return sources.add(StoredSource(sources.configs.newId(), DriveKind.ID, shownName, connection, folder = "/"))
    }

    private fun refusal(
        e: SourceException,
        withKey: Boolean,
    ): HttpException =
        when (e.kind) {
            SourceException.Kind.NOT_FOUND -> {
                notShared(e)
            }

            // Without a key it is the folder that Google refuses, with one it is the key.
            SourceException.Kind.UNAUTHORIZED -> {
                if (withKey) {
                    HttpException(400, "drive_key_refused", e.message.orEmpty(), mapOf("serviceAccountKey" to "Refused by Google"))
                } else {
                    notShared(e)
                }
            }

            SourceException.Kind.NOT_READABLE -> {
                HttpException(400, "drive_api_disabled", e.message.orEmpty(), mapOf("serviceAccountKey" to "Drive API is off"))
            }

            else -> {
                HttpException(502, "drive_unreachable", e.message.orEmpty())
            }
        }

    private fun notShared(e: SourceException) =
        HttpException(400, "drive_not_shared", e.message.orEmpty(), mapOf("link" to "Not shared with the frame"))

    private fun folderOf(connection: Connection): String? =
        when (connection) {
            is Connection.DriveLinkShare -> connection.folderId
            is Connection.DriveAccount -> connection.folderId
            is Connection.Account, is Connection.Share -> null
        }
}
