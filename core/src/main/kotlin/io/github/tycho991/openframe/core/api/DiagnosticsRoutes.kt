package io.github.tycho991.openframe.core.api

import io.github.tycho991.openframe.core.http.HttpException
import io.github.tycho991.openframe.core.http.HttpResponse
import io.github.tycho991.openframe.core.http.Router
import io.github.tycho991.openframe.core.log.AppLog
import kotlinx.serialization.Serializable

@Serializable
data class LogEntryDto(
    val time: String,
    val level: String,
    val tag: String,
    val message: String,
)

@Serializable
data class LogListDto(
    val entries: List<LogEntryDto>,
)

/** `GET /api/v1/logs`: the latest entries of the app log, or with `log=slides` of the slide log. */
fun Router.diagnosticsRoutes(
    log: AppLog,
    slideLog: AppLog,
) {
    get("/api/v1/logs") { req ->
        val chosen =
            when (req.queryParam("log")) {
                null, "app" -> log
                "slides" -> slideLog
                else -> throw HttpException.badRequest("log app or slides")
            }
        val limit =
            req.queryParam("limit")?.let {
                it.toIntOrNull()?.takeIf { n -> n in 1..5000 }
                    ?: throw HttpException.badRequest("limit 1 to 5000")
            }
                ?: 500
        val entries = chosen.recent(limit).map { LogEntryDto(it.time.toString(), it.level.name.lowercase(), it.tag, it.message) }
        HttpResponse.json(LogListDto.serializer(), LogListDto(entries))
    }
}
