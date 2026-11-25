package clockharbor.journal

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal

internal val gson: Gson = Gson()

object RecordJson {
    fun parse(text: String, maxDepth: Int = 24): JsonElement {
        val reader = JsonReader(StringReader(text))
        reader.strictness = Strictness.STRICT
        reader.use {
            val parsed = read(it, 0, maxDepth)
            require(it.peek() == JsonToken.END_DOCUMENT) { "extra JSON document" }
            return parsed
        }
    }

    private fun read(reader: JsonReader, depth: Int, maxDepth: Int): JsonElement {
        require(depth <= maxDepth) { "JSON nesting limit exceeded" }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val value = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(!value.has(key)) { "duplicate JSON key: $key" }
                    value.add(key, read(reader, depth + 1, maxDepth))
                }
                reader.endObject()
                value
            }
            JsonToken.BEGIN_ARRAY -> {
                val value = JsonArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    value.add(read(reader, depth + 1, maxDepth))
                }
                reader.endArray()
                value
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> JsonPrimitive(BigDecimal(reader.nextString()))
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                JsonNull.INSTANCE
            }
            else -> throw IllegalArgumentException("expected JSON value")
        }
    }
}

fun record(vararg fields: Pair<String, Any?>): JsonObject = JsonObject().apply {
    for ((key, value) in fields) {
        add(key, element(value))
    }
}

fun records(items: Iterable<JsonElement>): JsonArray = JsonArray().apply {
    for (item in items) {
        add(item)
    }
}

private fun element(value: Any?): JsonElement {
    return when (value) {
        null -> JsonNull.INSTANCE
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Enum<*> -> JsonPrimitive(value.name)
        is JsonElement -> value
        else -> throw IllegalArgumentException("unsupported JSON value: ${value::class.simpleName}")
    }
}

fun JsonElement.objectValue(): JsonObject {
    require(isJsonObject) { "expected a JSON object" }
    return asJsonObject
}

fun JsonObject.fields(required: Set<String>, optional: Set<String> = emptySet()): JsonObject {
    val missing = required - keySet()
    val unknown = keySet() - required - optional
    require(missing.isEmpty() && unknown.isEmpty()) { "missing keys $missing, unknown keys $unknown" }
    return this
}

fun JsonObject.string(name: String): String {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
        "$name must be a string"
    }
    return value.asString
}

fun JsonObject.integer(name: String): Long {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
        "$name must be an integer"
    }
    return try {
        value.asBigDecimal.longValueExact()
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("$name is outside integer bounds", error)
    }
}

fun JsonObject.int(name: String): Int {
    return try {
        Math.toIntExact(integer(name))
    } catch (error: ArithmeticException) {
        throw IllegalArgumentException("$name is outside integer bounds", error)
    }
}

fun JsonObject.bool(name: String): Boolean {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) {
        "$name must be a boolean"
    }
    return value.asBoolean
}

fun JsonObject.obj(name: String): JsonObject {
    return requireNotNull(get(name)) { "missing $name" }.objectValue()
}

fun JsonObject.array(name: String): JsonArray {
    val value = get(name)
    require(value != null && value.isJsonArray) { "$name must be an array" }
    return value.asJsonArray
}

inline fun <reified T : Enum<T>> JsonObject.choice(name: String): T {
    val text = string(name)
    return enumValues<T>().firstOrNull { it.name == text }
        ?: throw IllegalArgumentException("invalid $name: $text")
}
