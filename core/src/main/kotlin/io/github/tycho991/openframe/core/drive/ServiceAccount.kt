package io.github.tycho991.openframe.core.drive

import io.github.tycho991.openframe.core.platform.Clock
import io.github.tycho991.openframe.core.sources.Connection
import io.github.tycho991.openframe.core.sources.SourceException
import io.github.tycho991.openframe.core.sources.SourceLimits
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec

/** The key file of a Google service account: an account without a person, with which the user shares just one folder. */
data class ServiceAccountKey(
    val email: String,
    val privateKey: String,
) {
    override fun toString() = "ServiceAccountKey(email=$email)"

    companion object {
        /** The key in the JSON file that Google offers for download, `null` if [json] is something else. */
        fun parse(json: String): ServiceAccountKey? {
            val file =
                try {
                    Json.parseToJsonElement(json) as? JsonObject
                } catch (e: SerializationException) {
                    null
                } ?: return null
            if (file.string("type") != "service_account") return null
            val email = file.string("client_email")?.takeIf { it.isNotBlank() } ?: return null
            val pem = file.string("private_key") ?: return null
            return ServiceAccountKey(email, pem).takeIf { decode(pem) != null }
        }

        /** The RSA key of a PEM text, `null` if it holds none. */
        internal fun decode(pem: String): PrivateKey? {
            val body = pem.substringAfter("-----BEGIN PRIVATE KEY-----", "").substringBefore("-----END PRIVATE KEY-----", "")
            val der = body.filterNot { it.isWhitespace() }.decodeBase64()?.toByteArray() ?: return null
            return try {
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
            } catch (e: GeneralSecurityException) {
                null
            }
        }
    }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** Short-lived access tokens for service accounts, kept in memory until shortly before they expire. */
class DriveTokens(
    private val http: DriveHttp,
    private val clock: Clock,
) {
    private class Token(
        val value: String,
        val untilMs: Long,
    )

    private val tokens = HashMap<Connection.DriveAccount, Token>()

    @Synchronized
    fun tokenFor(account: Connection.DriveAccount): String {
        tokens[account]?.takeIf { clock.monotonicMillis() < it.untilMs }?.let { return it.value }
        val form =
            FormBody
                .Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
                .add("assertion", assertion(account))
                .build()
        val answer =
            http
                .execute(
                    Request
                        .Builder()
                        .url(TOKEN_URL)
                        .post(form)
                        .build(),
                    SourceLimits.LOGIN_MS,
                ).use { response ->
                    // Google refuses a deleted key, and also a frame whose clock is wrong, with 400 `invalid_grant`.
                    if (response.code == 400 || response.code == 401) {
                        throw SourceException(
                            SourceException.Kind.UNAUTHORIZED,
                            "Google refused the key of the service account; it may be deleted, or the clock of the frame is wrong",
                        )
                    }
                    http.requireSuccess(response, "The login of the service account")
                    http.text(response, "The login answer of Google")
                }
        val json =
            try {
                Json.parseToJsonElement(answer) as? JsonObject
            } catch (e: SerializationException) {
                null
            }
        val value =
            json?.string("access_token")
                ?: throw SourceException(SourceException.Kind.PROTOCOL, "The login answer of Google has no access token")
        val seconds = json.string("expires_in")?.toLongOrNull() ?: 0
        tokens[account] = Token(value, clock.monotonicMillis() + maxOf(0, seconds - MARGIN_S) * 1000)
        return value
    }

    /** Forgets the token of [account], after Google refused it. */
    @Synchronized
    fun forget(account: Connection.DriveAccount) {
        tokens.remove(account)
    }

    /** The signed statement (JWT) with which the key asks for a token to read, and only to read, Drive. */
    private fun assertion(account: Connection.DriveAccount): String {
        val now = clock.millis() / 1000
        val header = """{"alg":"RS256","typ":"JWT"}"""
        val claims =
            buildJsonObject {
                put("iss", account.email)
                put("scope", "https://www.googleapis.com/auth/drive.readonly")
                put("aud", TOKEN_URL)
                put("iat", now)
                put("exp", now + LIFETIME_S)
            }.toString()
        val content = "${header.encodeUtf8().url()}.${claims.encodeUtf8().url()}"
        val key =
            ServiceAccountKey.decode(account.privateKey)
                ?: throw SourceException(SourceException.Kind.UNAUTHORIZED, "The key of the service account cannot be used")
        val signature =
            Signature.getInstance("SHA256withRSA").run {
                initSign(key)
                update(content.toByteArray(Charsets.US_ASCII))
                sign()
            }
        return "$content.${signature.toByteString().url()}"
    }

    private fun okio.ByteString.url() = base64Url().trimEnd('=')

    private companion object {
        const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        const val LIFETIME_S = 3_600
        const val MARGIN_S = 120
    }
}
