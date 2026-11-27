package ai.quantumencoding.sdk

import ai.quantumencoding.sdk.models.ChatMessage
import ai.quantumencoding.sdk.models.ChatRequest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Model deprecation (gateway 2026-11-19) and the pricing table's wire shape.
 *
 * Wire shapes: `deprecated_models.go` (400 MODEL_DEPRECATED, with the
 * replacement in the message and in `Qai-Model-Replacement`) and
 * `routes_meta.go` (the models list; pricing as an object keyed by model id).
 */
class ModelDeprecationTest {

    private lateinit var server: MockWebServer
    private lateinit var client: QuantumClient

    private val deprecatedBody =
        """{"error":{"message":"model \"claude-sonnet-4-6\" is deprecated — use \"claude-sonnet-5-5\" (see /qai/v1/models)","type":"invalid_request","code":"MODEL_DEPRECATED"}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = QuantumClient(
            apiKey = "qai_test_key",
            baseUrl = server.url("/").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueue(status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val response = MockResponse()
            .setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
        headers.forEach { (k, v) -> response.setHeader(k, v) }
        server.enqueue(response)
    }

    private fun deprecatedRequest() =
        ChatRequest(model = "claude-sonnet-4-6", messages = listOf(ChatMessage.user("hi")))

    @Test
    fun modelListReadsDeprecatedAndReplacement() = runTest {
        enqueue(
            200,
            """{"models":[
              {"id":"claude-sonnet-4-6","provider":"anthropic","display_name":"Claude Sonnet 4.6","deprecated":true,"replacement":"claude-sonnet-5-5"},
              {"id":"claude-sonnet-5-5","provider":"anthropic","display_name":"Claude Sonnet 5.5"}]}""",
        )
        val models = client.listModels()
        assertTrue(models[0].deprecated)
        assertEquals("claude-sonnet-5-5", models[0].replacement)
        assertFalse(models[1].deprecated)
        assertNull(models[1].replacement)
    }

    @Test
    fun chatNamingADeprecatedModelCarriesTheReplacement() = runTest {
        enqueue(400, deprecatedBody, mapOf("Qai-Model-Replacement" to "claude-sonnet-5-5"))
        try {
            client.chat(deprecatedRequest())
            fail("expected QuantumApiException")
        } catch (e: QuantumApiException) {
            assertEquals(400, e.statusCode)
            assertTrue(e.isModelDeprecated)
            assertEquals("claude-sonnet-5-5", e.replacement)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun chatStreamNamingADeprecatedModelThrowsBeforeAnyEvent() = runTest {
        enqueue(400, deprecatedBody, mapOf("Qai-Model-Replacement" to "claude-sonnet-5-5"))
        try {
            client.chatStream(deprecatedRequest()).collect { fail("no event expected") }
            fail("expected QuantumApiException")
        } catch (e: QuantumApiException) {
            assertTrue(e.isModelDeprecated)
            assertEquals("claude-sonnet-5-5", e.replacement)
        }
    }

    @Test
    fun anErrorWithoutTheHeaderHasNoReplacement() = runTest {
        enqueue(400, """{"error":{"message":"bad","type":"invalid_request","code":"INVALID_REQUEST"}}""")
        try {
            client.chat(deprecatedRequest())
            fail("expected QuantumApiException")
        } catch (e: QuantumApiException) {
            assertFalse(e.isModelDeprecated)
            assertNull(e.replacement)
        }
    }

    @Test
    fun getPricingReadsTheMapKeyedByModelIdSortedById() = runTest {
        enqueue(
            200,
            """{"pricing":{
              "grok-imagine-image":{"provider":"xai","model":"grok-imagine-image","display_name":"Grok Imagine","category":"Image","per_unit_price":0.077,"price_unit":"per image"},
              "claude-sonnet-5-5":{"provider":"anthropic","model":"claude-sonnet-5-5","display_name":"Claude Sonnet 5.5","category":"Text","input_per_million":3.3,"output_per_million":16.5}},
              "count":2,"margin":0.1}""",
        )
        val pricing = client.getPricing()
        assertEquals(listOf("claude-sonnet-5-5", "grok-imagine-image"), pricing.map { it.id })
        assertEquals(3.3, pricing[0].inputPerMillion, 0.0)
        assertEquals("Grok Imagine", pricing[1].displayName)
    }
}
