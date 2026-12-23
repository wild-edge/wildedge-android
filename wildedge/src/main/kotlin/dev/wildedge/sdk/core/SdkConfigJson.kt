package dev.wildedge.sdk

import android.util.JsonReader
import android.util.JsonToken
import java.io.Reader
import java.util.Collections

private const val MAX_JSON_DEPTH = 64
internal typealias ConfigObject = Map<String, Any?>

// Only used for trees decoded below, where all object keys are strings.
@Suppress("UNCHECKED_CAST")
internal fun Any?.asConfigObject(): ConfigObject? = this as? ConfigObject

/** Read a single JSON object, bounding recursion even in unused response metadata. */
internal fun readConfigObject(input: Reader): ConfigObject? = try {
    JsonReader(input).use { reader ->
        val value = reader.readValue(0)
        require(reader.peek() == JsonToken.END_DOCUMENT)
        value.asConfigObject()
    }
} catch (_: Exception) {
    null
}

private fun JsonReader.readValue(depth: Int): Any? = when (peek()) {
    JsonToken.BEGIN_OBJECT -> {
        require(depth < MAX_JSON_DEPTH)
        beginObject()
        val fields = linkedMapOf<String, Any?>()
        while (hasNext()) {
            val name = nextName()
            require(name !in fields)
            fields[name] = readValue(depth + 1)
        }
        endObject()
        Collections.unmodifiableMap(fields)
    }
    JsonToken.BEGIN_ARRAY -> {
        require(depth < MAX_JSON_DEPTH)
        beginArray()
        val items = mutableListOf<Any?>()
        while (hasNext()) items.add(readValue(depth + 1))
        endArray()
        Collections.unmodifiableList(items)
    }
    JsonToken.STRING -> nextString()
    JsonToken.NUMBER -> decodeNumber(nextString())
    JsonToken.BOOLEAN -> nextBoolean()
    JsonToken.NULL -> {
        nextNull()
        null
    }
    else -> throw IllegalArgumentException("Expected a JSON value")
}

private fun decodeNumber(token: String): Number {
    token.toIntOrNull()?.let { return it }
    token.toLongOrNull()?.let { return it }
    val decimal = token.toBigDecimal().stripTrailingZeros()
    require(decimal.toDouble().isFinite())
    // Preserve precision at numeric bounds and treat 2.0 as an integer.
    if (decimal.scale() <= 0) {
        val integer = decimal.toPlainString()
        return integer.toIntOrNull() ?: integer.toLongOrNull() ?: decimal
    }
    return decimal
}
