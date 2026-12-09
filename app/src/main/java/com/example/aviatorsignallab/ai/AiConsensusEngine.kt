package com.example.aviatorsignallab.ai

import android.util.Log
import com.example.aviatorsignallab.engine.colour.ColourDraw
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Optional external AI consensus adapter supporting OpenAI (gpt-4o-mini) and Google Gemini (2.5 Flash)
 * for Colour Prediction secondary confirmation. Local quantitative models remain primary.
 */
object AiConsensusEngine {

    private const val TAG = "AiConsensusEngine"

    enum class AiProvider(val code: String, val displayName: String, val defaultModel: String) {
        OPENAI("OPENAI", "OpenAI (gpt-4o-mini)", "gpt-4o-mini"),
        GEMINI("GEMINI", "Google Gemini (2.5 Flash)", "gemini-2.5-flash");

        companion object {
            fun fromCode(code: String): AiProvider =
                entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: OPENAI
        }
    }

    data class AiPredictionResult(
        val provider: AiProvider,
        val recommendedSize: String,
        val sizeConfidencePct: Int,
        val recommendedColor: String,
        val recommendedNumbers: List<Int>,
        val pattern: String,
        val reasoning: String
    )

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun testConnection(provider: AiProvider, apiKey: String): Pair<Boolean, String> {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return Pair(false, "API Key is empty")
        }

        return try {
            when (provider) {
                AiProvider.OPENAI -> {
                    val payload = JSONObject().apply {
                        put("model", provider.defaultModel)
                        put("messages", JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("content", "ping")
                            })
                        })
                        put("max_tokens", 5)
                    }

                    val request = Request.Builder()
                        .url("https://api.openai.com/v1/chat/completions")
                        .addHeader("Authorization", "Bearer $trimmedKey")
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            Pair(true, "OpenAI Connected (gpt-4o-mini ready)")
                        } else {
                            val errBody = response.body?.string() ?: ""
                            val errMsg = try {
                                JSONObject(errBody).getJSONObject("error").getString("message")
                            } catch (_: Exception) {
                                "HTTP ${response.code}: ${response.message}"
                            }
                            Pair(false, "OpenAI Error: $errMsg")
                        }
                    }
                }

                AiProvider.GEMINI -> {
                    val payload = JSONObject().apply {
                        put("contents", JSONArray().apply {
                            put(JSONObject().apply {
                                put("parts", JSONArray().apply {
                                    put(JSONObject().apply { put("text", "ping") })
                                })
                            })
                        })
                    }

                    val url = "https://generativelanguage.googleapis.com/v1beta/models/${provider.defaultModel}:generateContent?key=$trimmedKey"
                    val request = Request.Builder()
                        .url(url)
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            Pair(true, "Gemini Connected (${provider.defaultModel} ready)")
                        } else {
                            Pair(false, "Gemini Error: HTTP ${response.code} (${response.message})")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Test connection error: ${e.message}", e)
            Pair(false, "Network error: ${e.message ?: "Could not connect"}")
        }
    }

    fun analyzeRounds(
        provider: AiProvider,
        apiKey: String,
        history: List<ColourDraw>,
        targetPeriod: String
    ): AiPredictionResult? {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank() || history.isEmpty()) return null

        val recentRounds = history.take(20)
        val promptBuilder = StringBuilder()
        promptBuilder.append("Analyze these recent WinGo Colour Prediction draws (newest first):\n")
        recentRounds.forEachIndexed { idx, draw ->
            promptBuilder.append("${idx + 1}. Period=${draw.periodId} Digit=${draw.number} Colour=${draw.colour} Size=${draw.size}\n")
        }
        promptBuilder.append("\nTarget Period: $targetPeriod\n")
        promptBuilder.append("Forecast the primary Colour (RED or GREEN), Size (BIG or SMALL), and top 3 digits (0-9). Output JSON only.")

        val prompt = promptBuilder.toString()

        return try {
            when (provider) {
                AiProvider.OPENAI -> callOpenAi(trimmedKey, prompt)
                AiProvider.GEMINI -> callGemini(trimmedKey, prompt)
            }
        } catch (e: Exception) {
            Log.e(TAG, "AI analysis error: ${e.message}", e)
            null
        }
    }

    private fun callOpenAi(apiKey: String, prompt: String): AiPredictionResult? {
        val payload = JSONObject().apply {
            put("model", AiProvider.OPENAI.defaultModel)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put(
                        "content",
                        "You are a quantitative sequence analyst. Return JSON only: {\"recommendedColor\":\"RED\"|\"GREEN\",\"recommendedSize\":\"BIG\"|\"SMALL\",\"sizeConfidencePct\":50-75,\"recommendedNumbers\":[int,int,int],\"pattern\":\"short name\",\"reasoning\":\"1 concise sentence\"}"
                    )
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            })
            put("response_format", JSONObject().apply { put("type", "json_object") })
            put("temperature", 0.2)
            put("max_tokens", 150)
        }

        val request = Request.Builder()
            .url("https://api.openai.com/v1/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string() ?: return null
            val root = JSONObject(body)
            val choices = root.getJSONArray("choices")
            if (choices.length() == 0) return null
            val content = choices.getJSONObject(0).getJSONObject("message").getString("content")
            return parsePredictionJson(AiProvider.OPENAI, content)
        }
    }

    private fun callGemini(apiKey: String, prompt: String): AiPredictionResult? {
        val systemInstruction = "You are a quantitative sequence analyst. Output valid JSON only with keys: recommendedColor ('RED' or 'GREEN'), recommendedSize ('BIG' or 'SMALL'), sizeConfidencePct (int 50-75), recommendedNumbers (array of 3 ints 0-9), pattern (short string), reasoning (1 concise sentence)."
        val fullPrompt = "$systemInstruction\n\n$prompt"

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", fullPrompt) })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("response_mime_type", "application/json")
                put("temperature", 0.2)
                put("maxOutputTokens", 150)
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/${AiProvider.GEMINI.defaultModel}:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string() ?: return null
            val root = JSONObject(body)
            val candidates = root.getJSONArray("candidates")
            if (candidates.length() == 0) return null
            val parts = candidates.getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            if (parts.length() == 0) return null
            val content = parts.getJSONObject(0).getString("text")
            return parsePredictionJson(AiProvider.GEMINI, content)
        }
    }

    private fun parsePredictionJson(provider: AiProvider, rawJson: String): AiPredictionResult? {
        return try {
            val cleanJson = rawJson.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val obj = JSONObject(cleanJson)

            val size = obj.optString("recommendedSize", "BIG").uppercase()
            val validSize = if (size == "SMALL") "SMALL" else "BIG"
            val conf = obj.optInt("sizeConfidencePct", 55).coerceIn(50, 75)
            val color = obj.optString("recommendedColor", "GREEN").uppercase()
            val validColor = if (color == "RED") "RED" else "GREEN"

            val numbersList = mutableListOf<Int>()
            val numsArr = obj.optJSONArray("recommendedNumbers")
            if (numsArr != null) {
                for (i in 0 until numsArr.length()) {
                    val n = numsArr.optInt(i, -1)
                    if (n in 0..9 && !numbersList.contains(n)) {
                        numbersList.add(n)
                    }
                }
            }

            AiPredictionResult(
                provider = provider,
                recommendedSize = validSize,
                sizeConfidencePct = conf,
                recommendedColor = validColor,
                recommendedNumbers = numbersList.take(3),
                pattern = obj.optString("pattern", "AI_CONSENSUS"),
                reasoning = obj.optString("reasoning", "Pattern evaluated.")
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse AI JSON: ${e.message}", e)
            null
        }
    }
}
