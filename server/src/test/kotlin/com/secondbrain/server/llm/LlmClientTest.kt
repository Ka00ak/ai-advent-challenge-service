package com.secondbrain.server.llm

import com.secondbrain.server.config.AppConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class LlmClientTest {
    private val config = AppConfig(
        deepSeekApiKey = "test-key",
        deepSeekBaseUrl = "https://api.deepseek.com",
        deepSeekModel = "deepseek-flash",
        corsAllowedHosts = emptyList(),
    )

    @Test
    fun encodesEmptyObjectArgumentsInToolCalls() {
        val request = LlmRequest(
            messages = listOf(
                LlmMessage(role = "system", content = "system"),
                LlmMessage(role = "user", content = "hello"),
                LlmMessage(
                    role = "assistant",
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "call-1", name = "count_notes", arguments = "{}"),
                    ),
                ),
                LlmMessage(role = "tool", content = "{}", toolCallId = "call-1", name = "count_notes"),
            ),
        )

        val body = Json.parseToJsonElement(OpenAiCompatibleLlmClient(config).encodeRequest(request))
        val assistantMessage = body.jsonObject["messages"]!!.jsonArray[2].jsonObject
        val function = assistantMessage["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject

        assertEquals("count_notes", function["name"]!!.jsonPrimitive.content)
        assertEquals("{}", function["arguments"]!!.jsonPrimitive.content)
    }
}
