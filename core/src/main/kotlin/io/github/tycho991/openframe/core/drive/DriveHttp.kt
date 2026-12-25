package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.nextcloud.LimitedResponseStream
import io.github.tycho991.openframe.core.nextcloud.NextcloudHttp
import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.sources.SourceException
import io.github.tycho991.openframe.core.sources.SourceLimits
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Requests to Google Drive. Google sends downloads from other hosts than it lists, so redirects are followed between
 * Google's hosts, only over `https`, and the `Authorization` header goes to the hosts of its API and downloads only.
 */
class DriveHttp(
    private val client: OkHttpClient = NextcloudHttp.defaultClient(),
    val clock: Clock = Clock.System,
) {
    /** The translation of failures and the check of a status are those of every source. */
    private val common = NextcloudHttp(client, clock)

    /** Runs [request] and returns the final response, which the caller closes. Throws [SourceException]. */
    fun execute(
        request: Request,
        totalMs: Long,
    ): Response {
        var current = request
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalMs)
        repeat(MAX_REDIRECTS + 1) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) throw SourceException(SourceException.Kind.UNREACHABLE, "Google Drive did not answer in time")
            val call = client.newCall(current)
            call.timeout().timeout(left, TimeUnit.MILLISECONDS)
            val response =
                try {
                    call.execute()
                } catch (e: IOException) {
                    throw common.translate(e, current.url)
                }
            if (response.code !in REDIRECTS) return response
            val target = response.header("Location")?.let { response.request.url.resolve(it) }
            response.close()
            if (target == null) throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive redirects without an address")
            // The sign-in page instead of the content: the folder is not shared with everyone who has the link.
            if (target.host == SIGN_IN) {
                throw SourceException(
                    SourceException.Kind.UNAUTHORIZED,
                    "The Google Drive folder is not shared with everyone who has the link",
                )
            }
            if (!target.isHttps || HOSTS.none { target.isBelow(it) }) {
                throw SourceException(SourceException.Kind.PROTOCOL, "Google Drive redirects to another address (${target.host})")
            }
            val next = current.newBuilder().url(target)
            if (CREDENTIAL_HOSTS.none { target.isBelow(it) }) next.removeHeader("Authorization")
            current = next.build()
        }
        throw SourceException(SourceException.Kind.PROTOCOL, "Too many redirects from ${request.url.host}")
    }

    /** The body of [response] as text, bounded like the listing of any source. */
    fun text(
        response: Response,
        what: String,
        cancelled: () -> Boolean = { false },
    ): String {
        val stream = response.body?.byteStream() ?: throw SourceException(SourceException.Kind.PROTOCOL, "$what is empty")
        val limited =
            LimitedResponseStream(stream, clock, what, MAX_TEXT_BYTES, SourceLimits.LISTING_MS, cancelled = cancelled)
        return try {
            limited.use { it.readBytes() }.toString(Charsets.UTF_8)
        } catch (e: IOException) {
            throw common.bodyFailure(e, response.request.url)
        }
    }

    fun requireSuccess(
        response: Response,
        what: String,
    ) = common.requireSuccess(response, what)

    fun bodyFailure(
        e: IOException,
        url: HttpUrl,
    ) = common.bodyFailure(e, url)

    private fun HttpUrl.isBelow(domain: String) = host == domain || host.endsWith(".$domain")

    private companion object {
        const val MAX_REDIRECTS = 5
        const val SIGN_IN = "accounts.google.com"
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        val CREDENTIAL_HOSTS = listOf("googleapis.com", "googleusercontent.com")
        val HOSTS = CREDENTIAL_HOSTS + "google.com"

        /** One page of a listing is held in memory as text, unlike the listing of a WebDAV server. */
        const val MAX_TEXT_BYTES = 16L * 1024 * 1024
    }
}
