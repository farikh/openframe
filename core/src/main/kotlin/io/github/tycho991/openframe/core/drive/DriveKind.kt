package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.sources.Connection
import io.github.tycho991.openframe.core.sources.RemoteFolder
import io.github.tycho991.openframe.core.sources.SourceKind
import io.github.tycho991.openframe.core.sources.StoredSource
import okhttp3.OkHttpClient

/** A Google Drive folder: shared by link, or only with a service account. Nothing to revoke, the frame only reads. */
class DriveKind(
    private val clients: DriveClients,
) : SourceKind {
    override val id = ID
    override val needsFolder = false

    override fun remoteFolder(source: StoredSource): RemoteFolder = clients.folder(source.connection, source.folder)

    companion object {
        const val ID = "google-drive"
    }
}

/** Where the Drive sources get their folders from; the tests hand in a client that answers without a network. */
class DriveClients(
    clock: Clock = Clock.System,
    client: OkHttpClient? = null,
) {
    /** Created at the first use, as for Nextcloud. */
    private val http by lazy { if (client == null) DriveHttp(clock = clock) else DriveHttp(client, clock) }
    private val tokens by lazy { DriveTokens(http, clock) }

    fun folder(
        connection: Connection,
        folder: String,
    ): DriveFolder =
        when (connection) {
            is Connection.DriveLinkShare -> PublicDriveFolder(http, DriveLink(connection.folderId, connection.resourceKey), folder)
            is Connection.DriveAccount -> AccountDriveFolder(http, connection, tokens, folder)
            is Connection.Account, is Connection.Share -> error("Not a connection to Google Drive")
        }
}
