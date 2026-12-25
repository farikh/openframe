package io.github.tycho991.openframe.core.drive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Google Drive without a network: an interceptor that answers what the real hosts answer, for public folders and for
 * folders shared with [email]. It checks the signature of a login like Google does.
 */
class FakeGoogle(
    /** How many entries one page of the API has. */
    private val pageSize: Int = 1000,
) : Interceptor {
    class Item(
        val id: String,
        val parent: String?,
        @Volatile var name: String,
        @Volatile var mime: String,
        @Volatile var content: ByteArray? = null,
        /** Google's JPEG of an image. */
        @Volatile var preview: ByteArray? = null,
        /** Google refuses the file itself, as after too many downloads. */
        @Volatile var refused: Boolean = false,
    )

    val items = ConcurrentHashMap<String, Item>()
    val public = ConcurrentHashMap.newKeySet<String>()
    val shared = ConcurrentHashMap.newKeySet<String>()
    val requests = CopyOnWriteArrayList<Request>()

    /** Answers in place of the fake when it returns something. */
    @Volatile var override: (Request) -> Response? = { null }

    val email = "frame@example.iam.gserviceaccount.com"
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Volatile var token = "token-1"

    /** The key file as Google offers it. */
    val keyFile: String =
        buildJsonObject {
            put("type", "service_account")
            put("client_email", email)
            val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded)
            put("private_key", "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n")
        }.toString()

    fun client(): OkHttpClient =
        OkHttpClient
            .Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(this)
            .build()

    fun folder(
        id: String,
        name: String,
        parent: String? = null,
    ) = Item(id, parent, name, FOLDER).also { items[id] = it }

    fun file(
        id: String,
        parent: String,
        name: String,
        content: ByteArray,
        mime: String = "image/jpeg",
    ) = Item(id, parent, name, mime, content).also { items[id] = it }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests += request
        return override(request) ?: answer(request)
    }

    private fun answer(request: Request): Response {
        val url = request.url
        return when {
            url.host == "oauth2.googleapis.com" -> login(request)

            url.host == "www.googleapis.com" -> api(request)

            url.encodedPath == "/embeddedfolderview" -> page(request)

            url.host == "drive.usercontent.google.com" -> content(request, reachable(url.queryParameter("id"), public))

            url.encodedPath == "/thumbnail" -> preview(request, reachable(url.queryParameter("id"), public))

            url.host == "lh3.googleusercontent.com" &&
                authorized(
                    request,
                )
            -> preview(request, items[url.pathSegments[0].substringBefore('=')])

            else -> respond(request, 404)
        }
    }

    /** The item with [id] if one of the folders above it, or it itself, is in [open]. */
    private fun reachable(
        id: String?,
        open: Set<String>,
    ): Item? {
        val item = items[id.orEmpty()] ?: return null
        return item.takeIf { generateSequence(it) { child -> items[child.parent.orEmpty()] }.any { above -> above.id in open } }
    }

    private fun children(id: String) = items.values.filter { it.parent == id }.sortedBy { it.id }

    private fun page(request: Request): Response {
        val folder =
            reachable(request.url.queryParameter("id"), public)
                ?: return redirect(request, "https://accounts.google.com/ServiceLogin")
        val entries =
            children(folder.id).joinToString("") {
                val href =
                    if (it.mime == FOLDER) {
                        "https://drive.google.com/drive/folders/${it.id}"
                    } else {
                        "https://drive.google.com/file/d/${it.id}/view?usp=drive_web"
                    }
                """<div class="flip-entry" id="entry-${it.id}"><div class="flip-entry-info"><a href="$href" target="_blank">""" +
                    """<div class="flip-entry-list-icon"><img src="https://drive-thirdparty.googleusercontent.com/16/type/${it.mime}"/>""" +
                    """</div><div class="flip-entry-title">${escape(it.name)}</div></a></div></div>"""
            }
        val html = """<html><head><title>${escape(
            folder.name,
        )}</title></head><body><div class="flip-entries">$entries</div></body></html>"""
        return respond(request, 200, html.toByteArray(), "text/html; charset=utf-8")
    }

    private fun escape(text: String) =
        text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace("'", "&#39;")

    private fun login(request: Request): Response {
        val form = request.body as FormBody
        val (header, claims, signature) = form.value(1).split('.')
        val valid =
            Signature.getInstance("SHA256withRSA").run {
                initVerify(keys.public)
                update("$header.$claims".toByteArray())
                verify(signature.decodeBase64()!!.toByteArray())
            }
        val said = Json.parseToJsonElement(claims.decodeBase64()!!.utf8()) as JsonObject
        if (!valid || said.string("iss") != email) return json(request, 400, """{"error":"invalid_grant"}""")
        return json(request, 200, """{"access_token":"$token","expires_in":3599,"token_type":"Bearer"}""")
    }

    private fun authorized(request: Request) = request.header("Authorization") == "Bearer $token"

    private fun api(request: Request): Response {
        if (!authorized(request)) return json(request, 401, """{"error":{"code":401}}""")
        val url = request.url
        val id = url.pathSegments.getOrNull(3)
        if (id != null) {
            val item = reachable(id, shared) ?: return json(request, 404, """{"error":{"code":404}}""")
            return when {
                url.queryParameter("alt") == "media" -> {
                    content(request, item)
                }

                url.queryParameter("fields") == "thumbnailLink" -> {
                    json(request, 200, """{"thumbnailLink":"https://lh3.googleusercontent.com/${item.id}=s220"}""")
                }

                else -> {
                    val answer =
                        buildJsonObject {
                            put("name", item.name)
                            put("mimeType", item.mime)
                            put("trashed", false)
                        }
                    json(request, 200, answer.toString())
                }
            }
        }
        val parent = url.queryParameter("q")!!.substringAfter('\'').substringBefore('\'')
        val all = if (reachable(parent, shared) == null) emptyList() else children(parent)
        val from = url.queryParameter("pageToken")?.toInt() ?: 0
        val answer =
            buildJsonObject {
                if (from + pageSize < all.size) put("nextPageToken", (from + pageSize).toString())
                put("incompleteSearch", false)
                putJsonArray("files") {
                    for (item in all.drop(from).take(pageSize)) {
                        addJsonObject {
                            put("id", item.id)
                            put("name", item.name)
                            put("mimeType", item.mime)
                            put("modifiedTime", Instant.parse("2026-05-01T10:00:00.000Z").toString())
                            item.content?.let {
                                put("size", it.size.toString())
                                put("md5Checksum", it.toByteString().md5().hex())
                            }
                        }
                    }
                }
            }
        return json(request, 200, answer.toString())
    }

    private fun content(
        request: Request,
        item: Item?,
    ): Response {
        val content = item?.content ?: return respond(request, 404)
        if (item.refused) return respond(request, 200, "<html>Quota exceeded</html>".toByteArray(), "text/html")
        return respond(request, 200, content, item.mime)
    }

    private fun preview(
        request: Request,
        item: Item?,
    ): Response = item?.preview?.let { respond(request, 200, it, "image/jpeg") } ?: respond(request, 404)

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"

        fun json(
            request: Request,
            code: Int,
            body: String,
        ) = respond(request, code, body.toByteArray(), "application/json")

        fun redirect(
            request: Request,
            target: String,
        ) = respond(request, 302).newBuilder().header("Location", target).build()

        fun respond(
            request: Request,
            code: Int,
            body: ByteArray = ByteArray(0),
            type: String = "text/plain",
        ): Response =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody(type.toMediaType()))
                .build()
    }
}
