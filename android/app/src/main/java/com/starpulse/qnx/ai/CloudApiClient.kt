package com.starpulse.qnx.ai

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Minimal cloud LLM client over HttpURLConnection (no SDK dependency).
 * Key prefix picks the provider: `sk-` = OpenAI Chat Completions, anything else = Gemini API.
 * Token counts come from the provider's own usage fields; cost is an estimate from list prices.
 */
class CloudApiClient {

    data class Result(
        val text: String,
        val engine: String,
        val inputTokens: Int,
        val outputTokens: Int,
        val estimatedCostUsd: Double,
    )

    /** Blocking call. Run on Dispatchers.IO. Throws on any HTTP or parse failure. */
    fun generate(apiKey: String, systemPrompt: String, userPrompt: String): Result =
        if (apiKey.startsWith("sk-")) openAi(apiKey, systemPrompt, userPrompt)
        else gemini(apiKey, systemPrompt, userPrompt)

    private fun openAi(key: String, system: String, user: String): Result {
        val body = JSONObject().apply {
            put("model", OPENAI_MODEL)
            put("temperature", 0.2)
            put("max_tokens", 220)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", system))
                put(JSONObject().put("role", "user").put("content", user))
            })
        }
        val json = post(
            URL("https://api.openai.com/v1/chat/completions"),
            body,
            mapOf("Authorization" to "Bearer $key"),
        )
        val text = json.getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content").trim()
        val usage = json.optJSONObject("usage")
        val inTok = usage?.optInt("prompt_tokens") ?: 0
        val outTok = usage?.optInt("completion_tokens") ?: 0
        return Result(
            text, "openai:$OPENAI_MODEL", inTok, outTok,
            inTok * OPENAI_IN_USD_PER_MTOK / 1e6 + outTok * OPENAI_OUT_USD_PER_MTOK / 1e6,
        )
    }

    private fun gemini(key: String, system: String, user: String): Result {
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            put("contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))
            ))
            put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 400))
        }
        val url = URL(
            "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent?key=" +
                URLEncoder.encode(key, "UTF-8")
        )
        val json = post(url, body, emptyMap())
        val parts = json.getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val text = buildString {
            for (i in 0 until parts.length()) append(parts.getJSONObject(i).optString("text"))
        }.trim()
        val usage = json.optJSONObject("usageMetadata")
        val inTok = usage?.optInt("promptTokenCount") ?: 0
        val outTok = (usage?.optInt("candidatesTokenCount") ?: 0) + (usage?.optInt("thoughtsTokenCount") ?: 0)
        return Result(
            text, "gemini:$GEMINI_MODEL", inTok, outTok,
            inTok * GEMINI_IN_USD_PER_MTOK / 1e6 + outTok * GEMINI_OUT_USD_PER_MTOK / 1e6,
        )
    }

    private fun post(url: URL, body: JSONObject, headers: Map<String, String>): JSONObject {
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(200)}")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val OPENAI_MODEL = "gpt-4o-mini"
        const val GEMINI_MODEL = "gemini-2.5-flash"
        // Published list prices (USD per 1M tokens) used only for the cost *estimate*.
        private const val OPENAI_IN_USD_PER_MTOK = 0.15
        private const val OPENAI_OUT_USD_PER_MTOK = 0.60
        private const val GEMINI_IN_USD_PER_MTOK = 0.30
        private const val GEMINI_OUT_USD_PER_MTOK = 2.50
    }
}
