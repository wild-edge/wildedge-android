package dev.wildedge.sdk

import java.io.InputStreamReader
import java.math.BigDecimal
import java.util.Collections

private const val MAX_SCHEMA_DEPTH = 16
private const val DRAFT = "https://json-schema.org/draft/2020-12/schema"
private typealias Rule = (Any?) -> Boolean

/** The portable JSON Schema subset exported by the WildEdge dashboard. */
internal class SdkConfigSchema private constructor(val defaults: ConfigObject, private val accepts: Rule) {
    fun settings(bytes: ByteArray): ConfigFetch {
        val reader = InputStreamReader(bytes.inputStream(), Charsets.UTF_8.newDecoder())
        val remote = readConfigObject(reader)?.get("config").asConfigObject()
            ?: return ConfigFetch(defaults, error = SdkConfigError.INVALID_RESPONSE)
        val merged = merge(defaults, remote)
        return if (accepts(merged)) {
            ConfigFetch(merged)
        } else {
            ConfigFetch(defaults, error = SdkConfigError.VALIDATION)
        }
    }

    // Only objects merge. Explicit nulls and arrays replace the entire value.
    private fun merge(base: ConfigObject, remote: ConfigObject): ConfigObject {
        val result = base.toMutableMap()
        for ((key, value) in remote) {
            val nested = base[key].asConfigObject()
            val incoming = value.asConfigObject()
            result[key] = if (nested != null && incoming != null) merge(nested, incoming) else value
        }
        return Collections.unmodifiableMap(result)
    }

    companion object {
        fun parse(json: String): SdkConfigSchema? {
            val root = readConfigObject(json.reader()) ?: return null
            return try {
                val accepts = compile(root, 0)
                val defaults = linkedMapOf<String, Any?>()
                for ((name, value) in root["properties"].asConfigObject().orEmpty()) {
                    val field = requireNotNull(value.asConfigObject())
                    if ("default" in field) defaults[name] = field["default"]
                }
                require(accepts(defaults))
                SdkConfigSchema(Collections.unmodifiableMap(defaults), accepts)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

// Check every rule at registration, even for optional fields absent from defaults.
private fun compile(field: ConfigObject, depth: Int): Rule {
    require(depth <= MAX_SCHEMA_DEPTH)
    if (depth == 0 && field.isEmpty()) return { true }
    val type = field["type"]
    require(depth != 0 || type == "object")
    for ((key, value) in field) {
        require(validKeyword(type, key, value, depth))
    }
    return when (type) {
        "object" -> objectRule(field, depth)
        "array" -> arrayRule(field, depth)
        "string" -> stringRule(field)
        "number", "integer" -> numberRule(field, type == "integer")
        "boolean" -> { value -> value is Boolean }
        "null" -> { value -> value == null }
        else -> throw IllegalArgumentException("Unsupported SDK config type")
    }
}

private fun validKeyword(type: Any?, key: String, value: Any?, depth: Int): Boolean = when (key) {
    "type", "title", "description" -> value is String
    "default" -> depth == 1
    "\$schema" -> depth == 0 && value == DRAFT
    "x-wildedge" -> depth == 0 && value is Map<*, *>
    "items" -> type == "array" && value is Map<*, *>
    "enum" -> type == "string" && value is List<*> && value.all { it is String } && value.isNotEmpty()
    "minLength", "maxLength" -> type == "string" && value is Number && value.isInteger() && value.toDouble() >= 0
    "minimum", "maximum" -> (type == "number" || type == "integer") && value is Number
    else -> type == "object" && validObjectKeyword(key, value)
}

private fun validObjectKeyword(key: String, value: Any?): Boolean = when (key) {
    "properties" -> value is Map<*, *> && "__proto__" !in value
    "required" -> value is List<*> && value.all { it is String } && value.distinct().size == value.size
    "additionalProperties" -> value is Boolean
    else -> false
}

private fun Number.isInteger() = this !is BigDecimal || scale() <= 0

private fun objectRule(field: ConfigObject, depth: Int): Rule {
    val properties = field["properties"].asConfigObject().orEmpty().mapValues { (_, child) ->
        compile(requireNotNull(child.asConfigObject()), depth + 1)
    }
    val required = (field["required"] as? List<*>).orEmpty()
    val allowExtra = field["additionalProperties"] != false
    return { value ->
        val obj = value.asConfigObject()
        obj != null && required.all { it in obj } &&
            obj.all { (key, item) -> properties[key]?.invoke(item) ?: allowExtra }
    }
}

private fun arrayRule(field: ConfigObject, depth: Int): Rule {
    val element = field["items"].asConfigObject()?.let { compile(it, depth + 1) }
    return { value -> value is List<*> && (element == null || value.all(element)) }
}

private fun stringRule(field: ConfigObject): Rule {
    val choices = (field["enum"] as? List<*>)?.toSet()
    val min = (field["minLength"] as? Number)?.toDouble() ?: 0.0
    val max = (field["maxLength"] as? Number)?.toDouble() ?: Double.MAX_VALUE
    return { value ->
        value is String && (choices == null || value in choices) &&
            value.codePointCount(0, value.length).toDouble() in min..max
    }
}

private fun numberRule(field: ConfigObject, integer: Boolean): Rule {
    val min = field["minimum"]?.toString()?.toBigDecimal()
    val max = field["maximum"]?.toString()?.toBigDecimal()
    return { value ->
        value is Number && (!integer || value.isInteger()) && value.toString().toBigDecimal().let {
            (min == null || it >= min) && (max == null || it <= max)
        }
    }
}
