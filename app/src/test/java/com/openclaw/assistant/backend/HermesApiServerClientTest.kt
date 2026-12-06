package com.openclaw.assistant.backend

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesApiServerClientTest {

    private fun client(model: String? = null, useRunsApi: Boolean = false) = HermesApiServerClient(
        AgentBackendConfig(
            displayName = "Hermes",
            type = BackendType.HERMES_API_SERVER,
            baseUrl = "http://host:8642",
            apiKeyOrToken = "key-123",
            modelName = model,
            useRunsApi = useRunsApi,
        ),
    )

    @Test fun `chat body uses default model when none provided`() {
        val body = client().buildChatRequestBody(listOf(AgentMessage.user("hi")), stream = true)
        assertTrue(body.contains("\"model\":\"default\""))
        assertTrue(body.contains("\"stream\":true"))
        assertTrue(body.contains("\"role\":\"user\""))
        assertTrue(body.contains("\"content\":\"hi\""))
    }

    @Test fun `chat body honors custom model`() {
        val body = client(model = "hermes-large").buildChatRequestBody(listOf(AgentMessage.user("hi")), stream = false)
        assertTrue(body.contains("\"model\":\"hermes-large\""))
        assertTrue(body.contains("\"stream\":false"))
    }

    @Test fun `runs body includes Hermes input and message history`() {
        val body = client(useRunsApi = true).buildRunsRequestBody(
            listOf(
                AgentMessage.system("be concise"),
                AgentMessage.user("first"),
                AgentMessage.assistant("ok"),
                AgentMessage.user("latest"),
            ),
        )
        assertTrue("Runs must inherit the configured server model", !body.contains("\"model\""))
        assertTrue(body.contains("\"input\":\"latest\""))
        assertTrue(body.contains("\"role\":\"system\""))
        assertTrue(body.contains("\"content\":\"first\""))
    }

    @Test fun `runs body treats default alias as server model rather than provider override`() {
        val body = client(model = "default", useRunsApi = true)
            .buildRunsRequestBody(listOf(AgentMessage.user("hi")))
        assertTrue(!body.contains("\"model\""))
    }

    @Test fun `runs body preserves an explicitly selected model`() {
        val body = client(model = "hermes-large", useRunsApi = true)
            .buildRunsRequestBody(listOf(AgentMessage.user("hi")))
        assertTrue(body.contains("\"model\":\"hermes-large\""))
    }

    @Test fun `tool progress event is parsed to ToolProgress`() {
        val ev = SseEvent(event = "hermes.tool.progress", data = """{"tool":"web.search","stage":"started","detail":"q=hi"}""")
        val collected = StringBuilder()
        val mapped = client().mapSseEvent(ev, collected)
        assertTrue(mapped is AgentEvent.ToolProgress)
        val tp = mapped as AgentEvent.ToolProgress
        assertEquals("web.search", tp.tool)
        assertEquals("started", tp.stage)
        assertEquals("q=hi", tp.detail)
    }

    @Test fun `token delta accumulates content`() {
        val collected = StringBuilder()
        val c = client()
        val a = c.mapSseEvent(SseEvent(null, """{"choices":[{"delta":{"content":"Hel"}}]}"""), collected)
        val b = c.mapSseEvent(SseEvent(null, """{"choices":[{"delta":{"content":"lo"}}]}"""), collected)
        assertTrue(a is AgentEvent.TokenDelta && (a as AgentEvent.TokenDelta).text == "Hel")
        assertTrue(b is AgentEvent.TokenDelta && (b as AgentEvent.TokenDelta).text == "lo")
        assertEquals("Hello", collected.toString())
    }

    @Test fun `DONE sentinel completes with collected text`() {
        val collected = StringBuilder("world")
        val mapped = client().mapSseEvent(SseEvent(null, "[DONE]"), collected)
        assertTrue(mapped is AgentEvent.Completed)
        assertEquals("world", (mapped as AgentEvent.Completed).finalText)
    }

    @Test fun `finish_reason completes stream`() {
        val collected = StringBuilder("x")
        val ev = SseEvent(null, """{"choices":[{"finish_reason":"stop","delta":{}}]}""")
        val mapped = client().mapSseEvent(ev, collected)
        assertTrue(mapped is AgentEvent.Completed)
    }

    @Test fun `initial assistant role chunk does not complete before answer arrives`() {
        val c = client()
        val collected = StringBuilder()
        val initial = c.mapSseEvent(
            SseEvent(null, """{"choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}"""),
            collected,
        )
        assertNull("The initial role chunk must not end the request before Hermes answers", initial)
        val answer = c.mapSseEvent(
            SseEvent(null, """{"choices":[{"index":0,"delta":{"content":"HERMES_OK"},"finish_reason":null}]}"""),
            collected,
        )
        assertTrue(answer is AgentEvent.TokenDelta)
        val completed = c.mapSseEvent(
            SseEvent(null, """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""),
            collected,
        )
        assertEquals("HERMES_OK", (completed as AgentEvent.Completed).finalText)
    }

    @Test fun `null content does not become spoken text or finish a streaming request`() {
        val collected = StringBuilder()
        val mapped = client().mapSseEvent(
            SseEvent(null, """{"choices":[{"delta":{"content":null},"finish_reason":null}]}"""),
            collected,
        )
        assertNull(mapped)
        assertEquals("", collected.toString())
    }

    @Test fun `streaming request reads answer after Hermes initial role event`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            // Wire shape captured from the deployed Hermes server on agentbox.
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{\"content\":\"HERMES_OK\"},\"finish_reason\":null}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
            )
            val c = HermesApiServerClient(
                AgentBackendConfig(
                    displayName = "Hermes",
                    type = BackendType.HERMES_API_SERVER,
                    baseUrl = server.url("/").toString(),
                    useRunsApi = false,
                    useStreaming = true,
                ),
            )
            val events = mutableListOf<AgentEvent>()
            c.sendMessage(listOf(AgentMessage.user("Diagnostic check"))).collect { events.add(it) }
            assertEquals(
                "HERMES_OK",
                events.filterIsInstance<AgentEvent.Completed>().single().finalText,
            )
            assertEquals("HERMES_OK", events.filterIsInstance<AgentEvent.TokenDelta>().single().text)
            assertEquals("/v1/chat/completions", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test fun `runs message delta accumulates content`() {
        val collected = StringBuilder()
        val mapped = client().mapSseEvent(
            SseEvent(null, """{"event":"message.delta","run_id":"r1","delta":"Hi"}"""),
            collected,
            runIdHint = "r1",
        )
        assertTrue(mapped is AgentEvent.TokenDelta)
        assertEquals("Hi", collected.toString())
    }

    @Test fun `reasoning events are not shown as tool progress`() {
        val mapped = client().mapSseEvent(
            SseEvent(null, """{"event":"reasoning.available","text":"internal thoughts"}"""),
            StringBuilder(),
        )
        assertNull(mapped)
    }

    @Test fun `runs failed event maps to error`() {
        val mapped = client().mapSseEvent(
            SseEvent(null, """{"event":"run.failed","error":"bad provider"}"""),
            StringBuilder(),
        )
        assertTrue(mapped is AgentEvent.Error)
        assertEquals("bad provider", (mapped as AgentEvent.Error).message)
    }
}
