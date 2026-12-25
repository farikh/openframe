package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.sources.SourceException

/** A file or folder in a Drive folder. */
data class DriveItem(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    /** Empty if Google does not say. */
    val mimeType: String,
    /** What changes with the content: the MD5 sum with a service account, empty for a public folder. */
    val revision: String = "",
    val resourceKey: String = "",
    val size: Long = 0,
    val modifiedMs: Long = 0,
)

/**
 * The page Google shows for a public folder embedded in a website (`embeddedfolderview`), the only listing of a folder
 * without an account. It is not a documented interface, so everything that does not look as expected fails the listing:
 * a page that is only half understood must never look like a folder whose photos were deleted.
 */
object DrivePage {
    private val ANCHOR =
        Regex("<a\\b[^>]*?href=\"(https://(?:drive|docs)\\.google\\.com/[^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
    private val FILE = Regex("^https://(?:drive|docs)\\.google\\.com/file/d/([-\\w]{10,128})(?:[/?#]|$)")
    private val DOCUMENT = Regex("^https://docs\\.google\\.com/")
    private val FOLDER = Regex("^https://drive\\.google\\.com/[^?#]*folders/([-\\w]{10,128})(?:[/?#]|$)")
    private val RESOURCE_KEY = Regex("[?&]resourcekey=([-\\w]{1,128})")
    private val ENTRY_TITLE = Regex("class=\"flip-entry-title\"[^>]*>(.*?)</div>", RegexOption.DOT_MATCHES_ALL)
    private val TYPE = Regex("/type/([-\\w.+]+/[-\\w.+]+)")
    private val PAGE_TITLE = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
    private val TAG = Regex("<[^>]*>")
    private val ENTRY = Regex("class=\"flip-entry\"")
    private const val ENTRIES = "class=\"flip-entries\""
    private val ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos|nbsp);")

    /** The files and folders on [html]. Google's own documents, which are no media files, are left out. */
    fun items(html: String): List<DriveItem> {
        val items = ArrayList<DriveItem>()
        var links = 0
        var understood = 0
        for (match in ANCHOR.findAll(html)) {
            links++
            val href = unescape(match.groupValues[1])
            val content = match.groupValues[2]
            val folder = FOLDER.find(href)
            val id = (folder ?: FILE.find(href))?.groupValues?.get(1)
            if (id != null || DOCUMENT.containsMatchIn(href)) understood++
            if (id == null) continue
            items +=
                DriveItem(
                    id = id,
                    name = text(ENTRY_TITLE.find(content)?.groupValues?.get(1) ?: content),
                    isFolder = folder != null,
                    mimeType =
                        TYPE
                            .find(content)
                            ?.groupValues
                            ?.get(1)
                            .orEmpty(),
                    resourceKey =
                        RESOURCE_KEY
                            .find(href)
                            ?.groupValues
                            ?.get(1)
                            .orEmpty(),
                )
        }
        val entries = ENTRY.findAll(html).count()
        if (understood < entries || (understood == 0 && (links > 0 || !html.contains(ENTRIES)))) {
            throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive sent a folder page that the frame does not understand")
        }
        return items
    }

    /** The name of the folder, empty if the page names none. */
    fun title(html: String): String =
        PAGE_TITLE
            .find(html)
            ?.groupValues
            ?.get(1)
            ?.let(::text)
            .orEmpty()

    private fun text(html: String) = unescape(TAG.replace(html, " ")).trim()

    private fun unescape(text: String): String =
        ENTITY.replace(text) { match ->
            when (val name = match.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> codePoint(name) ?: match.value
            }
        }

    private fun codePoint(entity: String): String? {
        val code = if (entity[1] in "xX") entity.substring(2).toInt(16) else entity.substring(1).toInt()
        return if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else null
    }
}
