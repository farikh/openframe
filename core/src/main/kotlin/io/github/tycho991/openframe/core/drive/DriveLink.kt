package io.github.tycho991.openframe.core.drive

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The link of a Google Drive folder: `https://drive.google.com/drive/[u/0/]folders/<id>` or `…/open?id=<id>`. */
data class DriveLink(
    val folderId: String,
    /** Older shared folders carry a resource key in their link, without which Google does not open them; else empty. */
    val resourceKey: String,
) {
    /** The ID opens a folder that is shared by link: it is kept out of logs like a share token. */
    override fun toString() = "DriveLink"

    companion object {
        const val HOST = "drive.google.com"
        const val SERVER_URL = "https://$HOST"
        private val ID = Regex("[-\\w]{10,128}")
        private val KEY = Regex("[-\\w]{1,128}")

        /** The folder [text] links to, `null` if it is no link of a Drive folder. */
        fun parse(text: String): DriveLink? {
            val url = text.trim().toHttpUrlOrNull() ?: return null
            if (!url.isHttps || url.host != HOST) return null
            val segments = url.pathSegments
            val at = segments.indexOf("folders")
            val id = (if (at >= 0) segments.getOrNull(at + 1) else url.queryParameter("id")) ?: return null
            if (!ID.matches(id)) return null
            val key = url.queryParameter("resourcekey").orEmpty()
            if (key.isNotEmpty() && !KEY.matches(key)) return null
            return DriveLink(id, key)
        }
    }
}
