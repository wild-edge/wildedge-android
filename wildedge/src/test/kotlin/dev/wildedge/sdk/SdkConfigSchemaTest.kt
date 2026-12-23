package dev.wildedge.sdk

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SdkConfigSchemaTest {
    private val schema = """
        {
          "${'$'}schema":"https://json-schema.org/draft/2020-12/schema",
          "type":"object",
          "properties":{
            "label":{"type":"string","minLength":2,"maxLength":2,"default":"ok"},
            "rate":{"type":"number","minimum":0.3,"maximum":1},
            "empty":{"type":"null","default":null},
            "params":{"type":"object","required":["id"]},
            "group":{"type":"object","default":{"nested":{"n":3,"ids":[1,2]}}}
          }
        }
    """.trimIndent()

    @Test fun invalidRulesOrDefaultsLeavePreviousSettingsIntact() = runBlocking {
        val store = WildEdgeClient.noop()
        assertTrue(store.setConfigSchema(schema))
        val original = store.currentConfig
        val nested = """{"type":"array","items":""".repeat(16) + """{"type":"null"}""" + "}".repeat(16)
        for (invalid in listOf(
            "[]", "invalid", """{"type":"string"}""", """{"type":"object","required":["missing"]}""",
            """{"type":"object","additionalProperties":0}""", """{"type":"object","unknown":true}""",
            """{"type":"object","properties":{"a":$nested}}""",
            """{"type":"object","properties":{"x":{"type":"array","items":{"type":"null","default":null}}}}""",
            schema.replace("\"minimum\":0.3", "\"minimum\":true"),
            schema.replace("\"minLength\":2", "\"enum\":[]"),
            schema.replace("\"minLength\":2", "\"minLength\":1.5"),
            schema.replace("\"default\":\"ok\"", "\"default\":\"too long\"")
        )) {
            assertFalse(invalid, store.setConfigSchema(invalid))
            assertSame(original, store.currentConfig)
            assertEquals(original, store.getConfig(defaultsOnly = true))
        }
    }

    @Test fun validatesUnicodeCodePointsExactNumericBoundsNullAndRequiredProperties() {
        val rules = requireNotNull(SdkConfigSchema.parse(schema))
        val valid = """{"config":{"label":"🇵🇱","rate":0.3,"empty":null,"params":{"id":null}}}"""
        assertNotNull(rules.settings(valid.toByteArray()))
        assertTrue(rules.defaults.containsKey("empty"))
        assertNull(rules.defaults["empty"])
        val invalid = listOf(
            """{"label":"x"}""",
            """{"label":"abc"}""",
            """{"empty":0}""",
            """{"params":{}}""",
            """{"rate":0.29999999999999999}""",
            """{"rate":1.001}""",
            """{"rate":false}"""
        )
        for (change in invalid) {
            val result = rules.settings("""{"config":$change}""".toByteArray())
            assertNull(change, result)
        }
    }

    @Test fun explicitNullOverridesNestedDefaultAndPublishedTreesCannotMutateDefaults() {
        val rules = requireNotNull(SdkConfigSchema.parse(schema))
        val result = rules.settings("""{"config":{"group":{"nested":{"n":null}}}}""".toByteArray())
        val nested = (requireNotNull(result)["group"] as Map<*, *>)["nested"] as Map<*, *>
        assertTrue(nested.containsKey("n"))
        assertNull(nested["n"])
        assertThrows(UnsupportedOperationException::class.java) { (nested["ids"] as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (nested as MutableMap<*, *>).clear() }
        val fresh = rules.settings("""{"config":{}}""".toByteArray())
        assertEquals(mapOf("nested" to mapOf("n" to 3, "ids" to listOf(1, 2))), requireNotNull(fresh)["group"])
    }

    @Test fun explicitEmptySchemaAcceptsArbitraryObjectsOnly() {
        val rules = requireNotNull(SdkConfigSchema.parse("{}"))
        val result = rules.settings("""{"config":{"list":[null,false,1]}}""".toByteArray())
        assertEquals(listOf(null, false, 1), requireNotNull(result)["list"])
        assertNull(rules.settings("""{"config":null}""".toByteArray()))
    }
}
