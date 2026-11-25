package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.calendar.checkedId
import clockharbor.journal.V1Json
import clockharbor.planner.OccurrenceKey
import clockharbor.planner.SortKey
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale

internal class RequestInput(private val exchange: HttpExchange) {
    private val parameters: Map<String, String> by lazy {
        val query = exchange.requestURI.rawQuery.orEmpty()
        require(query.length <= 4096) { "query is too long" }
        if (query.isEmpty()) {
            emptyMap()
        } else {
            buildMap {
                for (entry in query.split('&')) {
                    val sep = entry.indexOf('=')
                    require(sep > 0) { "invalid query parameter" }
                    val key = URLDecoder.decode(entry.substring(0, sep), UTF_8)
                    val value = URLDecoder.decode(entry.substring(sep + 1), UTF_8)
                    require(put(key, value) == null) { "duplicate query parameter: $key" }
                }
            }
        }
    }

    fun query(vararg supported: String): RequestInput {
        val unknown = parameters.keys - supported.toSet()
        require(unknown.isEmpty()) { "unexpected parameters: $unknown" }
        return this
    }

    fun value(name: String): String = requireNotNull(parameters[name]) { "missing parameter $name" }
    fun optional(name: String): String? = parameters[name]
    fun id(name: String): String? = optional(name)?.let { checkedId(it, name) }

    fun number(name: String): Long? {
        return optional(name)?.let { requireNotNull(it.toLongOrNull()) { "$name must be an integer" } }
    }

    fun size(name: String, default: Int, maximum: Int): Int {
        val value = number(name) ?: return default
        require(value in 1..maximum.toLong()) { "$name must be 1–$maximum" }
        return value.toInt()
    }

    fun cursor(): SortKey? {
        val key = optional("afterKey")
        val anchor = optional("afterAnchor")
        require((key == null) == (anchor == null)) { "afterKey and afterAnchor are required together" }
        return key?.let { SortKey(CivilTime.minute(checkNotNull(anchor)), OccurrenceKey.parse(it)) }
    }

    fun mutation(): RequestInput {
        if (exchange.requestHeaders["X-ClockHarbor-Control"] != listOf("1")) {
            throw HttpProblem(403, "X-ClockHarbor-Control: 1 is required")
        }
        return this
    }

    fun body(): JsonObject {
        val media = exchange.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()
        if (media?.lowercase(Locale.ROOT) != "application/json") {
            throw HttpProblem(415, "request body must be application/json")
        }
        val maximum = 256 * 1024
        val bytes = exchange.requestBody.use { it.readNBytes(maximum + 1) }
        if (bytes.size > maximum) {
            throw HttpProblem(413, "JSON body too large")
        }
        val decoder = UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = decoder.decode(ByteBuffer.wrap(bytes)).toString()
        return V1Json.objectText(text)
    }
}

internal class HttpProblem(val status: Int, message: String) : RuntimeException(message)
