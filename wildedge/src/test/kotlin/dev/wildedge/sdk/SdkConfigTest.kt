package dev.wildedge.sdk

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class SdkConfigTest {
    private val key = "4cc25bbb-ef10-4d74-b143-a123456789ab"
    private val server = MockWebServer()
    private lateinit var client: WildEdgeClient
    private val schema = """
        {
          "type":"object", "x-wildedge":{"updated_at":"old"},
          "required":["count"], "additionalProperties":false,
          "properties":{
            "count":{"type":"integer","minimum":1,"maximum":10,"default":2},
            "options":{
              "type":"object", "additionalProperties":false,
              "properties":{
                "enabled":{"type":"boolean"},
                "steps":{"type":"array","items":{"type":"string","enum":["a","b"]}}
              },
              "default":{"enabled":true,"steps":["a"]}
            }
          }
        }
    """.trimIndent()
    private val bundled = mapOf("count" to 2, "options" to mapOf("enabled" to true, "steps" to listOf("a")))

    @Before fun setUp() {
        server.start()
        client = WildEdge.init(RuntimeEnvironment.getApplication()) {
            dsn = "http://secret@localhost:${server.port}/${key.uppercase()}?token=private#fragment"
            device = fakeDevice()
            samplingIntervalMs = null
            autoTrackMemoryWarnings = false
        }
    }

    @After fun tearDown() {
        client.close()
        WildEdge.clearInstance()
        server.shutdown()
    }

    private suspend fun respond(body: String): Pair<ConfigObject, Boolean> {
        server.enqueue(MockResponse().setBody(body))
        return client.getConfigWithStatus()
    }

    private fun assertFallback(result: Pair<ConfigObject, Boolean>) {
        assertEquals(bundled to false, result)
        assertEquals(bundled, client.currentConfig)
    }

    @Test fun valuesOnlyFetchesOnceAndReturnsDefaultsOnFailure() = runBlocking {
        assertTrue(client.setConfigSchema(schema))
        assertEquals(bundled, client.getConfig(defaultsOnly = true))
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"config":{"count":6}}"""))
        val values = client.getConfig()
        assertEquals(6, values["count"])
        assertEquals(1, server.requestCount)
        assertFalse(client.setConfigSchema("bad"))
        assertEquals(values, client.currentConfig)
        server.enqueue(MockResponse().setBody("""{"config":{"count":99}}"""))
        assertEquals(bundled, client.getConfig())
        assertEquals(2, server.requestCount)
        assertEquals(bundled, client.currentConfig)
    }

    @Test fun statusComesFromTheSameRequestAndDefaultsOnlyDoesNotReplaceCurrentSettings() = runBlocking {
        assertTrue(WildEdge.getInstance().setConfigSchema(schema))
        assertEquals(bundled, client.currentConfig)
        assertEquals(0, server.requestCount)

        val (values, valid) = respond("""{"updated_at":"new","config":{"count":7.0,"options":{"enabled":false}}}""")
        assertTrue(valid)
        assertEquals(7, values["count"])
        assertEquals(mapOf("enabled" to false, "steps" to listOf("a")), values["options"])
        assertEquals(bundled to false, client.getConfigWithStatus(defaultsOnly = true))
        assertEquals(values, client.currentConfig)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/api/sdk-configs/$key", request.path)
        assertEquals(Config.SDK_VERSION, request.getHeader("User-Agent"))
        assertNull(request.getHeader("X-Project-Secret"))
        assertNull(request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)

        val next = respond("""{"config":{"options":{"steps":[]}}}""")
        assertEquals(2, next.first["count"])
        assertEquals(mapOf("enabled" to true, "steps" to emptyList<String>()), next.first["options"])
        assertTrue(respond("""{"config":{}}""").second)
        assertEquals(bundled, client.currentConfig)
    }

    @Test fun offlineFirstLaunchReadsBundledDefaults() = runBlocking {
        server.shutdown()
        assertTrue(client.setConfigSchema(schema))
        assertFallback(client.getConfigWithStatus())
    }

    @Test fun unavailableServerResetsPreviousRemoteValuesAndNextCallRetries() = runBlocking {
        assertTrue(client.setConfigSchema(schema))
        assertTrue(respond("""{"config":{"count":8}}""").second)
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"config":{"count":5}}"""))
        assertFallback(client.getConfigWithStatus())
        assertEquals(4, respond("""{"config":{"count":4}}""").first["count"])
    }

    @Test fun incompatibleSettingsDiscardEveryOverrideIncludingEarlierSuccess() = runBlocking {
        assertTrue(client.setConfigSchema(schema))
        val incompatible = listOf(
            """{"count":true}""", """{"count":null}""", """{"count":"3"}""", """{"count":1.5}""",
            """{"count":0}""", """{"count":11,"options":{"enabled":false}}""", """{"unknown":1}""",
            """{"count":3,"options":{"enabled":1}}""", """{"count":3,"options":{"steps":["a","c"]}}""",
            """{"count":3,"options":{"extra":true}}"""
        )
        for (change in incompatible) {
            assertEquals(9, respond("""{"config":{"count":9}}""").first["count"])
            assertFallback(respond("""{"config":$change}"""))
        }
    }

    @Test fun malformedOrDeepJsonNeverPublishes() = runBlocking {
        assertTrue(client.setConfigSchema(schema))
        for (body in listOf(
            "oops", "[]", "{}", """{"config":[]}""", """{"config":{"count":4}""",
            """{"config":{}} garbage""", """{"config":{},"bad":NaN}""", """{"config":{},"bad":1e999}""",
            """{"config":{},"extra":${"[".repeat(5000)}${"]".repeat(5000)}}"""
        )) {
            assertFallback(respond(body))
        }
    }

    @Test fun oversizedResponsesFailWithOrWithoutDeclaredLength() = runBlocking {
        assertTrue(client.setConfigSchema(schema))
        val body = " ".repeat(1_048_576) + """{"config":{"count":7}}"""
        assertFallback(respond(body))
        server.enqueue(MockResponse().setChunkedBody(body, 8192))
        assertFallback(client.getConfigWithStatus())
    }

    @Test fun disabledClosedAndUnconfiguredClientsDoNotFetch() = runBlocking {
        assertFalse(client.setConfigSchema("bad"))
        assertEquals(emptyMap<String, Any?>() to false, client.getConfigWithStatus())
        assertTrue(client.setConfigSchema(schema))
        client.close()
        assertFallback(client.getConfigWithStatus())
        val offline = WildEdgeClient.noop()
        assertTrue(offline.setConfigSchema(schema))
        assertEquals(bundled to false, offline.getConfigWithStatus())
        assertTrue(WildEdgeClient.noop().currentConfig.isEmpty())
        assertNull(configEndpoint(URI("https://secret@host/legacy")))
        assertNull(configEndpoint(URI("ftp://secret@host/$key")))
        assertEquals(0, server.requestCount)
    }

    @Test fun replacingSchemaSupersedesInFlightResponse() = runBlocking {
        withPendingRefresh {
            assertTrue(client.setConfigSchema(schema.replace("\"default\":2", "\"default\":6")))
        }
        assertEquals(6, client.currentConfig["count"])
    }

    @Test fun newerRefreshWinsEvenIfFirstRequestFinishesLast() = runBlocking {
        withPendingRefresh {
            assertEquals(5, client.getConfigWithStatus().first["count"])
        }
        assertEquals(5, client.currentConfig["count"])
    }

    @Test fun closeInvalidatesPendingRequest() = runBlocking {
        withPendingRefresh { client.close() }
        assertEquals(bundled, client.currentConfig)
    }

    private suspend fun withPendingRefresh(action: suspend () -> Unit) = coroutineScope {
        assertTrue(client.setConfigSchema(schema))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (started.count == 0L) return MockResponse().setBody("""{"config":{"count":5}}""")
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"config":{"count":8}}""")
            }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { client.getConfigWithStatus() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            action()
        } finally {
            release.countDown()
        }
        assertEquals(client.getConfig(defaultsOnly = true) to false, pending.await())
    }
}
